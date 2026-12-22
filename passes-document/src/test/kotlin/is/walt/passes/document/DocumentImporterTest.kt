package `is`.walt.passes.document

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import `is`.walt.passes.barcode.android.BarcodeImageDecoder
import `is`.walt.passes.barcode.android.BarcodeImageSource
import `is`.walt.passes.core.BarcodeDecodeResult
import `is`.walt.passes.core.DecodeFailureReason
import `is`.walt.passes.core.ScannableFormat
import `is`.walt.passes.document.DefaultDocumentImporter.ImageDecodeOutcome
import `is`.walt.passes.image.android.ImageDecodeRejectedKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * JVM orchestration tests for [DocumentImporter] — the trust-claim-bearing sniff/branch/map.
 * The two isolated backends are replaced by seams (no live binder, no real decode), so this
 * suite verifies exactly the importer's own contribution: which backend each magic gets routed
 * to, that the buffered ORIGINAL bytes reach `persist`, and how each backend outcome folds onto
 * [DocumentImportResult]. The real memfd + bind path is covered on device.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
internal class DocumentImporterTest : DocumentImporterTestBase() {

    @Test
    fun pdfMagicRoutesToThePdfBackendAndForwardsOriginalBytesToPersist() = runTest {
        var seenByBackend: ByteArray? = null
        val persisted = mutableListOf<DocumentPersist>()
        val importer = importer(
            pdfImport = { bytes, label, _, persist ->
                seenByBackend = bytes
                persist(label, bytes, 3, byteArrayOf(9, 9))
                PdfImportResult.Imported(pdfDoc(label, bytes.size.toLong(), pageCount = 3))
            },
        )

        val result = importer.importUnread(source(pdfBytes), "boarding.pdf") { persisted += it }

        assertThat(result).isInstanceOf(DocumentImportResult.ImportedPdf::class.java)
        assertThat(seenByBackend).isEqualTo(pdfBytes)
        val pdf = persisted.single() as DocumentPersist.Pdf
        assertThat(pdf.label).isEqualTo("boarding.pdf")
        assertThat(pdf.bytes).isEqualTo(pdfBytes)
        assertThat(pdf.pageCount).isEqualTo(3)
        assertThat(pdf.thumbnailBytes).isEqualTo(byteArrayOf(9, 9))
    }

    @Test
    fun pdfBackendStorageHandoffFailureHoistsToTheSharedArm() = runTest {
        val importer = importer(
            pdfImport = { _, _, _, _ ->
                PdfImportResult.Rejected(DocumentRejectedKind.StorageHandoffFailed)
            },
        )
        val result = importer.importUnread(source(pdfBytes), "x.pdf") {}
        assertThat(result).isEqualTo(DocumentImportResult.StorageHandoffFailed)
    }

    @Test
    fun pdfBackendOtherRejectionMapsToPdfRejectedWithTheSameKind() = runTest {
        val importer = importer(
            pdfImport = { _, _, _, _ -> PdfImportResult.Rejected(DocumentRejectedKind.Encrypted) },
        )
        val result = importer.importUnread(source(pdfBytes), "x.pdf") {}
        assertThat(result).isEqualTo(DocumentImportResult.PdfRejected(DocumentRejectedKind.Encrypted))
    }

    @Test
    fun imageMagicRoutesToTheImageBackendAndPersistsOriginalBytesWithDimensions() = runTest {
        var maxPxRequested = -1
        val persisted = mutableListOf<DocumentPersist>()
        val telemetry = RecordingImageGuard()
        val importer = importer(
            imageTelemetry = telemetry,
            imageDecode = { _, maxPx, _ ->
                maxPxRequested = maxPx
                decoded(7, 800, 600)
            },
        )

        val result = importer.importUnread(source(pngBytes), "ticket.png") { persisted += it }

        val imported = result as DocumentImportResult.ImportedImage
        assertThat(imported.doc.widthPx).isEqualTo(800)
        assertThat(imported.doc.heightPx).isEqualTo(600)
        assertThat(imported.doc.byteCount).isEqualTo(pngBytes.size.toLong())
        // importedAt is stamped from the injected wall clock, not System.currentTimeMillis().
        assertThat(imported.doc.importedAtEpochMs).isEqualTo(FIXED_WALL_CLOCK_MS)
        assertThat(maxPxRequested).isEqualTo(DocumentImportConfig.DEFAULT_MAX_IMAGE_DECODE_PX)
        val image = persisted.single() as DocumentPersist.Image
        assertThat(image.bytes).isEqualTo(pngBytes)
        assertThat(image.format).isEqualTo(ImageFormat.Png)
        assertThat(image.widthPx).isEqualTo(800)
        assertThat(image.thumbnailBytes).isEqualTo(byteArrayOf(7))
        assertThat(telemetry.events).containsExactly("started", "ok:Png:800:600").inOrder()
    }

    @Test
    fun imageDecodeRejectionMapsToImageRejectedAndEmitsDecodeTelemetry() = runTest {
        val telemetry = RecordingImageGuard()
        val importer = importer(
            imageTelemetry = telemetry,
            imageDecode = { _, _, _ -> ImageDecodeOutcome.Rejected(ImageDecodeRejectedKind.DimensionsTooLarge) },
        )
        val result = importer.importUnread(source(pngBytes), "big.png") {}
        assertThat(result)
            .isEqualTo(DocumentImportResult.ImageRejected(ImageDecodeRejectedKind.DimensionsTooLarge))
        assertThat(telemetry.events).containsExactly("started", "failed:Decode").inOrder()
    }

    @Test
    fun imagePersistFailureHoistsToStorageHandoffAndEmitsStorageTelemetry() = runTest {
        val telemetry = RecordingImageGuard()
        val importer = importer(
            imageTelemetry = telemetry,
            imageDecode = { _, _, _ -> decoded(1, 10, 10) },
        )
        val result = importer.importUnread(source(pngBytes), "ticket.png") { error("db down") }
        assertThat(result).isEqualTo(DocumentImportResult.StorageHandoffFailed)
        assertThat(telemetry.events).containsExactly("started", "failed:StorageHandoff").inOrder()
    }

    @Test
    fun unrecognizedBytesReturnUnrecognizedAndTouchNoBackend() = runTest {
        var pdfCalled = false
        var imageCalled = false
        val importer = importer(
            pdfImport = { _, _, _, _ ->
                pdfCalled = true
                PdfImportResult.Rejected(DocumentRejectedKind.NotAPdf)
            },
            imageDecode = { _, _, _ ->
                imageCalled = true
                ImageDecodeOutcome.Rejected(ImageDecodeRejectedKind.NotAnImage)
            },
        )
        val result = importer.importUnread(source(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)), "mystery.bin") {}
        assertThat(result).isEqualTo(DocumentImportResult.Unrecognized)
        assertThat(pdfCalled).isFalse()
        assertThat(imageCalled).isFalse()
    }

    // -- composite artifact ----------------------------------------------------------

    @Test
    fun imageWithBarcodeRoutesToCompositeAndPersistsPayloadAndFormat() = runTest {
        var extractSawBytes: ByteArray? = null
        val persisted = mutableListOf<DocumentPersist>()
        val importer = importer(
            imageDecode = { _, _, _ -> decoded(7, 640, 480) },
            barcodeExtract = { bytes ->
                extractSawBytes = bytes
                BarcodeDecodeResult.DecodedBarcode("PASS-12345", ScannableFormat.Code128)
            },
        )

        val result = importer.import(
            source = source(pngBytes),
            displayLabel = "card.png",
            lookForCode = true,
            confirm = { KEEP },
            persist = { persisted += it },
        )

        val imported = result as DocumentImportResult.ImportedBarcodedImage
        assertThat(imported.doc.widthPx).isEqualTo(640)
        assertThat(imported.doc.heightPx).isEqualTo(480)
        assertThat(imported.doc.barcodePayload).isEqualTo("PASS-12345")
        assertThat(imported.doc.barcodeFormat).isEqualTo(ScannableFormat.Code128)
        assertThat(imported.doc.byteCount).isEqualTo(pngBytes.size.toLong())
        // The barcode decoder saw the SAME ORIGINAL bytes the image decoder did.
        assertThat(extractSawBytes).isEqualTo(pngBytes)
        val persistedComposite = persisted.single() as DocumentPersist.BarcodedImage
        assertThat(persistedComposite.bytes).isEqualTo(pngBytes)
        assertThat(persistedComposite.format).isEqualTo(ImageFormat.Png)
        assertThat(persistedComposite.barcodePayload).isEqualTo("PASS-12345")
        assertThat(persistedComposite.barcodeFormat).isEqualTo(ScannableFormat.Code128)
        assertThat(persistedComposite.thumbnailBytes).isEqualTo(byteArrayOf(7))
    }

    @Test
    fun imageWithNoBarcodeDegradesToPlainImage() = runTest {
        val persisted = mutableListOf<DocumentPersist>()
        val importer = importer(
            imageDecode = { _, _, _ -> decoded(7, 100, 100) },
            barcodeExtract = { BarcodeDecodeResult.NoBarcodeFound },
        )

        val result = importer.import(
            source = source(pngBytes),
            displayLabel = "plain.png",
            lookForCode = true,
            confirm = { KEEP },
            persist = { persisted += it },
        )

        assertThat(result).isInstanceOf(DocumentImportResult.ImportedImage::class.java)
        val image = persisted.single() as DocumentPersist.Image
        assertThat(image.barcodeExtraction).isEqualTo(BarcodeExtractionOutcome.NoCodeFound)
    }

    @Test
    fun barcodeExtractionFailureDegradesToPlainImageRatherThanFailingImport() = runTest {
        val persisted = mutableListOf<DocumentPersist>()
        val importer = importer(
            imageDecode = { _, _, _ -> decoded(7, 100, 100) },
            barcodeExtract = { BarcodeDecodeResult.DecodeFailed(DecodeFailureReason.ImageDecodeFailed) },
        )
        val result = importer.import(
            source = source(pngBytes),
            displayLabel = "plain.png",
            lookForCode = true,
            confirm = { KEEP },
            persist = { persisted += it },
        )
        assertThat(result).isInstanceOf(DocumentImportResult.ImportedImage::class.java)
        val image = persisted.single() as DocumentPersist.Image
        assertThat(image.barcodeExtraction)
            .isEqualTo(BarcodeExtractionOutcome.Failed(DecodeFailureReason.ImageDecodeFailed))
    }

    // -- degrade reasons stay distinguishable ----------------------------------------

    @Test
    fun timedOutAndOversizeExtractionsProduceDistinguishableReasonsAtTheSeam() = runTest {
        // The acceptance case: a watchdog kill and an oversize rejection both degrade to a plain
        // image, but they must NOT read alike to the consumer — a timeout is a load signal a
        // user-initiated retry may clear, an oversize image never will.
        val timedOut = persistedImageFor(DecodeFailureReason.DecodeTimedOut)
        val oversize = persistedImageFor(DecodeFailureReason.ImageTooLarge)

        assertThat(timedOut.barcodeExtraction)
            .isEqualTo(BarcodeExtractionOutcome.Failed(DecodeFailureReason.DecodeTimedOut))
        assertThat(oversize.barcodeExtraction)
            .isEqualTo(BarcodeExtractionOutcome.Failed(DecodeFailureReason.ImageTooLarge))
        assertThat(timedOut.barcodeExtraction).isNotEqualTo(oversize.barcodeExtraction)
        // ...and neither collapses onto the genuinely code-free outcome.
        assertThat(timedOut.barcodeExtraction).isNotEqualTo(BarcodeExtractionOutcome.NoCodeFound)
        assertThat(oversize.barcodeExtraction).isNotEqualTo(BarcodeExtractionOutcome.NoCodeFound)
    }

    @Test
    fun everyDecodeFailureReasonReachesTheSeamVerbatim() = runTest {
        // No reason is folded into a neighbour on the way through the importer; the consumer sees
        // the decoder's own bucket, including the DecoderUnavailable/DecodeTimedOut split.
        for (reason in DecodeFailureReason.entries) {
            assertThat(persistedImageFor(reason).barcodeExtraction)
                .isEqualTo(BarcodeExtractionOutcome.Failed(reason))
        }
    }

    @Test
    fun aDeclinedReadDegradesToAPlainImageNamingItselfAndCarryingNoPayload() = runTest {
        // A BCBP payload carries passenger name and PNR: the degrade reason says the user declined,
        // never what they declined.
        val persisted = mutableListOf<DocumentPersist>()
        val importer = importer(
            imageDecode = { _, _, _ -> decoded(7, 100, 100) },
            barcodeExtract = { BarcodeDecodeResult.DecodedBarcode(SECRET_PAYLOAD, ScannableFormat.Aztec) },
        )

        val result = importer.import(
            source = source(pngBytes),
            displayLabel = "boarding.png",
            lookForCode = true,
            confirm = { LEAVE_OUT },
            persist = { persisted += it },
        )

        assertThat(result).isInstanceOf(DocumentImportResult.ImportedImage::class.java)
        val image = persisted.single() as DocumentPersist.Image
        assertThat(image.barcodeExtraction).isEqualTo(BarcodeExtractionOutcome.Declined)
        assertThat(image.barcodeExtraction.toString()).doesNotContain(SECRET_PAYLOAD)
    }

    @Test
    fun aHostThatDoesNotLookForACodeGetsAPlainImageAndNoDecodeRuns() = runTest {
        // No isolated barcode round-trip, and a present code never silently produces a composite.
        var extractionCalled = false
        val persisted = mutableListOf<DocumentPersist>()
        val importer = importer(
            imageDecode = { _, _, _ -> decoded(7, 100, 100) },
            barcodeExtract = {
                extractionCalled = true
                BarcodeDecodeResult.DecodedBarcode("INCIDENTAL", ScannableFormat.Qr)
            },
        )

        val result = importer.importUnread(source(pngBytes), "photo.png") { persisted += it }

        assertThat(extractionCalled).isFalse()
        assertThat(result).isInstanceOf(DocumentImportResult.ImportedImage::class.java)
        val image = persisted.single() as DocumentPersist.Image
        // NotAttempted, not NoCodeFound: nothing looked at the image, so absence is unknown.
        assertThat(image.barcodeExtraction).isEqualTo(BarcodeExtractionOutcome.NotAttempted)
    }

    @Test
    fun pdfWithEmbeddedBytesNeverRunsBarcodeExtraction() = runTest {
        var extractionCalled = false
        val importer = importer(
            pdfImport = { _, _, _, _ -> PdfImportResult.Imported(pdfDoc("x.pdf", 10, 1)) },
            barcodeExtract = {
                extractionCalled = true
                BarcodeDecodeResult.NoBarcodeFound
            },
        )
        // Opt in to composites; the PDF branch must STILL never run image-barcode extraction.
        importer.import(
            source = source(pdfBytes),
            displayLabel = "x.pdf",
            lookForCode = true,
            confirm = { KEEP },
            persist = {},
        )
        assertThat(extractionCalled).isFalse()
    }

    @Test
    fun pdfBelowTheMemfdFloorIsRejectedBeforeAnyBackendRuns() = runTest {
        var backendCalled = false
        val importer = importer(
            sdkInt = 29,
            pdfImport = { _, _, _, _ ->
                backendCalled = true
                PdfImportResult.Rejected(DocumentRejectedKind.NotAPdf)
            },
        )
        val result = importer.importUnread(source(pdfBytes), "x.pdf") {}
        assertThat(result)
            .isEqualTo(DocumentImportResult.PdfRejected(DocumentRejectedKind.UnsupportedAndroidVersion))
        assertThat(backendCalled).isFalse()
    }

    @Test
    fun pdfBelowTheMemfdFloorReportsUnsupportedVersionTelemetry() = runTest {
        val events = mutableListOf<DocumentRejectedKind>()
        val guard = object : DocumentTelemetryGuard by DocumentTelemetryGuard.NoOp {
            override fun onImportFailed(event: DocumentImportFailedEvent) {
                events += event.outcome
            }
        }
        val importer = importer(sdkInt = 29, pdfConfig = PdfImportConfig(telemetryGuard = guard))
        importer.importUnread(source(pdfBytes), "x.pdf") {}
        assertThat(events).containsExactly(DocumentRejectedKind.UnsupportedAndroidVersion)
    }

    @Test
    fun theMemfdFloorItselfIsAccepted() = runTest {
        val importer = importer(
            sdkInt = 30,
            pdfImport = { _, label, _, _ -> PdfImportResult.Imported(pdfDoc(label, 1L, 1)) },
            imageDecode = { _, _, _ -> decoded(1, 10, 10) },
        )
        assertThat(importer.importUnread(source(pdfBytes), "x.pdf") {})
            .isInstanceOf(DocumentImportResult.ImportedPdf::class.java)
        assertThat(importer.importUnread(source(pngBytes), "x.png") {})
            .isInstanceOf(DocumentImportResult.ImportedImage::class.java)
    }

    @Test
    fun imageBelowTheMemfdFloorIsRejectedBeforeAnyBackendRuns() = runTest {
        var backendCalled = false
        val telemetry = RecordingImageGuard()
        val importer = importer(
            sdkInt = 29,
            imageTelemetry = telemetry,
            imageDecode = { _, _, _ ->
                backendCalled = true
                decoded(1, 10, 10)
            },
            barcodeExtract = {
                backendCalled = true
                BarcodeDecodeResult.NoBarcodeFound
            },
        )
        val result = importer.import(source(pngBytes), "x.png", lookForCode = true, confirm = { KEEP }) {}
        assertThat(result)
            .isEqualTo(DocumentImportResult.ImageRejected(ImageDecodeRejectedKind.DecoderUnavailable))
        assertThat(backendCalled).isFalse()
        assertThat(telemetry.events).containsExactly("started", "failed:Decode").inOrder()
    }

    @Test
    fun unrecognizedBytesBelowTheMemfdFloorStayUnrecognized() = runTest {
        val result = importer(sdkInt = 29).importUnread(source(byteArrayOf(1, 2, 3)), "x.bin") {}
        assertThat(result).isEqualTo(DocumentImportResult.Unrecognized)
    }

    @Test
    fun pdfSealFailureRejectsAsRendererFailedWithTelemetry() = runTest {
        val started = mutableListOf<String>()
        val guard = object : DocumentTelemetryGuard by DocumentTelemetryGuard.NoOp {
            override fun onImportStarted() { started += "started" }
            override fun onImportFailed(event: DocumentImportFailedEvent) { started += "failed:${event.outcome}" }
        }
        val importer = failingFactoryImporter(PdfImportConfig(telemetryGuard = guard))
        val result = importer.importUnread(source(pdfBytes), "x.pdf") {}
        assertThat(result).isEqualTo(DocumentImportResult.PdfRejected(DocumentRejectedKind.RendererFailed))
        assertThat(started).containsExactly("started", "failed:RendererFailed").inOrder()
    }

    @Test
    fun imageSealFailureRejectsAsDecodeFailedWithTerminalTelemetry() = runTest {
        val telemetry = RecordingImageGuard()
        val importer = failingFactoryImporter(imageTelemetry = telemetry)
        val result = importer.importUnread(source(pngBytes), "x.png") {}
        assertThat(result).isEqualTo(DocumentImportResult.ImageRejected(ImageDecodeRejectedKind.DecodeFailed))
        assertThat(telemetry.events).containsExactly("started", "failed:Decode").inOrder()
    }

    @Test
    fun barcodeSealFailureReturnsDecodeFailedSoTheImportDegrades() = runTest {
        val noBackend = object : BarcodeImageDecoder {
            override suspend fun decode(source: BarcodeImageSource): BarcodeDecodeResult =
                error("backend must not run")
        }
        val result = DefaultDocumentImporter.barcodeSeam(throwingFactory, noBackend)(pngBytes)
        assertThat(result).isEqualTo(BarcodeDecodeResult.DecodeFailed(DecodeFailureReason.SourceUnreadable))
        // And the orchestrator turns that into a plain image rather than failing the import.
        val importer = importer(
            imageDecode = { _, _, _ -> decoded(7, 10, 10) },
            barcodeExtract = DefaultDocumentImporter.barcodeSeam(throwingFactory, noBackend),
        )
        val imported = importer.import(source(pngBytes), "x.png", lookForCode = true, confirm = { KEEP }) {}
        assertThat(imported).isInstanceOf(DocumentImportResult.ImportedImage::class.java)
    }
}
