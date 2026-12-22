package `is`.walt.passes.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertWithMessage
import `is`.walt.passes.core.ScannableCard
import `is`.walt.passes.core.ScannableFormat
import `is`.walt.passes.ui.internal.quietZoneModules
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** [ScannableCardView] at its own minimum size, read back from the pixels a device paints on a black page. */
@RunWith(AndroidJUnit4::class)
class ScannableCardViewInstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    private var shown by mutableStateOf(ScannableFixtures.card())

    @Test
    fun everyFormatReadsBackAndKeepsItsQuietZoneInsideTheView() {
        composeRule.setContent {
            Box(Modifier.testTag(PAGE).background(Color.Black).padding(24.dp)) {
                ScannableCardView(shown, Modifier.testTag(VIEW))
            }
        }

        (ScannableFormat.entries.map { ScannableFixtures.card(it) } + LONGER).forEach { card ->
            shown = card
            composeRule.waitForIdle()
            val name = "${card.format}, ${card.payload.length} characters"

            assertWithMessage(name).that(decoded(captured(composeRule.onNodeWithTag(PAGE))))
                .isEqualTo(card.format.zxing() to card.payload)
            val view = captured(composeRule.onNodeWithTag(VIEW))
            assertWithMessage("$name, white modules beside the code")
                .that(whiteModulesBeside(view, card.format, card.payload))
                .isAtLeast(card.format.quietZoneModules() - ROUNDING)
        }
    }

    private companion object {
        const val PAGE = "page"
        const val VIEW = "view"

        // The view adds no margin of its own, so an edge that lands between two pixels can cost part of a module.
        const val ROUNDING = 0.25f

        val LONGER: List<ScannableCard> =
            listOf(ScannableFormat.Code128, ScannableFormat.Code39)
                .map { ScannableFixtures.card(it, payload = "LIBRARY-CARD-2900-1234-5678-9012") }
    }
}
