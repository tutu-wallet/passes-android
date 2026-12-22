package `is`.walt.passes.document

import android.graphics.Bitmap
import android.graphics.Color
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import `is`.walt.passes.core.BarcodeEncoder
import `is`.walt.passes.core.BarcodeMatrix
import `is`.walt.passes.core.EncodeResult
import `is`.walt.passes.core.ScannableFormat
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The composite import through the public [DocumentImporter] and both real sandboxes: the app process never decodes
 * the picture, and gets only `{payload, format}` for its code. Fixtures are drawn from [BarcodeEncoder].
 */
@RunWith(AndroidJUnit4::class)
class CompositeImportInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun imageCarryingAQrCodeImportsAsACompositeWithTheDecodedPayload() {
        val payload = "WALT-COMPOSITE-8LU"
        val source = pngFd("composite-qr", barcodeBitmap(payload, ScannableFormat.Qr))

        val persisted = mutableListOf<DocumentPersist>()
        val result = source.use {
            runBlocking {
                importer().import(
                    source = DocumentImportSource.FileDescriptor(it),
                    displayLabel = "membership.png",
                    lookForCode = true,
                    confirm = { DocumentImportAnswer("card", keepCode = true) },
                    persist = { p -> persisted += p },
                )
            }
        }

        val composite = result as DocumentImportResult.ImportedBarcodedImage
        assertThat(composite.doc.barcodePayload).isEqualTo(payload)
        assertThat(composite.doc.barcodeFormat).isEqualTo(ScannableFormat.Qr)
        assertThat(composite.doc.widthPx).isGreaterThan(0)
        assertThat(composite.doc.heightPx).isGreaterThan(0)

        // The SAME single row carries the image bytes AND the barcode — one artifact.
        val persistedComposite = persisted.single() as DocumentPersist.BarcodedImage
        assertThat(persistedComposite.format).isEqualTo(ImageFormat.Png)
        assertThat(persistedComposite.barcodePayload).isEqualTo(payload)
        assertThat(persistedComposite.barcodeFormat).isEqualTo(ScannableFormat.Qr)
        assertThat(persistedComposite.thumbnailBytes).isNotEmpty()
    }

    @Test
    fun declinedConfirmationPersistsAPlainImageNotAComposite() {
        // The confirm-before-usable gate: a real code is present, but the consumer declines (a
        // suspected misread). Nothing composite is persisted; the artifact degrades to an image.
        val source = pngFd("declined-qr", barcodeBitmap("MAYBE-MISREAD", ScannableFormat.Qr))

        val persisted = mutableListOf<DocumentPersist>()
        val result = source.use {
            runBlocking {
                importer().import(
                    source = DocumentImportSource.FileDescriptor(it),
                    displayLabel = "card.png",
                    lookForCode = true,
                    confirm = { DocumentImportAnswer("card", keepCode = false) },
                    persist = { p -> persisted += p },
                )
            }
        }

        assertThat(result).isInstanceOf(DocumentImportResult.ImportedImage::class.java)
        assertThat(persisted.single()).isInstanceOf(DocumentPersist.Image::class.java)
    }

    @Test
    fun imageWithNoBarcodeDegradesToPlainImage() {
        // A barcode-less photo: extraction finds nothing in the sandbox, the import degrades to a
        // plain Document.Image (the wpass-i9x graceful-degradation path).
        val source = pngFd("no-barcode", solidBitmap(512, 384))

        val persisted = mutableListOf<DocumentPersist>()
        val result = source.use {
            runBlocking {
                importer().import(
                    source = DocumentImportSource.FileDescriptor(it),
                    displayLabel = "photo.png",
                    lookForCode = true,
                    confirm = { DocumentImportAnswer("card", keepCode = true) },
                    persist = { p -> persisted += p },
                )
            }
        }

        assertThat(result).isInstanceOf(DocumentImportResult.ImportedImage::class.java)
        assertThat(persisted.single()).isInstanceOf(DocumentPersist.Image::class.java)
    }

    @Test
    fun aRestoreKeepsTheCodeTheFileNamesAndNoOther() {
        val payload = "WALT-RESTORE"
        val kept = listOf(payload, "ANOTHER").map { named ->
            val persisted = mutableListOf<DocumentPersist>()
            pngFd("restore-qr", barcodeBitmap(payload, ScannableFormat.Qr)).use {
                runBlocking {
                    importer().restore(
                        source = DocumentImportSource.FileDescriptor(it),
                        displayLabel = "card",
                        expectedCode = ExpectedCode(named, ScannableFormat.Qr),
                        persist = { p -> persisted += p },
                    )
                }
            }
            (persisted.single() as? DocumentPersist.BarcodedImage)?.barcodePayload
        }

        assertThat(kept).containsExactly(payload, null).inOrder()
    }

    private fun importer(): DocumentImporter = DocumentImporter.create(context)

    /**
     * Render [payload] as [format] via the kernel encoder, scaling each module up and padding a
     * white quiet zone so the isolated decoder reliably re-reads it after the import-time
     * downscale. Returns an ARGB_8888 bitmap.
     */
    private fun barcodeBitmap(payload: String, format: ScannableFormat): Bitmap {
        val matrix: BarcodeMatrix =
            when (val r = BarcodeEncoder.encode(payload, format)) {
                is EncodeResult.Success -> r.matrix
                is EncodeResult.Failure -> error("fixture encode failed: ${r.reason}")
            }
        val scale = 8
        val quiet = 4 * scale
        val width = matrix.width * scale + quiet * 2
        val height = matrix.height * scale + quiet * 2
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        for (my in 0 until matrix.height) {
            for (mx in 0 until matrix.width) {
                if (!matrix.isSet(mx, my)) continue
                val left = quiet + mx * scale
                val top = quiet + my * scale
                for (py in top until top + scale) {
                    for (px in left until left + scale) {
                        bitmap.setPixel(px, py, Color.BLACK)
                    }
                }
            }
        }
        return bitmap
    }

    private fun solidBitmap(width: Int, height: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }

    private fun pngFd(name: String, bitmap: Bitmap): ParcelFileDescriptor {
        val file = File.createTempFile(name, ".png", context.cacheDir)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        // Unlink immediately: the open descriptor keeps the inode alive for the importer's read,
        // so nothing accumulates in cacheDir across repeated device/CI runs (review rec 1).
        file.delete()
        return pfd
    }
}
