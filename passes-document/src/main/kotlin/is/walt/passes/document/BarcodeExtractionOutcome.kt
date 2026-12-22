package `is`.walt.passes.document

import `is`.walt.passes.core.DecodeFailureReason

/**
 * Why an imported image stayed a plain image. It carries no payload, since a boarding pass's names its passenger:
 * one leaves the importer only in [CodeOffer.Found] and once the code is kept.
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
