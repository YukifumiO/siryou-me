package com.mimamoruca.cardscan.mlkit

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Thresholds of [FrameQualityGate]. Card designs and embossing change the numbers a lot, so the sharpness
 * limit is relative to the sharpest recent frame, and every value can be changed from the debug screen.
 */
internal data class QualitySettings(
    val enabled: Boolean = false,
    /** A frame is blurred when its sharpness is below this share of the sharpest frame of the last [sharpnessMemoryMs]. */
    val minSharpnessRatio: Float = 0.45f,
    /** Absolute floor of the sharpness (variance of the Laplacian on the small gray image). */
    val minSharpness: Float = 15f,
    val sharpnessMemoryMs: Long = 2_000,
    /** Mean brightness 0..255 of the guide area. */
    val minBrightness: Int = 40,
    val maxBrightness: Int = 225,
    /** Share of pixels at 250 or more (glare on a glossy card). */
    val maxGlareRatio: Float = 0.12f,
    /** Share of pixels at 10 or less. */
    val maxDarkRatio: Float = 0.5f,
    /** Mean absolute difference (0..255) to the previous frame; more = the card or the phone is moving. */
    val maxMotion: Float = 30f,
    /** A difference this large in [cardChangeFrames] frames in a row = another card (or no card) in the guide. */
    val cardChangeMotion: Float = 45f,
    val cardChangeFrames: Int = 2,
    /** Frames right after the camera starts are not used (exposure and focus settle). */
    val warmUpMs: Long = 400,
    /** After this long without a good frame, the next frame is used anyway, so reading never stops. */
    val maxWaitMs: Long = 1_500,
    /** Long side of the small gray image the checks run on. */
    val sampleLongSidePx: Int = 160,
) {
    init {
        require(minSharpnessRatio in 0f..1f) { "minSharpnessRatio must be 0..1" }
        require(minBrightness in 0..255 && maxBrightness in 0..255 && minBrightness < maxBrightness) { "brightness 0..255, min < max" }
        require(sampleLongSidePx >= 32) { "sampleLongSidePx must be >= 32" }
        require(cardChangeFrames >= 1) { "cardChangeFrames must be >= 1" }
    }
}

/** Measured values of one frame (no image data). */
internal data class QualityMetrics(
    val sharpness: Float,
    val brightness: Float,
    val glareRatio: Float,
    val darkRatio: Float,
    /** Mean absolute difference to the previous sample; null for the first frame. */
    val motion: Float?,
)

internal enum class QualityReject(val label: String) {
    WARM_UP("起動直後"),
    BLUR("ぼやけ"),
    TOO_DARK("暗い"),
    TOO_BRIGHT("明るすぎ"),
    GLARE("反射"),
    DARK_AREA("黒つぶれ"),
    MOTION("動いている"),
}

internal data class QualityVerdict(
    val metrics: QualityMetrics,
    /** null = the frame is used. */
    val reject: QualityReject?,
    /** Used although it failed, because no good frame came for [QualitySettings.maxWaitMs]. */
    val forced: Boolean,
    /** The picture changed completely ([QualitySettings.cardChangeMotion]); readings of the old card must be cleared. */
    val cardChanged: Boolean,
    /** Sharpness / sharpest recent sharpness (1 = as sharp as recently seen). */
    val sharpnessRatio: Float,
    val elapsedMs: Long,
) {
    val accepted: Boolean get() = reject == null || forced
}

/** Pure pixel measurements on a small gray image (values 0..255). */
internal object QualityMath {

    /** Variance of the 4-neighbour Laplacian: high when edges are sharp, low when blurred. */
    fun laplacianVariance(gray: IntArray, width: Int, height: Int): Float {
        if (width < 3 || height < 3) return 0f
        var sum = 0.0
        var sumSq = 0.0
        var n = 0
        for (y in 1 until height - 1) {
            for (x in 1 until width - 1) {
                val i = y * width + x
                val l = (gray[i - 1] + gray[i + 1] + gray[i - width] + gray[i + width] - 4 * gray[i]).toDouble()
                sum += l
                sumSq += l * l
                n++
            }
        }
        val mean = sum / n
        return (sumSq / n - mean * mean).toFloat()
    }

    fun measure(gray: IntArray, width: Int, height: Int, previous: IntArray?): QualityMetrics {
        var total = 0L
        var glare = 0
        var dark = 0
        for (v in gray) {
            total += v
            if (v >= 250) glare++
            if (v <= 10) dark++
        }
        val n = max(1, gray.size)
        val motion = if (previous != null && previous.size == gray.size) {
            var diff = 0L
            for (i in gray.indices) diff += abs(gray[i] - previous[i])
            diff.toFloat() / n
        } else {
            null
        }
        return QualityMetrics(
            sharpness = laplacianVariance(gray, width, height),
            brightness = total.toFloat() / n,
            glareRatio = glare.toFloat() / n,
            darkRatio = dark.toFloat() / n,
            motion = motion,
        )
    }

    /**
     * Small gray image of [rect] of an RGBA_8888 buffer (row stride in bytes, 4 bytes per pixel), sampled with
     * a fixed step so the long side is about [longSide] pixels. Reads the buffer with absolute gets only
     * (its position is not changed).
     */
    fun sampleGray(buffer: ByteBuffer, rowStride: Int, pixelStride: Int, rect: IntRect, longSide: Int): Triple<IntArray, Int, Int> {
        val step = max(1, max(rect.width, rect.height) / longSide)
        val w = max(1, rect.width / step)
        val h = max(1, rect.height / step)
        val out = IntArray(w * h)
        val limit = buffer.limit()
        for (y in 0 until h) {
            val row = (rect.top + y * step) * rowStride
            for (x in 0 until w) {
                val i = row + (rect.left + x * step) * pixelStride
                if (i + 2 >= limit) continue
                val r = buffer.get(i).toInt() and 0xFF
                val g = buffer.get(i + 1).toInt() and 0xFF
                val b = buffer.get(i + 2).toInt() and 0xFF
                out[y * w + x] = (r * 299 + g * 587 + b * 114) / 1000
            }
        }
        return Triple(out, w, h)
    }
}

/**
 * Decides before OCR whether a frame is good enough ([QualitySettings]). Runs on the analysis thread.
 *
 * A bad frame is skipped and the gate waits for a better one, but never longer than [QualitySettings.maxWaitMs]:
 * on phones whose focus never settles or with fixed-focus cameras, reading still goes on.
 * Keeps only the small gray image of the previous frame (in memory, overwritten every frame).
 */
internal class FrameQualityGate(
    private val settings: QualitySettings,
    private val clock: () -> Long,
) {
    private val startedAt = clock()
    private var lastAcceptedAt = startedAt
    private var previous: IntArray? = null
    private var bigChangeFrames = 0
    private val recentSharpness = ArrayDeque<Pair<Long, Float>>()

    @Synchronized
    fun evaluate(gray: IntArray, width: Int, height: Int): QualityVerdict {
        val now = clock()
        val metrics = QualityMath.measure(gray, width, height, previous)
        previous = gray

        while (recentSharpness.isNotEmpty() && recentSharpness.first().first < now - settings.sharpnessMemoryMs) {
            recentSharpness.removeFirst()
        }
        recentSharpness.addLast(now to metrics.sharpness)
        val sharpest = recentSharpness.maxOf { it.second }
        val ratio = if (sharpest > 0f) metrics.sharpness / sharpest else 1f

        val motion = metrics.motion
        bigChangeFrames = if (motion != null && motion >= settings.cardChangeMotion) bigChangeFrames + 1 else 0
        val cardChanged = bigChangeFrames == settings.cardChangeFrames

        val reject = when {
            now - startedAt < settings.warmUpMs -> QualityReject.WARM_UP
            motion != null && motion > settings.maxMotion -> QualityReject.MOTION
            metrics.brightness < settings.minBrightness -> QualityReject.TOO_DARK
            metrics.brightness > settings.maxBrightness -> QualityReject.TOO_BRIGHT
            metrics.glareRatio > settings.maxGlareRatio -> QualityReject.GLARE
            metrics.darkRatio > settings.maxDarkRatio -> QualityReject.DARK_AREA
            metrics.sharpness < settings.minSharpness || ratio < settings.minSharpnessRatio -> QualityReject.BLUR
            else -> null
        }
        val forced = reject != null && reject != QualityReject.WARM_UP && now - lastAcceptedAt >= settings.maxWaitMs
        if (reject == null || forced) lastAcceptedAt = now
        return QualityVerdict(metrics, reject, forced, cardChanged, min(ratio, 9.99f), now - startedAt)
    }
}
