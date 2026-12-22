package `is`.walt.passes.document

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import `is`.walt.passes.core.BarcodeDecodeResult
import `is`.walt.passes.core.ScannableFormat
import `is`.walt.passes.document.DefaultDocumentImporter.ImageDecodeOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** What [DocumentImporter.import] asks its host, and what [DocumentImporter.restore] keeps with nobody to ask. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
internal class DocumentImportQuestionTest : DocumentImporterTestBase() {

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
        assertThat(question.label).isEqualTo("card.png")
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
    fun theUsersTimeOverTheQuestionIsNoPartOfTheImportsDuration() = runTest {
        val clock = generateSequence(0L) { it + 1_000 }.iterator()
        val durations = mutableListOf<Long>()
        val telemetry = object : ImageImportTelemetryGuard by ImageImportTelemetryGuard.NoOp {
            override fun onImportSucceeded(event: ImageImportSucceededEvent) {
                durations += event.durationMillis
            }
        }
        val importer = importer(
            imageDecode = { _, _, _ -> decoded(7, 10, 10) },
            imageTelemetry = telemetry,
            now = { clock.next() },
        )

        importer.importUnread(source(pngBytes), "x.png") {}

        // Read at the start, on either side of the question and at the end, a second apart: 3 s, less 1 s asked.
        assertThat(durations).containsExactly(2_000L)
    }
}
