package com.mimamoruca.cardscan.mlkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-Kotlin checks of [EmbossFilters] on small synthetic relief images (no device, no card data). */
class EmbossFiltersTest {

    private val w = 80
    private val h = 40

    /**
     * Flat card of [card] brightness with a raised vertical bar (x 30..37, y 8..31) of the same brightness:
     * visible only by a bright edge on its top/left and a dark edge (shadow) on its bottom/right.
     */
    private fun reliefBar(card: Int = 140, edge: Int = 50): IntArray = IntArray(w * h) { i ->
        val x = i % w
        val y = i / w
        when {
            y in 8..31 && (x == 29 || x == 30) -> card + edge // lit edge
            y in 8..31 && (x == 37 || x == 38) -> card - edge // shadow
            (x in 30..37) && (y == 7) -> card + edge
            (x in 30..37) && (y == 32) -> card - edge
            else -> card
        }
    }

    @Test
    fun everyFilter_keepsSize_andRange() {
        val gray = reliefBar()
        for (filter in EmbossFilter.entries) for (invert in listOf(false, true)) {
            val out = EmbossFilters.apply(filter, gray, w, h, charHeightPx = 24f, invert = invert)
            assertEquals("$filter size", gray.size, out.size)
            assertTrue("$filter range", out.all { it in 0..255 })
        }
    }

    @Test
    fun topHat_marksHighlights_blackHat_marksShadows() {
        val gray = reliefBar()
        val r = 3
        val top = EmbossFilters.topHat(gray, w, h, r)
        val black = EmbossFilters.blackHat(gray, w, h, r)
        val lit = 20 * w + 29
        val shadow = 20 * w + 38
        val flat = 20 * w + 10
        assertTrue(top[lit] > 30 && top[shadow] == 0 && top[flat] == 0)
        assertTrue(black[shadow] > 30 && black[lit] == 0 && black[flat] == 0)
    }

    @Test
    fun topBlackHat_sumsWithoutSaturating() {
        // Highlight 255 next to shadow 0 on a mid card: the sum may exceed 255 before the stretch.
        val gray = reliefBar(card = 128, edge = 127)
        val sum = EmbossFilters.topBlackHat(gray, w, h, 3)
        assertTrue(sum.max() <= 510)
        val out = EmbossFilters.apply(EmbossFilter.TOP_BLACK_HAT, gray, w, h, 24f)
        // Dark features on white: both edges dark, flat card white.
        assertTrue(out[20 * w + 29] < 80 && out[20 * w + 38] < 80)
        assertEquals(255, out[20 * w + 10])
    }

    @Test
    fun featureFilters_sameResult_onAnyCardBrightness() {
        for (filter in listOf(EmbossFilter.TOP_BLACK_HAT, EmbossFilter.SCHARR)) {
            val dark = EmbossFilters.apply(filter, reliefBar(card = 70), w, h, 24f)
            val bright = EmbossFilters.apply(filter, reliefBar(card = 190), w, h, 24f)
            assertTrue("$filter", dark.indices.all { kotlin.math.abs(dark[it] - bright[it]) <= 2 })
        }
    }

    @Test
    fun sobelY_sign_followsLight() {
        val gray = reliefBar()
        val gy = EmbossFilters.gradient(gray, w, h, intArrayOf(1, 2, 1), xDirection = false)
        // Above the bar's lit top edge the image gets brighter downwards: positive.
        assertTrue(gy[6 * w + 33] > 0)
        // Below the shadow (bottom edge) it gets brighter again: positive; on the edge itself going down from the bar: negative.
        assertTrue(gy[31 * w + 33] < 0)
    }

    @Test
    fun clahe_raisesLocalContrast_ofAFaintBar() {
        val gray = IntArray(w * h) { i -> if ((i % w) in 30..37 && (i / w) in 8..31) 132 else 128 }
        val out = EmbossFilters.clahe(gray, w, h, clipLimit = 4f, tilesX = 4, tilesY = 2)
        // The clip limit caps the gain (slope ≤ clipLimit), but the faint step must still grow.
        assertTrue(out[20 * w + 33] - out[20 * w + 10] > (132 - 128))
    }

    @Test
    fun adaptiveThreshold_isBinary_andDarkOnlyBelowLocalMean() {
        val gray = IntArray(w * h) { i -> if ((i % w) in 30..37) 90 else 160 }
        val out = EmbossFilters.adaptiveThreshold(gray, w, h, r = 8, offset = 4)
        assertTrue(out.all { it == 0 || it == 255 })
        assertEquals(0, out[20 * w + 33])
        assertEquals(255, out[20 * w + 5])
    }

    @Test
    fun closing_withSmallKernel_keepsNeighbouringDigitsApart() {
        // Two strokes 6 px apart; a radius of 2 must not bridge them.
        val v = IntArray(w * h) { i -> if ((i % w) in 20..22 || (i % w) in 29..31) 255 else 0 }
        val closed = EmbossFilters.erode(EmbossFilters.dilate(v, w, h, 2, 2), w, h, 2, 2)
        assertEquals(0, closed[20 * w + 26])
        assertEquals(255, closed[20 * w + 21])
    }

    @Test
    fun invert_isExactOpposite() {
        val gray = reliefBar()
        val a = EmbossFilters.apply(EmbossFilter.CLAHE, gray, w, h, 24f)
        val b = EmbossFilters.apply(EmbossFilter.CLAHE, gray, w, h, 24f, invert = true)
        assertTrue(a.indices.all { a[it] + b[it] == 255 })
    }

    @Test
    fun flatNoise_staysWhite_inFeatureImages() {
        val noise = IntArray(w * h) { 120 + (it * 7 % 5) }
        val out = EmbossFilters.apply(EmbossFilter.TOP_BLACK_HAT, noise, w, h, 24f)
        assertTrue(out.count { it < 200 } < out.size / 50)
    }
}
