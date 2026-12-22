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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertWithMessage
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
            assertWithMessage("$format, white modules beside the code").that(whiteModulesBeside(view, format, payload))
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
