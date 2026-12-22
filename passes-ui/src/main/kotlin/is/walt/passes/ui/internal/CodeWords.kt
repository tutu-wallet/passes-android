package `is`.walt.passes.ui.internal

import `is`.walt.passes.core.PassLocale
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
            if (kind.isNamed()) "It joins the Wi-Fi network" else "It joins an unnamed Wi-Fi network"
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
    return FieldLinkScanner.spellOutHazards(part.ifBlank { payload })
}

/** Whole for a host, a number and an address, and for a link whose host cannot be read; else no longer than the cap. */
@Suppress("CyclomaticComplexMethod")
private fun QrPayloadKind.part(payload: String): String? = when (this) {
    is QrPayloadKind.Url -> host?.lowercase(Locale.ROOT)?.removeSuffix(".") ?: payload
    is QrPayloadKind.Phone -> number
    // `smsto:` carries the message after the number.
    is QrPayloadKind.Sms -> number.shortened(whole = number.substringBefore(':').length)
    is QrPayloadKind.Mailto -> address
    is QrPayloadKind.Geo -> coords.shortened(whole = coords.substringBefore('?').length)
    is QrPayloadKind.Wifi -> ssid?.takeIf { isNamed() }?.shortened()
    is QrPayloadKind.Bitcoin -> address
    is QrPayloadKind.Ethereum -> address
    QrPayloadKind.Magnet, QrPayloadKind.PlainText -> null
    is QrPayloadKind.Market -> productId.shortened()
    is QrPayloadKind.Intent -> raw.shortened(whole = raw.authorityEnd())
    is QrPayloadKind.UnknownScheme -> raw.shortened(whole = raw.authorityEnd())
}

private fun QrPayloadKind.Wifi.isNamed(): Boolean = !ssid.isNullOrBlank()

/** Cut with an ellipsis past [QUOTE_LENGTH], never inside the first [whole] characters or inside one character. */
private fun String.shortened(whole: Int = 0): String {
    val keep = maxOf(whole, QUOTE_LENGTH)
    if (length <= keep) return this
    val end = if (this[keep - 1].isHighSurrogate()) keep - 1 else keep
    return substring(0, end) + "\u2026"
}

/** Where the host of a `scheme://host/` address ends, or 0 when it names none. */
private fun String.authorityEnd(): Int {
    val start = indexOf("://").takeIf { it >= 0 } ?: return 0
    return indexOfAny(charArrayOf('/', '\\', '?', '#'), start + "://".length).takeIf { it >= 0 } ?: length
}

/** Longer than any Wi-Fi name, which is 32 bytes at most. */
private const val QUOTE_LENGTH = 48
