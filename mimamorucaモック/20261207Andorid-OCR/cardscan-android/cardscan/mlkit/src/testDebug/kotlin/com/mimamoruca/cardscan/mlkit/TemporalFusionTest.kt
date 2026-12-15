package com.mimamoruca.cardscan.mlkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/** Pure-Kotlin checks of [TemporalFusion] on tiny synthetic frame stacks (no device, no card data). */
class TemporalFusionTest {

    private fun stack(vararg frames: IntArray, w: Int = frames[0].size, masks: List<BooleanArray?>? = null) =
        AlignedStack(w, frames[0].size / w, frames.toList(), masks ?: frames.map { null })

    private fun none(s: AlignedStack) = TemporalFusion.normalize(s, BrightnessNormalization.NONE)

    @Test
    fun constantPixels_haveNoTemporalChange() {
        val s = stack(intArrayOf(100, 50), intArrayOf(100, 50), intArrayOf(100, 50))
        for (m in listOf(FusionMethod.TEMPORAL_VARIANCE, FusionMethod.TEMPORAL_RANGE, FusionMethod.PERCENTILE_RANGE, FusionMethod.FRAME_DIFFERENCE)) {
            val out = TemporalFusion.compute(m, s, none(s)).values
            assertTrue("$m", out.all { it == 0f })
        }
    }

    @Test
    fun stdDev_range_percentile_ofOnePixel() {
        // Pixel 0 over 5 frames: 10, 20, 30, 40, 200 (one glare frame). Pixel 1 constant.
        val values = intArrayOf(10, 20, 30, 40, 200)
        val s = stack(*values.map { intArrayOf(it, 7) }.toTypedArray())
        val f = none(s)
        val mean = values.average()
        val std = sqrt(values.sumOf { (it - mean) * (it - mean) } / values.size)
        assertEquals(std.toFloat(), TemporalFusion.temporalStdDev(s, f).values[0], 1e-3f)
        assertEquals(190f, TemporalFusion.temporalRange(s, f).values[0], 1e-4f)
        // Sorted 10,20,30,40,200: p10 at rank 0.4 = 14, p90 at rank 3.6 = 40 + 0.6·160 = 136.
        assertEquals(136f - 14f, TemporalFusion.percentileRange(s, f, 0.1f, 0.9f).values[0], 1e-3f)
        // The percentile range is less affected by the single glare frame than the full range.
        assertTrue(TemporalFusion.percentileRange(s, f, 0.1f, 0.9f).values[0] < TemporalFusion.temporalRange(s, f).values[0])
        assertEquals(0f, TemporalFusion.temporalRange(s, f).values[1], 0f)
    }

    @Test
    fun invalidPixels_areIgnored() {
        // Frame 2 has no picture at pixel 0 (outside the warped card): its 255 must not count.
        val masks = listOf(null, null, booleanArrayOf(false, true))
        val s = stack(intArrayOf(100, 1), intArrayOf(100, 2), intArrayOf(255, 3), masks = masks)
        assertEquals(0f, TemporalFusion.temporalRange(s, none(s)).values[0], 0f)
        // Fewer than 2 valid frames: no information.
        val s2 = stack(intArrayOf(100), intArrayOf(200), masks = listOf(null, booleanArrayOf(false)))
        assertEquals(0f, TemporalFusion.temporalStdDev(s2, none(s2)).values[0], 0f)
    }

    @Test
    fun globalNormalization_removesAWholeCardExposureChange() {
        // Same picture, second frame 30% brighter: without normalisation everything "changes".
        val base = IntArray(64) { 60 + (it % 8) * 10 }
        val brighter = IntArray(64) { (base[it] * 1.3f).toInt() }
        val s = stack(base, brighter, w = 8)
        val raw = TemporalFusion.temporalRange(s, none(s)).values.average()
        val norm = TemporalFusion.temporalRange(s, TemporalFusion.normalize(s, BrightnessNormalization.GLOBAL)).values.average()
        assertTrue("raw $raw", raw > 15)
        assertTrue("normalised $norm", norm < 1.0)
    }

    @Test
    fun localNormalization_flattensBroadShading() {
        // A smooth brightness ramp (broad glare) is flattened to ~128 by dividing by the local mean.
        val w = 40
        val ramp = IntArray(w * 10) { 60 + (it % w) * 4 }
        val out = TemporalFusion.localNormalize(ramp, null, w, 10, 3)
        val inner = (0 until 10).flatMap { y -> (5 until w - 5).map { x -> out[y * w + x] } }
        assertTrue(inner.all { abs(it - 128f) < 6f })
    }

    @Test
    fun embossedEdge_changesMoreThanTheFlatCard_overLights() {
        // 1-D card: flat at 140, a raised digit edge at x = 5. Light from the left lights the edge, from the
        // right it falls into shadow; the flat card only gets a little brighter or darker.
        val w = 10
        fun frame(edge: Int, flat: Int) = IntArray(w) { x -> if (x == 5) 140 + edge else 140 + flat }
        val s = stack(frame(60, 3), frame(-50, -2), frame(30, 1), frame(-20, 0), w = w)
        val f = TemporalFusion.normalize(s, BrightnessNormalization.NONE)
        for (m in listOf(FusionMethod.TEMPORAL_VARIANCE, FusionMethod.TEMPORAL_RANGE, FusionMethod.PERCENTILE_RANGE, FusionMethod.FRAME_DIFFERENCE)) {
            val v = TemporalFusion.compute(m, s, f).values
            assertTrue("$m edge ${v[5]} flat ${v[2]}", v[5] > 10 * v[2] && v[5] > 20f)
        }
    }

    @Test
    fun frameDifference_usesTheMostDifferentFrame() {
        val s = stack(intArrayOf(100, 100), intArrayOf(101, 100), intArrayOf(160, 40), intArrayOf(110, 95))
        val map = TemporalFusion.frameDifference(s, none(s))
        assertEquals("pair=0-2", map.note)
        assertEquals(60f, map.values[0], 0f)
    }

    @Test
    fun gradientFusion_marksEdges_notFlatAreas() {
        val w = 12
        val h = 6
        val step = IntArray(w * h) { if (it % w >= 6) 200 else 50 }
        val s = stack(step, step, w = w)
        val v = TemporalFusion.gradientFusion(s, none(s)).values
        assertTrue(v[3 * w + 6] > 50f)
        assertEquals(0f, v[3 * w + 2], 0f)
    }

    @Test
    fun toImage_isDarkStrokesOnWhite_andInvertGivesTheOpposite() {
        val w = 20
        val h = 20
        val values = FloatArray(w * h) { if (it % w == 10) 80f else 0f }
        val map = TemporalFusion.FeatureMap(values, w, h)
        for (post in FusionPost.entries) {
            val img = TemporalFusion.toImage(FusionMethod.TEMPORAL_RANGE, map, post, invert = false, charHeightPx = 16f)
            val inv = TemporalFusion.toImage(FusionMethod.TEMPORAL_RANGE, map, post, invert = true, charHeightPx = 16f)
            assertEquals(w * h, img.size)
            assertTrue("$post range", img.all { it in 0..255 })
            assertTrue("$post feature dark ${img[5 * w + 10]} background ${img[5 * w + 2]}", img[5 * w + 10] < img[5 * w + 2])
            assertEquals(255 - img[5 * w + 2], inv[5 * w + 2])
        }
    }

    @Test
    fun stretch_doesNotBlowUpNoise() {
        val noise = FloatArray(100) { (it % 3).toFloat() } // 0..2: sensor noise only
        assertTrue(TemporalFusion.stretch(noise).all { it <= 128 })
    }

    @Test
    fun photometricDifference_ignoresExposure_seesLightChange() {
        val a = IntArray(400) { 80 + (it % 20) * 5 }
        val brighter = IntArray(400) { (a[it] * 1.2f).toInt() }
        assertTrue(TemporalFusion.photometricDifference(a, null, brighter, null, step = 1) < 1.5f)
        val relit = IntArray(400) { if (it % 20 < 10) a[it] + 40 else a[it] - 40 }
        assertTrue(TemporalFusion.photometricDifference(a, null, relit, null, step = 1) > 20f)
    }
}
