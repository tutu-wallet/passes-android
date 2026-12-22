package `is`.walt.passes.ui

import `is`.walt.passes.core.QrPayloadKind
import `is`.walt.passes.core.ScannableFormat
import `is`.walt.passes.core.canCarryActionablePayload

/**
 * Whether threat model control C4 has this payload put to the user before it is saved in [format]: never for
 * [QrPayloadKind.PlainText], nor for a linear symbology, which no scanner acts on unasked.
 */
public fun QrPayloadKind.requiresCreateConfirmation(format: ScannableFormat): Boolean =
    format.canCarryActionablePayload() && this !is QrPayloadKind.PlainText
