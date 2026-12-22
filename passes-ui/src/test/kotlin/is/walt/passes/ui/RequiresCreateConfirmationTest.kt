package `is`.walt.passes.ui

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import `is`.walt.passes.core.QrPayloadKind
import `is`.walt.passes.core.ScannableFormat
import `is`.walt.passes.core.canCarryActionablePayload
import org.junit.Test

/** Which codes C4 has put to the user before they are saved. */
class RequiresCreateConfirmationTest {

    @Test
    fun onlyPlainTextIsExemptInAByteCapableFormat() {
        assertThat(QrPayloadKind.PlainText.requiresCreateConfirmation(ScannableFormat.Qr)).isFalse()
        listOf(LINK, QrPayloadKind.Magnet, QrPayloadKind.Wifi(ssid = null)).forEach { kind ->
            assertWithMessage("$kind").that(kind.requiresCreateConfirmation(ScannableFormat.Qr)).isTrue()
        }
    }

    @Test
    fun aLinkIsFlaggedInEveryFormatThatCanCarryAnActionablePayloadAndInNoOther() {
        // Asking about QR alone would let an Aztec with a link in it be saved unseen. Read from the roster, so a new
        // format cannot slip past.
        ScannableFormat.entries.forEach { format ->
            assertWithMessage(format.name).that(LINK.requiresCreateConfirmation(format))
                .isEqualTo(format.canCarryActionablePayload())
        }
        assertThat(ScannableFormat.entries.filter { it.canCarryActionablePayload() })
            .containsExactly(ScannableFormat.Qr, ScannableFormat.Pdf417, ScannableFormat.Aztec)
    }

    private companion object {
        val LINK = QrPayloadKind.Url("https", "example.com", "https://example.com")
    }
}
