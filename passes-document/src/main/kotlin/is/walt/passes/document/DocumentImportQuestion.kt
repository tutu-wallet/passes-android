package `is`.walt.passes.document

import android.graphics.Bitmap
import `is`.walt.passes.core.ScannableFormat

/**
 * What [DocumentImporter.import] asks before anything is stored. [preview] fits [DocumentPreviewBounds], or is an
 * image's whole raster where memory was too short to scale it. No data class, whose text would hold a payload.
 */
public sealed interface DocumentImportQuestion {
    /** The name `import` was called with, to show until the user changes it. */
    public val label: String
    public val byteCount: Long
    public val preview: Bitmap

    /** [preview] is page 0 in the upright box, clear around the page, or white where only a thumbnail could be had. */
    public class Pdf(
        public override val label: String,
        public override val byteCount: Long,
        public override val preview: Bitmap,
        public val pageCount: Int,
    ) : DocumentImportQuestion

    /** [widthPx] and [heightPx] are the document's, not [preview]'s. */
    @Suppress("LongParameterList")
    public class Image(
        public override val label: String,
        public override val byteCount: Long,
        public override val preview: Bitmap,
        public val format: ImageFormat,
        public val widthPx: Int,
        public val heightPx: Int,
        public val code: CodeOffer,
    ) : DocumentImportQuestion
}

/** The code an image holds, or why there is none to offer. */
public sealed interface CodeOffer {
    /** The decoder's reading, untrimmed. The card validator passes it once trimmed, and the encoder can draw it. */
    public class Found(public val payload: String, public val format: ScannableFormat) : CodeOffer

    /** [reason] is never [BarcodeExtractionOutcome.Declined], which only an answer makes. */
    public data class None(public val reason: BarcodeExtractionOutcome) : CodeOffer
}

/** The name to store the document under, and whether to keep the code offered, which is moot where none was. */
public data class DocumentImportAnswer(
    public val label: String,
    public val keepCode: Boolean,
)
