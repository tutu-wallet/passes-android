package `is`.walt.passes.ui.internal

import `is`.walt.passes.core.PassLocale
import `is`.walt.passes.core.QrPayloadClassifier
import `is`.walt.passes.core.QrPayloadKind
import `is`.walt.passes.core.ScannableFormat
import `is`.walt.passes.ui.FieldLinkScanner
import java.util.Locale

/** One language's words for what a code does. What a sentence quotes follows it, so none ends in a full stop. */
internal interface CodeWords {
    fun actionOf(kind: QrPayloadKind): String

    fun nameOf(format: ScannableFormat): String
}

/** Every locale's fallback. */
internal object EnglishCodeWords : CodeWords {
    @Suppress("CyclomaticComplexMethod")
    override fun actionOf(kind: QrPayloadKind): String = when (kind) {
        is QrPayloadKind.Url -> "It opens"
        is QrPayloadKind.Phone -> "It calls"
        is QrPayloadKind.Sms -> "It texts"
        is QrPayloadKind.Mailto -> "It emails"
        is QrPayloadKind.Geo -> "It opens a map at"
        is QrPayloadKind.Wifi ->
            if (kind.isNamed()) "It joins the Wi-Fi network" else "It joins a Wi-Fi network with no clear name"
        is QrPayloadKind.Bitcoin -> "It starts a Bitcoin payment to"
        is QrPayloadKind.Ethereum -> "It starts an Ethereum payment to"
        QrPayloadKind.Magnet -> "It starts a torrent download"
        is QrPayloadKind.Market -> "It opens the Play Store at"
        is QrPayloadKind.Intent -> "It starts an action in an app:"
        is QrPayloadKind.UnknownScheme -> "What it does is not recognized:"
        QrPayloadKind.PlainText -> error("a code with no known action is named by its format")
    }

    override fun nameOf(format: ScannableFormat): String = when (format) {
        ScannableFormat.Qr -> "QR code"
        ScannableFormat.Aztec -> "Aztec code"
        ScannableFormat.Pdf417 -> "PDF417"
        ScannableFormat.Code128 -> "Code 128"
        ScannableFormat.Code39 -> "Code 39"
        ScannableFormat.Ean13 -> "EAN-13"
        ScannableFormat.UpcA -> "UPC-A"
    }
}

// Compiled in, not string resources: a host resource of the same name would replace a library's string.
internal val CODE_WORDS_BY_LANGUAGE: Map<String, CodeWords> = mapOf("en" to EnglishCodeWords)

internal fun codeWordsFor(locale: PassLocale): CodeWords = CODE_WORDS_BY_LANGUAGE[locale.language] ?: EnglishCodeWords

/** What [kind]'s sentence quotes, hidden characters written out, or null where the sentence stands alone. */
internal fun quotedFrom(kind: QrPayloadKind, payload: String): String? {
    val part = kind.part(payload) ?: return null
    // A sentence that waits for a name never gets a blank one.
    return FieldLinkScanner.spellOutHazards(if (part.isBlankToTheEye()) payload else part, ::isHidden)
}

/** What tells the reader where the code leads, whole; the whole payload where more of it than that may decide. */
@Suppress("CyclomaticComplexMethod")
private fun QrPayloadKind.part(payload: String): String? = when (this) {
    is QrPayloadKind.Url -> host?.lowercase(Locale.ROOT)?.removeSuffix(".") ?: payload
    is QrPayloadKind.Phone -> number
    is QrPayloadKind.Sms -> number.unlessRedirected(payload, "body")
    is QrPayloadKind.Mailto -> address.unlessRedirected(payload, "subject", "body")
    is QrPayloadKind.Geo -> coords
    is QrPayloadKind.Wifi -> ssid?.takeIf { isNamed() }
    is QrPayloadKind.Bitcoin -> address.unlessRedirected(payload, "amount", "label", "message")
    // A path calls a contract, and names the one paid in its query.
    is QrPayloadKind.Ethereum ->
        if ('/' in address) payload else address.unlessRedirected(payload, "value", "gas", "gaslimit", "gasprice")
    QrPayloadKind.Magnet, QrPayloadKind.PlainText -> null
    is QrPayloadKind.Market -> productId
    is QrPayloadKind.Intent -> raw
    is QrPayloadKind.UnknownScheme -> raw.shortened()
}

private fun QrPayloadKind.Wifi.isNamed(): Boolean = ssid?.isBlankToTheEye() == false

/** This part, or [payload] when its query holds a key past [harmless]: a second recipient, or another way to pay. */
private fun String.unlessRedirected(payload: String, vararg harmless: String): String {
    val keys = payload.substringAfter('?', "").split('&').map { it.substringBefore('=').lowercase(Locale.ROOT) }
    return if (keys.all { it.isEmpty() || it in harmless }) this else payload
}

/** Cut with an ellipsis past [QUOTE_LENGTH], but not inside the host of a `scheme://host/` or inside a character. */
private fun String.shortened(): String {
    val keep = maxOf(authorityEnd(), QUOTE_LENGTH)
    if (length <= keep) return this
    val end = if (this[keep - 1].isHighSurrogate()) keep - 1 else keep
    return substring(0, end) + "\u2026"
}

/** Where the host of a `scheme://host/` address ends, or 0 when it names none. */
private fun String.authorityEnd(): Int {
    val start = indexOf("://").takeIf { it >= 0 } ?: return 0
    return indexOfAny(charArrayOf('/', '\\', '?', '#'), start + "://".length).takeIf { it >= 0 } ?: length
}

private fun String.isBlankToTheEye(): Boolean = codePoints().allMatch(QrPayloadClassifier::drawsNothing)

/** Whether a character draws nothing, but for the space and what gives an emoji its colours. */
private fun isHidden(codePoint: Int): Boolean =
    QrPayloadClassifier.drawsNothing(codePoint) && codePoint != ' '.code && codePoint !in VARIATION_SELECTORS

private const val QUOTE_LENGTH = 48

private val VARIATION_SELECTORS = 0xFE00..0xFE0F
