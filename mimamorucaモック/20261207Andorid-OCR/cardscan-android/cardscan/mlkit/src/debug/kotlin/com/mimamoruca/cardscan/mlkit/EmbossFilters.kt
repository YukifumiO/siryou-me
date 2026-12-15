package com.mimamoruca.cardscan.mlkit

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * Debug only: the embossed-digit filters ([EmbossFilter]) compared in 「浮き出し文字の前処理を比べる」.
 * Pure Kotlin: no OpenCV. Release builds do not contain this file.
 */

/** Parameters that the debug screen can change. */
internal data class EmbossParams(
    val claheClipLimit: Float = 2.0f,
    val claheTilesX: Int = 8,
    val claheTilesY: Int = 4,
    /** Morphology kernel radius as a share of the digit height (stroke ≈ 1/7 of the height). */
    val hatRadiusOfCharHeight: Float = 0.2f,
    val closeRadiusOfCharHeight: Float = 0.08f,
    val adaptiveRadiusOfCharHeight: Float = 0.5f,
    val adaptiveOffset: Int = 4,
)

internal object EmbossFilters {

    fun apply(
        filter: EmbossFilter,
        gray: IntArray,
        width: Int,
        height: Int,
        charHeightPx: Float,
        invert: Boolean = false,
        params: EmbossParams = EmbossParams(),
    ): IntArray {
        require(gray.size == width * height) { "gray size ${gray.size} != $width×$height" }
        val ch = max(8f, charHeightPx)
        val out = when (filter) {
            EmbossFilter.ORIGINAL -> gray.copyOf()
            EmbossFilter.CONTRAST -> CardImagePreprocessor.enhanceLocalContrast(gray, width, height, 1f, radius = max(4, (ch * 0.6f).roundToInt()))
            EmbossFilter.RELIEF -> CardImagePreprocessor.reliefToStrokes(gray, width, height, closeRadius = max(1, (ch / 14f).roundToInt()))
            EmbossFilter.CLAHE -> clahe(gray, width, height, params.claheClipLimit, params.claheTilesX, params.claheTilesY)
            EmbossFilter.TOP_HAT -> darkOnWhite(stretch(topHat(gray, width, height, hatRadius(ch, params))))
            EmbossFilter.BLACK_HAT -> darkOnWhite(stretch(blackHat(gray, width, height, hatRadius(ch, params))))
            EmbossFilter.TOP_BLACK_HAT -> darkOnWhite(stretch(topBlackHat(gray, width, height, hatRadius(ch, params))))
            EmbossFilter.SOBEL_X -> darkOnWhite(stretch(gradient(gray, width, height, SOBEL, xDirection = true).map(::abs)))
            EmbossFilter.SOBEL_Y -> darkOnWhite(stretch(gradient(gray, width, height, SOBEL, xDirection = false).map(::abs)))
            EmbossFilter.SOBEL_Y_POSITIVE -> darkOnWhite(stretch(gradient(gray, width, height, SOBEL, xDirection = false).map { max(0, it) }))
            EmbossFilter.SOBEL_Y_NEGATIVE -> darkOnWhite(stretch(gradient(gray, width, height, SOBEL, xDirection = false).map { max(0, -it) }))
            EmbossFilter.SCHARR -> {
                val gx = gradient(gray, width, height, SCHARR, xDirection = true)
                val gy = gradient(gray, width, height, SCHARR, xDirection = false)
                darkOnWhite(stretch(IntArray(gray.size) { abs(gx[it]) + abs(gy[it]) }))
            }
            EmbossFilter.CONTOUR_CLOSE -> {
                val features = stretch(topBlackHat(gray, width, height, hatRadius(ch, params)))
                val r = max(1, (ch * params.closeRadiusOfCharHeight).roundToInt())
                darkOnWhite(erode(dilate(features, width, height, r, r), width, height, r, r))
            }
            EmbossFilter.ADAPTIVE_THRESHOLD -> adaptiveThreshold(
                gray, width, height, max(2, (ch * params.adaptiveRadiusOfCharHeight).roundToInt()), params.adaptiveOffset,
            )
        }
        return if (invert) IntArray(out.size) { 255 - out[it] } else out
    }

    private fun hatRadius(charHeight: Float, params: EmbossParams) = max(2, (charHeight * params.hatRadiusOfCharHeight).roundToInt())

    private fun IntArray.map(f: (Int) -> Int): IntArray = IntArray(size) { f(this[it]) }

    private fun darkOnWhite(v: IntArray): IntArray = IntArray(v.size) { 255 - v[it] }

    // ---- CLAHE ----

    /**
     * Contrast Limited Adaptive Histogram Equalization: each of [tilesX] × [tilesY] tiles gets its own
     * equalisation curve, with every histogram bin clipped at [clipLimit] × the mean bin count (the excess spread
     * over all bins) so flat areas are not blown up; curves are blended bilinearly between tile centres.
     */
    fun clahe(gray: IntArray, width: Int, height: Int, clipLimit: Float, tilesX: Int, tilesY: Int): IntArray {
        val tx = tilesX.coerceIn(1, max(1, width))
        val ty = tilesY.coerceIn(1, max(1, height))
        val tileW = (width + tx - 1) / tx
        val tileH = (height + ty - 1) / ty
        val maps = Array(tx * ty) { IntArray(256) }
        for (j in 0 until ty) for (i in 0 until tx) {
            val x0 = i * tileW
            val y0 = j * tileH
            val x1 = min(width, x0 + tileW)
            val y1 = min(height, y0 + tileH)
            val n = max(1, (x1 - x0) * (y1 - y0))
            val hist = IntArray(256)
            for (y in y0 until y1) for (x in x0 until x1) hist[gray[y * width + x].coerceIn(0, 255)]++
            val limit = max(1, (clipLimit * n / 256f).roundToInt())
            var excess = 0
            for (v in 0..255) if (hist[v] > limit) {
                excess += hist[v] - limit
                hist[v] = limit
            }
            val add = excess / 256
            val rest = excess % 256
            for (v in 0..255) hist[v] += add + if (v < rest) 1 else 0
            var cdf = 0
            val map = maps[j * tx + i]
            for (v in 0..255) {
                cdf += hist[v]
                map[v] = (cdf * 255L / n).toInt().coerceIn(0, 255)
            }
        }
        val out = IntArray(gray.size)
        for (y in 0 until height) {
            val fy = (y - tileH / 2f) / tileH
            val j0 = fy.toInt().coerceIn(0, ty - 1).let { if (fy < 0) 0 else it }
            val j1 = min(ty - 1, j0 + 1)
            val wy = (fy - j0).coerceIn(0f, 1f)
            for (x in 0 until width) {
                val fx = (x - tileW / 2f) / tileW
                val i0 = fx.toInt().coerceIn(0, tx - 1).let { if (fx < 0) 0 else it }
                val i1 = min(tx - 1, i0 + 1)
                val wx = (fx - i0).coerceIn(0f, 1f)
                val v = gray[y * width + x].coerceIn(0, 255)
                val top = maps[j0 * tx + i0][v] * (1 - wx) + maps[j0 * tx + i1][v] * wx
                val bottom = maps[j1 * tx + i0][v] * (1 - wx) + maps[j1 * tx + i1][v] * wx
                out[y * width + x] = (top * (1 - wy) + bottom * wy).roundToInt().coerceIn(0, 255)
            }
        }
        return out
    }

    // ---- Morphology ----

    /** Grey-scale dilation (max) over a (2·rx+1) × (2·ry+1) rectangle; separable. */
    fun dilate(v: IntArray, width: Int, height: Int, rx: Int, ry: Int): IntArray = rank(v, width, height, rx, ry, takeMax = true)

    /** Grey-scale erosion (min). */
    fun erode(v: IntArray, width: Int, height: Int, rx: Int, ry: Int): IntArray = rank(v, width, height, rx, ry, takeMax = false)

    /** White top hat: the image minus its opening = bright details narrower than the kernel (highlights). */
    fun topHat(gray: IntArray, width: Int, height: Int, r: Int): IntArray {
        val opened = dilate(erode(gray, width, height, r, r), width, height, r, r)
        return IntArray(gray.size) { max(0, gray[it] - opened[it]) }
    }

    /** Black hat: closing minus the image = dark details narrower than the kernel (shadows). */
    fun blackHat(gray: IntArray, width: Int, height: Int, r: Int): IntArray {
        val closed = erode(dilate(gray, width, height, r, r), width, height, r, r)
        return IntArray(gray.size) { max(0, closed[it] - gray[it]) }
    }

    /** Highlights and shadows together, summed in Int (0..510) so nothing saturates before [stretch]. */
    fun topBlackHat(gray: IntArray, width: Int, height: Int, r: Int): IntArray {
        val top = topHat(gray, width, height, r)
        val black = blackHat(gray, width, height, r)
        return IntArray(gray.size) { top[it] + black[it] }
    }

    private fun rank(v: IntArray, width: Int, height: Int, rx: Int, ry: Int, takeMax: Boolean): IntArray {
        val rows = IntArray(v.size)
        for (y in 0 until height) {
            val base = y * width
            for (x in 0 until width) {
                var best = v[base + x]
                for (xx in max(0, x - rx)..min(width - 1, x + rx)) {
                    val c = v[base + xx]
                    if (if (takeMax) c > best else c < best) best = c
                }
                rows[base + x] = best
            }
        }
        val out = IntArray(v.size)
        for (y in 0 until height) for (x in 0 until width) {
            var best = rows[y * width + x]
            for (yy in max(0, y - ry)..min(height - 1, y + ry)) {
                val c = rows[yy * width + x]
                if (if (takeMax) c > best else c < best) best = c
            }
            out[y * width + x] = best
        }
        return out
    }

    // ---- Gradients ----

    private val SOBEL = intArrayOf(1, 2, 1)
    private val SCHARR = intArrayOf(3, 10, 3)

    /**
     * Signed gradient with a 3×3 derivative kernel whose smoothing weights are [weights]: X = right minus left,
     * Y = below minus above (positive where the image gets brighter downwards). Border pixels are 0.
     */
    fun gradient(gray: IntArray, width: Int, height: Int, weights: IntArray, xDirection: Boolean): IntArray {
        val out = IntArray(gray.size)
        if (width < 3 || height < 3) return out
        val (a, b, c) = Triple(weights[0], weights[1], weights[2])
        for (y in 1 until height - 1) for (x in 1 until width - 1) {
            val i = y * width + x
            out[i] = if (xDirection) {
                a * (gray[i - width + 1] - gray[i - width - 1]) + b * (gray[i + 1] - gray[i - 1]) + c * (gray[i + width + 1] - gray[i + width - 1])
            } else {
                a * (gray[i + width - 1] - gray[i - width - 1]) + b * (gray[i + width] - gray[i - width]) + c * (gray[i + width + 1] - gray[i - width + 1])
            }
        }
        return out
    }

    // ---- Threshold / scaling ----

    /**
     * Binarisation against the local mean: a pixel darker than the mean of its (2r+1)² neighbourhood by more
     * than [offset] becomes black (0), everything else white (255).
     */
    fun adaptiveThreshold(gray: IntArray, width: Int, height: Int, r: Int, offset: Int): IntArray {
        val stride = width + 1
        val sum = LongArray(stride * (height + 1))
        for (y in 0 until height) {
            var row = 0L
            for (x in 0 until width) {
                row += gray[y * width + x]
                sum[(y + 1) * stride + x + 1] = sum[y * stride + x + 1] + row
            }
        }
        val out = IntArray(gray.size)
        for (y in 0 until height) {
            val y0 = max(0, y - r)
            val y1 = min(height, y + r + 1)
            for (x in 0 until width) {
                val x0 = max(0, x - r)
                val x1 = min(width, x + r + 1)
                val n = (y1 - y0) * (x1 - x0)
                val s = sum[y1 * stride + x1] - sum[y0 * stride + x1] - sum[y1 * stride + x0] + sum[y0 * stride + x0]
                out[y * width + x] = if (gray[y * width + x] * n < s - offset.toLong() * n) 0 else 255
            }
        }
        return out
    }

    /**
     * Linear stretch of non-negative feature values to 0..255: the 99.5th percentile becomes 255 (a few
     * outliers saturate, the rest keeps its gradation). Very weak images ([MIN_FEATURE] or less) are not
     * blown up, so sensor noise on a flat area stays near 0.
     */
    fun stretch(v: IntArray): IntArray {
        if (v.isEmpty()) return v
        val top = v.max()
        if (top <= 0) return IntArray(v.size)
        val hist = IntArray(top + 1)
        v.forEach { hist[max(0, it)]++ }
        val target = (v.size * 0.995).toInt()
        var seen = 0
        var p = top
        for (i in hist.indices) {
            seen += hist[i]
            if (seen > target) {
                p = i
                break
            }
        }
        val scale = max(p, MIN_FEATURE)
        return IntArray(v.size) { ((v[it].toLong() * 255) / scale).toInt().coerceIn(0, 255) }
    }

    private const val MIN_FEATURE = 24
}
