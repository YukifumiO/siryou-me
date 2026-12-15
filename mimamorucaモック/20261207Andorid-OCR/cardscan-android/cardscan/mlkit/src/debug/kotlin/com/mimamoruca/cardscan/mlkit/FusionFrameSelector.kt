package com.mimamoruca.cardscan.mlkit

import java.io.Closeable
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/*
 * Debug only (docs/framerate.md 1, 2, 5): choosing the frames for multi-frame fusion.
 *
 * Unlike the quality check of normal reading ([FrameQualityGate]), a frame is NOT dropped because the card moved:
 * fusion needs frames taken from different angles. Only these are dropped:
 * - blurred frames (out of focus or motion blur: sharpness far below the sharpest frame seen),
 * - frames too close in time to the last kept one,
 * - frames that look the same as one already kept once aligned (same angle and same reflections),
 * - frames that cannot be aligned to the reference, or only with a large error.
 * Several alignment failures in a row mean another card (or none) is in the guide: everything is discarded.
 */

/** Settings of one capture (changeable on the debug screen). */
internal data class FusionCaptureSettings(
    /** Frames kept for fusion, the reference included. */
    val targetFrames: Int = 10,
    /** Minimum time between two kept frames. */
    val minIntervalMs: Long = 120,
    /** Frames are reduced so their long side is at most this (memory: 10 frames × 1000 × 630 px). */
    val maxLongSidePx: Int = 1000,
    /** Blurred = sharpness below this share of the sharpest frame of this capture... */
    val minSharpnessRatio: Float = 0.5f,
    /** ...or below this absolute floor (variance of the Laplacian on a small copy). */
    val minSharpness: Float = 8f,
    /** Same state = mean absolute difference (0..255, after alignment and exposure matching) below this. */
    val duplicateMaxDiff: Float = 1.5f,
    /** Mean reprojection error (px) above which an aligned frame is not used. */
    val maxAlignmentErrorPx: Float = 2.5f,
    /**
     * This many alignment failures in a row = another card: the frames are discarded. Kept high because a frame
     * under a very different light can fail on its own without the card having changed.
     */
    val cardChangeFailures: Int = 6,
    /** The capture stops after this long even with fewer frames (at least 2 are needed). */
    val timeoutMs: Long = 12_000,
) {
    init {
        require(targetFrames in 2..30) { "targetFrames 2..30" }
        require(minSharpnessRatio in 0f..1f) { "minSharpnessRatio 0..1" }
        require(cardChangeFailures >= 1) { "cardChangeFailures >= 1" }
    }
}

/** Result of aligning one frame onto the reference. */
internal class Alignment(
    /** The frame in reference coordinates; null when alignment failed. */
    val aligned: IntArray?,
    /** true where [aligned] has picture. */
    val mask: BooleanArray?,
    /** Mean reprojection error of the inlier matches (px); -1 when not measured (e.g. ECC). */
    val errorPx: Float,
    val inliers: Int,
    val matches: Int,
    /** "orb", "ecc" or "identity". */
    val method: String,
    /** Why it failed (no image data); null on success. */
    val failure: String?,
    val elapsedMs: Long,
    /** Frame → reference homography, row-major 3×3; null when alignment failed. */
    val homography: DoubleArray? = null,
    /** Share (0..1) of the cells of a 4×4 grid over the frame that hold inlier matches. */
    val coverage: Float = 0f,
) {
    val ok: Boolean get() = aligned != null && failure == null
}

/** Puts frames into the coordinates of a reference frame. Used from one thread at a time. */
internal interface FrameAligner : Closeable {
    fun setReference(reference: GrayImage)
    fun align(frame: GrayImage): Alignment
}

internal class FusionFrameSelector(
    private val settings: FusionCaptureSettings,
    private val aligner: FrameAligner,
) {
    enum class Decision(val label: String) {
        REFERENCE("基準"),
        KEPT("採用"),
        TOO_SOON("間隔が短い"),
        BLUR("ぼやけ"),
        DUPLICATE("同じ状態"),
        ALIGN_FAILED("位置合わせ失敗"),
        ALIGN_ERROR("位置合わせ誤差大"),
        CARD_CHANGED("カード入れ替わり"),
        FULL("もう足りている"),
    }

    class Kept(
        val image: IntArray,
        val mask: BooleanArray?,
        val sharpness: Float,
        val alignmentErrorPx: Float,
        val inliers: Int,
        val alignMethod: String,
        /** Mean change of light to the closest kept frame (0..255). */
        val photometricDiff: Float,
        /** The frame before alignment (for the debug view: 元画像). */
        val original: GrayImage,
    )

    private val kept = mutableListOf<Kept>()
    private var width = 0
    private var height = 0
    private var lastKeptAt = Long.MIN_VALUE / 2
    private var sharpest = 0f
    private var failuresInRow = 0
    private val counts = IntArray(Decision.entries.size)
    var cardChanges = 0
        private set
    var alignMsTotal = 0L
        private set

    val frames: List<Kept> get() = kept
    val isFull: Boolean get() = kept.size >= settings.targetFrames
    fun count(decision: Decision): Int = counts[decision.ordinal]

    /** Cheap check before a frame is copied: is a new frame wanted at [nowMs]? */
    fun wantsFrameAt(nowMs: Long): Boolean = !isFull && nowMs - lastKeptAt >= settings.minIntervalMs

    fun offer(frame: GrayImage, nowMs: Long): Decision = record(decide(frame, nowMs))

    private fun record(d: Decision): Decision {
        counts[d.ordinal]++
        return d
    }

    private fun decide(frame: GrayImage, nowMs: Long): Decision {
        if (isFull) return Decision.FULL
        if (nowMs - lastKeptAt < settings.minIntervalMs) return Decision.TOO_SOON
        if (kept.isNotEmpty() && (frame.width != width || frame.height != height)) {
            // Another guide size (screen rotated): start over.
            clear()
        }

        val sharpness = GrayFrames.sharpness(frame)
        sharpest = max(sharpest, sharpness)
        if (sharpness < settings.minSharpness || sharpness < sharpest * settings.minSharpnessRatio) return Decision.BLUR

        if (kept.isEmpty()) return takeReference(frame, sharpness, nowMs)
        // A much sharper frame while only the reference is kept: it becomes the reference.
        if (kept.size == 1 && kept[0].sharpness < sharpness * settings.minSharpnessRatio) {
            clear()
            return takeReference(frame, sharpness, nowMs)
        }

        val alignment = aligner.align(frame)
        alignMsTotal += alignment.elapsedMs
        if (!alignment.ok) {
            failuresInRow++
            if (failuresInRow >= settings.cardChangeFailures) {
                // Probably another card (or none): nothing of the old card may be fused with the new one.
                cardChanges++
                clear()
                takeReference(frame, sharpness, nowMs)
                return Decision.CARD_CHANGED
            }
            return Decision.ALIGN_FAILED
        }
        failuresInRow = 0
        if (alignment.errorPx > settings.maxAlignmentErrorPx) return Decision.ALIGN_ERROR

        val aligned = alignment.aligned!!
        val closest = kept.minOf { TemporalFusion.photometricDifference(it.image, it.mask, aligned, alignment.mask) }
        if (closest < settings.duplicateMaxDiff) return Decision.DUPLICATE

        kept += Kept(aligned, alignment.mask, sharpness, alignment.errorPx, alignment.inliers, alignment.method, closest, frame)
        lastKeptAt = nowMs
        return Decision.KEPT
    }

    private fun takeReference(frame: GrayImage, sharpness: Float, nowMs: Long): Decision {
        aligner.setReference(frame)
        // After a reset the blur limit must still know how sharp this card can be.
        sharpest = max(sharpest, sharpness)
        width = frame.width
        height = frame.height
        kept += Kept(frame.pixels, null, sharpness, 0f, 0, "reference", Float.NaN, frame)
        lastKeptAt = nowMs
        failuresInRow = 0
        return Decision.REFERENCE
    }

    /** Forget every frame (another card, or the panel was closed). Counters stay for the report. */
    fun clear() {
        kept.clear()
        sharpest = 0f
        failuresInRow = 0
        lastKeptAt = Long.MIN_VALUE / 2
    }

    fun stack(): AlignedStack = AlignedStack(width, height, kept.map { it.image }, kept.map { it.mask })

    fun countsLine(): String =
        Decision.entries.filter { counts[it.ordinal] > 0 }.joinToString(" ") { "${it.name}=${counts[it.ordinal]}" }
}

/** Gray frames from camera buffers and bitmaps (memory only). */
internal object GrayFrames {

    /** Sharpness: variance of the Laplacian on a copy reduced to a long side of about 320 px. */
    fun sharpness(frame: GrayImage): Float {
        val step = max(1, max(frame.width, frame.height) / 320)
        val w = frame.width / step
        val h = frame.height / step
        if (w < 3 || h < 3) return 0f
        val small = IntArray(w * h) { i -> frame.pixels[(i / w) * step * frame.width + (i % w) * step] }
        return QualityMath.laplacianVariance(small, w, h)
    }

    fun fromArgb(argb: IntArray, width: Int, height: Int): GrayImage = GrayImage(width, height, CardImagePreprocessor.toGray(argb))

    fun fromBitmap(bitmap: android.graphics.Bitmap): GrayImage {
        val px = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(px, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return fromArgb(px, bitmap.width, bitmap.height)
    }

    fun toBitmap(gray: IntArray, width: Int, height: Int): android.graphics.Bitmap =
        android.graphics.Bitmap.createBitmap(CardImagePreprocessor.grayToArgb(gray), width, height, android.graphics.Bitmap.Config.ARGB_8888)

    /**
     * Gray copy of [raw] (a rectangle of the camera buffer, sensor orientation), sampled every [step] pixels.
     * [pixelStride] 4 = RGBA_8888 (luma from R, G, B), 1 = the Y plane of YUV_420_888.
     * Absolute gets only: the buffer position is not changed.
     */
    fun sampleRaw(buffer: ByteBuffer, rowStride: Int, pixelStride: Int, raw: IntRect, step: Int): GrayImage {
        val w = max(1, raw.width / step)
        val h = max(1, raw.height / step)
        val out = IntArray(w * h)
        val limit = buffer.limit()
        for (y in 0 until h) {
            val row = (raw.top + y * step) * rowStride
            for (x in 0 until w) {
                val i = row + (raw.left + x * step) * pixelStride
                out[y * w + x] = if (pixelStride >= 3) {
                    if (i + 2 >= limit) 0 else {
                        val r = buffer.get(i).toInt() and 0xFF
                        val g = buffer.get(i + 1).toInt() and 0xFF
                        val b = buffer.get(i + 2).toInt() and 0xFF
                        (r * 299 + g * 587 + b * 114) / 1000
                    }
                } else {
                    if (i >= limit) 0 else buffer.get(i).toInt() and 0xFF
                }
            }
        }
        return GrayImage(w, h, out)
    }

    /** Turns a sensor-oriented image upright (clockwise by [rotationDegrees], as CameraX reports it). */
    fun rotate(src: GrayImage, rotationDegrees: Int): GrayImage {
        val w = src.width
        val h = src.height
        val p = src.pixels
        return when (((rotationDegrees % 360) + 360) % 360) {
            0 -> src
            90 -> GrayImage(h, w, IntArray(w * h) { i -> val x = i % h; val y = i / h; p[(h - 1 - x) * w + y] })
            180 -> GrayImage(w, h, IntArray(w * h) { i -> p[w * h - 1 - i] })
            270 -> GrayImage(h, w, IntArray(w * h) { i -> val x = i % h; val y = i / h; p[x * w + (w - 1 - y)] })
            else -> throw IllegalArgumentException("rotation $rotationDegrees")
        }
    }

    /** Sampling step so the long side of a [width] × [height] region is at most [maxLongSide]. */
    fun stepFor(width: Int, height: Int, maxLongSide: Int): Int {
        val long = max(width, height)
        return max(1, (long + maxLongSide - 1) / maxLongSide)
    }

    /** Nearest-neighbour reduction so the long side is at most [maxLongSide] (no change when already small). */
    fun reduce(src: GrayImage, maxLongSide: Int): GrayImage {
        val step = stepFor(src.width, src.height, maxLongSide)
        if (step == 1) return src
        val w = src.width / step
        val h = src.height / step
        return GrayImage(w, h, IntArray(w * h) { i -> src.pixels[min(src.height - 1, (i / w) * step) * src.width + (i % w) * step] })
    }
}

/** Row-major 3×3 homographies (pure Kotlin, for checks and tests). */
internal object Homography {
    fun apply(h: DoubleArray, x: Double, y: Double): Pair<Double, Double> {
        val z = h[6] * x + h[7] * y + h[8]
        return (h[0] * x + h[1] * y + h[2]) / z to (h[3] * x + h[4] * y + h[5]) / z
    }

    fun multiply(a: DoubleArray, b: DoubleArray): DoubleArray = DoubleArray(9) { i ->
        val r = i / 3
        val c = i % 3
        a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c]
    }

    fun invert(m: DoubleArray): DoubleArray {
        val (a, b, c) = Triple(m[0], m[1], m[2])
        val (d, e, f) = Triple(m[3], m[4], m[5])
        val (g, h, i) = Triple(m[6], m[7], m[8])
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        require(kotlin.math.abs(det) > 1e-12) { "singular" }
        return doubleArrayOf(
            (e * i - f * h) / det, (c * h - b * i) / det, (b * f - c * e) / det,
            (f * g - d * i) / det, (a * i - c * g) / det, (c * d - a * f) / det,
            (d * h - e * g) / det, (b * g - a * h) / det, (a * e - b * d) / det,
        )
    }
}
