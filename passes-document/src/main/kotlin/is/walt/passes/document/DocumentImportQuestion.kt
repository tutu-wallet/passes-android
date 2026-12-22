package `is`.walt.passes.document

import android.graphics.Bitmap
import `is`.walt.passes.core.ScannableFormat

/**
 * What [DocumentImporter.import] asks before anything is stored, for one screen to show. [preview] fits
 * [DocumentPreviewBounds] and is never stored. No data class, whose text would hold a payload.
 */
public sealed interface DocumentImportQuestion {
    public val byteCount: Long
    public val preview: Bitmap

    /** [preview] is the first page, clear beside it where its shape differs from the box. */
    public class Pdf(
        public override val byteCount: Long,
        public override val preview: Bitmap,
        public val pageCount: Int,
    ) : DocumentImportQuestion

    /** [widthPx] and [heightPx] are the document's, not [preview]'s. */
    public class Image(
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
    /** As the isolated decoder read it, and met by no validator but for whether a card of it can be drawn. */
    public class Found(public val payload: String, public val format: ScannableFormat) : CodeOffer

    /** [reason] is never [BarcodeExtractionOutcome.Declined], which only an answer makes. */
    public data class None(public val reason: BarcodeExtractionOutcome) : CodeOffer
}

/** The name to store the document under, and whether to keep the code offered, which is moot where none was. */
public data class DocumentImportAnswer(
    public val label: String,
    public val keepCode: Boolean,
)
