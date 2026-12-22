package `is`.walt.passes.ui.internal

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.ui.layout.ContentScale
import `is`.walt.passes.core.BarcodeMatrix
import `is`.walt.passes.core.ScannableFormat

/**
 * Failure-placeholder wording shared by ScannableCardView and CompactCodeView; both
 * surfaces' tests pin the literal, this constant keeps the two from drifting.
 */
internal const val BARCODE_RENDER_FAILURE_DESCRIPTION: String = "Barcode failed to render"

/**
 * [ContentScale.Fit] where a symbology carries data on both axes, PDF417's stacked rows included, since a stretch
 * would corrupt it; [ContentScale.FillBounds] for a linear one, whose matrix is one module tall.
 */
internal fun ScannableFormat.barcodeContentScale(): ContentScale = when (this) {
    ScannableFormat.Qr,
    ScannableFormat.Aztec,
    ScannableFormat.Pdf417,
    -> ContentScale.Fit
    ScannableFormat.Code128,
    ScannableFormat.Ean13,
    ScannableFormat.UpcA,
    ScannableFormat.Code39,
    -> ContentScale.FillBounds
}

/**
 * White modules each symbology's specification asks for beside its bars, EAN-13's wider side on both.
 * The encoder's matrices carry QR's and PDF417's whole, and about half of a linear code's; Aztec needs none.
 */
internal fun ScannableFormat.quietZoneModules(): Int = when (this) {
    ScannableFormat.Ean13 -> 11
    ScannableFormat.Code128, ScannableFormat.Code39 -> 10
    ScannableFormat.UpcA -> 9
    ScannableFormat.Qr -> 4
    ScannableFormat.Pdf417 -> 2
    ScannableFormat.Aztec -> 0
}

/** The white columns this matrix lacks, before its first dark one and after its last, to hold [modules] of each. */
internal fun BarcodeMatrix.columnsMissingFrom(modules: Int): Pair<Int, Int> {
    val columns = 0 until width
    fun dark(x: Int) = (0 until height).any { y -> isSet(x, y) }
    val before = columns.first(::dark)
    val after = width - 1 - columns.last(::dark)
    return (modules - before).coerceAtLeast(0) to (modules - after).coerceAtLeast(0)
}

/** This matrix of a [format] code as a bitmap, with the white beside it that the encoder left short. */
internal fun BarcodeMatrix.toBitmapWithQuietZone(format: ScannableFormat): Bitmap {
    val (before, after) = columnsMissingFrom(format.quietZoneModules())
    return toMonochromeBitmap(before, after)
}

/**
 * Paints a [BarcodeMatrix] into a matrix-sized ARGB_8888 bitmap, wider by any white columns [before] and [after].
 * Compose scales it to the final container nearest-neighbor via `BitmapPainter(filterQuality = None)`.
 */
private fun BarcodeMatrix.toMonochromeBitmap(before: Int, after: Int): Bitmap {
    val paintedWidth = before + width + after
    val pixels = IntArray(paintedWidth * height) { AndroidColor.WHITE }
    for (y in 0 until height) {
        for (x in 0 until width) {
            if (isSet(x, y)) pixels[y * paintedWidth + before + x] = AndroidColor.BLACK
        }
    }
    return Bitmap.createBitmap(pixels, paintedWidth, height, Bitmap.Config.ARGB_8888)
}
