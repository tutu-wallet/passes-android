package `is`.walt.passes.ui.internal

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import `is`.walt.passes.core.BarcodeEncoder
import `is`.walt.passes.core.BarcodeMatrix
import `is`.walt.passes.core.EncodeResult
import `is`.walt.passes.core.ScannableFormat
import `is`.walt.passes.ui.ScannableFixtures
import org.junit.Test

/** The white a code needs beside it, against what the encoder's matrix brings. */
class QuietZoneTest {

    @Test
    fun eachSymbologyAsksForTheWhiteItsSpecificationNames() {
        assertThat(ScannableFormat.entries.associateWith { it.quietZoneModules() }).containsExactly(
            ScannableFormat.Code128, 10,
            ScannableFormat.Code39, 10,
            ScannableFormat.Ean13, 11,
            ScannableFormat.UpcA, 9,
            ScannableFormat.Qr, 4,
            ScannableFormat.Pdf417, 2,
            ScannableFormat.Aztec, 0,
        )
    }

    @Test
    fun everyFormatHoldsItsQuietZoneOnceTheMissingColumnsAreAdded() {
        ScannableFormat.entries.forEach { format ->
            val matrix = matrixOf(format)
            val (before, after) = matrix.columnsMissingFrom(format.quietZoneModules())

            assertWithMessage("$format, before").that(matrix.whiteBefore() + before)
                .isAtLeast(format.quietZoneModules())
            assertWithMessage("$format, after").that(matrix.whiteAfter() + after)
                .isAtLeast(format.quietZoneModules())
        }
    }

    @Test
    fun onlyALinearCodeLacksColumns() {
        val lacking = ScannableFormat.entries.filter { format ->
            matrixOf(format).columnsMissingFrom(format.quietZoneModules()) != 0 to 0
        }

        assertWithMessage("formats the encoder leaves short of their quiet zone").that(lacking)
            .containsExactly(
                ScannableFormat.Code128,
                ScannableFormat.Code39,
                ScannableFormat.Ean13,
                ScannableFormat.UpcA,
            )
    }

    @Test
    fun aStackedOrSquareCodeBringsItsQuietZoneAboveAndBelowToo() {
        // Nothing adds rows, so these two hold only while the encoder's own margins do.
        listOf(ScannableFormat.Qr, ScannableFormat.Pdf417).forEach { format ->
            val matrix = matrixOf(format)
            val dark = (0 until matrix.height).filter { y -> (0 until matrix.width).any { x -> matrix.isSet(x, y) } }

            assertWithMessage("$format, above").that(dark.first()).isAtLeast(format.quietZoneModules())
            assertWithMessage("$format, below").that(matrix.height - 1 - dark.last())
                .isAtLeast(format.quietZoneModules())
        }
    }

    private fun matrixOf(format: ScannableFormat): BarcodeMatrix =
        (BarcodeEncoder.encode(ScannableFixtures.PAYLOADS.getValue(format), format) as EncodeResult.Success).matrix

    private fun BarcodeMatrix.whiteBefore(): Int = darkColumns().first()

    private fun BarcodeMatrix.whiteAfter(): Int = width - 1 - darkColumns().last()

    private fun BarcodeMatrix.darkColumns(): List<Int> =
        (0 until width).filter { x -> (0 until height).any { y -> isSet(x, y) } }
}
