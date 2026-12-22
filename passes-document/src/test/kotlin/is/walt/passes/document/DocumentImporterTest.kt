package `is`.walt.passes.document

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import `is`.walt.passes.barcode.android.BarcodeImageDecoder
import `is`.walt.passes.barcode.android.BarcodeImageSource
import `is`.walt.passes.core.BarcodeDecodeResult
import `is`.walt.passes.core.DecodeFailureReason
import `is`.walt.passes.core.ScannableFormat
import `is`.walt.passes.document.DefaultDocumentImporter.ImageDecodeOutcome
import `is`.walt.passes.image.android.BoundedImageDecoder
import `is`.walt.passes.image.android.ImageDecodeRejectedKind
import `is`.walt.passes.image.android.ImageDecodeResult
import `is`.walt.passes.image.android.ImageSource
import `is`.walt.passes.isolation.PfdFactory
import `is`.walt.passes.pdf.android.PdfImportSource
import `is`.walt.passes.pdf.android.PdfImporter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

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
class DocumentImporterTest {

    @get:Rule
    val tmp: TemporaryFolder = TemporaryFolder()

    private val pngBytes = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4,
    )
    private val pdfBytes = "%PDF-1.7\n%binary".toByteArray()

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

    // -- composite artifact (wpass-8lu) ---------------------------------------------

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

    // -- degrade reasons stay distinguishable (wpass-pl7.5) --------------------------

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
        // the decoder's own bucket, including the DecoderUnavailable/DecodeTimedOut split wpass-qw3
        // exists to preserve.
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
    fun aQuestionThatThrowsStoresNothing() = runTest {
        val persisted = mutableListOf<DocumentPersist>()
        val importer = importer(
            imageDecode = { _, _, _ -> decoded(7, 100, 100) },
            barcodeExtract = { BarcodeDecodeResult.DecodedBarcode("CODE", ScannableFormat.Qr) },
        )

        val result = importer.import(
            source = source(pngBytes),
            displayLabel = "card.png",
            lookForCode = true,
            confirm = { error("confirm UI crashed") },
            persist = { persisted += it },
        )

        assertThat(result).isEqualTo(DocumentImportResult.StorageHandoffFailed)
        assertThat(persisted).isEmpty()
    }

    @Test
    fun aCancelledQuestionPropagatesOutOfImportAndPersistsNothing() = runTest {
        // How a host cancels the import: rethrown to preserve structured concurrency, with nothing stored.
        var persisted = false
        var propagated = false
        val importer = importer(
            imageDecode = { _, _, _ -> decoded(7, 100, 100) },
            barcodeExtract = { BarcodeDecodeResult.DecodedBarcode("CODE", ScannableFormat.Qr) },
        )

        try {
            importer.import(
                source = source(pngBytes),
                displayLabel = "card.png",
                lookForCode = true,
                confirm = { throw CancellationException("scope cancelled") },
                persist = { persisted = true },
            )
        } catch (_: CancellationException) {
            propagated = true
        }

        assertThat(propagated).isTrue()
        assertThat(persisted).isFalse()
    }

    @Test
    fun theHostIsAskedOnceWithThePictureTheReadingAndItsSizeBeforeAnythingIsStored() = runTest {
        val order = mutableListOf<String>()
        val questions = mutableListOf<DocumentImportQuestion>()
        val picture = decoded(7, 1536, 2048)
        val importer = importer(
            imageDecode = { _, _, _ -> picture },
            barcodeExtract = { BarcodeDecodeResult.DecodedBarcode("4006381333931", ScannableFormat.Ean13) },
        )

        importer.import(
            source = source(pngBytes),
            displayLabel = "card.png",
            lookForCode = true,
            confirm = {
                order += "asked"
                questions += it
                KEEP
            },
            persist = { order += "stored" },
        )

        assertThat(order).containsExactly("asked", "stored").inOrder()
        val question = questions.single() as DocumentImportQuestion.Image
        assertThat(question.preview).isSameInstanceAs(picture.preview)
        assertThat(question.byteCount).isEqualTo(pngBytes.size.toLong())
        assertThat(question.format).isEqualTo(ImageFormat.Png)
        assertThat(question.widthPx to question.heightPx).isEqualTo(1536 to 2048)
        val code = question.code as CodeOffer.Found
        assertThat(code.payload to code.format).isEqualTo("4006381333931" to ScannableFormat.Ean13)
        // What a log or a crash report would print of them.
        assertThat("$question $code").doesNotContain("4006381333931")
    }

    @Test
    fun theNameIsTheAnswersWhetherTheCodeIsKeptOrNot() = runTest {
        listOf(true, false).forEach { keep ->
            val persisted = mutableListOf<DocumentPersist>()
            val importer = importer(
                imageDecode = { _, _, _ -> decoded(7, 100, 100) },
                barcodeExtract = { BarcodeDecodeResult.DecodedBarcode("CODE", ScannableFormat.Qr) },
            )

            val result = importer.import(
                source = source(pngBytes),
                displayLabel = "IMG_0001.png",
                lookForCode = true,
                confirm = { DocumentImportAnswer(label = "Gym", keepCode = keep) },
                persist = { persisted += it },
            )

            val stored = when (result) {
                is DocumentImportResult.ImportedBarcodedImage -> result.doc.displayLabel
                is DocumentImportResult.ImportedImage -> result.doc.displayLabel
                else -> error("not stored: $result")
            }
            assertThat(stored).isEqualTo("Gym")
            assertThat(persisted.single().label).isEqualTo("Gym")
            assertThat(persisted.single() is DocumentPersist.BarcodedImage).isEqualTo(keep)
        }
    }

    @Test
    fun aCodeNoSurfaceCouldDrawIsNotOfferedAndCannotBeKept() = runTest {
        val refused = mapOf(
            "a control character" to BarcodeDecodeResult.DecodedBarcode("ABC\u202E123", ScannableFormat.Qr),
            "a wrong check digit" to BarcodeDecodeResult.DecodedBarcode("4006381333930", ScannableFormat.Ean13),
            "past the encoder" to BarcodeDecodeResult.DecodedBarcode("\u6F22".repeat(790), ScannableFormat.Pdf417),
        )

        refused.forEach { (why, read) ->
            val questions = mutableListOf<DocumentImportQuestion>()
            val persisted = mutableListOf<DocumentPersist>()
            val importer = importer(imageDecode = { _, _, _ -> decoded(7, 100, 100) }, barcodeExtract = { read })

            importer.import(
                source = source(pngBytes),
                displayLabel = "card.png",
                lookForCode = true,
                confirm = { KEEP.also { _ -> questions += it } },
                persist = { persisted += it },
            )

            val offer = (questions.single() as DocumentImportQuestion.Image).code
            assertWithMessage(why).that(offer).isEqualTo(CodeOffer.None(BarcodeExtractionOutcome.CannotBeDrawn))
            assertWithMessage(why).that((persisted.single() as DocumentPersist.Image).barcodeExtraction)
                .isEqualTo(BarcodeExtractionOutcome.CannotBeDrawn)
        }
    }

    @Test
    fun aPdfIsAskedAboutWithItsPageAndStoredUnderTheAnswersName() = runTest {
        val page = Bitmap.createBitmap(3, 4, Bitmap.Config.ARGB_8888)
        val questions = mutableListOf<DocumentImportQuestion>()
        val importer = importer(
            pdfImport = { bytes, _, confirm, persist ->
                val label = checkNotNull(confirm)(2, page)
                persist(label, bytes, 2, byteArrayOf(9))
                PdfImportResult.Imported(pdfDoc(label, bytes.size.toLong(), pageCount = 2))
            },
        )

        val result = importer.import(
            source = source(pdfBytes),
            displayLabel = "scan.pdf",
            lookForCode = true,
            confirm = { DocumentImportAnswer("Ticket", keepCode = true).also { _ -> questions += it } },
            persist = {},
        )

        assertThat((result as DocumentImportResult.ImportedPdf).doc.displayLabel).isEqualTo("Ticket")
        val question = questions.single() as DocumentImportQuestion.Pdf
        assertThat(question.preview).isSameInstanceAs(page)
        assertThat(question.pageCount).isEqualTo(2)
        assertThat(question.byteCount).isEqualTo(pdfBytes.size.toLong())
    }

    // -- a wallet file's restore ------------------------------------------------------

    @Test
    fun aRestoreKeepsTheCodeOnlyWhereTheDecoderReadsTheOneTheFileNames() = runTest {
        val read = BarcodeDecodeResult.DecodedBarcode("CODE", ScannableFormat.Qr)
        val cases = mapOf(
            ExpectedCode("CODE", ScannableFormat.Qr) to null,
            ExpectedCode("OTHER", ScannableFormat.Qr) to BarcodeExtractionOutcome.Declined,
            ExpectedCode("CODE", ScannableFormat.Aztec) to BarcodeExtractionOutcome.Declined,
            null to BarcodeExtractionOutcome.NotAttempted,
        )

        cases.forEach { (expected, leftOut) ->
            val persisted = mutableListOf<DocumentPersist>()
            var previewAsked = true
            var decodes = 0
            val importer = importer(
                imageDecode = { _, _, withPreview ->
                    previewAsked = withPreview
                    ImageDecodeOutcome.Decoded(byteArrayOf(7), 100, 100)
                },
                barcodeExtract = { read.also { decodes++ } },
            )

            importer.restore(source(pngBytes), "card.png", expected) { persisted += it }

            val stored = persisted.single()
            assertThat((stored as? DocumentPersist.Image)?.barcodeExtraction).isEqualTo(leftOut)
            assertThat(stored is DocumentPersist.BarcodedImage).isEqualTo(leftOut == null)
            assertThat(stored.label).isEqualTo("card.png")
            assertThat(previewAsked).isFalse()
            assertThat(decodes).isEqualTo(if (expected == null) 0 else 1)
        }
    }

    @Test
    fun aRestoreGivesBackACodeThatCannotBeDrawn() = runTest {
        // It was stored once, and the file and the decoder agree on it; an import would not have offered it.
        val payload = "4006381333930"
        val importer = importer(
            imageDecode = { _, _, _ -> decoded(7, 100, 100) },
            barcodeExtract = { BarcodeDecodeResult.DecodedBarcode(payload, ScannableFormat.Ean13) },
        )

        val result = importer.restore(source(pngBytes), "x", ExpectedCode(payload, ScannableFormat.Ean13)) {}

        assertThat(result).isInstanceOf(DocumentImportResult.ImportedBarcodedImage::class.java)
    }

    @Test
    fun aRestoredPdfIsStoredWithNoQuestion() = runTest {
        var asked = true
        val importer = importer(
            pdfImport = { bytes, label, confirm, persist ->
                asked = confirm != null
                persist(label, bytes, 1, byteArrayOf(9))
                PdfImportResult.Imported(pdfDoc(label, bytes.size.toLong(), pageCount = 1))
            },
        )

        val result = importer.restore(source(pdfBytes), "scan.pdf", expectedCode = null) {}

        assertThat((result as DocumentImportResult.ImportedPdf).doc.displayLabel).isEqualTo("scan.pdf")
        assertThat(asked).isFalse()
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

    // -- helpers --------------------------------------------------------------------

    /** An import that looks for no code. */
    private suspend fun DocumentImporter.importUnread(
        source: DocumentImportSource,
        label: String,
        persist: suspend (DocumentPersist) -> Unit,
    ): DocumentImportResult = import(source, label, lookForCode = false, confirm = { KEEP }, persist = persist)

    private fun decoded(thumbnail: Byte, widthPx: Int, heightPx: Int): ImageDecodeOutcome.Decoded =
        ImageDecodeOutcome.Decoded(
            thumbnailBytes = byteArrayOf(thumbnail),
            widthPx = widthPx,
            heightPx = heightPx,
            preview = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888),
        )

    @Suppress("LongParameterList")
    private fun importer(
        pdfImport: suspend (ByteArray, String, PdfConfirm?, PdfPersist) -> PdfImportResult =
            { _, _, _, _ -> PdfImportResult.Rejected(DocumentRejectedKind.NotAPdf) },
        imageDecode: suspend (ByteArray, Int, Boolean) -> ImageDecodeOutcome =
            { _, _, _ -> ImageDecodeOutcome.Rejected(ImageDecodeRejectedKind.NotAnImage) },
        // Default: no barcode found, so an image import yields a plain ImportedImage. Composite
        // tests override this to a DecodedBarcode.
        barcodeExtract: suspend (ByteArray) -> BarcodeDecodeResult =
            { BarcodeDecodeResult.NoBarcodeFound },
        imageTelemetry: ImageImportTelemetryGuard = ImageImportTelemetryGuard.NoOp,
        wallClock: () -> Long = { FIXED_WALL_CLOCK_MS },
        sdkInt: Int = 34,
        pdfConfig: PdfImportConfig = PdfImportConfig(),
    ): DefaultDocumentImporter =
        DefaultDocumentImporter(
            config = DocumentImportConfig(pdfConfig = pdfConfig, imageTelemetryGuard = imageTelemetry),
            pdfImport = pdfImport,
            imageDecode = imageDecode,
            barcodeExtract = barcodeExtract,
            now = { 0L },
            wallClock = wallClock,
            idGenerator = { "fixed-id" },
            sdkInt = sdkInt,
        )

    private val throwingFactory = object : PfdFactory {
        override fun fromBytes(bytes: ByteArray): ParcelFileDescriptor = error("seal failed")
    }

    private val noPdfBackend = object : PdfImporter {
        override suspend fun import(
            source: PdfImportSource,
            displayLabel: String,
            confirm: (suspend (Int, Bitmap) -> String)?,
            persist: suspend (String, ByteArray, Int, ByteArray) -> Unit,
        ): PdfImportResult = error("backend must not run")
    }

    /** Production seams wired over a factory that always throws, as a failed seal would. */
    private fun failingFactoryImporter(
        pdfConfig: PdfImportConfig = PdfImportConfig(),
        imageTelemetry: ImageImportTelemetryGuard = ImageImportTelemetryGuard.NoOp,
    ): DefaultDocumentImporter {
        val config = DocumentImportConfig(pdfConfig = pdfConfig, imageTelemetryGuard = imageTelemetry)
        val noImageBackend = object : BoundedImageDecoder {
            override suspend fun decode(source: ImageSource, maxWidthPx: Int, maxHeightPx: Int): ImageDecodeResult =
                error("backend must not run")
        }
        return importer(
            pdfConfig = pdfConfig,
            imageTelemetry = imageTelemetry,
            pdfImport = DefaultDocumentImporter.pdfSeam(config, throwingFactory, noPdfBackend),
            imageDecode = DefaultDocumentImporter.imageSeam(throwingFactory, noImageBackend),
        )
    }

    /** Imports an image whose isolated barcode extraction failed with [reason]. */
    private suspend fun persistedImageFor(reason: DecodeFailureReason): DocumentPersist.Image {
        val persisted = mutableListOf<DocumentPersist>()
        val importer = importer(
            imageDecode = { _, _, _ -> decoded(7, 100, 100) },
            barcodeExtract = { BarcodeDecodeResult.DecodeFailed(reason) },
        )
        importer.import(
            source = source(pngBytes),
            displayLabel = "card.png",
            lookForCode = true,
            confirm = { KEEP },
            persist = { persisted += it },
        )
        return persisted.single() as DocumentPersist.Image
    }

    private fun source(bytes: ByteArray): DocumentImportSource.FileDescriptor {
        val file: File = tmp.newFile()
        file.writeBytes(bytes)
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        return DocumentImportSource.FileDescriptor(pfd)
    }

    private fun pdfDoc(label: String, byteCount: Long, pageCount: Int): PdfDocument =
        PdfDocument(
            id = PdfDocumentId("pdf-id"),
            displayLabel = label,
            byteCount = byteCount,
            pageCount = pageCount,
            importedAtEpochMs = 0L,
        )

    private class RecordingImageGuard : ImageImportTelemetryGuard {
        val events: MutableList<String> = mutableListOf()
        override fun onImportStarted() { events += "started" }
        override fun onImportSucceeded(event: ImageImportSucceededEvent) {
            events += "ok:${event.format}:${event.widthPx}:${event.heightPx}"
        }
        override fun onImportFailed(event: ImageImportFailedEvent) {
            events += "failed:${event.outcome.name}"
        }
    }

    private companion object {
        val KEEP = DocumentImportAnswer(label = "answered", keepCode = true)
        val LEAVE_OUT = DocumentImportAnswer(label = "answered", keepCode = false)

        // Arbitrary fixed epoch-ms the injected wall clock returns, so importedAt is pinnable.
        const val FIXED_WALL_CLOCK_MS: Long = 1_700_000_000_000L

        // Stands in for a BCBP payload (passenger name + PNR) to assert it never rides a
        // degrade reason.
        const val SECRET_PAYLOAD: String = "M1DOE/JANE       EABC123 SFOJFK"
    }
}
