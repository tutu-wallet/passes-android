package `is`.walt.passes.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import `is`.walt.passes.core.BarcodeEncoder
import `is`.walt.passes.core.EncodeResult
import `is`.walt.passes.core.ScannableFormat

/** The code a scanner reads off [capture], or null when it finds none. */
internal fun decoded(capture: Capture): Pair<BarcodeFormat, String>? {
    val source = RGBLuminanceSource(capture.width, capture.height, capture.pixels)
    val hints = mapOf(DecodeHintType.POSSIBLE_FORMATS to ScannableFormat.entries.map { it.zxing() })
    return try {
        MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(source)), hints).let { it.barcodeFormat to it.text }
    } catch (_: NotFoundException) {
        null
    }
}

/**
 * The white [view] paints on the narrower side of its code, in that code's own modules. Black at the view's edges is
 * the page behind it, where a code that keeps its shape does not fill the view.
 */
internal fun whiteModulesBeside(view: Capture, format: ScannableFormat, payload: String): Float {
    val rows = (0 until view.height).filter { y -> (0 until view.width).any { x -> !view.at(x, y).isDark() } }
    val painted = (0 until view.width).filter { x -> rows.any { y -> !view.at(x, y).isDark() } }
    val dark = (painted.first()..painted.last()).filter { x -> rows.any { y -> view.at(x, y).isDark() } }
    val module = (dark.last() - dark.first() + 1f) / darkModules(format, payload)
    return minOf(dark.first() - painted.first(), painted.last() - dark.last()) / module
}

/** From the first dark column to the last, in modules. */
private fun darkModules(format: ScannableFormat, payload: String): Int {
    val matrix = (BarcodeEncoder.encode(payload, format) as EncodeResult.Success).matrix
    val dark = (0 until matrix.width).filter { x -> (0 until matrix.height).any { y -> matrix.isSet(x, y) } }
    return dark.last() - dark.first() + 1
}

private fun Int.isDark(): Boolean = this == Color.Black.toArgb()

internal fun ScannableFormat.zxing(): BarcodeFormat = when (this) {
    ScannableFormat.Code128 -> BarcodeFormat.CODE_128
    ScannableFormat.Ean13 -> BarcodeFormat.EAN_13
    ScannableFormat.UpcA -> BarcodeFormat.UPC_A
    ScannableFormat.Code39 -> BarcodeFormat.CODE_39
    ScannableFormat.Qr -> BarcodeFormat.QR_CODE
    ScannableFormat.Pdf417 -> BarcodeFormat.PDF_417
    ScannableFormat.Aztec -> BarcodeFormat.AZTEC
}
