package `is`.walt.passes.document

import android.graphics.Bitmap
import android.os.SharedMemory
import `is`.walt.passes.document.DefaultDocumentImporter.ImageDecodeOutcome
import `is`.walt.passes.image.android.ImageDecodeRejectedKind
import `is`.walt.passes.image.android.ImageDecodeResult
import java.io.ByteArrayOutputStream

/**
 * The sandbox's raster as the stored PNG thumbnail and, with [withPreview], as the larger picture to ask with.
 * No codec reads untrusted bytes here; a throw folds to `DecodeFailed`, and the `SharedMemory` is always closed.
 */
internal fun encodeRaster(ok: ImageDecodeResult.Ok, withPreview: Boolean): ImageDecodeOutcome =
    runCatching {
        val raster = bitmapOf(ok)
        val png = runCatching { thumbnailPng(raster) }.onFailure { raster.recycle() }.getOrThrow()
        val preview = if (withPreview) previewOf(raster) else null
        if (preview !== raster) raster.recycle()
        ImageDecodeOutcome.Decoded(png, ok.widthPx, ok.heightPx, preview)
    }.getOrElse { ImageDecodeOutcome.Rejected(ImageDecodeRejectedKind.DecodeFailed) }

private fun bitmapOf(ok: ImageDecodeResult.Ok): Bitmap =
    try {
        val mapped = ok.sharedMemory.mapReadOnly()
        try {
            val bitmap = Bitmap.createBitmap(ok.widthPx, ok.heightPx, Bitmap.Config.ARGB_8888)
            runCatching { bitmap.copyPixelsFromBuffer(mapped) }.onFailure { bitmap.recycle() }.getOrThrow()
            bitmap
        } finally {
            SharedMemory.unmap(mapped)
        }
    } finally {
        ok.sharedMemory.close()
    }

private fun thumbnailPng(raster: Bitmap): ByteArray {
    val thumbnail = scaledDown(raster, thumbnailSize(raster.width, raster.height))
    try {
        val out = ByteArrayOutputStream()
        thumbnail.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, out)
        return out.toByteArray()
    } finally {
        if (thumbnail !== raster) thumbnail.recycle()
    }
}

// Where memory is too short to scale it, the raster itself is shown: a preview never fails an import.
private fun previewOf(raster: Bitmap): Bitmap =
    runCatching { scaledDown(raster, previewSize(raster.width, raster.height)) }.getOrDefault(raster)

// Halving first keeps a single bilinear pass from aliasing text in a large screenshot.
private fun scaledDown(source: Bitmap, target: ThumbnailSize): Bitmap =
    scaleSteps(ThumbnailSize(source.width, source.height), target).fold(source) { current, step ->
        Bitmap.createScaledBitmap(current, step.widthPx, step.heightPx, true).also {
            if (current !== source) current.recycle()
        }
    }

private const val PNG_QUALITY: Int = 100
