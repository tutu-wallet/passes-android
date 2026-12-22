package `is`.walt.passes.document

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ThumbnailSizeTest {
    @Test
    fun landscapeRasterFitsTheBoxWidth() {
        assertThat(thumbnailSize(2048, 1536)).isEqualTo(ThumbnailSize(600, 450))
    }

    @Test
    fun portraitRasterFillsTheBox() {
        assertThat(thumbnailSize(1536, 2048)).isEqualTo(ThumbnailSize(600, 800))
    }

    @Test
    fun rasterInsideTheBoxKeepsItsSize() {
        assertThat(thumbnailSize(300, 200)).isEqualTo(ThumbnailSize(300, 200))
        assertThat(thumbnailSize(600, 800)).isEqualTo(ThumbnailSize(600, 800))
    }

    @Test
    fun extremeAspectKeepsAtLeastOnePixel() {
        assertThat(thumbnailSize(2048, 1)).isEqualTo(ThumbnailSize(600, 1))
        assertThat(thumbnailSize(1, 2048)).isEqualTo(ThumbnailSize(1, 800))
    }
}

class PreviewSizeTest {
    @Test
    fun aRasterInsideTheBoxKeepsItsSizeEitherWayUp() {
        assertThat(previewSize(1536, 2048)).isEqualTo(ThumbnailSize(1536, 2048))
        assertThat(previewSize(2048, 1536)).isEqualTo(ThumbnailSize(2048, 1536))
        assertThat(previewSize(300, 200)).isEqualTo(ThumbnailSize(300, 200))
    }

    @Test
    fun aSquareRasterFitsTheShortSide() {
        assertThat(previewSize(2048, 2048)).isEqualTo(ThumbnailSize(1536, 1536))
    }
}

class ScaleStepsTest {
    @Test
    fun halvesWhileTheHalfStillCoversTheTargetThenScalesOnce() {
        assertThat(scaleSteps(ThumbnailSize(2048, 1536), ThumbnailSize(600, 450)))
            .containsExactly(ThumbnailSize(1024, 768), ThumbnailSize(600, 450))
            .inOrder()
    }

    @Test
    fun aSmallReductionIsOneStep() {
        assertThat(scaleSteps(ThumbnailSize(1000, 750), ThumbnailSize(600, 450)))
            .containsExactly(ThumbnailSize(600, 450))
    }

    @Test
    fun theSameSizeNeedsNoStep() {
        assertThat(scaleSteps(ThumbnailSize(600, 450), ThumbnailSize(600, 450))).isEmpty()
    }
}
