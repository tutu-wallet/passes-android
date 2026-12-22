package `is`.walt.passes.document

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import android.os.SystemClock
import `is`.walt.passes.barcode.android.BarcodeImageDecoder
import `is`.walt.passes.barcode.android.BarcodeImageSource
import `is`.walt.passes.core.BarcodeDecodeResult
import `is`.walt.passes.core.BarcodeEncoder
import `is`.walt.passes.core.DecodeFailureReason
import `is`.walt.passes.core.EncodeResult
import `is`.walt.passes.core.PassInstant
import `is`.walt.passes.core.ScannableCardCreateInput
import `is`.walt.passes.core.ScannableCardCreateResult
import `is`.walt.passes.core.ScannableCardId
import `is`.walt.passes.core.ScannableCardInputValidator
import `is`.walt.passes.core.ScannableFormat
import `is`.walt.passes.image.android.BoundedImageDecoder
import `is`.walt.passes.image.android.ImageDecodeRejectedKind
import `is`.walt.passes.image.android.ImageDecodeResult
import `is`.walt.passes.image.android.ImageSource
import `is`.walt.passes.isolation.MemfdPfdFactory
import `is`.walt.passes.isolation.PfdFactory
import `is`.walt.passes.pdf.android.PdfImportSource
import `is`.walt.passes.pdf.android.PdfImporter
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException

/** [PdfImporter]'s persist callback, `(label, pdfBytes, pageCount, thumbnailBytes)`, adapted to [DocumentPersist]. */
internal typealias PdfPersist = suspend (String, ByteArray, Int, ByteArray) -> Unit

/** [PdfImporter]'s question, `(pageCount, preview)`, answered with the label; null where nobody is asked. */
internal typealias PdfConfirm = suspend (Int, Bitmap) -> String

/**
 * Default [DocumentImporter]. The orchestration is the whole trust contribution and is kept
 * deliberately small and seam-injected so it is exercised without a live binder:
 *
 *  1. Read the source ONCE into a bounded buffer (`config.maxBytes + 1`). One read closes the
 *     offset-corruption hazard a peek-then-reopen would open on a one-shot fd source: whatever
 *     the backend receives is materialized from this exact buffer, not a second read of the
 *     source.
 *  2. Sniff: `isPdfHeader` → PDF arm; else `sniffImageFormat` → image arm; else
 *     [DocumentImportResult.Unrecognized].
 *  3. Reject below API 30 before any memfd is allocated; there is no file-backed fallback.
 *  4. Hand the buffered bytes to the chosen backend through the [pdfImport] / [imageDecode]
 *     seams, which pass them as a sealed in-RAM `memfd` PFD (ADR 0005 F.1). Oversize and the
 *     per-kind caps are enforced inside the backend.
 *  5. Fold the per-backend outcome onto [DocumentImportResult].
 *
 * `StorageHandoffFailed` is hoisted to a shared arm for both kinds: the PDF backend's own
 * [DocumentRejectedKind.StorageHandoffFailed] is translated to it so a persist failure reads
 * the same regardless of document kind.
 */
// LongParameterList: every parameter is an injected seam (three isolated-backend seams plus the
// two clocks and the id generator) so the orchestration is unit-tested without a live binder.
// Bundling them into a holder would only relocate the list and obscure what each seam fakes.
@Suppress("LongParameterList")
internal class DefaultDocumentImporter(
    private val config: DocumentImportConfig,
    private val pdfImport: suspend (ByteArray, String, PdfConfirm?, PdfPersist) -> PdfImportResult,
    private val imageDecode: suspend (ByteArray, Int, Boolean) -> ImageDecodeOutcome,
    // Composite-artifact seam (wpass-8lu): runs the isolated still-image barcode decoder over the
    // SAME once-read bytes the image decode saw, on its own memfd. Returns the pure
    // BarcodeDecodeResult; the host never decodes the source bytes. Seam-injected so the
    // orchestration is unit-tested without a live binder.
    private val barcodeExtract: suspend (ByteArray) -> BarcodeDecodeResult,
    // Monotonic clock for telemetry durations only. Must NOT be used for importedAt: the
    // [wallClock] below supplies wall time for the persisted record.
    private val now: () -> Long,
    // Wall clock for the stamped importedAt. Seam-injected so a test can pin it; `now` cannot
    // serve here because it is monotonic (elapsedRealtime), not epoch time.
    private val wallClock: () -> Long,
    private val idGenerator: () -> String,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
) : DocumentImporter {

    override suspend fun import(
        source: DocumentImportSource,
        displayLabel: String,
        lookForCode: Boolean,
        confirm: suspend (DocumentImportQuestion) -> DocumentImportAnswer,
        persist: suspend (DocumentPersist) -> Unit,
    ): DocumentImportResult = route(source, displayLabel, Decider.Host(lookForCode, confirm), persist)

    override suspend fun restore(
        source: DocumentImportSource,
        displayLabel: String,
        expectedCode: ExpectedCode?,
        persist: suspend (DocumentPersist) -> Unit,
    ): DocumentImportResult = route(source, displayLabel, Decider.WalletFile(expectedCode), persist)

    /** Who says what is kept: the host, asked once, or the wallet file being restored. */
    private sealed interface Decider {
        class Host(
            val lookForCode: Boolean,
            val confirm: suspend (DocumentImportQuestion) -> DocumentImportAnswer,
        ) : Decider

        class WalletFile(val expected: ExpectedCode?) : Decider
    }

    private suspend fun route(
        source: DocumentImportSource,
        displayLabel: String,
        decider: Decider,
        persist: suspend (DocumentPersist) -> Unit,
    ): DocumentImportResult {
        val bytes = readBounded(source) ?: return DocumentImportResult.Unrecognized
        val belowFloor = sdkInt < MEMFD_MIN_SDK
        val isPdf = isPdfHeader(bytes)
        val format = if (isPdf) null else sniffImageFormat(bytes)
        return when {
            isPdf -> if (belowFloor) rejectPdfBelowMemfdFloor() else importPdf(bytes, displayLabel, decider, persist)
            format == null -> DocumentImportResult.Unrecognized
            belowFloor -> rejectImageBelowMemfdFloor()
            else -> importImage(bytes, format, displayLabel, decider, persist)
        }
    }

    private fun rejectPdfBelowMemfdFloor(): DocumentImportResult {
        val kind = DocumentRejectedKind.UnsupportedAndroidVersion
        config.pdfConfig.telemetryGuard.onImportFailed(DocumentImportFailedEvent(kind, 0L))
        return DocumentImportResult.PdfRejected(kind)
    }

    private fun rejectImageBelowMemfdFloor(): DocumentImportResult {
        config.imageTelemetryGuard.onImportStarted()
        config.imageTelemetryGuard.onImportFailed(ImageImportFailedEvent(ImageImportFailureKind.Decode, 0L))
        return DocumentImportResult.ImageRejected(ImageDecodeRejectedKind.DecoderUnavailable)
    }

    private suspend fun importPdf(
        bytes: ByteArray,
        displayLabel: String,
        decider: Decider,
        persist: suspend (DocumentPersist) -> Unit,
    ): DocumentImportResult {
        val confirm: PdfConfirm? = (decider as? Decider.Host)?.let { host ->
            { pages, preview -> host.confirm(DocumentImportQuestion.Pdf(bytes.size.toLong(), preview, pages)).label }
        }
        val adapter: PdfPersist = { label, pdfBytes, pageCount, thumbnailBytes ->
            persist(
                DocumentPersist.Pdf(
                    label = label,
                    bytes = pdfBytes,
                    thumbnailBytes = thumbnailBytes,
                    pageCount = pageCount,
                ),
            )
        }
        return when (val result = pdfImport(bytes, displayLabel, confirm, adapter)) {
            is PdfImportResult.Imported -> DocumentImportResult.ImportedPdf(result.doc)
            is PdfImportResult.Rejected ->
                if (result.kind == DocumentRejectedKind.StorageHandoffFailed) {
                    DocumentImportResult.StorageHandoffFailed
                } else {
                    DocumentImportResult.PdfRejected(result.kind)
                }
        }
    }

    // ReturnCount: each stage (decode reject, persist failure, success) is its own
    // short-circuit, matching the precedent DefaultPdfImporter sets.
    @Suppress("ReturnCount")
    private suspend fun importImage(
        bytes: ByteArray,
        format: ImageFormat,
        displayLabel: String,
        decider: Decider,
        persist: suspend (DocumentPersist) -> Unit,
    ): DocumentImportResult {
        val startedAt = now()
        val guard = config.imageTelemetryGuard
        guard.onImportStarted()

        val decoded = when (val outcome = imageDecode(bytes, config.maxImageDecodePx, decider is Decider.Host)) {
            is ImageDecodeOutcome.Rejected -> {
                guard.onImportFailed(
                    ImageImportFailedEvent(ImageImportFailureKind.Decode, now() - startedAt),
                )
                return DocumentImportResult.ImageRejected(outcome.kind)
            }
            is ImageDecodeOutcome.Decoded -> outcome
        }

        // A code that cannot be read never fails the import: the image is stored without one.
        val settled = runCatching {
            when (decider) {
                is Decider.Host -> askHost(decider, bytes, format, decoded)
                is Decider.WalletFile -> Settled(displayLabel, matchWalletFile(decider.expected, bytes))
            }.also { persist(buildPersist(it, bytes, decoded, format)) }
        }.getOrElse { t ->
            if (t is CancellationException) throw t
            guard.onImportFailed(
                ImageImportFailedEvent(ImageImportFailureKind.StorageHandoff, now() - startedAt),
            )
            return DocumentImportResult.StorageHandoffFailed
        }

        val byteCount = bytes.size.toLong()
        // Same no-PII telemetry event for both arms: it carries only byte count / format /
        // dimensions, never the decoded payload, so a composite import emits no barcode contents.
        guard.onImportSucceeded(
            ImageImportSucceededEvent(
                byteCount = byteCount,
                format = format,
                widthPx = decoded.widthPx,
                heightPx = decoded.heightPx,
                durationMillis = now() - startedAt,
            ),
        )
        return buildImportedResult(settled, byteCount, decoded)
    }

    private suspend fun askHost(
        host: Decider.Host,
        bytes: ByteArray,
        format: ImageFormat,
        decoded: ImageDecodeOutcome.Decoded,
    ): Settled {
        val offer = if (host.lookForCode) offerOf(barcodeExtract(bytes)) else NOT_ATTEMPTED
        val answer = host.confirm(
            DocumentImportQuestion.Image(
                byteCount = bytes.size.toLong(),
                preview = checkNotNull(decoded.preview) { "a host is asked with a preview" },
                format = format,
                widthPx = decoded.widthPx,
                heightPx = decoded.heightPx,
                code = offer,
            ),
        )
        val extraction = when {
            offer is CodeOffer.None -> BarcodeExtraction.Degraded(offer.reason)
            offer is CodeOffer.Found && answer.keepCode -> BarcodeExtraction.Confirmed(offer.payload, offer.format)
            else -> BarcodeExtraction.Degraded(BarcodeExtractionOutcome.Declined)
        }
        return Settled(answer.label, extraction)
    }

    private fun offerOf(read: BarcodeDecodeResult): CodeOffer = when (read) {
        is BarcodeDecodeResult.DecodedBarcode ->
            if (read.canBeDrawn()) CodeOffer.Found(read.payload, read.format)
            else CodeOffer.None(BarcodeExtractionOutcome.CannotBeDrawn)
        BarcodeDecodeResult.NoBarcodeFound -> CodeOffer.None(BarcodeExtractionOutcome.NoCodeFound)
        is BarcodeDecodeResult.DecodeFailed -> CodeOffer.None(BarcodeExtractionOutcome.Failed(read.reason))
    }

    /** Threat model C4: a scan-size surface draws only a card the validator built, and only if the encoder holds it. */
    private fun BarcodeDecodeResult.DecodedBarcode.canBeDrawn(): Boolean {
        val input = ScannableCardCreateInput(payload, format, label = "code")
        val card = ScannableCardInputValidator.validate(input, ScannableCardId("unsaved"), PassInstant(0))
        return card is ScannableCardCreateResult.Success &&
            BarcodeEncoder.encode(card.card.payload, card.card.format) is EncodeResult.Success
    }

    // A code that cannot be drawn is still kept if the file names it: a restore gives back what was stored.
    private suspend fun matchWalletFile(expected: ExpectedCode?, bytes: ByteArray): BarcodeExtraction {
        if (expected == null) return BarcodeExtraction.Degraded(BarcodeExtractionOutcome.NotAttempted)
        return when (val read = barcodeExtract(bytes)) {
            is BarcodeDecodeResult.DecodedBarcode ->
                if (read.payload == expected.payload && read.format == expected.format) {
                    BarcodeExtraction.Confirmed(read.payload, read.format)
                } else {
                    BarcodeExtraction.Degraded(BarcodeExtractionOutcome.Declined)
                }
            BarcodeDecodeResult.NoBarcodeFound -> BarcodeExtraction.Degraded(BarcodeExtractionOutcome.NoCodeFound)
            is BarcodeDecodeResult.DecodeFailed ->
                BarcodeExtraction.Degraded(BarcodeExtractionOutcome.Failed(read.reason))
        }
    }

    private fun buildImportedResult(
        settled: Settled,
        byteCount: Long,
        decoded: ImageDecodeOutcome.Decoded,
    ): DocumentImportResult {
        val importedAt = wallClock()
        val displayLabel = settled.label
        return when (val extraction = settled.extraction) {
            is BarcodeExtraction.Confirmed -> DocumentImportResult.ImportedBarcodedImage(
                BarcodedImageDocument(
                    id = BarcodedImageDocumentId(idGenerator()),
                    displayLabel = displayLabel,
                    byteCount = byteCount,
                    widthPx = decoded.widthPx,
                    heightPx = decoded.heightPx,
                    barcodePayload = extraction.payload,
                    barcodeFormat = extraction.format,
                    importedAtEpochMs = importedAt,
                ),
            )
            // The reason rides the question and the persist seam, not the stored ImageDocument: it
            // describes this import attempt, not the artifact.
            is BarcodeExtraction.Degraded -> DocumentImportResult.ImportedImage(
                ImageDocument(
                    id = ImageDocumentId(idGenerator()),
                    displayLabel = displayLabel,
                    byteCount = byteCount,
                    widthPx = decoded.widthPx,
                    heightPx = decoded.heightPx,
                    importedAtEpochMs = importedAt,
                ),
            )
        }
    }

    private fun buildPersist(
        settled: Settled,
        bytes: ByteArray,
        decoded: ImageDecodeOutcome.Decoded,
        format: ImageFormat,
    ): DocumentPersist =
        when (val extraction = settled.extraction) {
            is BarcodeExtraction.Confirmed -> DocumentPersist.BarcodedImage(
                label = settled.label,
                bytes = bytes,
                thumbnailBytes = decoded.thumbnailBytes,
                format = format,
                widthPx = decoded.widthPx,
                heightPx = decoded.heightPx,
                barcodePayload = extraction.payload,
                barcodeFormat = extraction.format,
            )
            is BarcodeExtraction.Degraded -> DocumentPersist.Image(
                label = settled.label,
                bytes = bytes,
                thumbnailBytes = decoded.thumbnailBytes,
                format = format,
                widthPx = decoded.widthPx,
                heightPx = decoded.heightPx,
                barcodeExtraction = extraction.outcome,
            )
        }

    private fun readBounded(source: DocumentImportSource): ByteArray? {
        val stream = openSource(source) ?: return null
        return stream.use { drainBounded(it, config.maxBytes) }
    }

    private fun openSource(source: DocumentImportSource): InputStream? =
        when (source) {
            is DocumentImportSource.ContentUri -> {
                // Scheme allowlist mirrors PdfImportSource / ImageSource: openInputStream would
                // happily resolve a `file://` URI to an arbitrary path, the escape hatch the
                // sealed source shape exists to close.
                if (source.uri.scheme != ContentResolver.SCHEME_CONTENT) {
                    null
                } else {
                    runCatching { source.resolver.openInputStream(source.uri) }.getOrNull()
                }
            }
            is DocumentImportSource.FileDescriptor -> {
                // Dup so our read closes only the duplicate; the caller's original fd survives,
                // honouring the "importer does not close the source PFD" ownership contract.
                val dup = runCatching { source.pfd.dup() }.getOrNull()
                dup?.let { ParcelFileDescriptor.AutoCloseInputStream(it) }
            }
        }

    private fun drainBounded(input: InputStream, maxBytes: Long): ByteArray? {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(COPY_BUFFER_SIZE)
        var total = 0L
        // One extra byte beyond maxBytes so the chosen backend can still observe an over-cap
        // file (size > maxBytes) and reject it, without this importer ever buffering the whole
        // oversized file.
        val ceiling = maxBytes + 1
        while (total < ceiling) {
            val want = minOf(buf.size.toLong(), ceiling - total).toInt()
            val n = runCatching { input.read(buf, 0, want) }.getOrElse { return null }
            if (n < 0) break
            baos.write(buf, 0, n)
            total += n
        }
        return baos.toByteArray()
    }

    /**
     * Outcome of the image-decode seam: the decode + thumbnail-encode collapsed into a small
     * value so the orchestrator never touches `SharedMemory`. That keeps the SharedMemory
     * lifetime (map / unmap / close) and the hostile-image raster handling inside the seam,
     * and lets unit tests fake the seam with plain bytes.
     */
    internal sealed interface ImageDecodeOutcome {
        data class Decoded(
            val thumbnailBytes: ByteArray,
            val widthPx: Int,
            val heightPx: Int,
            val preview: Bitmap? = null,
        ) : ImageDecodeOutcome

        data class Rejected(val kind: ImageDecodeRejectedKind) : ImageDecodeOutcome
    }

    /**
     * What the composite path produced: either a confirmed barcode to persist, or the reason the
     * artifact stays a plain image.
     */
    internal sealed interface BarcodeExtraction {
        /** The confirmed `(payload, format)` to persist as a composite. */
        data class Confirmed(val payload: String, val format: ScannableFormat) : BarcodeExtraction

        /** No composite: [outcome] is the reason. */
        data class Degraded(val outcome: BarcodeExtractionOutcome) : BarcodeExtraction
    }

    /** What is to be stored: the name the host answered or the wallet file gave, and the code if it is kept. */
    private class Settled(val label: String, val extraction: BarcodeExtraction)

    internal companion object {
        private val NOT_ATTEMPTED = CodeOffer.None(BarcodeExtractionOutcome.NotAttempted)

        // Read buffer for the bounded materialization loop. 64 KiB matches the
        // InputStream.copyTo default and keeps the read syscall count low.
        const val COPY_BUFFER_SIZE: Int = 64 * 1024

        // `Os.memfd_create` needs API 30; the PDF backend's own API 34 gate still applies.
        const val MEMFD_MIN_SDK: Int = Build.VERSION_CODES.R

        // Cosmetic memfd label for the import PFD (visible in /proc/<pid>/fd).
        const val MEMFD_DEBUG_NAME: String = "walt-document-import"

        // Production wiring; the on-device suite covers it.
        internal fun create(context: Context, config: DocumentImportConfig): DocumentImporter {
            val appContext = context.applicationContext
            return create(
                config = config,
                pfdFactory = MemfdPfdFactory(MEMFD_DEBUG_NAME),
                pdfImporter = PdfImporter.create(appContext, config.pdfConfig),
                imageDecoder = BoundedImageDecoder.create(appContext),
                barcodeDecoder = BarcodeImageDecoder.create(appContext),
            )
        }

        internal fun create(
            config: DocumentImportConfig,
            pfdFactory: PfdFactory,
            pdfImporter: PdfImporter,
            imageDecoder: BoundedImageDecoder,
            barcodeDecoder: BarcodeImageDecoder,
        ): DocumentImporter =
            DefaultDocumentImporter(
                config = config,
                pdfImport = pdfSeam(config, pfdFactory, pdfImporter),
                imageDecode = imageSeam(pfdFactory, imageDecoder),
                barcodeExtract = barcodeSeam(pfdFactory, barcodeDecoder),
                now = { SystemClock.elapsedRealtime() },
                wallClock = { System.currentTimeMillis() },
                idGenerator = { UUID.randomUUID().toString() },
            )

        // Each seam rejects fail-closed when the factory throws (allocation or sealing), so a
        // factory failure never escapes import().
        internal fun pdfSeam(
            config: DocumentImportConfig,
            pfdFactory: PfdFactory,
            pdfImporter: PdfImporter,
        ): suspend (ByteArray, String, PdfConfirm?, PdfPersist) -> PdfImportResult = { bytes, label, confirm, persist ->
            val pfd = runCatching { pfdFactory.fromBytes(bytes) }.getOrNull()
            if (pfd == null) {
                pdfAllocationFailed(config)
            } else {
                try {
                    pdfImporter.import(PdfImportSource.FileDescriptor(pfd), label, confirm, persist)
                } finally {
                    runCatching { pfd.close() }
                }
            }
        }

        internal fun imageSeam(
            pfdFactory: PfdFactory,
            imageDecoder: BoundedImageDecoder,
        ): suspend (ByteArray, Int, Boolean) -> ImageDecodeOutcome = { bytes, maxPx, withPreview ->
            val pfd = runCatching { pfdFactory.fromBytes(bytes) }.getOrNull()
            if (pfd == null) {
                ImageDecodeOutcome.Rejected(ImageDecodeRejectedKind.DecodeFailed)
            } else {
                try {
                    when (val r = imageDecoder.decode(ImageSource.FileDescriptor(pfd), maxPx, maxPx)) {
                        is ImageDecodeResult.Rejected -> ImageDecodeOutcome.Rejected(r.kind)
                        is ImageDecodeResult.Ok -> encodeRasterToThumbnail(r, withPreview)
                    }
                } finally {
                    runCatching { pfd.close() }
                }
            }
        }

        // Its own memfd: each sandbox consumes its own fd over the once-read bytes.
        internal fun barcodeSeam(
            pfdFactory: PfdFactory,
            barcodeDecoder: BarcodeImageDecoder,
        ): suspend (ByteArray) -> BarcodeDecodeResult = { bytes ->
            val pfd = runCatching { pfdFactory.fromBytes(bytes) }.getOrNull()
            if (pfd == null) {
                BarcodeDecodeResult.DecodeFailed(DecodeFailureReason.SourceUnreadable)
            } else {
                try {
                    barcodeDecoder.decode(BarcodeImageSource.FileDescriptor(pfd))
                } finally {
                    runCatching { pfd.close() }
                }
            }
        }

        private fun pdfAllocationFailed(config: DocumentImportConfig): PdfImportResult {
            val kind = DocumentRejectedKind.RendererFailed
            config.pdfConfig.telemetryGuard.onImportStarted()
            config.pdfConfig.telemetryGuard.onImportFailed(DocumentImportFailedEvent(kind, 0L))
            return PdfImportResult.Rejected(kind)
        }

        /**
         * PNG-encodes the sandbox's raster, scaled into [DocumentThumbnailBounds], as the stored thumbnail, and keeps a
         * larger one to ask with. No codec reads untrusted bytes here, and the `SharedMemory` is always closed.
         */
        private fun encodeRasterToThumbnail(ok: ImageDecodeResult.Ok, withPreview: Boolean): ImageDecodeOutcome =
            runCatching {
                val mapped = ok.sharedMemory.mapReadOnly()
                try {
                    val bitmap = Bitmap.createBitmap(ok.widthPx, ok.heightPx, Bitmap.Config.ARGB_8888)
                    var preview: Bitmap? = null
                    try {
                        bitmap.copyPixelsFromBuffer(mapped)
                        if (withPreview) preview = scaledDown(bitmap, previewSize(ok.widthPx, ok.heightPx))
                        val thumbnail = scaledDown(bitmap, thumbnailSize(ok.widthPx, ok.heightPx))
                        try {
                            val png = ByteArrayOutputStream().also { out ->
                                thumbnail.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, out)
                            }.toByteArray()
                            ImageDecodeOutcome.Decoded(png, ok.widthPx, ok.heightPx, preview)
                        } finally {
                            if (thumbnail !== bitmap) thumbnail.recycle()
                        }
                    } finally {
                        if (preview !== bitmap) bitmap.recycle()
                    }
                } finally {
                    SharedMemory.unmap(mapped)
                    ok.sharedMemory.close()
                }
            }.getOrElse {
                runCatching { ok.sharedMemory.close() }
                ImageDecodeOutcome.Rejected(ImageDecodeRejectedKind.DecodeFailed)
            }

        // Halving first keeps a single bilinear pass from aliasing text in a large screenshot.
        private fun scaledDown(source: Bitmap, target: ThumbnailSize): Bitmap =
            scaleSteps(ThumbnailSize(source.width, source.height), target).fold(source) { current, step ->
                Bitmap.createScaledBitmap(current, step.widthPx, step.heightPx, true).also {
                    if (current !== source) current.recycle()
                }
            }

        private const val PNG_QUALITY: Int = 100
    }
}
