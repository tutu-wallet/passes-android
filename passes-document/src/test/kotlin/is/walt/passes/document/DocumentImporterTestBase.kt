package `is`.walt.passes.document

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import `is`.walt.passes.core.BarcodeDecodeResult
import `is`.walt.passes.core.DecodeFailureReason
import `is`.walt.passes.document.DefaultDocumentImporter.ImageDecodeOutcome
import `is`.walt.passes.image.android.BoundedImageDecoder
import `is`.walt.passes.image.android.ImageDecodeRejectedKind
import `is`.walt.passes.image.android.ImageDecodeResult
import `is`.walt.passes.image.android.ImageSource
import `is`.walt.passes.isolation.PfdFactory
import `is`.walt.passes.pdf.android.PdfImportSource
import `is`.walt.passes.pdf.android.PdfImporter
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.robolectric.annotation.Config
import java.io.File

/** An importer whose two isolated backends are seams: no live binder, no real decode. */
internal abstract class DocumentImporterTestBase {

    @get:Rule
    val tmp: TemporaryFolder = TemporaryFolder()

    protected val pngBytes = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4,
    )
    protected val pdfBytes = "%PDF-1.7\n%binary".toByteArray()

    /** An import that looks for no code. */
    protected suspend fun DocumentImporter.importUnread(
        source: DocumentImportSource,
        label: String,
        persist: suspend (DocumentPersist) -> Unit,
    ): DocumentImportResult = import(source, label, lookForCode = false, confirm = { KEEP }, persist = persist)

    protected fun decoded(thumbnail: Byte, widthPx: Int, heightPx: Int): ImageDecodeOutcome.Decoded =
        ImageDecodeOutcome.Decoded(
            thumbnailBytes = byteArrayOf(thumbnail),
            widthPx = widthPx,
            heightPx = heightPx,
            preview = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888),
        )

    @Suppress("LongParameterList")
    protected fun importer(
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
        now: () -> Long = { 0L },
    ): DefaultDocumentImporter =
        DefaultDocumentImporter(
            config = DocumentImportConfig(pdfConfig = pdfConfig, imageTelemetryGuard = imageTelemetry),
            pdfImport = pdfImport,
            imageDecode = imageDecode,
            barcodeExtract = barcodeExtract,
            now = now,
            wallClock = wallClock,
            idGenerator = { "fixed-id" },
            sdkInt = sdkInt,
        )

    protected val throwingFactory = object : PfdFactory {
        override fun fromBytes(bytes: ByteArray): ParcelFileDescriptor = error("seal failed")
    }

    protected val noPdfBackend = object : PdfImporter {
        override suspend fun import(
            source: PdfImportSource,
            displayLabel: String,
            confirm: (suspend (Int, Bitmap) -> String)?,
            persist: suspend (String, ByteArray, Int, ByteArray) -> Unit,
        ): PdfImportResult = error("backend must not run")
    }

    /** Production seams wired over a factory that always throws, as a failed seal would. */
    protected fun failingFactoryImporter(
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
    protected suspend fun persistedImageFor(reason: DecodeFailureReason): DocumentPersist.Image {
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

    protected fun source(bytes: ByteArray): DocumentImportSource.FileDescriptor {
        val file: File = tmp.newFile()
        file.writeBytes(bytes)
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        return DocumentImportSource.FileDescriptor(pfd)
    }

    protected fun pdfDoc(label: String, byteCount: Long, pageCount: Int): PdfDocument =
        PdfDocument(
            id = PdfDocumentId("pdf-id"),
            displayLabel = label,
            byteCount = byteCount,
            pageCount = pageCount,
            importedAtEpochMs = 0L,
        )

    protected class RecordingImageGuard : ImageImportTelemetryGuard {
        val events: MutableList<String> = mutableListOf()
        override fun onImportStarted() { events += "started" }
        override fun onImportSucceeded(event: ImageImportSucceededEvent) {
            events += "ok:${event.format}:${event.widthPx}:${event.heightPx}"
        }
        override fun onImportFailed(event: ImageImportFailedEvent) {
            events += "failed:${event.outcome.name}"
        }
    }

    protected companion object {
        val KEEP = DocumentImportAnswer(label = "answered", keepCode = true)
        val LEAVE_OUT = DocumentImportAnswer(label = "answered", keepCode = false)

        // Arbitrary fixed epoch-ms the injected wall clock returns, so importedAt is pinnable.
        const val FIXED_WALL_CLOCK_MS: Long = 1_700_000_000_000L

        // Stands in for a BCBP payload (passenger name + PNR) to assert it never rides a
        // degrade reason.
        const val SECRET_PAYLOAD: String = "M1DOE/JANE       EABC123 SFOJFK"
    }
}
