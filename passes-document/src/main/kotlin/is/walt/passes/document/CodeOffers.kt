package `is`.walt.passes.document

import `is`.walt.passes.core.BarcodeDecodeResult
import `is`.walt.passes.core.BarcodeEncoder
import `is`.walt.passes.core.EncodeResult
import `is`.walt.passes.core.PassInstant
import `is`.walt.passes.core.ScannableCardCreateInput
import `is`.walt.passes.core.ScannableCardCreateResult
import `is`.walt.passes.core.ScannableCardId
import `is`.walt.passes.core.ScannableCardInputValidator
import `is`.walt.passes.document.DefaultDocumentImporter.ImageDecodeOutcome

/** What the host is offered of the decoder's reading: no code that a surface could not draw once saved. */
internal fun offerOf(read: BarcodeDecodeResult): CodeOffer = when (read) {
    is BarcodeDecodeResult.DecodedBarcode ->
        if (read.canBeDrawn()) CodeOffer.Found(read.payload, read.format)
        else CodeOffer.None(BarcodeExtractionOutcome.CannotBeDrawn)
    BarcodeDecodeResult.NoBarcodeFound -> CodeOffer.None(BarcodeExtractionOutcome.NoCodeFound)
    is BarcodeDecodeResult.DecodeFailed -> CodeOffer.None(BarcodeExtractionOutcome.Failed(read.reason))
}

internal fun ImageDecodeOutcome.Decoded.questionOf(
    label: String,
    byteCount: Long,
    format: ImageFormat,
    offer: CodeOffer,
): DocumentImportQuestion = DocumentImportQuestion.Image(
    label = label,
    byteCount = byteCount,
    preview = checkNotNull(preview) { "a host is asked with a preview" },
    format = format,
    widthPx = widthPx,
    heightPx = heightPx,
    code = offer,
)

/** Threat model C4: a scan-size surface draws only a card the validator built, and only if the encoder holds it. */
private fun BarcodeDecodeResult.DecodedBarcode.canBeDrawn(): Boolean {
    val input = ScannableCardCreateInput(payload, format, label = "code")
    val result = ScannableCardInputValidator.validate(input, ScannableCardId("unsaved"), PassInstant(0))
    return result is ScannableCardCreateResult.Success &&
        BarcodeEncoder.encode(result.card.payload, result.card.format) is EncodeResult.Success
}
