package `is`.walt.passes.pdf.android.internal

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PorterDuff
import android.os.SharedMemory
import `is`.walt.passes.pdf.android.RenderResult
import java.io.ByteArrayOutputStream

/** Turns a render into a bitmap, and a bitmap into the PNG thumbnail BLOB; a seam so importer tests can fake it. */
internal interface ThumbnailEncoder {
    /** The page as rendered, its letterbox bars clear. Closes the render's memory. */
    fun raster(render: RenderResult.Ok): Bitmap

    /** [raster] laid on white, in place, as PNG. */
    fun png(raster: Bitmap): ByteArray
}

internal object PngThumbnailEncoder : ThumbnailEncoder {
    override fun raster(render: RenderResult.Ok): Bitmap {
        // Close the SharedMemory even if mapReadOnly throws, so the handle never leaks.
        try {
            val buffer = render.sharedMemory.mapReadOnly()
            try {
                val bitmap = Bitmap.createBitmap(render.widthPx, render.heightPx, Bitmap.Config.ARGB_8888)
                runCatching { bitmap.copyPixelsFromBuffer(buffer) }.onFailure { bitmap.recycle() }.getOrThrow()
                return bitmap
            } finally {
                SharedMemory.unmap(buffer)
            }
        } finally {
            render.sharedMemory.close()
        }
    }

    override fun png(raster: Bitmap): ByteArray = thumbnailPng(raster)
}

/**
 * [render] laid on white, in place, and encoded as PNG: the renderer leaves letterbox bars
 * transparent, and a stored thumbnail is the page centred on white in the whole box.
 */
internal fun thumbnailPng(render: Bitmap): ByteArray {
    Canvas(render).drawColor(Color.WHITE, PorterDuff.Mode.DST_OVER)
    val baos = ByteArrayOutputStream()
    // PNG is lossless and ignores the quality argument.
    render.compress(Bitmap.CompressFormat.PNG, 100, baos)
    return baos.toByteArray()
}
