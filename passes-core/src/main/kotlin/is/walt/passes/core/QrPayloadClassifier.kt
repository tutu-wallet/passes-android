package `is`.walt.passes.core

import java.net.URI
import java.net.URISyntaxException

/**
 * Names what a phone would do with a payload, by its URI scheme, matched in any letter case. Any string maps to
 * some arm: a link the parser refuses is a [QrPayloadKind.Url] with no host, a string with no scheme
 * [QrPayloadKind.PlainText]. No network call, normalization or redirect.
 *
 * Leading control, format, separator and blank characters are skipped to find the scheme; `raw` keeps them.
 * One hidden inside the scheme is not looked for.
 */
public object QrPayloadClassifier {
    // An RFC 3986 scheme and its `:`, without which a bare number would not be plain text.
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
    ): QrPayloadKind {
        val host =
            try {
                URI(text).host
            } catch (_: URISyntaxException) {
                // A browser may open what this parser refuses, so it stays a link.
                null
            }
        return QrPayloadKind.Url(scheme = scheme, host = host, raw = raw)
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

    // WIFI:T:<auth>;S:<ssid>;P:<password>;H:<hidden>;; with `\` escaping `;`, `,`, `:`, `\` and `"`.
    private fun classifyWifi(body: String): QrPayloadKind {
        val ssidStart = findFieldStart(body, "S:") ?: return QrPayloadKind.Wifi(ssid = null)
        val ssid = readUntilUnescapedSemicolon(body, ssidStart)
        return QrPayloadKind.Wifi(ssid = ssid)
    }

    private fun findFieldStart(
        body: String,
        key: String,
    ): Int? {
        // An escaped `;` ends no field: `P:my\;S:secret;S:realnet;;` names realnet, not secret.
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

    // Unicode's Default_Ignorable_Code_Point outside those types, and the characters that are blank by design.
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
            0xFFFC..0xFFFC,
            0x13441..0x13442,
            0x16FE4..0x16FE4,
            0x1D159..0x1D159,
            0xE0000..0xE0FFF,
        )
}
