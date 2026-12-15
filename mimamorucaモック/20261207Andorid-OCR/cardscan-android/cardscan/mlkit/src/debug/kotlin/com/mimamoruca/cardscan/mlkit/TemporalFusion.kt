package com.mimamoruca.cardscan.mlkit

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/*
 * Debug only (docs/framerate.md 3): temporal image processing over several aligned frames of the same card.
 *
 * A silver embossed digit has about the colour of the card. What gives it away is that its edges change
 * brightness when the light or the viewing angle changes (one side lights up, the other falls into shadow),
 * while the flat card around it changes much less. Each method below turns that change over time into a
 * still image. Pure Kotlin (no OpenCV), so it can be unit-tested; the frames must already be aligned
 * ([OpenCvFrameAligner]). Nothing is stored: arrays live in memory only.
 */

/** A gray image, values 0..255, row-major. */
internal class GrayImage(val width: Int, val height: Int, val pixels: IntArray) {
    init {
        require(width > 0 && height > 0 && pixels.size == width * height) { "GrayImage $width×$height, ${pixels.size} px" }
    }
}

/**
 * Frames of one card in the coordinates of the reference frame (index 0).
 * [masks]: true where the frame has picture (the warp leaves empty borders); null = every pixel valid.
 */
internal class AlignedStack(
    val width: Int,
    val height: Int,
    val frames: List<IntArray>,
    val masks: List<BooleanArray?>,
) {
    init {
        require(frames.isNotEmpty() && frames.size == masks.size) { "frames ${frames.size}, masks ${masks.size}" }
        require(frames.all { it.size == width * height } && masks.all { it == null || it.size == width * height }) { "size" }
    }

    val size: Int get() = frames.size

    fun valid(frame: Int, pixel: Int): Boolean = masks[frame]?.get(pixel) ?: true
}

internal enum class FusionMethod(val label: String, val logName: String) {
    FRAME_DIFFERENCE("動画＋Frame Difference（2枚の差）", "diff"),
    TEMPORAL_VARIANCE("動画＋Temporal Variance（標準偏差）", "variance"),
    TEMPORAL_RANGE("動画＋Temporal Range（最大−最小）", "range"),
    PERCENTILE_RANGE("動画＋Percentile Range（90%−10%）", "p90-p10"),
    GRADIENT_FUSION("動画＋Gradient Fusion（Scharr の平均）", "gradient"),

    /** Reference only: the mean of the aligned frames (noise reduction, no use of the change over time). */
    TEMPORAL_MEAN("参考: 動画＋平均（ノイズを減らすだけ）", "mean"),
}

/** Brightness normalisation of each aligned frame before the temporal statistics (exposure changes, glare). */
internal enum class BrightnessNormalization(val label: String, val logName: String) {
    NONE("なし", "none"),

    /** Each frame gets the mean and spread of the reference frame (whole-card exposure change). */
    GLOBAL("全体（平均と広がりを合わせる）", "global"),

    /** Each pixel divided by the local mean of its frame (removes broad glare and shading, keeps fine edges). */
    LOCAL("局所（広い範囲の平均で割る）", "local"),
}

/** Optional step after a method, on its feature image (docs/framerate.md 4). */
internal enum class FusionPost(val label: String, val logName: String) {
    NONE("なし", "none"),
    CLAHE("CLAHE", "clahe"),
    CLOSING("Morphological Closing", "close"),
    ADAPTIVE_THRESHOLD("Adaptive Threshold", "adaptive"),
}

internal object TemporalFusion {

    /** Minimum number of valid frames at a pixel for a temporal statistic; fewer = no information (0). */
    const val MIN_FRAMES_PER_PIXEL = 2

    // ---- Normalisation ----

    /** Frames as floats (0..255 scale), normalised by [mode]. Invalid pixels are left as they are. */
    fun normalize(stack: AlignedStack, mode: BrightnessNormalization, localRadius: Int = defaultLocalRadius(stack)): List<FloatArray> =
        when (mode) {
            BrightnessNormalization.NONE -> stack.frames.map { f -> FloatArray(f.size) { f[it].toFloat() } }
            BrightnessNormalization.GLOBAL -> stack.frames.indices.map { k ->
                // Measured on the pixels valid in both this frame and the reference: each frame shows a different
                // part of the desk around the card, which must not bias the exposure estimate.
                val common = if (k == 0) stack.masks[0] else BooleanArray(stack.width * stack.height) { stack.valid(0, it) && stack.valid(k, it) }
                val (refMean, refStd) = meanStd(stack.frames[0], common)
                val (mean, std) = meanStd(stack.frames[k], common)
                val gain = if (std > 1e-3f) refStd / std else 1f
                val f = stack.frames[k]
                FloatArray(f.size) { (f[it] - mean) * gain + refMean }
            }
            BrightnessNormalization.LOCAL -> stack.frames.indices.map { k ->
                localNormalize(stack.frames[k], stack.masks[k], stack.width, stack.height, localRadius)
            }
        }

    /** About one and a half digit widths on a card cut to the guide (the digit height is ~8% of the card). */
    fun defaultLocalRadius(stack: AlignedStack): Int = max(4, (stack.height * 0.08f).roundToInt())

    fun meanStd(v: IntArray, mask: BooleanArray?): Pair<Float, Float> {
        var n = 0
        var sum = 0.0
        var sumSq = 0.0
        for (i in v.indices) {
            if (mask != null && !mask[i]) continue
            val x = v[i].toDouble()
            sum += x
            sumSq += x * x
            n++
        }
        if (n == 0) return 0f to 0f
        val mean = sum / n
        return mean.toFloat() to sqrt(max(0.0, sumSq / n - mean * mean)).toFloat()
    }

    /** `128 · v / localMean`, the local mean taken over valid pixels of a (2r+1)² square (integral images). */
    fun localNormalize(v: IntArray, mask: BooleanArray?, width: Int, height: Int, r: Int): FloatArray {
        val stride = width + 1
        val sum = DoubleArray(stride * (height + 1))
        val cnt = IntArray(stride * (height + 1))
        for (y in 0 until height) {
            var rowSum = 0.0
            var rowCnt = 0
            for (x in 0 until width) {
                val i = y * width + x
                if (mask == null || mask[i]) {
                    rowSum += v[i]
                    rowCnt++
                }
                sum[(y + 1) * stride + x + 1] = sum[y * stride + x + 1] + rowSum
                cnt[(y + 1) * stride + x + 1] = cnt[y * stride + x + 1] + rowCnt
            }
        }
        val out = FloatArray(v.size)
        for (y in 0 until height) {
            val y0 = max(0, y - r)
            val y1 = min(height, y + r + 1)
            for (x in 0 until width) {
                val x0 = max(0, x - r)
                val x1 = min(width, x + r + 1)
                val s = sum[y1 * stride + x1] - sum[y0 * stride + x1] - sum[y1 * stride + x0] + sum[y0 * stride + x0]
                val n = cnt[y1 * stride + x1] - cnt[y0 * stride + x1] - cnt[y1 * stride + x0] + cnt[y0 * stride + x0]
                val mean = if (n > 0) s / n else 128.0
                out[y * width + x] = (128.0 * v[y * width + x] / max(mean, 4.0)).toFloat()
            }
        }
        return out
    }

    // ---- Methods (feature images: high = the pixel changed over time / has an edge) ----

    class FeatureMap(val values: FloatArray, val width: Int, val height: Int, val note: String = "")

    fun compute(method: FusionMethod, stack: AlignedStack, normalized: List<FloatArray>): FeatureMap = when (method) {
        FusionMethod.FRAME_DIFFERENCE -> frameDifference(stack, normalized)
        FusionMethod.TEMPORAL_VARIANCE -> temporalStdDev(stack, normalized)
        FusionMethod.TEMPORAL_RANGE -> temporalRange(stack, normalized)
        FusionMethod.PERCENTILE_RANGE -> percentileRange(stack, normalized, 0.1f, 0.9f)
        FusionMethod.GRADIENT_FUSION -> gradientFusion(stack, normalized)
        FusionMethod.TEMPORAL_MEAN -> temporalMean(stack, normalized)
    }

    /**
     * A. Absolute difference between the reference frame and the aligned frame that differs most from it
     * (mean over the pixels valid in both) = the pair with the largest change of light.
     */
    fun frameDifference(stack: AlignedStack, f: List<FloatArray>): FeatureMap {
        val n = stack.width * stack.height
        var best = -1
        var bestDiff = -1.0
        for (k in 1 until stack.size) {
            var sum = 0.0
            var cnt = 0
            for (i in 0 until n step 3) {
                if (!stack.valid(0, i) || !stack.valid(k, i)) continue
                sum += abs(f[k][i] - f[0][i])
                cnt++
            }
            val d = if (cnt > 0) sum / cnt else -1.0
            if (d > bestDiff) {
                bestDiff = d
                best = k
            }
        }
        if (best < 0) return FeatureMap(FloatArray(n), stack.width, stack.height, "pair=-")
        val out = FloatArray(n) { i ->
            if (stack.valid(0, i) && stack.valid(best, i)) abs(f[best][i] - f[0][i]) else 0f
        }
        return FeatureMap(out, stack.width, stack.height, "pair=0-$best")
    }

    /** B. Standard deviation of each pixel over the valid frames. */
    fun temporalStdDev(stack: AlignedStack, f: List<FloatArray>): FeatureMap {
        val n = stack.width * stack.height
        val out = FloatArray(n)
        for (i in 0 until n) {
            var cnt = 0
            var sum = 0.0
            var sumSq = 0.0
            for (k in 0 until stack.size) {
                if (!stack.valid(k, i)) continue
                val v = f[k][i].toDouble()
                sum += v
                sumSq += v * v
                cnt++
            }
            if (cnt < MIN_FRAMES_PER_PIXEL) continue
            val mean = sum / cnt
            out[i] = sqrt(max(0.0, sumSq / cnt - mean * mean)).toFloat()
        }
        return FeatureMap(out, stack.width, stack.height)
    }

    /** C. Brightest minus darkest value of each pixel over the valid frames. */
    fun temporalRange(stack: AlignedStack, f: List<FloatArray>): FeatureMap {
        val n = stack.width * stack.height
        val out = FloatArray(n)
        for (i in 0 until n) {
            var cnt = 0
            var lo = Float.MAX_VALUE
            var hi = -Float.MAX_VALUE
            for (k in 0 until stack.size) {
                if (!stack.valid(k, i)) continue
                val v = f[k][i]
                if (v < lo) lo = v
                if (v > hi) hi = v
                cnt++
            }
            if (cnt >= MIN_FRAMES_PER_PIXEL) out[i] = hi - lo
        }
        return FeatureMap(out, stack.width, stack.height)
    }

    /**
     * D. Upper minus lower percentile of each pixel (linear interpolation between ranks). Less sensitive than the
     * range to one frame with a glare spot or a small misalignment.
     */
    fun percentileRange(stack: AlignedStack, f: List<FloatArray>, low: Float, high: Float): FeatureMap {
        require(low in 0f..1f && high in 0f..1f && low < high) { "percentiles" }
        val n = stack.width * stack.height
        val out = FloatArray(n)
        val values = FloatArray(stack.size)
        for (i in 0 until n) {
            var cnt = 0
            for (k in 0 until stack.size) if (stack.valid(k, i)) values[cnt++] = f[k][i]
            if (cnt < MIN_FRAMES_PER_PIXEL) continue
            insertionSort(values, cnt)
            out[i] = percentile(values, cnt, high) - percentile(values, cnt, low)
        }
        return FeatureMap(out, stack.width, stack.height, "p${(low * 100).roundToInt()}-p${(high * 100).roundToInt()}")
    }

    /** Value at quantile [q] of the first [n] sorted values (linear interpolation, like numpy's default). */
    fun percentile(sorted: FloatArray, n: Int, q: Float): Float {
        if (n == 1) return sorted[0]
        val pos = q * (n - 1)
        val lo = pos.toInt().coerceIn(0, n - 1)
        val hi = min(n - 1, lo + 1)
        val t = pos - lo
        return sorted[lo] * (1 - t) + sorted[hi] * t
    }

    private fun insertionSort(a: FloatArray, n: Int) {
        for (i in 1 until n) {
            val v = a[i]
            var j = i - 1
            while (j >= 0 && a[j] > v) {
                a[j + 1] = a[j]
                j--
            }
            a[j + 1] = v
        }
    }

    /**
     * E. Scharr gradient magnitude (|gx| + |gy|) of every aligned frame, averaged over the frames whose 3×3
     * neighbourhood is valid: the outline of the digits seen under every light at once.
     */
    fun gradientFusion(stack: AlignedStack, f: List<FloatArray>): FeatureMap {
        val w = stack.width
        val h = stack.height
        val sum = FloatArray(w * h)
        val cnt = IntArray(w * h)
        if (w >= 3 && h >= 3) {
            for (k in 0 until stack.size) {
                val v = f[k]
                for (y in 1 until h - 1) for (x in 1 until w - 1) {
                    val i = y * w + x
                    if (!neighbourhoodValid(stack, k, i, w)) continue
                    val gx = 3 * (v[i - w + 1] - v[i - w - 1]) + 10 * (v[i + 1] - v[i - 1]) + 3 * (v[i + w + 1] - v[i + w - 1])
                    val gy = 3 * (v[i + w - 1] - v[i - w - 1]) + 10 * (v[i + w] - v[i - w]) + 3 * (v[i + w + 1] - v[i - w + 1])
                    // Scharr weights sum to 32 per direction: back to the 0..255 scale of one step.
                    sum[i] += (abs(gx) + abs(gy)) / 32f
                    cnt[i]++
                }
            }
        }
        val out = FloatArray(w * h) { if (cnt[it] > 0) sum[it] / cnt[it] else 0f }
        return FeatureMap(out, w, h)
    }

    private fun neighbourhoodValid(stack: AlignedStack, k: Int, i: Int, w: Int): Boolean {
        val m = stack.masks[k] ?: return true
        return m[i] && m[i - 1] && m[i + 1] && m[i - w] && m[i + w] && m[i - w - 1] && m[i - w + 1] && m[i + w - 1] && m[i + w + 1]
    }

    /** Mean of each pixel over the valid frames (a gray image, not a feature map). */
    fun temporalMean(stack: AlignedStack, f: List<FloatArray>): FeatureMap {
        val n = stack.width * stack.height
        val out = FloatArray(n)
        for (i in 0 until n) {
            var cnt = 0
            var sum = 0f
            for (k in 0 until stack.size) if (stack.valid(k, i)) {
                sum += f[k][i]
                cnt++
            }
            out[i] = if (cnt > 0) sum / cnt else f[0][i]
        }
        return FeatureMap(out, stack.width, stack.height)
    }

    // ---- To an image ML Kit can read ----

    /**
     * Feature map → gray image of dark strokes on white (the way ML Kit reads printed text), after [post];
     * [invert] gives the opposite polarity. [TemporalFusion.temporalMean] is already a picture of the card and is
     * only clamped (and optionally post-processed).
     */
    fun toImage(method: FusionMethod, map: FeatureMap, post: FusionPost, invert: Boolean, charHeightPx: Float): IntArray {
        val w = map.width
        val h = map.height
        val ch = max(8f, charHeightPx)
        if (method == FusionMethod.TEMPORAL_MEAN) {
            var img = IntArray(map.values.size) { map.values[it].roundToInt().coerceIn(0, 255) }
            img = when (post) {
                FusionPost.NONE, FusionPost.CLOSING -> img
                FusionPost.CLAHE -> EmbossFilters.clahe(img, w, h, 2.0f, 8, 4)
                FusionPost.ADAPTIVE_THRESHOLD -> EmbossFilters.adaptiveThreshold(img, w, h, max(2, (ch * 0.5f).roundToInt()), 4)
            }
            return if (invert) IntArray(img.size) { 255 - img[it] } else img
        }
        // Bright = feature (changed over time / edge).
        var features = stretch(map.values)
        features = when (post) {
            FusionPost.CLAHE -> EmbossFilters.clahe(features, w, h, 2.0f, 8, 4)
            // Join the two outlines of a stroke (lit edge, shadow edge) into one solid stroke. The radius stays
            // well below the gap between digits, so neighbouring digits do not merge.
            FusionPost.CLOSING -> {
                val r = max(1, (ch * 0.08f).roundToInt())
                EmbossFilters.erode(EmbossFilters.dilate(features, w, h, r, r), w, h, r, r)
            }
            else -> features
        }
        var image = IntArray(features.size) { 255 - features[it] }
        if (post == FusionPost.ADAPTIVE_THRESHOLD) {
            image = EmbossFilters.adaptiveThreshold(image, w, h, max(2, (ch * 0.5f).roundToInt()), 4)
        }
        return if (invert) IntArray(image.size) { 255 - image[it] } else image
    }

    /**
     * Linear stretch of non-negative values to 0..255: the 99.5th percentile becomes 255. Very weak maps
     * ([MIN_FEATURE] or less, e.g. sensor noise only) are not blown up.
     */
    fun stretch(v: FloatArray): IntArray {
        if (v.isEmpty()) return IntArray(0)
        val top = v.max()
        if (top <= 0f) return IntArray(v.size)
        val bins = 2048
        val hist = IntArray(bins + 1)
        for (x in v) hist[((max(0f, x) / top) * bins).toInt().coerceIn(0, bins)]++
        val target = (v.size * 0.995).toInt()
        var seen = 0
        var p = top
        for (b in hist.indices) {
            seen += hist[b]
            if (seen > target) {
                p = (b + 1).toFloat() / bins * top
                break
            }
        }
        val scale = max(min(p, top), MIN_FEATURE)
        return IntArray(v.size) { ((v[it] * 255f) / scale).roundToInt().coerceIn(0, 255) }
    }

    private const val MIN_FEATURE = 4f

    /**
     * Mean absolute difference of two frames (globally normalised to each other) over the pixels valid in both,
     * sampled every [step] pixels: how much the light changed between them once the card is aligned.
     */
    fun photometricDifference(a: IntArray, maskA: BooleanArray?, b: IntArray, maskB: BooleanArray?, step: Int = 4): Float {
        val (ma, sa) = meanStd(a, maskA)
        val (mb, sb) = meanStd(b, maskB)
        val gain = if (sb > 1e-3f) sa / sb else 1f
        var sum = 0.0
        var cnt = 0
        var i = 0
        while (i < a.size) {
            if ((maskA == null || maskA[i]) && (maskB == null || maskB[i])) {
                sum += abs(a[i] - ((b[i] - mb) * gain + ma))
                cnt++
            }
            i += step
        }
        return if (cnt > 0) (sum / cnt).toFloat() else Float.MAX_VALUE
    }
}
