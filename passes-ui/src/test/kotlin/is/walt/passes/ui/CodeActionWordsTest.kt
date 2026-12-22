package `is`.walt.passes.ui

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import `is`.walt.passes.core.PassLocale
import `is`.walt.passes.core.QrPayloadClassifier
import `is`.walt.passes.core.QrPayloadKind
import `is`.walt.passes.core.ScannableFormat
import `is`.walt.passes.core.canCarryActionablePayload
import `is`.walt.passes.ui.core.FSI
import `is`.walt.passes.ui.core.PDI
import `is`.walt.passes.ui.internal.CODE_WORDS_BY_LANGUAGE
import `is`.walt.passes.ui.internal.CodeWords
import `is`.walt.passes.ui.internal.EnglishCodeWords
import `is`.walt.passes.ui.internal.codeWordsFor
import org.junit.Test
import java.io.File
import java.lang.reflect.Modifier

/** [codeActionWords]: the kernel's words for what a code does, for a photo confirm to draw (threat model C4). */
class CodeActionWordsTest {

    // -- The words ---------------------------------------------------------------------------------

    @Test
    fun eachKindYieldsItsSentenceAndWhatItQuotes() {
        val expected = mapOf(
            "https://adgang.example/kort?id=1" to ("It opens" to "adgang.example"),
            "tel:+4512345678" to ("It calls" to "+4512345678"),
            "sms:+4512345678?body=hej" to ("It texts" to "+4512345678"),
            "mailto:hello@adgang.example?subject=hej" to ("It emails" to "hello@adgang.example"),
            "geo:55.6761,12.5683" to ("It opens a map at" to "55.6761,12.5683"),
            "WIFI:T:WPA;S:Adgang Guest;P:hunter2;;" to ("It joins the Wi-Fi network" to "Adgang Guest"),
            "WIFI:T:WPA;P:hunter2;;" to ("It joins a Wi-Fi network with no clear name" to null),
            "bitcoin:$BITCOIN_ADDRESS?amount=1" to ("It starts a Bitcoin payment to" to BITCOIN_ADDRESS),
            "ethereum:$ETHEREUM_ADDRESS" to ("It starts an Ethereum payment to" to ETHEREUM_ADDRESS),
            "magnet:?xt=urn:btih:abc" to ("It starts a torrent download" to null),
            "market://details?id=com.example.app" to ("It opens the Play Store at" to "details?id=com.example.app"),
            "intent://scan/#Intent;end" to ("It starts an action in an app:" to "intent://scan/#Intent;end"),
            "foo:bar" to ("What it does is not recognized:" to "foo:bar"),
        )

        expected.forEach { (payload, words) ->
            assertWithMessage(payload).that(wordsFor(payload)).isEqualTo(words)
        }
        // Read from the sealed type, so a new kind cannot go untested; plain text is the format names' test.
        val kinds = expected.keys.map { QrPayloadClassifier.classify(it)::class } + QrPayloadKind.PlainText::class
        assertThat(kinds.toSet()).containsExactlyElementsIn(QrPayloadKind::class.sealedSubclasses)
    }

    @Test
    fun aCodeWithNoKnownActionIsNamedByItsFormatAlone() {
        val names = ScannableFormat.entries.associateWith { wordsFor("1234567890", it) }

        assertThat(names).containsExactly(
            ScannableFormat.Qr, "QR code" to null,
            ScannableFormat.Aztec, "Aztec code" to null,
            ScannableFormat.Pdf417, "PDF417" to null,
            ScannableFormat.Code128, "Code 128" to null,
            ScannableFormat.Code39, "Code 39" to null,
            ScannableFormat.Ean13, "EAN-13" to null,
            ScannableFormat.UpcA, "UPC-A" to null,
        )
    }

    @Test
    fun aLinkIsStatedInEveryFormatThatFlagsItAndInNoOther() {
        ScannableFormat.entries.forEach { format ->
            val sentence = codeActionWords("https://adgang.example", format, ENGLISH).sentence
            val stated = if (format.canCarryActionablePayload()) "It opens" else wordsFor("1", format).first

            assertWithMessage(format.name).that(sentence).isEqualTo(stated)
        }
    }

    @Test
    fun theWifiPasswordIsNeverInTheWords() {
        val payloads =
            listOf(
                "WIFI:T:WPA;S:Guest;P:hunter2;;",
                "WIFI:P:hunter2;;",
                "WIFI:S:;P:hunter2;;",
                "wifi:hunter2",
                """WIFI:S:Guest\;P:hunter2;;""",
                """WIFI:P:my\;S:hunter2;;""",
            )

        payloads.forEach { payload ->
            val words = codeActionWords(payload, ScannableFormat.Qr, ENGLISH)
            assertWithMessage(payload).that("${words.sentence} ${words.quoted}").doesNotContain("hunter2")
        }
    }

    // -- Links: the host a phone opens, or the whole link --------------------------------------------

    @Test
    fun aLinkIsQuotedByTheHostItOpens() {
        val hosts = mapOf(
            "https://bank.example@evil.example" to "evil.example",
            "https://bank.example:443@evil.example/login" to "evil.example",
            "https://bank.example%2F@evil.example" to "evil.example",
            "https://evil.example#@bank.example" to "evil.example",
            "https://evil.example?@bank.example" to "evil.example",
            "https://evil.example:8443/x" to "evil.example",
            "https://192.168.0.1/x" to "192.168.0.1",
            "https://[::1]:8080/x" to "[::1]",
            "https://xn--pple-43d.example/" to "xn--pple-43d.example",
            "https://evil.example./x" to "evil.example",
            "HTTPS://EVIL.EXAMPLE/X" to "evil.example",
            "https://bank.example@evil.example/a b" to "evil.example",
            "https://bank.example@evil.example/##" to "evil.example",
            "https://bank.example\u2215login@evil.example/|" to "evil.example",
        )

        hosts.forEach { (link, host) ->
            assertWithMessage(link).that(wordsFor(link)).isEqualTo("It opens" to host)
        }
    }

    @Test
    fun aLinkWithNoReadableHostIsQuotedWhole() {
        val tail = "/" + "a".repeat(200)
        val links = listOf(
            "https://\u0430pple.example$tail",
            "https://b\u00FCcher.example$tail",
            "https://a@b@evil.example$tail",
            "https://%65vil.example$tail",
            "https://evil.example\\@bank.example$tail",
            "https:evil.example$tail",
            "https:///evil.example$tail",
            "http://",
        )

        links.forEach { link -> assertWithMessage(link).that(wordsFor(link)).isEqualTo("It opens" to link) }
    }

    // -- What is quoted ------------------------------------------------------------------------------

    @Test
    fun whatSaysWhereACodeLeadsIsNeverCut() {
        val long = "1".repeat(300)
        val host = "a.".repeat(100) + "evil.example"
        val whole = mapOf(
            "https://$host/x" to host,
            "tel:$long" to long,
            "sms:$long" to long,
            "smsto:+4512345678:$long" to "+4512345678:$long",
            "mailto:$long@a.example" to "$long@a.example",
            "geo:1,2?q=$long" to "1,2?q=$long",
            "WIFI:S:$long;;" to long,
            "bitcoin:$long" to long,
            "ethereum:$long" to long,
            "market://details?x=$long&id=com.evil.app" to "details?x=$long&id=com.evil.app",
            "intent:#Intent;x=$long;S.browser_fallback_url=https://evil.example;end" to
                "intent:#Intent;x=$long;S.browser_fallback_url=https://evil.example;end",
        )

        whole.forEach { (payload, quoted) ->
            assertWithMessage(payload).that(wordsFor(payload).second).isEqualTo(quoted)
        }
    }

    @Test
    fun aQueryThatCanLeadElsewhereHasTheWholePayloadQuoted() {
        listOf(
            "bitcoin:$BITCOIN_ADDRESS?amount=1&lightning=lnbc1evil",
            "bitcoin:$BITCOIN_ADDRESS?r=https://evil.example/pay",
            "bitcoin:$BITCOIN_ADDRESS?%6cightning=lnbc1evil",
            "ethereum:$ETHEREUM_ADDRESS@1/transfer?address=0xbad&uint256=1e9",
            "ethereum:$ETHEREUM_ADDRESS?address=0xbad",
            "sms://open?addresses=+4590012345&body=YES",
            "mailto:hello@bank.example?to=evil@evil.example",
            "mailto:hello@bank.example?subject=x&BCC=evil@evil.example",
            "mailto:hello@bank.example?subject=x%26to=evil@evil.example",
        ).forEach { payload -> assertWithMessage(payload).that(wordsFor(payload).second).isEqualTo(payload) }
    }

    @Test
    fun aQueryThatCannotLeadElsewhereIsLeftOut() {
        val parts = mapOf(
            "bitcoin:$BITCOIN_ADDRESS?amount=1&label=a&message=b" to BITCOIN_ADDRESS,
            "ethereum:$ETHEREUM_ADDRESS@1?value=1e18&gas=1" to "$ETHEREUM_ADDRESS@1",
            "mailto:hello@adgang.example?subject=a&body=b" to "hello@adgang.example",
        )

        parts.forEach { (payload, part) ->
            assertWithMessage(payload).that(wordsFor(payload).second).isEqualTo(part)
        }
    }

    @Test
    fun aNumberIsQuotedWithAllADialerWouldKeep() {
        assertThat(wordsFor("tel:112?0900123456").second).isEqualTo("112?0900123456")
        assertThat(wordsFor("sms:+4511111111:${"a".repeat(51)},+45900123456?body=YES").second).endsWith(",+45900123456")
    }

    @Test
    fun textWithAnUnknownSchemeIsCutBetweenWordsAndSaysSo() {
        val rest = " words that nobody needs to read".repeat(10)

        assertThat(wordsFor("Note: the door is at the back of the house, ring twice$rest").second)
            .isEqualTo("Note: the door is at the back of the house, ring\u2026")
        assertThat(wordsFor("Note: " + "x".repeat(60) + rest).second).isEqualTo("Note:\u2026")
        assertThat(wordsFor("foo:" + "x".repeat(60) + rest).second).isEqualTo("foo:" + "x".repeat(60) + "\u2026")
        assertThat(wordsFor("Note: " + "x".repeat(42)).second).isEqualTo("Note: " + "x".repeat(42))
    }

    @Test
    fun anAddressOrLinkUnderAnUnknownSchemeIsNeverShortened() {
        listOf(
            "litecoin:ltc1qw508d6qejxtdg4y5r3zarvary0c5xw7kgmn4n9",
            "bitcoincash:qpm2qsznhks23z7629mms6cwef74vcwvy22gdx6a",
            "foo://${"a.".repeat(100)}evil.example/",
            "foo:open?url=https%3A%2F%2F${"a.".repeat(100)}evil.example",
            "Note: read more than forty-eight characters of this at https://evil.example/ now",
        ).forEach { payload -> assertWithMessage(payload).that(wordsFor(payload).second).isEqualTo(payload) }
    }

    @Test
    fun blanksAroundTextDoNotPushItOutOfTheQuote() {
        assertThat(wordsFor(" ".repeat(60) + "foo:bar" + " ".repeat(60)).second).isEqualTo("foo:bar")
    }

    @Test
    fun aHiddenCharacterIsWrittenOutAndNoneActs() {
        assertThat(wordsFor("tel:123\u202E456").second).isEqualTo("123[U+202E]456")
        assertThat(wordsFor("https://evil.example\u200B/").second).isEqualTo("https://evil.example[U+200B]/")
        // A blank by design: it leaves a gap, or nothing at all.
        assertThat(wordsFor("tel:+45\u3164123").second).isEqualTo("+45[U+3164]123")
        // What gives an emoji its colours stays, and so does a space.
        assertThat(wordsFor("WIFI:S:Caf\u00E9 \u2615\uFE0F;;").second).isEqualTo("Caf\u00E9 \u2615\uFE0F")
        assertThat(wordsFor("WIFI:S:Guest\u2029It is safe;;").second).isEqualTo("Guest[U+2029]It is safe")
        assertThat(wordsFor("foo:\uDB40\uDC01").second).isEqualTo("foo:[U+E0001]")
        // A line feed would break the quote into lines; a visible character past the basic plane stays whole.
        assertThat(wordsFor("foo:a\nb").second).isEqualTo("foo:a[U+000A]b")
        assertThat(wordsFor("WIFI:S:Guest \uD83D\uDE00;;").second).isEqualTo("Guest \uD83D\uDE00")
    }

    @Test
    fun theQuotedPartIsIsolatedAndAPayloadCannotCloseTheIsolate() {
        val payloads = listOf("tel:1${PDI}2", "WIFI:S:a$PDI$FSI;;", "foo:${"x$PDI".repeat(100)}", "https://a.example")

        payloads.forEach { payload ->
            val quoted = checkNotNull(codeActionWords(payload, ScannableFormat.Qr, ENGLISH).quoted)
            val inside = quoted.drop(1).dropLast(1)

            assertWithMessage(payload).that(quoted.first()).isEqualTo(FSI)
            assertWithMessage(payload).that(quoted.last()).isEqualTo(PDI)
            assertWithMessage(payload).that(FieldLinkScanner.containsRenderingHazard(inside)).isFalse()
        }
    }

    @Test
    fun aSentenceThatWaitsForAQuoteNeverGetsABlankOne() {
        val nameless = listOf("tel:", "sms: ", "mailto:?subject=x", "geo:", "bitcoin:?amount=1", "ethereum:", "market:")

        nameless.forEach { payload -> assertWithMessage(payload).that(wordsFor(payload).second).isEqualTo(payload) }
        listOf(" ", "\u3164", "\u2800").forEach { blank ->
            assertThat(wordsFor("WIFI:S:$blank;P:x;;")).isEqualTo("It joins a Wi-Fi network with no clear name" to null)
        }
    }

    // -- The locale --------------------------------------------------------------------------------

    @Test
    fun englishIsTheOnlyLanguageTheKernelHasToday() {
        // A second language changes every document that says English is the only one.
        assertThat(CODE_WORDS_BY_LANGUAGE).containsExactly("en", EnglishCodeWords)
    }

    @Test
    fun aLocaleTheKernelHasNoWordsForGetsEnglish() {
        listOf("en-GB", "da-DK", "", "-", "\u202Exx").forEach { tag ->
            val words = codeActionWords("foo:bar", ScannableFormat.Qr, PassLocale(tag))
            assertWithMessage("tag '$tag'").that(words.sentence).isEqualTo("What it does is not recognized:")
        }
    }

    @Test
    fun aTagIsMatchedByItsLanguageWhateverItsRegionOrScript() {
        val other = object : CodeWords by EnglishCodeWords {}
        val table = mapOf("xx" to other, "en" to EnglishCodeWords)

        listOf("xx", "xx-YY", "xx_YY", "xx-Latn-YY").forEach { tag ->
            assertWithMessage(tag).that(codeWordsFor(PassLocale(tag), table)).isSameInstanceAs(other)
        }
        listOf("XX", "yy-xx", "en-GB", "").forEach { tag ->
            assertWithMessage(tag).that(codeWordsFor(PassLocale(tag), table)).isSameInstanceAs(EnglishCodeWords)
        }
    }

    // -- The shape ----------------------------------------------------------------------------------

    @Test
    fun theWordsComeFromOneFunctionOfAPayloadAFormatAndALocale() {
        // One method and no `$default` bridge: no overload takes a kind or words of the host's. PassLocale is a value
        // class, so it compiles to its String and mangles the name.
        val words = Class.forName("is.walt.passes.ui.CodeActionWordsKt").declaredMethods.single()

        assertThat(words.name).startsWith("codeActionWords-")
        assertThat(Modifier.isPublic(words.modifiers)).isTrue()
        assertThat(words.parameterTypes.toList())
            .containsExactly(String::class.java, ScannableFormat::class.java, String::class.java)
            .inOrder()
        assertThat(words.returnType).isEqualTo(CodeActionWords::class.java)
    }

    @Test
    fun aHostCannotBuildTheWordsAndTheirTextIsNotTheirToString() {
        assertThat(CodeActionWords::class.constructors.map { it.visibility.toString() }).containsExactly("INTERNAL")
        assertThat(codeActionWords("tel:12345", ScannableFormat.Qr, ENGLISH).toString()).doesNotContain("12345")
    }

    @Test
    fun noOtherFileInTheModuleNamesTheFunctionOrItsResult() {
        // The reflection above sees one file: a function in another could be a second way to the words.
        val sources = File(System.getProperty("walt.passes.ui.moduleDir") ?: ".", "src/main").walkTopDown()
            .filter { it.extension == "kt" }
            .toList()
        assertWithMessage("no sources scanned; wrong module dir").that(sources).isNotEmpty()

        assertThat(sources.filter { it.readText().contains("CodeActionWords", ignoreCase = true) }.map { it.name })
            .containsExactly("CodeActionWords.kt")
    }

    /** The sentence, and what is quoted without its isolates. */
    private fun wordsFor(payload: String, format: ScannableFormat = ScannableFormat.Qr): Pair<String, String?> =
        codeActionWords(payload, format, ENGLISH).let { it.sentence to it.quoted?.removeSurrounding("$FSI", "$PDI") }

    private companion object {
        val ENGLISH = PassLocale("en")
        const val BITCOIN_ADDRESS = "bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq"
        const val ETHEREUM_ADDRESS = "0x71C7656EC7ab88b098defB751B7401B5f6d8976F"
    }
}
