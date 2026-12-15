package com.mimamoruca.cardscan.mlkit

import android.graphics.Bitmap
import com.mimamoruca.cardscan.core.CardScanConfig
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Preprocessing of the number band before ML Kit, for digits with little contrast
 * (embossed digits on a silver card, digits in the same colour as the card).
 *
 * 1. Cut the number band out of the card ([numberBand]; position from [CardScanConfig]).
 * 2. Gray, then local contrast normalisation ([enhanceLocalContrast]): every pixel is compared
 *    with the mean / spread of its neighbourhood (a large-radius unsharp mask). The faint edges and
 *    shadows of embossed digits become dark/bright, while a uniformly coloured background pattern is
 *    not darkened along with them (as it would be by stretching the contrast of the whole image).
 * 3. Enlarge 2× when the band is low ([CardScanConfig.upscaleBandBelowHeightPx]).
 *
 * Everything runs in memory only. The input bitmap is never modified, nothing is written to files.
 * The pixel functions are pure Kotlin so they can be unit-tested without a device.
 */
internal object CardImagePreprocessor {

    /** Number band of [card] (both in the same coordinates): full card width, configured height range. */
    fun numberBand(card: FloatBox, config: CardScanConfig): FloatBox = FloatBox(
        left = card.left,
        top = card.top + card.height * config.numberBandTopFraction,
        right = card.right,
        bottom = card.top + card.height * config.numberBandBottomFraction,
    )

    /**
     * The band actually cut out: [numberBand] plus [BAND_MARGIN] of its height above and below,
     * so digits slightly outside the configured range (card not exactly in the guide, or the
     * ISO 7811 embossing line at about 52–60 % of the card height) are not cut off.
     */
    fun numberBandWithMargin(card: FloatBox, config: CardScanConfig): FloatBox {
        val band = numberBand(card, config)
        val margin = band.height * BAND_MARGIN
        return FloatBox(band.left, band.top - margin, band.right, band.bottom + margin)
    }

    /** 2 when the band is lower than the configured height, else 1. */
    fun upscaleFactor(bandHeight: Int, config: CardScanConfig): Int =
        if (bandHeight < config.upscaleBandBelowHeightPx) 2 else 1

    /** ARGB pixels → luminance 0..255 (BT.601). */
    fun toGray(argb: IntArray): IntArray = IntArray(argb.size) { i ->
        val c = argb[i]
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        (r * 299 + g * 587 + b * 114) / 1000
    }

    /**
     * Local contrast normalisation of a gray image ([width] × [height], values 0..255):
     * `out = 128 + strength * TARGET_SPREAD * (v - localMean) / max(localSpread, MIN_SPREAD)`.
     * The neighbourhood is a square of [radius] pixels around each pixel (box filter on integral images,
     * so the cost does not depend on the radius). [strength] 0 returns the gray image unchanged.
     */
    fun enhanceLocalContrast(
        gray: IntArray,
        width: Int,
        height: Int,
        strength: Float,
        radius: Int = defaultRadius(height),
    ): IntArray {
        require(gray.size == width * height) { "gray size ${gray.size} != $width×$height" }
        if (strength <= 0f || width == 0 || height == 0) return gray.copyOf()

        val stride = width + 1
        val sum = LongArray(stride * (height + 1))
        val sumSq = LongArray(stride * (height + 1))
        for (y in 0 until height) {
            var rowSum = 0L
            var rowSumSq = 0L
            for (x in 0 until width) {
                val v = gray[y * width + x].toLong()
                rowSum += v
                rowSumSq += v * v
                val i = (y + 1) * stride + (x + 1)
                sum[i] = sum[i - stride] + rowSum
                sumSq[i] = sumSq[i - stride] + rowSumSq
            }
        }

        val r = max(1, radius)
        val out = IntArray(gray.size)
        for (y in 0 until height) {
            val y0 = max(0, y - r)
            val y1 = minOf(height, y + r + 1)
            for (x in 0 until width) {
                val x0 = max(0, x - r)
                val x1 = minOf(width, x + r + 1)
                val n = ((y1 - y0) * (x1 - x0)).toDouble()
                val a = y0 * stride + x0
                val b = y0 * stride + x1
                val c = y1 * stride + x0
                val d = y1 * stride + x1
                val mean = (sum[d] - sum[b] - sum[c] + sum[a]) / n
                val meanSq = (sumSq[d] - sumSq[b] - sumSq[c] + sumSq[a]) / n
                val spread = sqrt(max(0.0, meanSq - mean * mean))
                val v = gray[y * width + x]
                val value = 128.0 + strength * TARGET_SPREAD * (v - mean) / max(spread, MIN_SPREAD)
                out[y * width + x] = value.roundToInt().coerceIn(0, 255)
            }
        }
        return out
    }

    /**
     * Neighbourhood radius: a quarter of the band height (about half a digit). Larger neighbourhoods
     * let a background gradient dominate the local spread and weaken the effect on the digits.
     */
    fun defaultRadius(height: Int): Int = max(MIN_RADIUS, height / 4)

    /** Gray values → opaque gray ARGB pixels. */
    fun grayToArgb(gray: IntArray): IntArray = IntArray(gray.size) { i ->
        val v = gray[i].coerceIn(0, 255)
        (0xFF shl 24) or (v shl 16) or (v shl 8) or v
    }

    /**
     * Embossed (raised) digits → solid dark strokes on white, whatever the colours of digit and card.
     *
     * A silver embossed digit often has about the same brightness as the card, so it is visible
     * only by its relief: a bright edge on the side facing the light and a dark edge (shadow) on the
     * other. [enhanceLocalContrast] keeps those as thin bright/dark outlines with a card-coloured
     * inside, which ML Kit reads poorly. Here:
     * 1. light 3×3 blur (sensor noise),
     * 2. edge strength (Sobel, |gx| + |gy|), stretched so the strongest [EDGE_PERCENTILE] of the
     *    band becomes full strength (flat bands below [MIN_EDGE] stay white),
     * 3. closing (max filter, then min filter, square of [closeRadius]) fills the gap between the
     *    two edges of a stroke, so each stroke becomes solid,
     * 4. inverted: strokes dark, background white.
     */
    fun reliefToStrokes(
        gray: IntArray,
        width: Int,
        height: Int,
        closeRadius: Int = reliefCloseRadius(height),
    ): IntArray {
        require(gray.size == width * height) { "gray size ${gray.size} != $width×$height" }
        if (width < 3 || height < 3) return IntArray(gray.size) { 255 }

        val blurred = boxBlur3(gray, width, height)
        val edges = IntArray(gray.size)
        for (y in 1 until height - 1) {
            for (x in 1 until width - 1) {
                val i = y * width + x
                val tl = blurred[i - width - 1]; val t = blurred[i - width]; val tr = blurred[i - width + 1]
                val l = blurred[i - 1]; val r = blurred[i + 1]
                val bl = blurred[i + width - 1]; val b = blurred[i + width]; val br = blurred[i + width + 1]
                val gx = (tr + 2 * r + br) - (tl + 2 * l + bl)
                val gy = (bl + 2 * b + br) - (tl + 2 * t + tr)
                edges[i] = abs(gx) + abs(gy)
            }
        }

        val high = max(percentile(edges, EDGE_PERCENTILE), MIN_EDGE)
        val stretched = IntArray(edges.size) { i -> (edges[i] * 255 / high).coerceIn(0, 255) }
        val radius = max(1, closeRadius)
        val closed = minFilter(maxFilter(stretched, width, height, radius), width, height, radius)
        return IntArray(closed.size) { i -> 255 - closed[i] }
    }

    /** Closing radius: about half the stroke width of an embossed digit (band about 1.6 digit heights). */
    fun reliefCloseRadius(height: Int): Int = max(1, height / 24)

    private fun boxBlur3(gray: IntArray, width: Int, height: Int): IntArray = IntArray(gray.size) { i ->
        val x = i % width
        val y = i / width
        var sum = 0
        var n = 0
        for (dy in -1..1) {
            val yy = y + dy
            if (yy < 0 || yy >= height) continue
            for (dx in -1..1) {
                val xx = x + dx
                if (xx < 0 || xx >= width) continue
                sum += gray[yy * width + xx]
                n++
            }
        }
        sum / n
    }

    /** Value below which [fraction] of [values] lie (values are small non-negative ints). */
    private fun percentile(values: IntArray, fraction: Float): Int {
        if (values.isEmpty()) return 0
        val top = values.max()
        val histogram = IntArray(top + 1)
        values.forEach { histogram[it]++ }
        val target = (values.size * fraction).toInt()
        var seen = 0
        for (v in histogram.indices) {
            seen += histogram[v]
            if (seen > target) return v
        }
        return top
    }

    private fun maxFilter(v: IntArray, width: Int, height: Int, radius: Int): IntArray =
        rankFilter(v, width, height, radius, takeMax = true)

    private fun minFilter(v: IntArray, width: Int, height: Int, radius: Int): IntArray =
        rankFilter(v, width, height, radius, takeMax = false)

    /** Square max / min filter, separable (rows, then columns). Edges use the pixels inside only. */
    private fun rankFilter(v: IntArray, width: Int, height: Int, radius: Int, takeMax: Boolean): IntArray {
        val rows = IntArray(v.size)
        for (y in 0 until height) {
            for (x in 0 until width) {
                var best = v[y * width + x]
                for (xx in max(0, x - radius)..minOf(width - 1, x + radius)) {
                    val c = v[y * width + xx]
                    if (if (takeMax) c > best else c < best) best = c
                }
                rows[y * width + x] = best
            }
        }
        val out = IntArray(v.size)
        for (y in 0 until height) {
            for (x in 0 until width) {
                var best = rows[y * width + x]
                for (yy in max(0, y - radius)..minOf(height - 1, y + radius)) {
                    val c = rows[yy * width + x]
                    if (if (takeMax) c > best else c < best) best = c
                }
                out[y * width + x] = best
            }
        }
        return out
    }

    /**
     * Bitmap → new preprocessed bitmap ([filter], local contrast by default; enlarged 2× when low).
     * [source] is not modified; the caller recycles both bitmaps.
     */
    fun preprocess(
        source: Bitmap,
        config: CardScanConfig,
        filter: EmbossFilter = EmbossFilter.CONTRAST,
        invert: Boolean = false,
        charHeightPx: Float = 0f,
    ): Bitmap {
        val width = source.width
        val height = source.height
        val pixels = IntArray(width * height)
        source.getPixels(pixels, 0, width, 0, 0, width, height)
        val gray = toGray(pixels)
        val enhanced = if (filter == EmbossFilter.CONTRAST && !invert && charHeightPx <= 0f) {
            // Unchanged production path: local contrast of the number strip.
            enhanceLocalContrast(gray, width, height, config.localContrastStrength)
        } else {
            // Debug-only filters (release: null, never reached since release always uses CONTRAST).
            // Number strip: the digits fill about 60 % of its height.
            val ch = if (charHeightPx > 0f) charHeightPx else height * 0.6f
            ScanDebug.applyEmbossFilter(filter, gray, width, height, ch, invert)
                ?: enhanceLocalContrast(gray, width, height, config.localContrastStrength)
        }
        val processed = Bitmap.createBitmap(grayToArgb(enhanced), width, height, Bitmap.Config.ARGB_8888)
        val factor = upscaleFactor(height, config)
        if (factor == 1) return processed
        val scaled = Bitmap.createScaledBitmap(processed, width * factor, height * factor, true)
        if (scaled !== processed) processed.recycle()
        return scaled
    }

    /** Spread (standard deviation) every neighbourhood is stretched to, at strength 1. */
    private const val TARGET_SPREAD = 48.0

    /** Flat areas (spread below this) are not stretched, so sensor noise is not amplified. */
    private const val MIN_SPREAD = 6.0

    private const val MIN_RADIUS = 8

    /** Share of the band that is not edge: the strongest 15 % of edge pixels become full strength. */
    private const val EDGE_PERCENTILE = 0.85f

    /** Edge strength (Sobel |gx|+|gy| of 0..255 values) treated as "no relief" in a flat band. */
    private const val MIN_EDGE = 60

    private const val BAND_MARGIN = 0.25f
}
