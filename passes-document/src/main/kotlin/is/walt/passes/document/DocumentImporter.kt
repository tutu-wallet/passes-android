package `is`.walt.passes.document

import android.content.Context
import `is`.walt.passes.core.ScannableFormat

/**
 * The one document import: sniffs PDF or image and runs it through the isolated backends (ADR 0005 I3).
 * It owns the branch, the one bounded read and the result mapping; storage is the consumer's `persist`.
 */
public interface DocumentImporter {
    /**
     * Asks [confirm] once, then calls [persist] once with what it answered. [lookForCode] has an image read for a code.
     * Either may throw to stop: a cancellation is rethrown, anything else is StorageHandoffFailed, nothing stored.
     */
    public suspend fun import(
        source: DocumentImportSource,
        displayLabel: String,
        lookForCode: Boolean,
        confirm: suspend (DocumentImportQuestion) -> DocumentImportAnswer,
        persist: suspend (DocumentPersist) -> Unit,
    ): DocumentImportResult

    /**
     * For a wallet file, with nobody to ask. An image keeps a code only where the isolated decoder reads the very one
     * the file names in [expectedCode]; with null, none is looked for. Otherwise as [import].
     */
    public suspend fun restore(
        source: DocumentImportSource,
        displayLabel: String,
        expectedCode: ExpectedCode?,
        persist: suspend (DocumentPersist) -> Unit,
    ): DocumentImportResult

    public companion object {
        public fun create(
            context: Context,
            config: DocumentImportConfig = DocumentImportConfig(),
        ): DocumentImporter = DefaultDocumentImporter.create(context, config)
    }
}

/** The code a wallet file says its image carries. No data class, whose text would hold the payload. */
public class ExpectedCode(public val payload: String, public val format: ScannableFormat)
