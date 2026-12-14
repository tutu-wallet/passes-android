package `is`.walt.passes.ui

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import `is`.walt.passes.core.ImageRole
import `is`.walt.passes.core.PassFields
import `is`.walt.passes.core.PassInstant
import `is`.walt.passes.core.PassLocale
import `is`.walt.passes.core.PassType
import `is`.walt.passes.ui.PassFaceFixtures.field
import `is`.walt.passes.ui.PassFaceFixtures.pass
import `is`.walt.passes.ui.PassFaceFixtures.qr
import `is`.walt.passes.ui.core.FSI
import `is`.walt.passes.ui.core.PDI
import `is`.walt.passes.ui.core.isolated
import `is`.walt.passes.ui.internal.BACKGROUND_DECODE_BOUNDS
import `is`.walt.passes.ui.internal.LOGO_HEIGHT
import `is`.walt.passes.ui.internal.LOGO_MAX_WIDTH
import `is`.walt.passes.ui.internal.PassFaceTags
import `is`.walt.passes.ui.internal.STRIP_HEIGHT
import `is`.walt.passes.ui.internal.STRIP_WIDTH
import `is`.walt.passes.ui.internal.THUMBNAIL_HEIGHT
import `is`.walt.passes.ui.internal.THUMBNAIL_WIDTH
import `is`.walt.passes.ui.internal.expiredWords
import `is`.walt.passes.ui.internal.faceImageBounds
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.TimeZone

/**
 * The wash [PassFront] gives an expired or voided pass, as ADR 0003's face amendment sets it: where its label stands
 * and what removes it, and which images it draws. What it paints is read from pixels on a device.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w480dp-h2000dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PassFaceWashTest : PassFaceTestBase() {

    override val cache = PassImageCache()

    // -- The label's words and state -----------------------------------------------------------

    @Test
    fun anExpiredPassReadsExpiredWithItsDate() {
        show(pass(expirationDate = PassInstant(EXPIRY)), now = EXPIRY + 1)

        assertThat(labelText()).isEqualTo("Expired ${isolated(EXPIRED_ON)}")
        assertThat(EXPIRED_ON).contains("2026")
    }

    @Test
    fun anExpiryEqualToNowCountsAndOneAfterItDoesNot() {
        show(pass(expirationDate = PassInstant(EXPIRY)), now = EXPIRY)
        assertThat(labelText()).isEqualTo("Expired ${isolated(EXPIRED_ON)}")

        shown = pass(expirationDate = PassInstant(EXPIRY + 1))
        composeRule.waitForIdle()
        assertThat(isDrawn(PassFaceTags.EXPIRED_LABEL)).isFalse()
    }

    @Test
    fun aVoidedPassReadsVoidedWhateverItsDate() {
        val dates = listOf(null, PassInstant(EXPIRY - 1), PassInstant(EXPIRY + 1))
        show(pass(), now = EXPIRY)

        for (date in dates) {
            shown = pass(expirationDate = date, voided = true)
            composeRule.waitForIdle()

            assertWithMessage("$date").that(labelText()).isEqualTo("Voided")
        }
    }

    @Test
    fun aCurrentPassHasNoLabelAndKeepsItsFirstHeaderField() {
        show(pass(fields = HEADER, expirationDate = PassInstant(EXPIRY + 1)), now = EXPIRY)

        assertThat(isDrawn(PassFaceTags.EXPIRED_LABEL)).isFalse()
        composeRule.onNodeWithText(isolated("gate value")).assertExists()
    }

    /** No other parameter reaches the label: not the badge switch, a user label, a cache or the layout. */
    @Test
    fun onlyShowExpiredOverlayRemovesTheLabel() {
        val expired = pass(fields = HEADER, expirationDate = PassInstant(EXPIRY))
        val hosts =
            listOf(true, false).flatMap { showBadge ->
                listOf(null, "Trip home").flatMap { userLabel ->
                    listOf(null, PassImageCache()).map { cache -> Triple(showBadge, userLabel, cache) }
                }
            }
        for ((showBadge, userLabel, cache) in hosts) for (direction in LayoutDirection.entries) {
            show(expired, userLabel, cache, direction = direction, now = EXPIRY, showBadge = showBadge)

            val which = "$showBadge $userLabel $cache $direction"
            assertWithMessage(which).that(labelText()).isEqualTo("Expired ${isolated(EXPIRED_ON)}")
        }

        show(expired, now = EXPIRY, showExpired = false)

        assertThat(isDrawn(PassFaceTags.EXPIRED_LABEL)).isFalse()
        composeRule.onNodeWithText(isolated("gate value")).assertExists()
    }

    @Test
    fun aWashedFaceIsTheSameAtEverySignatureStatus() {
        val images = mapOf(ImageRole.Logo to LOGO, ImageRole.Strip to STRIP)
        show(pass(PassType.Coupon, fields = HEADER, barcode = qr(), images = images, expirationDate = PassInstant(0L)))
        awaitDecodeOf(STRIP, cache, faceImageBounds(STRIP_WIDTH, STRIP_HEIGHT, composeRule.density))

        assertOneFaceAtEveryStatus()
    }

    // -- The label's slot ----------------------------------------------------------------------

    @Test
    fun theLabelHasTheFirstRowAndTheHeaderKeepsItsThreeFields() {
        show(pass(fields = HEADER, logoText = "Harbour Line", expirationDate = PassInstant(0L)))

        val label = boundsOf(PassFaceTags.EXPIRED_LABEL)
        val name = boundsOf(PassFaceTags.NAME)
        assertThat(label.top).isLessThan(boundsOf(PassFaceTags.LETTER_TILE).top)
        assertThat(label.bottom).isLessThan(name.top)
        for (value in listOf("gate value", "seat value", "zone value", "Harbour Line")) {
            assertWithMessage(value).that(boundsOfText(value).top).isAtLeast(label.bottom)
        }
        // PassKit's limit of three header fields holds.
        assertThat(allNodes().flatMap { it.texts() }).containsNoneOf(isolated("Row"), isolated("row value"))
    }

    /** Unfenced, the day's digits would take the Latin word's direction and leave the rest of the date. */
    @Test
    fun inARightToLeftLayoutTheWholeDateFollowsTheWord() {
        show(pass(expirationDate = PassInstant(EXPIRY)), now = EXPIRY, direction = LayoutDirection.Rtl, locale = HEBREW)
        val drawn = labelText()

        assertThat(wholeDateFollowsTheWord(drawn)).isTrue()
        // The control: the same words with no isolate.
        assertThat(wholeDateFollowsTheWord(drawn.filterNot { it == FSI || it == PDI })).isFalse()
    }

    @Test
    fun theHeaderUnderTheLabelIsTheOneACurrentPassHas() {
        val ticket = pass(fields = HEADER, logoText = "Harbour Line", expirationDate = PassInstant(0L))
        val parts = listOf("gate value", "seat value", "zone value", "Harbour Line")
        show(ticket, showExpired = false)
        val current = parts.map { boundsOfText(it) }

        show(ticket)

        val lowered = boundsOfText(parts.first()).top - current.first().top
        assertThat(lowered).isGreaterThan(0f)
        assertThat(parts.map { boundsOfText(it) }).isEqualTo(current.map { it.translate(0f, lowered) })
    }

    /** The label's row is the face's whole width, whatever the header under it holds. */
    @Test
    fun noLogoTextOrHeaderFieldCutsCoversOrNarrowsTheLabel() {
        val long = "Harbour Line and Northern Ferries Joint Ticketing Office ".repeat(8)
        val logoAlone = pass(images = mapOf(ImageRole.Logo to LOGO), expirationDate = PassInstant(0L))
        val crowded =
            logoAlone.copy(
                logoText = long,
                frontFields = PassFields(header = List(4) { field("f$it", label = long, value = long) }),
            )

        for (fontScale in listOf(1f, 2f)) for (width in listOf(FACE_WIDTH, 260.dp)) {
            show(logoAlone, width = width, fontScale = fontScale)
            awaitDecodeOf(LOGO, cache, faceImageBounds(LOGO_MAX_WIDTH, LOGO_HEIGHT, composeRule.density))
            val uncrowded = boundsOf(PassFaceTags.EXPIRED_LABEL)
            show(crowded, width = width, fontScale = fontScale)
            val which = "at $fontScale in $width"
            val label = boundsOf(PassFaceTags.EXPIRED_LABEL)

            assertWithMessage("width $which").that(label.width).isWithin(1f).of(uncrowded.width)
            assertWithMessage("height $which").that(label.height).isWithin(1f).of(uncrowded.height)
            val layout = labelLayout()
            val widest = (0 until layout.lineCount).maxOf { layout.getLineRight(it) - layout.getLineLeft(it) }
            assertWithMessage("cut $which").that(layout.isCut()).isFalse()
            if (fontScale == 2f && width < FACE_WIDTH) assertThat(layout.lineCount).isGreaterThan(1)
            assertWithMessage("lines in its box $which").that(widest).isAtMost(label.width + 1f)
            assertWithMessage("in the face $which").that(boundsOf(FACE).holds(label)).isTrue()
            val others = allNodes().filter { it.texts().isNotEmpty() && it.id != labelNode().id }
            for (node in others) {
                val top = node.laidOut().top
                assertWithMessage("${node.describe()} beside the label $which").that(top).isAtLeast(label.bottom)
            }
            assertWithMessage("logo $which").that(boundsOf(PassFaceTags.LOGO).top).isAtLeast(label.bottom)
            assertNothingLeavesTheFace()
        }
    }

    @Test
    fun noImageSharesTheLabelsSlot() {
        val all =
            mapOf(
                ImageRole.Logo to LOGO,
                ImageRole.Strip to STRIP,
                ImageRole.Thumbnail to THUMBNAIL,
                ImageRole.Footer to FOOTER,
            )
        show(pass())

        for (type in PassType.entries) for (images in listOf(all, all - ImageRole.Strip)) {
            shown = pass(type, fields = HEADER, barcode = qr(), images = images, expirationDate = PassInstant(0L))
            composeRule.waitForIdle()

            val drawn = PassFaceTags.run { listOf(LOGO, STRIP, THUMBNAIL, FOOTER) }.filter(::isDrawn)
            assertWithMessage(type.name).that(drawn).isNotEmpty()
            for (slot in drawn) assertNoOverlapWithTheKernelsSlots(slot)
        }
    }

    // -- What a washed face draws --------------------------------------------------------------

    /** A refusal is the one trace a decode leaves, so the background holds bytes that every decode refuses. */
    @Test
    fun aWashedFaceNeitherDrawsNorDecodesABackgroundAndStillDrawsTheThumbnail() {
        val images = mapOf(ImageRole.Background to PassFaceFixtures.notAPng(), ImageRole.Thumbnail to THUMBNAIL)
        val ticket = pass(PassType.EventTicket, images = images, expirationDate = PassInstant(0L))

        show(ticket)
        awaitDecodeOf(THUMBNAIL, cache, faceImageBounds(THUMBNAIL_WIDTH, THUMBNAIL_HEIGHT, composeRule.density))
        awaitDecodesAskedFor()

        assertThat(isDrawn(PassFaceTags.BACKGROUND)).isFalse()
        assertThat(isDrawn(PassFaceTags.THUMBNAIL)).isTrue()
        assertThat(telemetry.refusals).isEmpty()

        show(ticket, showExpired = false)
        awaitRefusals(1)

        assertThat(isDrawn(PassFaceTags.BACKGROUND)).isTrue()
        assertThat(telemetry.refusals).containsExactly(ImageDecodeRejection.NotPng)
    }

    @Test
    fun aWashedFaceKeepsItsBackgroundOutOfTheCache() {
        val background = PassFaceFixtures.solidPng(180, 220, Color.Red)
        val ticket = pass(PassType.EventTicket, images = mapOf(ImageRole.Background to background))

        show(ticket.copy(expirationDate = PassInstant(0L)))
        awaitDecodesAskedFor()

        assertThat(cache.lookup(background, BACKGROUND_DECODE_BOUNDS).cached()).isNull()
    }

    @Test
    fun aWashedFaceStillDrawsItsCodeItsNameLineAndItsBadge() {
        show(pass(barcode = qr(altText = "ALT 123"), expirationDate = PassInstant(0L)), userLabel = "Trip home")

        composeRule.onNodeWithTag(PassFaceTags.CODE_PANEL).assertExists()
        composeRule.onNodeWithContentDescription("QR code").assertExists()
        composeRule.onNodeWithText(isolated("ALT 123"), useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText(isolated("Acme Rail")).assertExists()
        composeRule.onNodeWithText(isolated("Trip home")).assertExists()
        composeRule.onNodeWithText("Unsigned").assertExists()
        assertNothingLeavesTheFace()
    }

    /** TalkBack reads the label first, as one item. */
    @Test
    fun theLabelIsReadAheadOfEveryIssuerText() {
        show(pass(fields = HEADER, expirationDate = PassInstant(EXPIRY)), now = EXPIRY)

        assertThat(allNodes().flatMap { it.texts() }.first()).isEqualTo("Expired ${isolated(EXPIRED_ON)}")
    }

    // -- helpers -------------------------------------------------------------------------------

    private fun labelNode(): SemanticsNode =
        composeRule.onNodeWithTag(PassFaceTags.EXPIRED_LABEL, useUnmergedTree = true).fetchSemanticsNode()

    // Measured here: the layout a Text's semantics give back does not carry the layout's direction.
    private fun wholeDateFollowsTheWord(text: String): Boolean {
        val fonts = createFontFamilyResolver(ApplicationProvider.getApplicationContext<Context>())
        val layout = TextMeasurer(fonts, composeRule.density, LayoutDirection.Rtl).measure(text)
        val date = text.indices.filter { it > "Expired".length && text[it].isLetterOrDigit() }
        return date.all { layout.getBoundingBox(it).right <= layout.getBoundingBox(0).left + 1f }
    }

    private fun labelLayout(): TextLayoutResult = checkNotNull(labelNode().textLayout())

    private fun labelText(): String = labelNode().texts().single()

    private companion object {
        // 2026-12-20T12:00:00Z: the 20th in every zone a test host is likely to be in.
        const val EXPIRY = 1_797_768_000_000L

        val HEBREW = PassLocale("he")

        // The face's own function gives the date, in the default locale and this host's zone; never a literal one.
        val EXPIRED_ON: String =
            ExpiredOverlayState.Expired(PassInstant(EXPIRY))
                .let { checkNotNull(expiredWords(it, PassLocale("en"), TimeZone.getDefault().id)?.date) }

        val HEADER = PassFields(header = listOf(field("gate"), field("seat"), field("zone"), field("row")))

        val LOGO = PassFaceFixtures.solidPng(320, 100, Color.Red)
        val STRIP = PassFaceFixtures.solidPng(375, 144, Color.Blue)
        val THUMBNAIL = PassFaceFixtures.solidPng(90, 90, Color.Green)
        val FOOTER = PassFaceFixtures.solidPng(286, 15, Color.Magenta)
    }
}
