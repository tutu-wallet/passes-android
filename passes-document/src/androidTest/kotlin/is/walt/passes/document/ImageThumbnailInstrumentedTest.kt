package `is`.walt.passes.document

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** The stored thumbnail and the preview of an imported image, through the real sandbox and encoder. */
@RunWith(AndroidJUnit4::class)
class ImageThumbnailInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun largeImageStoresAThumbnailInsideTheBoxAndKeepsItsRasterDimensions() {
        val persist = importImage(width = 2000, height = 1500)

        assertThat(persist.widthPx).isEqualTo(2000)
        assertThat(persist.heightPx).isEqualTo(1500)
        assertThat(pngSize(persist.thumbnailBytes)).isEqualTo(600 to 450)
    }

    @Test
    fun smallImageStoresAThumbnailAtItsOwnSize() {
        val persist = importImage(width = 300, height = 400)

        assertThat(pngSize(persist.thumbnailBytes)).isEqualTo(300 to 400)
    }

    @Test
    fun theHostIsAskedWithALargerPictureThatStoresNothing() {
        val questions = mutableListOf<DocumentImportQuestion>()

        val persist = importImage(width = 3000, height = 4000, questions)

        val question = questions.single() as DocumentImportQuestion.Image
        assertThat(question.preview.width to question.preview.height).isEqualTo(1536 to 2048)
        assertThat(question.preview.getPixel(700, 900)).isEqualTo(Color.GRAY)
        assertThat(pngSize(persist.thumbnailBytes)).isEqualTo(600 to 800)
    }

    @Test
    fun aSquarePictureIsScaledIntoThePreviewsBox() {
        val questions = mutableListOf<DocumentImportQuestion>()

        importImage(width = 2000, height = 2000, questions)

        val preview = questions.single().preview
        assertThat(preview.width to preview.height).isEqualTo(1536 to 1536)
        assertThat(preview.getPixel(700, 900)).isEqualTo(Color.GRAY)
    }

    private fun importImage(
        width: Int,
        height: Int,
        questions: MutableList<DocumentImportQuestion> = mutableListOf(),
    ): DocumentPersist.Image {
        val persisted = mutableListOf<DocumentPersist>()
        val result = pngFd(width, height).use {
            runBlocking {
                DocumentImporter.create(context).import(
                    source = DocumentImportSource.FileDescriptor(it),
                    displayLabel = "photo.png",
                    lookForCode = false,
                    confirm = { question ->
                        questions += question
                        DocumentImportAnswer("photo", keepCode = false)
                    },
                    persist = { p -> persisted += p },
                )
            }
        }
        assertThat(result).isInstanceOf(DocumentImportResult.ImportedImage::class.java)
        return persisted.single() as DocumentPersist.Image
    }

    // Test-side read of the stored PNG's header; the kernel itself never decodes it here.
    private fun pngSize(png: ByteArray): Pair<Int, Int> {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(png, 0, png.size, options)
        assertThat(options.outMimeType).isEqualTo("image/png")
        return options.outWidth to options.outHeight
    }

    private fun pngFd(width: Int, height: Int): ParcelFileDescriptor {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
        val file = File.createTempFile("thumbnail", ".png", context.cacheDir)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        file.delete()
        return pfd
    }
}
