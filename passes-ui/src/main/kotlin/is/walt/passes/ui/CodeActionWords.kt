package `is`.walt.passes.ui

import `is`.walt.passes.core.PassLocale
import `is`.walt.passes.core.QrPayloadClassifier
import `is`.walt.passes.core.ScannableFormat
import `is`.walt.passes.ui.core.isolated
import `is`.walt.passes.ui.internal.codeWordsFor
import `is`.walt.passes.ui.internal.quotedFrom

/**
 * What a code does: the kernel's [sentence], then what it [quoted] from the payload, isolated and hidden characters
 * written out. No data class, whose text would hold the payload.
 */
public class CodeActionWords internal constructor(
    public val sentence: String,
    public val quoted: String?,
)

/**
 * The words a photo confirm draws beside the choice to keep a code, both parts whole; where they do not fit, it offers
 * no code (`SCANNABLE_CARD_THREAT_MODEL.md` C4). A code C4 does not flag is named by its format. [locale] is the user's.
 */
public fun codeActionWords(payload: String, format: ScannableFormat, locale: PassLocale): CodeActionWords {
    val words = codeWordsFor(locale)
    val kind = QrPayloadClassifier.classify(payload)
    if (!kind.requiresCreateConfirmation(format)) return CodeActionWords(words.nameOf(format), quoted = null)
    return CodeActionWords(words.actionOf(kind), quotedFrom(kind, payload)?.let(::isolated))
}
