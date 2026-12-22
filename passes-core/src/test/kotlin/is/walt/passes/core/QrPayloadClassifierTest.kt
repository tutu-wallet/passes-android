package `is`.walt.passes.core

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test

/**
 * Behavior lock for [QrPayloadClassifier]. Every arm of [QrPayloadKind] is covered, plus
 * the security-sensitive edge cases:
 *
 *  - bare numeric strings are PlainText (not Phone)
 *  - WIFI passwords are never carried into the kind
 *  - Punycode / RTL hostnames are passed through verbatim (no IDN conversion in core)
 *  - a scheme is found behind leading characters that draw nothing, and `raw` keeps them
 */
class QrPayloadClassifierTest {
    @Test
    fun emptyStringIsPlainText() {
        assertThat(QrPayloadClassifier.classify("")).isEqualTo(QrPayloadKind.PlainText)
    }

    @Test
    fun bareNumericStringIsPlainTextNotPhone() {
        // Regression: a 10-digit member number must not be classified as a tel: URI just
        // because its glyphs are dial-able. The scheme regex requires a leading ALPHA and
        // a trailing `:`, so this is locked by construction; the test pins the property.
        assertThat(QrPayloadClassifier.classify("1234567890")).isEqualTo(QrPayloadKind.PlainText)
    }

    @Test
    fun arbitraryTextWithoutSchemeIsPlainText() {
        assertThat(QrPayloadClassifier.classify("hello world")).isEqualTo(QrPayloadKind.PlainText)
    }

    @Test
    fun newlineSeparatedTextIsPlainText() {
        // "line1\nline2" has no leading scheme (no `:` follows an ALPHA-led prefix before
        // the newline), so this short-circuits at the scheme regex and lands in PlainText.
        // Documented behavior: classifier does NOT split multi-line payloads.
        assertThat(QrPayloadClassifier.classify("line1\nline2")).isEqualTo(QrPayloadKind.PlainText)
    }

    @Test
    fun httpsUrlExposesScheme_HostAndRaw() {
        val raw = "https://walt.is/example"
        val kind = QrPayloadClassifier.classify(raw)
        assertThat(kind).isEqualTo(QrPayloadKind.Url(scheme = "https", host = "walt.is", raw = raw))
    }

    @Test
    fun httpUrlExposesScheme_HostAndRaw() {
        val raw = "http://example.com/path?q=1"
        val kind = QrPayloadClassifier.classify(raw)
        assertThat(kind).isEqualTo(QrPayloadKind.Url(scheme = "http", host = "example.com", raw = raw))
    }

    @Test
    fun httpsUrlWithUserInfoUsesAuthorityHost() {
        val raw = "https://user:pass@host.example/"
        val kind = QrPayloadClassifier.classify(raw) as QrPayloadKind.Url
        assertThat(kind.host).isEqualTo("host.example")
        assertThat(kind.raw).isEqualTo(raw)
    }

    @Test
    fun httpsUrlWithMixedScriptHostnameClassifiesWithoutCrash() {
        // U+0440 CYRILLIC SMALL LETTER ER, U+03B3 GREEK SMALL LETTER GAMMA inside an
        // otherwise Latin-looking hostname. Classifier must NOT homoglyph-detect or
        // normalize; that's the preview UI's job to surface visibly.
        //
        // JDK's java.net.URI considers non-ASCII characters illegal in the host portion of
        // an absolute hierarchical URI: the parse succeeds but `host` comes back as null.
        // Walt's classifier surfaces what the JDK gives us; downstream UI uses [raw] (which
        // contains the original glyphs) to render what the user actually typed. The trust
        // claim is preserved: the user sees their string verbatim, not a sanitized version.
        val raw = "https://паγpal.com/"
        val kind = QrPayloadClassifier.classify(raw)
        assertThat(kind).isInstanceOf(QrPayloadKind.Url::class.java)
        val url = kind as QrPayloadKind.Url
        assertThat(url.scheme).isEqualTo("https")
        assertThat(url.raw).isEqualTo(raw)
    }

    @Test
    fun punycodeHostnameIsLeftVerbatim() {
        val raw = "https://xn--80ak6aa92e.com/"
        val kind = QrPayloadClassifier.classify(raw) as QrPayloadKind.Url
        assertThat(kind.host).isEqualTo("xn--80ak6aa92e.com")
        assertThat(kind.raw).isEqualTo(raw)
    }

    @Test
    fun aLinkIsReadByItsHostWhateverItsPathHolds() {
        // The parser refuses each of these as a whole, for a character that says nothing of the host.
        for (path in listOf("/a b", "/  ", "/|x", "/##", "?q=|", "#a#b")) {
            val raw = "https://bank.example@attacker.example$path"
            assertWithMessage(raw)
                .that(QrPayloadClassifier.classify(raw))
                .isEqualTo(QrPayloadKind.Url(scheme = "https", host = "attacker.example", raw = raw))
        }
    }

    @Test
    fun aLinkWhoseHostCannotBeReadIsStillALink() {
        // A browser may open each of these, so none is a scheme that is not recognised.
        val unreadable =
            listOf(
                "https://attacker.example\\@bank.example",
                "https://bank.example\t@attacker.example/",
                "https://b\u00FCcher.example/",
                "https:attacker.example",
                "http://",
            )
        for (raw in unreadable) {
            assertWithMessage(raw)
                .that(QrPayloadClassifier.classify(raw))
                .isEqualTo(QrPayloadKind.Url(scheme = raw.substringBefore(":"), host = null, raw = raw))
        }
    }

    @Test
    fun telUriIsPhone() {
        assertThat(QrPayloadClassifier.classify("tel:+15551234567"))
            .isEqualTo(QrPayloadKind.Phone("+15551234567"))
    }

    @Test
    fun telUriKeepsWhatFollowsAQuestionMark() {
        // RFC 3966 gives `?` no meaning, and a dialer drops it and dials the digits on both sides.
        assertThat(QrPayloadClassifier.classify("tel:112?0900123456"))
            .isEqualTo(QrPayloadKind.Phone("112?0900123456"))
    }

    @Test
    fun smsUriStripsQueryTail() {
        assertThat(QrPayloadClassifier.classify("sms:+15551234567?body=hi"))
            .isEqualTo(QrPayloadKind.Sms("+15551234567"))
    }

    @Test
    fun mailtoUriStripsQueryTail() {
        assertThat(QrPayloadClassifier.classify("mailto:a@b.com?subject=hello"))
            .isEqualTo(QrPayloadKind.Mailto("a@b.com"))
    }

    @Test
    fun geoUriExposesCoords() {
        assertThat(QrPayloadClassifier.classify("geo:37.7749,-122.4194"))
            .isEqualTo(QrPayloadKind.Geo("37.7749,-122.4194"))
    }

    @Test
    fun wifiUriExposesSsidButNeverPassword() {
        val payload = "WIFI:T:WPA;S:my-network;P:hunter2;;"
        val kind = QrPayloadClassifier.classify(payload) as QrPayloadKind.Wifi
        assertThat(kind.ssid).isEqualTo("my-network")
        // Belt-and-suspenders: no field on the result type carries the password substring.
        // The Wifi data class has exactly one property (ssid); this assertion locks the
        // shape against a future "let's add a password field for convenience" PR.
        assertThat(kind.toString()).doesNotContain("hunter2")
    }

    @Test
    fun wifiUriWithoutSsidReturnsNullSsid() {
        val payload = "WIFI:T:nopass;;"
        assertThat(QrPayloadClassifier.classify(payload)).isEqualTo(QrPayloadKind.Wifi(ssid = null))
    }

    @Test
    fun wifiUriWithEscapedSemicolonInSsidUnescapes() {
        // SSID is `weird;name`. Escaped `\;` should produce a literal `;` and not terminate
        // the field.
        val payload = """WIFI:S:weird\;name;T:WPA;P:secret;;"""
        val kind = QrPayloadClassifier.classify(payload) as QrPayloadKind.Wifi
        assertThat(kind.ssid).isEqualTo("weird;name")
        assertThat(kind.toString()).doesNotContain("secret")
    }

    @Test
    fun wifiNameIsNotReadWhereScannersMayDisagreeOnIt() {
        val ambiguous =
            listOf(
                "WIFI:T:nopass;s:Guest;S:attacker;;",
                "WIFI:T:nopass; S:attacker;S:Guest;;",
                "WIFI:X:S:attacker;T:nopass;S:Guest;;",
                "WIFI:S:Guest;S:attacker;;",
                "WIFI:T:nopass; S:attacker;;",
            )
        for (payload in ambiguous) {
            assertWithMessage(payload)
                .that(QrPayloadClassifier.classify(payload))
                .isEqualTo(QrPayloadKind.Wifi(ssid = null))
        }
    }

    @Test
    fun wifiPasswordIsNeverReadAsTheName() {
        val payloads =
            listOf(
                """WIFI:T:WPA;P:my\;S:secret;S:realnet;;""",
                """WIFI:T:WPA;P:my\;S:secret;;""",
                """WIFI:T:WPA;S:Guest\;P:secret;;""",
                """WIFI:T:WPA;S:Guest\; P:secret;;""",
                "WIFI:T:WPA;S:Guest\\;\u00A0P:secret;;",
            )
        for (payload in payloads) {
            assertWithMessage(payload)
                .that(QrPayloadClassifier.classify(payload))
                .isEqualTo(QrPayloadKind.Wifi(ssid = null))
        }
    }

    @Test
    fun wifiFieldAfterAnEscapedBackslashStillStarts() {
        assertThat(QrPayloadClassifier.classify("""WIFI:P:x\\;S:Guest;;"""))
            .isEqualTo(QrPayloadKind.Wifi(ssid = "Guest"))
    }

    @Test
    fun bitcoinUriStripsAmountTail() {
        assertThat(QrPayloadClassifier.classify("bitcoin:1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa?amount=0.5"))
            .isEqualTo(QrPayloadKind.Bitcoin("1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa"))
    }

    @Test
    fun ethereumUriStripsValueTail() {
        assertThat(QrPayloadClassifier.classify("ethereum:0xabc?value=1"))
            .isEqualTo(QrPayloadKind.Ethereum("0xabc"))
    }

    @Test
    fun magnetUriClassifies() {
        assertThat(QrPayloadClassifier.classify("magnet:?xt=urn:btih:abc"))
            .isEqualTo(QrPayloadKind.Magnet)
    }

    @Test
    fun marketUriWithAuthoritySliceExposesProductId() {
        assertThat(QrPayloadClassifier.classify("market://details?id=com.example.app"))
            .isEqualTo(QrPayloadKind.Market("details?id=com.example.app"))
    }

    @Test
    fun marketUriWithoutAuthoritySliceExposesProductId() {
        assertThat(QrPayloadClassifier.classify("market:details?id=com.example.app"))
            .isEqualTo(QrPayloadKind.Market("details?id=com.example.app"))
    }

    @Test
    fun intentUriKeepsRawString() {
        val raw = "intent://scan/#Intent;scheme=zxing;package=com.google.zxing.client.android;end"
        assertThat(QrPayloadClassifier.classify(raw)).isEqualTo(QrPayloadKind.Intent(raw))
    }

    @Test
    fun uppercaseSchemeIsNormalizedBeforeDispatch() {
        // Schemes are case-insensitive per RFC 3986. The kind dispatches on lowercase,
        // and the Bitcoin arm carries the address verbatim from after the scheme.
        val payload = "BITCOIN:1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa"
        assertThat(QrPayloadClassifier.classify(payload))
            .isEqualTo(QrPayloadKind.Bitcoin("1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa"))
    }

    @Test
    fun unrecognizedSchemeReturnsUnknownScheme() {
        val raw = "foo://bar"
        assertThat(QrPayloadClassifier.classify(raw))
            .isEqualTo(QrPayloadKind.UnknownScheme(scheme = "foo", raw = raw))
    }

    @Test
    fun unknownSchemeNormalizesToLowercase() {
        val raw = "FOO://bar"
        assertThat(QrPayloadClassifier.classify(raw))
            .isEqualTo(QrPayloadKind.UnknownScheme(scheme = "foo", raw = raw))
    }

    @Test
    fun linkBehindAFormatCharacterIsAUrl() {
        // Soft hyphen, zero-width space, word joiner, byte order mark; a bidi override, isolate and mark.
        assertLinkFoundBehind(0x00AD, 0x200B, 0x2060, 0xFEFF, 0x202E, 0x2066, 0x200F)
    }

    @Test
    fun linkBehindASupplementaryPlaneFormatCharacterIsAUrl() {
        // Tag characters and a musical format control: two Chars each, and a surrogate is no format character.
        assertLinkFoundBehind(0xE0001, 0xE0020, 0xE007F, 0x1D173)
    }

    @Test
    fun linkBehindAControlCharacterIsAUrl() {
        assertLinkFoundBehind(0x0000, 0x0009, 0x000A, 0x000D, 0x001F, 0x007F, 0x0085)
    }

    @Test
    fun linkBehindASpaceOrLineSeparatorIsAUrl() {
        assertLinkFoundBehind(0x0020, 0x00A0, 0x2003, 0x202F, 0x3000, 0x2028, 0x2029)
    }

    @Test
    fun linkBehindAnInvisibleLetterOrMarkIsAUrl() {
        // Hangul fillers, Khmer inherent vowels, the grapheme joiner, Mongolian selectors, the blank Braille cell.
        assertLinkFoundBehind(0x115F, 0x1160, 0x3164, 0xFFA0, 0x17B4, 0x17B5, 0x034F, 0x180B, 0x180E, 0x180F, 0x2800)
    }

    @Test
    fun linkBehindACharacterBlankByDesignIsAUrl() {
        // The object placeholder, blank hieroglyphs, the Khitan filler, the null notehead.
        assertLinkFoundBehind(0xFFFC, 0x13441, 0x13442, 0x16FE4, 0x1D159)
    }

    @Test
    fun linkBehindAVariationSelectorIsAUrl() {
        assertLinkFoundBehind(0xFE00, 0xFE0F, 0xE0100, 0xE01EF)
    }

    @Test
    fun linkBehindAReservedIgnorableCodePointIsAUrl() {
        // Unassigned, but Unicode has every renderer draw nothing for them.
        assertLinkFoundBehind(0x2065, 0xFFF0, 0xFFF8, 0xE0000, 0xE0FFF)
    }

    @Test
    fun linkBehindSeveralInvisibleCharactersIsAUrl() {
        val lead = text(0xFEFF, 0x0020, 0xE0001, 0x202E, 0x000A, 0x3164, 0xFE0F)
        val raw = lead + "https://attacker.example/x"
        assertThat(QrPayloadClassifier.classify(raw))
            .isEqualTo(QrPayloadKind.Url(scheme = "https", host = "attacker.example", raw = raw))
    }

    @Test
    fun everySchemeIsFoundBehindAnInvisibleCharacter() {
        val hidden = text(0x200B)
        val payloads =
            listOf(
                "tel:+15551234567", "SMSTO:+15551234567", "mailto:a@b.com", "geo:1,2", "WIFI:T:WPA;S:my-network;P:x;;",
                "BITCOIN:1abc?amount=1", "ethereum:0xabc", "magnet:?xt=urn:btih:abc", "market://details?id=a.b",
            )
        for (payload in payloads) {
            assertWithMessage(payload)
                .that(QrPayloadClassifier.classify(hidden + payload))
                .isEqualTo(QrPayloadClassifier.classify(payload))
        }
    }

    @Test
    fun rawKeepsTheInvisibleCharacterInFront() {
        val hidden = text(0x200B)
        val intent = hidden + "intent://scan/#Intent;end"
        assertThat(QrPayloadClassifier.classify(intent)).isEqualTo(QrPayloadKind.Intent(intent))
        val unknown = hidden + "FOO://bar"
        assertThat(QrPayloadClassifier.classify(unknown))
            .isEqualTo(QrPayloadKind.UnknownScheme(scheme = "foo", raw = unknown))
        val malformed = hidden + "https://attacker.example|x"
        assertThat(QrPayloadClassifier.classify(malformed))
            .isEqualTo(QrPayloadKind.Url(scheme = "https", host = null, raw = malformed))
    }

    @Test
    fun invisibleCharactersAloneArePlainText() {
        assertThat(QrPayloadClassifier.classify(text(0x200B, 0x0020, 0xE0001))).isEqualTo(QrPayloadKind.PlainText)
    }

    @Test
    fun textWithNoSchemeBehindAnInvisibleCharacterStaysPlainText() {
        val hidden = text(0xFEFF)
        for (payload in listOf("1234567890", "hello world", "walt.is/example", ":", "1https://walt.is")) {
            assertWithMessage(payload)
                .that(QrPayloadClassifier.classify(hidden + payload))
                .isEqualTo(QrPayloadKind.PlainText)
        }
    }

    @Test
    fun aVisibleCharacterInFrontOfALinkIsNotSkipped() {
        // A letter, a digit, a bullet, a combining mark, an emoji and a private-use glyph all show.
        for (codePoint in listOf(0x00E9, 0x0031, 0x2022, 0x0301, 0x1F600, 0xE000)) {
            assertWithMessage("U+%04X".format(codePoint))
                .that(QrPayloadClassifier.classify(text(codePoint) + "https://walt.is"))
                .isEqualTo(QrPayloadKind.PlainText)
        }
    }

    private fun assertLinkFoundBehind(vararg codePoints: Int) {
        for (codePoint in codePoints) {
            for (link in listOf("https://attacker.example/x", "HTTPS://attacker.example/x")) {
                val raw = text(codePoint) + link
                assertWithMessage("U+%04X before %s".format(codePoint, link))
                    .that(QrPayloadClassifier.classify(raw))
                    .isEqualTo(QrPayloadKind.Url(scheme = "https", host = "attacker.example", raw = raw))
            }
        }
    }

    private fun text(vararg codePoints: Int): String = String(codePoints, 0, codePoints.size)

    @Test
    fun allKindArmsAreReachableViaWhen() {
        // Drift detection: removing an arm breaks compilation in [branchName] before it
        // breaks any downstream `when`. Mirrors PublicApiSurfaceTest conventions.
        val kinds: List<QrPayloadKind> =
            listOf(
                QrPayloadKind.PlainText,
                QrPayloadKind.Url(scheme = "https", host = "x", raw = "https://x"),
                QrPayloadKind.Phone("1"),
                QrPayloadKind.Sms("1"),
                QrPayloadKind.Mailto("a@b"),
                QrPayloadKind.Geo("0,0"),
                QrPayloadKind.Wifi(ssid = null),
                QrPayloadKind.Bitcoin("a"),
                QrPayloadKind.Ethereum("0x"),
                QrPayloadKind.Magnet,
                QrPayloadKind.Market("x"),
                QrPayloadKind.Intent("intent://x"),
                QrPayloadKind.UnknownScheme("foo", "foo:x"),
            )
        val branches = kinds.map(::branchName).toSet()
        assertThat(branches).hasSize(kinds.size)
    }

    private fun branchName(k: QrPayloadKind): String =
        when (k) {
            QrPayloadKind.PlainText -> "plain"
            is QrPayloadKind.Url -> "url"
            is QrPayloadKind.Phone -> "phone"
            is QrPayloadKind.Sms -> "sms"
            is QrPayloadKind.Mailto -> "mailto"
            is QrPayloadKind.Geo -> "geo"
            is QrPayloadKind.Wifi -> "wifi"
            is QrPayloadKind.Bitcoin -> "btc"
            is QrPayloadKind.Ethereum -> "eth"
            QrPayloadKind.Magnet -> "magnet"
            is QrPayloadKind.Market -> "market"
            is QrPayloadKind.Intent -> "intent"
            is QrPayloadKind.UnknownScheme -> "unknown"
        }
}
