package `is`.walt.passes.pdf.android

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.ParcelFileDescriptor
import `is`.walt.passes.document.DocumentImportFailedEvent
import `is`.walt.passes.document.DocumentImportSucceededEvent
import `is`.walt.passes.document.DocumentPreviewBounds
import `is`.walt.passes.document.DocumentRejectedKind
import `is`.walt.passes.document.DocumentThumbnailBounds
import `is`.walt.passes.document.PdfDocument
import `is`.walt.passes.document.PdfDocumentId
import `is`.walt.passes.document.PdfImportConfig
import `is`.walt.passes.document.PdfImportResult
import `is`.walt.passes.pdf.android.internal.PngThumbnailEncoder
import `is`.walt.passes.pdf.android.internal.ThumbnailEncoder
import `is`.walt.passes.document.isPdfHeader
import `is`.walt.passes.isolation.AndroidIsolatedWorkerSessionFactory
import `is`.walt.passes.isolation.ConnectResult
import `is`.walt.passes.isolation.IsolatedWorkerSessionFactory
import `is`.walt.passes.isolation.MemfdPfdFactory
import `is`.walt.passes.isolation.PfdFactory
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException

/**
 * The single import entry point honouring ADR 0005 G.1's "API-34-or-reject" gate and
 * the F.1 memfd discipline. The orchestration sequence is the load-bearing contract:
 *
 *  1. SDK gate (G.1) — before *any* source byte is read.
 *  2. Materialize the source to a bounded, in-memory byte buffer with a fail-fast cap.
 *  3. Header-sniff the first 8 bytes (D4 cover) — before binding the renderer service.
 *  4. Memfd-allocate a fresh [ParcelFileDescriptor] (F.1) — no plaintext on disk.
 *  5. Bind the renderer service, await connection, wrap the binder.
 *  6. Probe → render(page=0) for a smoke thumbnail, and once more, larger, where the consumer is to be asked.
 *  7. Reconstruct the bitmap from SharedMemory, encode as PNG. Unbind the renderer.
 *  8. Ask the consumer, where it gave a `confirm`, then hand off to its `persist` lambda.
 *
 * Each step's rejection routes back into the importer's [DocumentRejectedKind] enum;
 * the renderer service is unbound before the consumer is called, and on every rejection.
 *
 * Rejection-arm routing keeps trust bands distinct:
 *
 *  - [DocumentRejectedKind.RendererFailed] is reserved for the bind→probe→render window
 *    (including pfd-alloc and source-fd dup failures, which are part of preparing the
 *    renderer handoff). A spike here is the signal that PDFium may have refused a file.
 *  - [DocumentRejectedKind.EncoderFailed] covers post-render PNG encoding failures
 *    (SharedMemory map / bitmap reconstruction / PNG compress). A spike here is "the
 *    renderer succeeded but our PNG path blew up."
 *  - [DocumentRejectedKind.StorageHandoffFailed] is reserved for `confirm` and `persist` throws.
 *    A spike here points the on-call at the consumer's storage layer, not the renderer.
 *
 * [CancellationException] is rethrown from the encode and persist wrap points so a
 * parent-scope cancel during import surfaces as cancellation, preserving structured
 * concurrency instead of silently converting cancellation into an import rejection.
 *
 * Test seams are kept internal — the public entry remains the [PdfImporter.create]
 * factory. Unit tests in this module construct [DefaultPdfImporter] directly with fake
 * factories so the orchestration can be exercised without a live binder or
 * `Os.memfd_create`. Adding a third seam in the consumer would re-open the
 * parallel-implementation gap the importer exists to close.
 */
internal class DefaultPdfImporter(
    private val context: Context,
    private val config: PdfImportConfig,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    private val deps: Deps = Deps(),
) : PdfImporter {
    /**
     * Internal seams folded into one record so the constructor stays under detekt's
     * parameter cap. Every field is independently overridable from tests; production
     * callers never construct [Deps] directly because the public [PdfImporter.create]
     * factory builds [DefaultPdfImporter] with the production-default [Deps].
     */
    internal data class Deps(
        val pfdFactory: PfdFactory = MemfdPfdFactory(MEMFD_DEBUG_NAME),
        val sessionFactoryFor: (Context) -> IsolatedWorkerSessionFactory<PdfRendererBinder> = { ctx ->
            AndroidIsolatedWorkerSessionFactory(ctx, PdfRendererService::class.java) { PdfRendererClient(it) }
        },
        val thumbnailEncoder: ThumbnailEncoder = PngThumbnailEncoder,
        val now: () -> Long = { android.os.SystemClock.elapsedRealtime() },
        val idGenerator: () -> String = { UUID.randomUUID().toString() },
    )

    private val sessionFactory: IsolatedWorkerSessionFactory<PdfRendererBinder> by lazy {
        deps.sessionFactoryFor(context)
    }

    /**
     * `@Suppress("ReturnCount")` matches the precedent set by `DefaultPassParser.runPipeline`
     * in passes-core: each stage (SDK gate, materialize, pfd alloc, render+persist) is its
     * own short-circuit, and collapsing the four returns into two either re-introduces a
     * helper-chain or hides the early-exit shape behind monadic plumbing whose payoff
     * does not justify the indirection at this size.
     */
    @Suppress("ReturnCount")
    override suspend fun import(
        source: PdfImportSource,
        displayLabel: String,
        confirm: (suspend (pageCount: Int, preview: Bitmap) -> String)?,
        persist: suspend (label: String, pdfBytes: ByteArray, pageCount: Int, thumbnailBytes: ByteArray) -> Unit,
    ): PdfImportResult {
        val startedAt = deps.now()
        if (sdkInt < ANDROID_14_API) {
            return rejectAndReport(DocumentRejectedKind.UnsupportedAndroidVersion, startedAt)
        }
        config.telemetryGuard.onImportStarted()
        val bytes =
            when (val m = materialize(source, startedAt)) {
                is Materialized.Ok -> m.bytes
                is Materialized.Reject -> return m.result
            }
        val pfd =
            when (val a = allocatePfd(bytes, startedAt)) {
                is PfdAlloc.Ok -> a.pfd
                is PfdAlloc.Reject -> return a.result
            }
        // The renderer and its file are gone before the consumer is called, which may take as long as it likes.
        val drawn =
            try {
                connectAndDraw(pfd, withPreview = confirm != null)
            } finally {
                runCatching { pfd.close() }
            }
        return when (drawn) {
            is Drawn.Reject -> rejectAndReport(drawn.kind, startedAt)
            is Drawn.Ok -> askAndPersist(drawn, PersistRequest(displayLabel, bytes, confirm, persist), startedAt)
        }
    }

    @Suppress("ReturnCount")
    private fun materialize(source: PdfImportSource, startedAt: Long): Materialized {
        val bytes =
            when (val r = readBounded(source, config.maxBytes)) {
                is BoundedRead.Bytes -> r.bytes
                BoundedRead.Oversized ->
                    return Materialized.Reject(rejectAndReport(DocumentRejectedKind.OversizedAtImport, startedAt))
                BoundedRead.SourceUnavailable ->
                    return Materialized.Reject(rejectAndReport(DocumentRejectedKind.NotAPdf, startedAt))
            }
        if (bytes.size < HEADER_BYTES || !isPdfHeader(bytes.copyOfRange(0, HEADER_BYTES))) {
            return Materialized.Reject(rejectAndReport(DocumentRejectedKind.NotAPdf, startedAt))
        }
        return Materialized.Ok(bytes)
    }

    private fun allocatePfd(bytes: ByteArray, startedAt: Long): PfdAlloc =
        runCatching { deps.pfdFactory.fromBytes(bytes) }
            .fold(
                onSuccess = { PfdAlloc.Ok(it) },
                onFailure = { PfdAlloc.Reject(rejectAndReport(DocumentRejectedKind.RendererFailed, startedAt)) },
            )

    private sealed interface Materialized {
        class Ok(val bytes: ByteArray) : Materialized

        class Reject(val result: PdfImportResult.Rejected) : Materialized
    }

    private sealed interface PfdAlloc {
        class Ok(val pfd: ParcelFileDescriptor) : PfdAlloc

        class Reject(val result: PdfImportResult.Rejected) : PfdAlloc
    }

    private suspend fun connectAndDraw(pfd: ParcelFileDescriptor, withPreview: Boolean): Drawn =
        // Bind failure folds to RendererFailed: the same band the bind→probe→render window owns.
        when (val conn = sessionFactory.connect()) {
            ConnectResult.BindFailed -> Drawn.Reject(DocumentRejectedKind.RendererFailed)
            is ConnectResult.Connected -> conn.session.use { draw(it.client, pfd, withPreview) }
        }

    private sealed interface Drawn {
        class Ok(val pageCount: Int, val thumbnailBytes: ByteArray, val preview: Bitmap?) : Drawn

        class Reject(val kind: DocumentRejectedKind) : Drawn
    }

    /**
     * `@Suppress("ReturnCount")` matches the precedent set by `import` / `materialize`: each
     * stage (probe, render, encode) is its own short-circuit.
     */
    @Suppress("ReturnCount")
    private suspend fun draw(client: PdfRendererBinder, pfd: ParcelFileDescriptor, withPreview: Boolean): Drawn {
        val pages =
            when (val probe = client.probe(pfd)) {
                is ProbeResult.Rejected -> return Drawn.Reject(probe.kind)
                is ProbeResult.Ok -> probe.pageCount
            }
        val render =
            client.render(
                pfd,
                page = 0,
                widthPx = DocumentThumbnailBounds.MAX_WIDTH_PX,
                heightPx = DocumentThumbnailBounds.MAX_HEIGHT_PX,
            )
        val larger: (suspend () -> Bitmap?)? = if (withPreview) suspend { largerPreview(client, pfd) } else null
        return when (render) {
            is RenderResult.Rejected -> Drawn.Reject(render.kind)
            is RenderResult.Ok -> encode(render, pages, larger)
        }
    }

    // A cancel is rethrown: folding it to EncoderFailed would hide a parent scope's cancel from it.
    private suspend fun encode(render: RenderResult.Ok, pages: Int, larger: (suspend () -> Bitmap?)?): Drawn {
        var raster: Bitmap? = null
        var preview: Bitmap? = null
        try {
            val drawn = deps.thumbnailEncoder.raster(render).also { raster = it }
            val thumbnailBytes = deps.thumbnailEncoder.png(drawn)
            // A page that cannot be drawn large is asked about at the thumbnail's size, not refused.
            if (larger != null) preview = larger() ?: drawn
            return Drawn.Ok(pages, thumbnailBytes, preview)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return Drawn.Reject(DocumentRejectedKind.EncoderFailed)
        } finally {
            if (preview !== raster) raster?.recycle()
        }
    }

    private suspend fun largerPreview(client: PdfRendererBinder, pfd: ParcelFileDescriptor): Bitmap? {
        val render =
            client.render(
                pfd,
                page = 0,
                widthPx = DocumentPreviewBounds.SHORT_SIDE_PX,
                heightPx = DocumentPreviewBounds.LONG_SIDE_PX,
            )
        return (render as? RenderResult.Ok)?.let { ok ->
            runCatching { deps.thumbnailEncoder.raster(ok) }.getOrNull()
        }
    }

    // A throw from the consumer is StorageHandoffFailed, apart from the renderer's own band; a cancel is rethrown.
    private suspend fun askAndPersist(drawn: Drawn.Ok, request: PersistRequest, startedAt: Long): PdfImportResult {
        // The user's own time over the question is no part of an import's duration.
        var waited = 0L
        val label =
            runCatching {
                val chosen =
                    if (request.confirm == null) {
                        request.displayLabel
                    } else {
                        val preview = checkNotNull(drawn.preview) { "a consumer is asked with a preview" }
                        val askedAt = deps.now()
                        try {
                            request.confirm.invoke(drawn.pageCount, preview)
                        } finally {
                            waited = deps.now() - askedAt
                        }
                    }
                request.persist(chosen, request.bytes, drawn.pageCount, drawn.thumbnailBytes)
                chosen
            }.getOrElse { t ->
                if (t is CancellationException) throw t
                return rejectAndReport(DocumentRejectedKind.StorageHandoffFailed, startedAt + waited)
            }
        val doc =
            PdfDocument(
                id = PdfDocumentId(deps.idGenerator()),
                displayLabel = label,
                byteCount = request.bytes.size.toLong(),
                pageCount = drawn.pageCount,
                importedAtEpochMs = System.currentTimeMillis(),
            )
        config.telemetryGuard.onImportSucceeded(
            DocumentImportSucceededEvent(
                byteCount = doc.byteCount,
                pageCount = doc.pageCount,
                durationMillis = deps.now() - startedAt - waited,
            ),
        )
        return PdfImportResult.Imported(doc)
    }

    /** What the consumer gave and what it is to store. */
    private class PersistRequest(
        val displayLabel: String,
        val bytes: ByteArray,
        val confirm: (suspend (Int, Bitmap) -> String)?,
        val persist: suspend (String, ByteArray, Int, ByteArray) -> Unit,
    )

    private fun rejectAndReport(
        kind: DocumentRejectedKind,
        startedAt: Long,
    ): PdfImportResult.Rejected {
        config.telemetryGuard.onImportFailed(
            DocumentImportFailedEvent(outcome = kind, durationMillis = deps.now() - startedAt),
        )
        return PdfImportResult.Rejected(kind)
    }

    private fun readBounded(source: PdfImportSource, maxBytes: Long): BoundedRead {
        val stream = openSource(source) ?: return BoundedRead.SourceUnavailable
        return stream.use { drainBounded(it, maxBytes) }
    }

    private fun openSource(source: PdfImportSource): InputStream? =
        when (source) {
            is PdfImportSource.ContentUri -> {
                // Scheme allowlist: ContentResolver.openInputStream will happily resolve a
                // `file://` URI to an arbitrary filesystem path, which is exactly the
                // path-arm escape hatch the sealed PdfImportSource shape was supposed to
                // close. Refusing non-`content://` schemes here keeps the implementation
                // aligned with the documented threat model on PdfImportSource.
                if (source.uri.scheme != ContentResolver.SCHEME_CONTENT) {
                    null
                } else {
                    runCatching { source.resolver.openInputStream(source.uri) }.getOrNull()
                }
            }
            is PdfImportSource.FileDescriptor -> {
                // Dup the caller's PFD so AutoCloseInputStream's `close()` releases only
                // our duplicate; the caller's original fd survives, honouring the
                // "importer does not close the source PFD" ownership contract on
                // PdfImportSource.
                val dup = runCatching { source.pfd.dup() }.getOrNull()
                dup?.let { ParcelFileDescriptor.AutoCloseInputStream(it) }
            }
        }

    private fun drainBounded(input: InputStream, maxBytes: Long): BoundedRead {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(COPY_BUFFER_SIZE)
        var total = 0L
        // One extra byte beyond maxBytes so the loop distinguishes "exactly at cap" from
        // "over". The renderer never sees more bytes than what we ultimately hand back.
        val ceiling = maxBytes + 1
        while (total < ceiling) {
            val want = minOf(buf.size.toLong(), ceiling - total).toInt()
            val n =
                runCatching { input.read(buf, 0, want) }
                    .getOrElse { return BoundedRead.SourceUnavailable }
            if (n < 0) break
            baos.write(buf, 0, n)
            total += n
        }
        return if (total > maxBytes) BoundedRead.Oversized else BoundedRead.Bytes(baos.toByteArray())
    }

    private sealed interface BoundedRead {
        data class Bytes(val bytes: ByteArray) : BoundedRead

        data object Oversized : BoundedRead

        data object SourceUnavailable : BoundedRead
    }

    internal companion object {
        // Read buffer for the materialization loop. 64 KiB matches the InputStream.copyTo
        // default and keeps the read syscall count low without inflating per-import RAM.
        const val COPY_BUFFER_SIZE: Int = 64 * 1024

        const val HEADER_BYTES: Int = 8

        // ADR 0005 G.1 floor.
        const val ANDROID_14_API: Int = 34

        // Cosmetic memfd label for the import PFD (visible in /proc/<pid>/fd).
        const val MEMFD_DEBUG_NAME: String = "walt-pdf-import"
    }
}
