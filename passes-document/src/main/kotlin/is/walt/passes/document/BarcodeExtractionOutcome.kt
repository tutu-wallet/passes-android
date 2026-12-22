package `is`.walt.passes.document

import `is`.walt.passes.core.DecodeFailureReason

/**
 * Why an imported image stayed a plain image. No payload here: a boarding pass payload names its passenger,
 * so only [CodeOffer.Found] and, once kept, [DocumentPersist.BarcodedImage] carry one.
 */
public sealed interface BarcodeExtractionOutcome {
    /** The consumer did not ask for a code, so no decode ran: whether the image holds one is unknown. */
    public data object NotAttempted : BarcodeExtractionOutcome

    /** The isolated decode completed and located no barcode in the image. */
    public data object NoCodeFound : BarcodeExtractionOutcome

    /** The isolated decode could not complete; [reason] is the decoder's own bucket, verbatim. */
    public data class Failed(public val reason: DecodeFailureReason) : BarcodeExtractionOutcome

    /** A code was read that no surface could show once saved: the card validator or the encoder refuses it. */
    public data object CannotBeDrawn : BarcodeExtractionOutcome

    /** The consumer's answer left the code out, or a restore read another than the wallet file names. */
    public data object Declined : BarcodeExtractionOutcome
}
