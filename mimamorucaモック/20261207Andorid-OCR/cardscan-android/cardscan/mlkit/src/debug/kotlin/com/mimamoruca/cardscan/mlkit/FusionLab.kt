package com.mimamoruca.cardscan.mlkit

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.text.Text
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.sin
import kotlin.random.Random

/*
 * Debug only (docs/framerate.md): the multi-frame fusion lab.
 *
 * Collects frames of one card (camera or mock video), aligns them, builds the temporal images and reads each one
 * with the existing ML Kit client; the results are scored with the same code as the single-frame filter lab
 * ([EmbossComparison.score]). Nothing here touches normal reading: the black printed text path, the number
 * extraction, Luhn and the confirmation rules are unchanged.
 *
 * Security: frames and images live in memory only and are dropped when the panel closes. No digits are logged.
 */

/** Mock video of a silver embossed card: the light goes round, the card shifts and tilts a little. */
internal object DebugEmbossSequence {

    /** [cardToFrame]: where the card was drawn in this frame (row-major 3×3), to measure the true alignment error. */
    class Frame(val image: GrayImage, val kind: Kind, val cardToFrame: DoubleArray)

    enum class Kind { NORMAL, BLURRED, DUPLICATE }

    /**
     * [count] normal frames plus one motion-blurred frame and one exact repeat (both must be dropped by
     * [FusionFrameSelector]). [shadeStrength] 45 makes the digits faint in any single frame.
     *
     * Tilting a card in the hand swings the light over a limited range, here 150°..300° (around the top-left),
     * not a full circle. The card carries printed marks (chip, brand mark, bank name) like a real one.
     */
    fun create(
        style: DebugEmbossCards.Style,
        count: Int = 12,
        shadeStrength: Float = 45f,
        noise: Float = 14f,
        seed: Int = 11,
        width: Int = 1000,
        height: Int = 630,
    ): List<Frame> {
        val random = Random(seed)
        val frames = mutableListOf<Frame>()
        for (i in 0 until count) {
            val angle = 150f + 150f * i / max(1, count - 1) + random.nextFloat() * 10f - 5f
            val card = DebugEmbossCards.create(
                style, width = width, height = height, seed = seed + i,
                lightAngleDeg = angle, shadeStrength = shadeStrength, glareOffsetPx = (i - count / 2f) * 45f, noise = noise,
                printedMarks = true,
            )
            val gain = 1f + 0.12f * sin(i * 1.3f)
            val (shot, placement) = place(card, random, gain, first = i == 0)
            card.recycle()
            frames += Frame(GrayFrames.fromBitmap(shot), Kind.NORMAL, placement)
            shot.recycle()
            val last = frames.last()
            if (i == count / 2) frames += Frame(motionBlur(last.image, radius = 7), Kind.BLURRED, last.cardToFrame)
            if (i == count / 3) frames += Frame(GrayImage(width, height, last.image.pixels.copyOf()), Kind.DUPLICATE, last.cardToFrame)
        }
        return frames
    }

    /** The card as a hand-held camera sees it: shifted, slightly rotated and tilted, exposure changed, on a desk. */
    private fun place(card: Bitmap, random: Random, gain: Float, first: Boolean): Pair<Bitmap, DoubleArray> {
        val w = card.width.toFloat()
        val h = card.height.toFloat()
        val jitter = if (first) 0.01f else 0.035f
        fun j(size: Float) = (random.nextFloat() * 2f - 1f) * jitter * size
        val dx = j(w) * 0.6f
        val dy = j(h) * 0.6f
        val src = floatArrayOf(0f, 0f, w, 0f, w, h, 0f, h)
        val dst = floatArrayOf(
            dx + j(w), dy + j(h), w + dx + j(w), dy + j(h), w + dx + j(w), h + dy + j(h), dx + j(w), h + dy + j(h),
        )
        val matrix = Matrix().apply { setPolyToPoly(src, 0, dst, 0, 4) }
        val out = Bitmap.createBitmap(card.width, card.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(android.graphics.Color.rgb(48, 46, 44))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setScale(gain, gain, gain, 1f) })
        }
        canvas.drawBitmap(card, matrix, paint)
        val v = FloatArray(9).also { matrix.getValues(it) }
        return out to DoubleArray(9) { v[it].toDouble() }
    }

    /**
     * True alignment error of [estimated] (frame → reference) for [frame] against the [reference] frame: the largest
     * distance (px) between where the estimate and the truth put the points of a 5×5 grid over the card.
     */
    fun trueErrorPx(estimated: DoubleArray, frame: Frame, reference: Frame): Float {
        val truth = Homography.multiply(reference.cardToFrame, Homography.invert(frame.cardToFrame))
        val w = frame.image.width.toDouble()
        val h = frame.image.height.toDouble()
        var worst = 0.0
        for (gy in 0..4) for (gx in 0..4) {
            // Points of the card in this frame.
            val (fx, fy) = Homography.apply(frame.cardToFrame, w * (0.05 + 0.9 * gx / 4), h * (0.05 + 0.9 * gy / 4))
            val (ex, ey) = Homography.apply(estimated, fx, fy)
            val (tx, ty) = Homography.apply(truth, fx, fy)
            worst = max(worst, kotlin.math.hypot(ex - tx, ey - ty))
        }
        return worst.toFloat()
    }

    private fun motionBlur(src: GrayImage, radius: Int): GrayImage {
        val w = src.width
        val out = IntArray(src.pixels.size)
        for (y in 0 until src.height) for (x in 0 until w) {
            var s = 0
            var n = 0
            for (xx in max(0, x - radius)..minOf(w - 1, x + radius)) {
                s += src.pixels[y * w + xx]
                n++
            }
            out[y * w + x] = s / n
        }
        return GrayImage(w, src.height, out)
    }
}

/** Normalisation and post-processing of one comparison run (changeable without capturing again). */
internal data class FusionRunSettings(
    val normalization: BrightnessNormalization = BrightnessNormalization.GLOBAL,
    val post: FusionPost = FusionPost.NONE,
    val methods: List<FusionMethod> = FusionMethod.entries,
    /** Also read the single-frame baselines (reference frame as is, + CLAHE, + Top Hat, + Black Hat). */
    val singleFrameBaselines: Boolean = true,
)

/** One image of the lab (memory only), shown on request. */
internal class LabImage(val key: String, val label: String, val width: Int, val height: Int, private val gray: ByteArray) {
    fun toBitmap(): Bitmap = GrayFrames.toBitmap(IntArray(gray.size) { gray[it].toInt() and 0xFF }, width, height)

    companion object {
        fun of(key: String, label: String, width: Int, height: Int, gray: IntArray) =
            LabImage(key, label, width, height, ByteArray(gray.size) { gray[it].coerceIn(0, 255).toByte() })
    }
}

internal object FusionComparison {

    class Row(
        val label: String,
        val logName: String,
        /** null = single-frame baseline. */
        val method: FusionMethod?,
        val inverted: Boolean,
        val score: EmbossComparison.Score,
        /** Time to build the image (normalisation shared by all methods is counted once, in the report). */
        val computeMs: Long,
        val ocrMs: Long,
        val imageKey: String,
        val note: String,
    ) {
        val hit: Boolean get() = score.exactNumber || score.luhnValid > 0
    }

    class Report(
        val rows: List<Row>,
        val images: List<LabImage>,
        val frames: Int,
        val width: Int,
        val height: Int,
        val alignmentErrors: List<Float>,
        val alignMethods: List<String>,
        val normalizeMs: Long,
        val settings: FusionRunSettings,
    ) {
        /**
         * docs/framerate.md 4: all images of one frame set are ONE observation. If several methods read the
         * number, that is still one reading, never several agreeing frames.
         */
        val setReadNumber: Boolean get() = rows.any { it.method != null && it.score.exactNumber }
        val setLuhnCandidate: Boolean get() = rows.any { it.method != null && it.score.luhnValid > 0 }
    }

    suspend fun run(
        stack: AlignedStack,
        alignmentErrors: List<Float>,
        alignMethods: List<String>,
        settings: FusionRunSettings,
        truth: DebugEmbossCards.Truth?,
        charHeightPx: Float,
        recognize: suspend (Bitmap) -> Text,
    ): Report {
        val w = stack.width
        val h = stack.height
        val rows = mutableListOf<Row>()
        val images = mutableListOf<LabImage>()

        suspend fun read(label: String, logName: String, method: FusionMethod?, inverted: Boolean, gray: IntArray, computeMs: Long, key: String, note: String = "") {
            val bitmap = GrayFrames.toBitmap(gray, w, h)
            try {
                val started = SystemClock.elapsedRealtime()
                val text = recognize(bitmap)
                val ocrMs = SystemClock.elapsedRealtime() - started
                rows += Row(label, logName, method, inverted, EmbossComparison.score(text, truth), computeMs, ocrMs, key, note)
            } finally {
                bitmap.recycle()
            }
        }

        // Single frame (the reference): docs/framerate.md 7 「既存OCR」「静止画像＋CLAHE」「静止画像＋Top Hat／Black Hat」.
        val reference = stack.frames[0]
        images += LabImage.of("original", "元画像（基準フレーム）", w, h, reference)
        if (settings.singleFrameBaselines) {
            read("既存OCR（基準フレームそのまま）", "single-original", null, false, reference, 0, "original")
            val singles = listOf(
                Triple("静止画＋CLAHE", "single-clahe", EmbossFilter.CLAHE),
                Triple("静止画＋Top Hat", "single-tophat", EmbossFilter.TOP_HAT),
                Triple("静止画＋Black Hat", "single-blackhat", EmbossFilter.BLACK_HAT),
            )
            for ((label, logName, filter) in singles) {
                val started = SystemClock.elapsedRealtime()
                val out = EmbossFilters.apply(filter, reference, w, h, charHeightPx)
                val ms = SystemClock.elapsedRealtime() - started
                images += LabImage.of(logName, label, w, h, out)
                read(label, logName, null, false, out, ms, logName)
            }
        }

        val normStarted = SystemClock.elapsedRealtime()
        val normalized = TemporalFusion.normalize(stack, settings.normalization)
        val normalizeMs = SystemClock.elapsedRealtime() - normStarted

        for (method in settings.methods) {
            val started = SystemClock.elapsedRealtime()
            val map = TemporalFusion.compute(method, stack, normalized)
            val image = TemporalFusion.toImage(method, map, settings.post, invert = false, charHeightPx = charHeightPx)
            val ms = SystemClock.elapsedRealtime() - started
            images += LabImage.of(method.logName, method.label, w, h, image)
            read(method.label, method.logName, method, false, image, ms, method.logName, map.note)
            val inverted = IntArray(image.size) { 255 - image[it] }
            read("${method.label}・反転", "${method.logName}-inv", method, true, inverted, ms, method.logName, map.note)
        }
        return Report(rows, images, stack.size, w, h, alignmentErrors, alignMethods, normalizeMs, settings)
    }

    /** One log line per row: rates and counts only, never the text. */
    fun logLine(source: String, report: Report, row: Row): String {
        val s = row.score
        return "fusion compare: source=$source frames=${report.frames} size=${report.width}x${report.height} " +
            "norm=${report.settings.normalization.logName} post=${report.settings.post.logName} method=${row.logName} " +
            "digits=${s.digitsDetected} digitAccuracy=${s.digitAccuracy?.let { "%.2f".format(it) } ?: "-"} exact=${s.exactNumber} " +
            "luhnValid=${s.luhnValid} computeMs=${row.computeMs} ocrMs=${row.ocrMs}${if (row.note.isNotEmpty()) " ${row.note}" else ""}"
    }

    fun summaryLine(source: String, report: Report, captureMs: Long, alignMs: Long, selectorCounts: String): String {
        val errs = report.alignmentErrors.filter { it >= 0f }
        return "fusion set: source=$source frames=${report.frames} alignErrMeanPx=${if (errs.isEmpty()) "-" else "%.2f".format(errs.average())} " +
            "alignErrMaxPx=${errs.maxOrNull()?.let { "%.2f".format(it) } ?: "-"} alignMethods=${report.alignMethods.groupingBy { it }.eachCount()} " +
            "captureMs=$captureMs alignMs=$alignMs normalizeMs=${report.normalizeMs} selector=[$selectorCounts] " +
            "setReadNumber=${report.setReadNumber} setLuhnCandidate=${report.setLuhnCandidate} (one frame set = one observation)"
    }
}

/**
 * The lab session: one capture at a time. Frames are offered from the camera analyzer thread (or from a mock
 * video); selection, alignment, fusion and OCR run on one worker. The UI polls [snapshot].
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal object FusionLab {

    enum class Phase(val label: String) {
        IDLE("待機中"),
        CAPTURING("フレームを集めています"),
        PROCESSING("合成して読んでいます"),
        DONE("完了"),
        FAILED("失敗"),
    }

    class Snapshot(
        val phase: Phase,
        val source: String,
        val kept: Int,
        val target: Int,
        val counts: Map<FusionFrameSelector.Decision, Int>,
        val cardChanges: Int,
        val elapsedMs: Long,
        val message: String,
        val report: FusionComparison.Report?,
        val captureMs: Long,
        val alignMs: Long,
        /** Alignment of each kept frame (index 0 = reference). */
        val keptInfo: List<String>,
        val alignedCount: Int,
    )

    @Volatile var captureSettings = FusionCaptureSettings()
    @Volatile var runSettings = FusionRunSettings()

    private val worker = Dispatchers.Default.limitedParallelism(1)
    private var scope = CoroutineScope(SupervisorJob() + worker)
    private val workerBusy = AtomicBoolean(false)

    // Written on the worker only; read by the UI through [snapshot].
    @Volatile private var phase = Phase.IDLE
    @Volatile private var source = ""
    @Volatile private var message = ""
    @Volatile private var startedAt = 0L
    @Volatile private var captureMs = 0L
    @Volatile private var report: FusionComparison.Report? = null
    @Volatile private var selector: FusionFrameSelector? = null
    @Volatile private var aligner: FrameAligner? = null
    @Volatile private var truth: DebugEmbossCards.Truth? = null
    @Volatile private var charHeightPx = 0f
    @Volatile private var recognize: (suspend (Bitmap) -> Text)? = null
    @Volatile private var cameraCapture = false
    private var timeoutJob: Job? = null

    /** Selector state copied on the worker after every frame, so the UI never reads the selector itself. */
    private class Progress(
        val kept: Int = 0,
        val counts: Map<FusionFrameSelector.Decision, Int> = emptyMap(),
        val cardChanges: Int = 0,
        val alignMs: Long = 0,
        val keptInfo: List<String> = emptyList(),
        val frames: List<FusionFrameSelector.Kept> = emptyList(),
    )

    @Volatile private var progress = Progress()

    private fun publish(sel: FusionFrameSelector?) {
        progress = if (sel == null) Progress() else Progress(
            kept = sel.frames.size,
            counts = FusionFrameSelector.Decision.entries.associateWith { sel.count(it) },
            cardChanges = sel.cardChanges,
            alignMs = sel.alignMsTotal,
            keptInfo = sel.frames.mapIndexed { i, k ->
                if (i == 0) "#0 基準（${k.original.width}x${k.original.height}）"
                else "#$i ${k.alignMethod} 誤差${if (k.alignmentErrorPx >= 0) "%.2f".format(k.alignmentErrorPx) else "-"}px 一致点${k.inliers} 光の変化${"%.1f".format(k.photometricDiff)}"
            },
            frames = sel.frames.toList(),
        )
    }

    fun snapshot(): Snapshot {
        val p = progress
        return Snapshot(
            phase = phase,
            source = source,
            kept = p.kept,
            target = captureSettings.targetFrames,
            counts = p.counts,
            cardChanges = p.cardChanges,
            elapsedMs = if (phase == Phase.CAPTURING) SystemClock.elapsedRealtime() - startedAt else captureMs,
            message = message,
            report = report,
            captureMs = captureMs,
            alignMs = p.alignMs,
            keptInfo = p.keptInfo,
            alignedCount = p.kept,
        )
    }

    /** A kept frame after alignment (outside the valid area black). */
    fun alignedImage(index: Int): LabImage? {
        val k = progress.frames.getOrNull(index) ?: return null
        val masked = IntArray(k.image.size) { i -> if (k.mask?.get(i) == false) 0 else k.image[i] }
        return LabImage.of("aligned$index", "位置合わせ済み #$index", k.original.width, k.original.height, masked)
    }

    /** A kept frame as the camera gave it (before alignment). */
    fun originalImage(index: Int): LabImage? {
        val k = progress.frames.getOrNull(index) ?: return null
        return LabImage.of("raw$index", "元画像 #$index（位置合わせ前）", k.original.width, k.original.height, k.original.pixels)
    }

    // ---- Camera ----

    fun startCamera(recognizer: suspend (Bitmap) -> Text) {
        start("camera", null, 0f, recognizer)
        cameraCapture = true
        val timeout = captureSettings.timeoutMs
        timeoutJob = scope.launch {
            delay(timeout)
            if (phase == Phase.CAPTURING) finishCapture("時間切れ")
        }
    }

    fun wantsCameraFrame(): Boolean =
        cameraCapture && phase == Phase.CAPTURING && !workerBusy.get() &&
            (selector?.wantsFrameAt(SystemClock.elapsedRealtime()) ?: false)

    /**
     * Called on the analyzer thread with an open frame: copies the guide area as a reduced gray image (the camera
     * buffer is only read, never kept) and hands it to the worker. Does not close [imageProxy].
     */
    fun offerCameraFrame(imageProxy: ImageProxy, geometry: GuideGeometry?) {
        if (!wantsCameraFrame()) return
        val rotation = imageProxy.imageInfo.rotationDegrees
        val swaps = rotation == 90 || rotation == 270
        val uw = if (swaps) imageProxy.height else imageProxy.width
        val uh = if (swaps) imageProxy.width else imageProxy.height
        val guide = geometry?.guideRegionInImage(uw, uh, margin = 0f) ?: return
        val plane = imageProxy.planes.firstOrNull() ?: return
        val upright = IntRect.inside(guide, uw, uh)
        val raw = uprightRectToRaw(upright, rotation, imageProxy.width, imageProxy.height)
        val step = GrayFrames.stepFor(raw.width, raw.height, captureSettings.maxLongSidePx)
        val gray = GrayFrames.rotate(GrayFrames.sampleRaw(plane.buffer, plane.rowStride, plane.pixelStride, raw, step), rotation)
        if (charHeightPx <= 0f) charHeightPx = gray.height * EMBOSSED_DIGIT_SHARE_OF_CARD
        if (!workerBusy.compareAndSet(false, true)) return
        val now = SystemClock.elapsedRealtime()
        scope.launch {
            try {
                if (phase == Phase.CAPTURING) offer(gray, now)
            } finally {
                workerBusy.set(false)
            }
        }
    }

    // ---- Mock video ----

    fun startMock(style: DebugEmbossCards.Style, recognizer: suspend (Bitmap) -> Text) {
        start("mock:${style.name}", DebugEmbossCards.TRUTH, DebugEmbossCards.NUMBER_CHAR_HEIGHT_PX, recognizer)
        scope.launch {
            message = "模擬の動画を作っています"
            val frames = DebugEmbossSequence.create(style, count = max(captureSettings.targetFrames + 2, 8))
            message = ""
            var t = 0L
            for (frame in frames) {
                if (phase != Phase.CAPTURING) break
                t += captureSettings.minIntervalMs + 30
                offer(frame.image, startedAt + t)
            }
            if (phase == Phase.CAPTURING) finishCapture("模擬の動画の終わり")
        }
    }

    // ---- Re-run on the same frames (other normalisation / post-processing) ----

    fun rerun() {
        if (phase != Phase.DONE && phase != Phase.FAILED) return
        val sel = selector ?: return
        if (sel.frames.size < 2) return
        scope.launch { compare(sel) }
    }

    fun stop() {
        if (phase == Phase.CAPTURING) scope.launch { finishCapture("中止") }
    }

    /** Drops every frame and image (panel closed). */
    fun release() {
        cameraCapture = false
        timeoutJob?.cancel()
        val old = scope
        scope = CoroutineScope(SupervisorJob() + worker)
        old.cancel()
        // Close the aligner on the worker, after anything still running there.
        CoroutineScope(worker).launch {
            aligner?.close()
            aligner = null
            selector = null
            publish(null)
            report = null
            phase = Phase.IDLE
            message = ""
        }
    }

    private fun start(src: String, t: DebugEmbossCards.Truth?, ch: Float, recognizer: suspend (Bitmap) -> Text) {
        cameraCapture = false
        timeoutJob?.cancel()
        phase = Phase.CAPTURING
        source = src
        truth = t
        charHeightPx = ch
        recognize = recognizer
        report = null
        message = ""
        captureMs = 0
        startedAt = SystemClock.elapsedRealtime()
        val settings = captureSettings
        scope.launch {
            aligner?.close()
            val created = runCatching { OpenCvFrameAligner() }
            val a = created.getOrNull()
            if (a == null) {
                phase = Phase.FAILED
                message = "OpenCV を読み込めませんでした: ${created.exceptionOrNull()?.javaClass?.simpleName}"
                return@launch
            }
            aligner = a
            selector = FusionFrameSelector(settings, a).also { publish(it) }
        }
    }

    private suspend fun offer(gray: GrayImage, now: Long) {
        val sel = selector ?: return
        val decision = sel.offer(gray, now)
        publish(sel)
        if (decision == FusionFrameSelector.Decision.CARD_CHANGED) {
            CardScanDebugLog.d("fusion capture: card changed, frames discarded")
        }
        if (sel.isFull) finishCapture("必要な枚数がそろった")
    }

    private suspend fun finishCapture(reason: String) {
        if (phase != Phase.CAPTURING) return
        cameraCapture = false
        timeoutJob?.cancel()
        captureMs = SystemClock.elapsedRealtime() - startedAt
        val sel = selector
        if (sel == null || sel.frames.size < 2) {
            phase = Phase.FAILED
            message = "$reason: 使えるフレームが ${sel?.frames?.size ?: 0} 枚（2 枚以上必要）。カードを少しずつ傾けてください。"
            CardScanDebugLog.d("fusion capture FAILED: frames=${sel?.frames?.size ?: 0} selector=[${sel?.countsLine() ?: ""}]")
            return
        }
        message = reason
        compare(sel)
    }

    private suspend fun compare(sel: FusionFrameSelector) {
        val rec = recognize ?: return
        phase = Phase.PROCESSING
        try {
            val stack = sel.stack()
            val ch = if (charHeightPx > 0f) charHeightPx else stack.height * EMBOSSED_DIGIT_SHARE_OF_CARD
            val r = FusionComparison.run(
                stack, sel.frames.map { it.alignmentErrorPx }, sel.frames.drop(1).map { it.alignMethod },
                runSettings, truth, ch, rec,
            )
            r.rows.forEach { CardScanDebugLog.d(FusionComparison.logLine(source, r, it)) }
            CardScanDebugLog.d(FusionComparison.summaryLine(source, r, captureMs, sel.alignMsTotal, sel.countsLine()))
            report = r
            phase = Phase.DONE
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            CardScanDebugLog.w("fusion compare FAILED", error)
            message = "失敗しました: ${error.javaClass.simpleName}"
            phase = Phase.FAILED
        }
    }

    /** Digit height as a share of the card height (same as the scan screen's embossed-digit assist). */
    private const val EMBOSSED_DIGIT_SHARE_OF_CARD = 0.08f
}
