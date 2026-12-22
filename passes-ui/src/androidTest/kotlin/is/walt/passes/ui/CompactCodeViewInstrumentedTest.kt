package `is`.walt.passes.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertWithMessage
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
import `is`.walt.passes.ui.internal.quietZoneModules
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** [CompactCodeView] at a code form's full width, read back from the pixels a device paints. */
@RunWith(AndroidJUnit4::class)
class CompactCodeViewInstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    private var shown by mutableStateOf(ScannableFormat.Qr to "")
    private var composed = false

    @Test
    fun everyFormatReadsBackAtAFormsWidth() {
        ScannableFormat.entries.forEach { format ->
            listOf(ScannableFixtures.PAYLOADS.getValue(format), longPayload(format)).forEach { payload ->
                show(format, payload)

                // On a black page, so nothing but the view's own white sets the code off.
                val page = captured(composeRule.onNodeWithTag(PAGE))

                assertWithMessage("$format, ${payload.length} characters").that(decoded(page))
                    .isEqualTo(format.zxing() to payload)
            }
        }
    }

    @Test
    fun everyFormatKeepsItsQuietZoneInsideTheViewAtAFormsWidth() {
        ScannableFormat.entries.forEach { format ->
            val payload = SHORTEST[format] ?: ScannableFixtures.PAYLOADS.getValue(format)
            show(format, payload)

            val view = captured(composeRule.onNodeWithTag(VIEW))
            val dark = (0 until view.width).filter { x -> (0 until view.height).any { y -> view.at(x, y).isDark() } }
            val module = (dark.last() - dark.first() + 1f) / darkModules(format, payload)
            val narrower = minOf(dark.first(), view.width - 1 - dark.last()) / module

            assertWithMessage("$format, white modules beside the code").that(narrower)
                .isAtLeast(format.quietZoneModules().toFloat())
        }
    }

    private fun show(format: ScannableFormat, payload: String) {
        shown = format to payload
        if (!composed) {
            composed = true
            composeRule.setContent {
                val (shownFormat, shownPayload) = shown
                Box(Modifier.testTag(PAGE).background(Color.Black).padding(PAGE_MARGIN)) {
                    CompactCodeView(
                        payload = shownPayload,
                        format = shownFormat,
                        modifier = Modifier.testTag(VIEW).size(FORM_WIDTH, shownFormat.formHeight()),
                    )
                }
            }
        }
        composeRule.waitForIdle()
    }

    /** A square for the square codes; the others fill the form's card. */
    private fun ScannableFormat.formHeight(): Dp = when (this) {
        ScannableFormat.Qr, ScannableFormat.Aztec -> FORM_WIDTH
        else -> CARD_HEIGHT
    }

    /** Dense enough to matter, short of where one reading at one size of painted pixels turns on rounding. */
    private fun longPayload(format: ScannableFormat): String = when (format) {
        ScannableFormat.Qr, ScannableFormat.Aztec -> prose(600)
        ScannableFormat.Pdf417 -> prose(320)
        ScannableFormat.Code128, ScannableFormat.Code39 -> "LIBRARY-CARD-2900-1234-5678-9012"
        ScannableFormat.Ean13 -> "9780201379624"
        ScannableFormat.UpcA -> "012345678905"
    }

    private fun prose(length: Int): String = "https://a.example/Zq7-".repeat(length).take(length)

    /** Null when no code is found. */
    private fun decoded(capture: Capture): Pair<BarcodeFormat, String>? {
        val source = RGBLuminanceSource(capture.width, capture.height, capture.pixels)
        val hints = mapOf(DecodeHintType.POSSIBLE_FORMATS to ScannableFormat.entries.map { it.zxing() })
        return try {
            MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(source)), hints).let { it.barcodeFormat to it.text }
        } catch (_: NotFoundException) {
            null
        }
    }

    /** From the first dark column to the last, in modules. */
    private fun darkModules(format: ScannableFormat, payload: String): Int {
        val matrix = (BarcodeEncoder.encode(payload, format) as EncodeResult.Success).matrix
        val dark = (0 until matrix.width).filter { x -> (0 until matrix.height).any { y -> matrix.isSet(x, y) } }
        return dark.last() - dark.first() + 1
    }

    private fun Int.isDark(): Boolean = this == Color.Black.toArgb()

    private fun ScannableFormat.zxing(): BarcodeFormat = when (this) {
        ScannableFormat.Code128 -> BarcodeFormat.CODE_128
        ScannableFormat.Ean13 -> BarcodeFormat.EAN_13
        ScannableFormat.UpcA -> BarcodeFormat.UPC_A
        ScannableFormat.Code39 -> BarcodeFormat.CODE_39
        ScannableFormat.Qr -> BarcodeFormat.QR_CODE
        ScannableFormat.Pdf417 -> BarcodeFormat.PDF_417
        ScannableFormat.Aztec -> BarcodeFormat.AZTEC
    }

    private companion object {
        const val PAGE = "page"
        const val VIEW = "view"
        val FORM_WIDTH = 313.dp
        val CARD_HEIGHT = 296.dp
        val PAGE_MARGIN = 24.dp

        // One character makes the widest modules, against which the fixed 8 dp counts least.
        val SHORTEST = mapOf(ScannableFormat.Code128 to "A", ScannableFormat.Code39 to "A")
    }
}
