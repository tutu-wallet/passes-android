package `is`.walt.passes.core

import java.net.URI
import java.net.URISyntaxException

/**
 * Classifies a QR payload string by its URI scheme so the create-time preview dialog can
 * warn the user about what a future scanner phone would do.
 *
 * Leading characters that draw nothing (control, format, separator and white-space characters, default-ignorable
 * code points, the blank Braille cell) are skipped to find the scheme; `raw` keeps them.
 *
 * Pure logic. No network calls, no IDN normalization, no redirect following. Never
 * rejects an input: any string maps to *some* arm of [QrPayloadKind], because the
 * structural-hazard guard (bidi controls, length caps) is [ScannableCardInputValidator]'s job.
 * The classifier is deliberately conservative: when a per-scheme parse fails, the result
 * falls back to [QrPayloadKind.UnknownScheme] (or [QrPayloadKind.PlainText] when no
 * scheme matched at all) rather than guessing.
 *
 * Scheme matching is case-insensitive per RFC 3986; the matched scheme is normalized to
 * lowercase before dispatch.
 */
public object QrPayloadClassifier {
    // RFC 3986: scheme = ALPHA *( ALPHA / DIGIT / "+" / "-" / "." ) ":"
    // Anchored at the start; the trailing `:` is required so a bare numeric string like
    // "1234567890" does NOT match as scheme "1234567890" (it starts with a digit anyway,
    // but the leading-ALPHA rule plus the `:` requirement together close the door).
    private val schemeRegex = Regex("^([a-zA-Z][a-zA-Z0-9+.\\-]*):")

    public fun classify(payload: String): QrPayloadKind {
        val text = payload.withoutInvisibleStart()
        val match = schemeRegex.find(text) ?: return QrPayloadKind.PlainText
        val scheme = match.groupValues[1].lowercase()
        // By match length, not a string literal, so `BITCOIN:` is stripped like `bitcoin:`.
        val afterScheme = text.substring(match.range.last + 1)

        return when (scheme) {
            "http", "https" -> classifyHttp(scheme, text, raw = payload)
            "tel" -> QrPayloadKind.Phone(afterScheme.substringBefore("?"))
            "sms", "smsto" -> QrPayloadKind.Sms(afterScheme.substringBefore("?"))
            "mailto" -> QrPayloadKind.Mailto(afterScheme.substringBefore("?"))
            "geo" -> QrPayloadKind.Geo(afterScheme)
            "wifi" -> classifyWifi(afterScheme)
            "bitcoin" -> QrPayloadKind.Bitcoin(afterScheme.substringBefore("?"))
            "ethereum" -> QrPayloadKind.Ethereum(afterScheme.substringBefore("?"))
            "magnet" -> QrPayloadKind.Magnet
            "market" -> QrPayloadKind.Market(afterScheme.removePrefix("//"))
            "intent" -> QrPayloadKind.Intent(payload)
            else -> QrPayloadKind.UnknownScheme(scheme, payload)
        }
    }

    private fun classifyHttp(
        scheme: String,
        text: String,
        raw: String,
    ): QrPayloadKind =
        try {
            QrPayloadKind.Url(scheme = scheme, host = URI(text).host, raw = raw)
        } catch (_: URISyntaxException) {
            // No host to surface, so the preview shows the scheme and the raw string instead.
            QrPayloadKind.UnknownScheme(scheme, raw)
        }

    // By code point: a format character outside the BMP is two surrogate Chars, neither of them a format character.
    private fun String.withoutInvisibleStart(): String {
        var start = 0
        while (start < length) {
            val codePoint = codePointAt(start)
            if (!isInvisible(codePoint)) break
            start += Character.charCount(codePoint)
        }
        return substring(start)
    }

    private fun isInvisible(codePoint: Int): Boolean =
        Character.getType(codePoint).toByte() in INVISIBLE_TYPES || INVISIBLE_RANGES.any { codePoint in it }

    // WIFI:T:<auth>;S:<ssid>;P:<password>;H:<hidden>;;
    // SSID and password may be escaped with `\` before `;`, `,`, `:`, `\`, `"`. Field-start
    // detection walks the body with the same escape state machine [readUntilUnescapedSemicolon]
    // uses, so an escaped `\;` inside (say) a password value cannot be mistaken for a real
    // field separator and cause an `S:` substring inside the password to surface as the SSID.
    private fun classifyWifi(body: String): QrPayloadKind {
        // [body] is everything after `WIFI:` (case-insensitive prefix already stripped by
        // the caller). Locate the `S:` field and read until the next *unescaped* `;`.
        val ssidStart = findFieldStart(body, "S:") ?: return QrPayloadKind.Wifi(ssid = null)
        val ssid = readUntilUnescapedSemicolon(body, ssidStart)
        return QrPayloadKind.Wifi(ssid = ssid)
    }

    private fun findFieldStart(
        body: String,
        key: String,
    ): Int? {
        // Walk the body honoring backslash escapes so `body[i - 1] == ';'` is only treated as
        // a field boundary when the `;` wasn't itself escaped. Without this, an SSID-key
        // substring inside an escaped value (e.g. `P:my\;S:secret;S:realnet;;`) would match
        // and surface the wrong network name in the preview.
        var i = 0
        var prevWasUnescapedSemicolon = false
        while (i < body.length) {
            val atBoundary = i == 0 || prevWasUnescapedSemicolon
            val fits = i + key.length <= body.length
            if (atBoundary && fits && body.regionMatches(i, key, 0, key.length, ignoreCase = true)) {
                return i + key.length
            }
            val c = body[i]
            if (c == '\\' && i + 1 < body.length) {
                prevWasUnescapedSemicolon = false
                i += 2
            } else {
                prevWasUnescapedSemicolon = c == ';'
                i++
            }
        }
        return null
    }

    private fun readUntilUnescapedSemicolon(
        body: String,
        start: Int,
    ): String {
        val out = StringBuilder()
        var i = start
        while (i < body.length) {
            val c = body[i]
            if (c == '\\' && i + 1 < body.length) {
                out.append(body[i + 1])
                i += 2
                continue
            }
            if (c == ';') return out.toString()
            out.append(c)
            i++
        }
        return out.toString()
    }

    private val INVISIBLE_TYPES: Set<Byte> =
        setOf(
            Character.CONTROL,
            Character.FORMAT,
            Character.SPACE_SEPARATOR,
            Character.LINE_SEPARATOR,
            Character.PARAGRAPH_SEPARATOR,
        )

    // Unicode's Default_Ignorable_Code_Point outside those types, and the blank Braille cell.
    private val INVISIBLE_RANGES: List<IntRange> =
        listOf(
            0x034F..0x034F,
            0x115F..0x1160,
            0x17B4..0x17B5,
            0x180B..0x180F,
            0x2065..0x2065,
            0x2800..0x2800,
            0x3164..0x3164,
            0xFE00..0xFE0F,
            0xFFA0..0xFFA0,
            0xFFF0..0xFFF8,
            0xE0000..0xE0FFF,
        )
}
