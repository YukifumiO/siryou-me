package com.mimamoruca.cardscan.mlkit

import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import com.mimamoruca.cardscan.core.CardScanConfig
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Preprocessing of the number band (docs/指示文_Android.md「前処理」).
 * The images are synthetic: low-contrast "digits" on a patterned background, no card data.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class CardImagePreprocessorTest {

    private val config = CardScanConfig()

    // ---- Band position ----

    @Test
    fun numberBand_isTheConfiguredPartOfTheCard() {
        val card = FloatBox(100f, 50f, 1100f, 680f) // 1000 × 630
        val band = CardImagePreprocessor.numberBand(card, config)
        assertEquals(100f, band.left, 0f)
        assertEquals(1100f, band.right, 0f)
        assertEquals(50f + 630f * 0.55f, band.top, 0.01f)
        assertEquals(50f + 630f * 0.70f, band.bottom, 0.01f)

        val custom = CardImagePreprocessor.numberBand(card, config.copy(numberBandTopFraction = 0.4f, numberBandBottomFraction = 0.5f))
        assertEquals(50f + 630f * 0.4f, custom.top, 0.01f)
        assertEquals(50f + 630f * 0.5f, custom.bottom, 0.01f)
    }

    // ---- Pixel functions (pure Kotlin) ----

    /** Background with a vertical gradient (a "pattern"), digits only 10 levels darker. */
    private fun lowContrastBand(width: Int, height: Int): IntArray = IntArray(width * height) { i ->
        val x = i % width
        val y = i / width
        val background = 110 + y * 60 / height
        val isDigitStroke = (x / 6) % 3 == 0 && y in height / 4 until height * 3 / 4
        if (isDigitStroke) background - 10 else background
    }

    @Test
    fun localContrast_keepsSize_andDoesNotModifyInput() {
        val gray = lowContrastBand(120, 40)
        val copy = gray.copyOf()
        val out = CardImagePreprocessor.enhanceLocalContrast(gray, 120, 40, strength = 1f)
        assertEquals(gray.size, out.size)
        assertArrayEquals(copy, gray)
        assertTrue(out.all { it in 0..255 })
    }

    @Test
    fun localContrast_makesFaintDigitsStandOutFromThePattern() {
        val width = 120
        val height = 40
        val gray = lowContrastBand(width, height)
        val out = CardImagePreprocessor.enhanceLocalContrast(gray, width, height, strength = 1f)
        val y = height / 2
        val stroke = out[y * width + 36] // x / 6 = 6 -> stroke
        val gap = out[y * width + 42] // x / 6 = 7 -> background
        assertTrue("before: 10 levels apart", gray[y * width + 42] - gray[y * width + 36] == 10)
        assertTrue("after: stroke ${stroke}, gap ${gap}", gap - stroke >= 40)
    }

    @Test
    fun localContrast_doesNotAmplifyAFlatArea() {
        val flat = IntArray(60 * 20) { 140 + (it % 2) } // ±1 sensor noise
        val out = CardImagePreprocessor.enhanceLocalContrast(flat, 60, 20, strength = 1f)
        assertTrue(out.max() - out.min() <= 20)
    }

    @Test
    fun strengthZero_isGrayOnly() {
        val gray = lowContrastBand(30, 10)
        assertArrayEquals(gray, CardImagePreprocessor.enhanceLocalContrast(gray, 30, 10, strength = 0f))
    }

    @Test
    fun toGray_usesLuminance() {
        val pixels = intArrayOf(0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0xFFFF0000.toInt())
        assertArrayEquals(intArrayOf(255, 0, 76), CardImagePreprocessor.toGray(pixels))
    }

    @Test
    fun upscale_onlyWhenTheBandIsLow() {
        assertEquals(2, CardImagePreprocessor.upscaleFactor(60, config))
        assertEquals(1, CardImagePreprocessor.upscaleFactor(config.upscaleBandBelowHeightPx, config))
        assertEquals(1, CardImagePreprocessor.upscaleFactor(60, config.copy(upscaleBandBelowHeightPx = 0)))
    }

    // ---- Bitmap → Bitmap ----

    private fun bitmapOf(width: Int, height: Int): Bitmap {
        val gray = lowContrastBand(width, height)
        val argb = IntArray(gray.size) { i -> (0xFF shl 24) or (gray[i] shl 16) or (gray[i] shl 8) or gray[i] }
        return Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun pixelsOf(bitmap: Bitmap): IntArray =
        IntArray(bitmap.width * bitmap.height).also { bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height) }

    @Test
    fun preprocess_tallBand_keepsSize_andLeavesInputUntouched() {
        val input = bitmapOf(300, 120)
        val before = pixelsOf(input)
        val out = CardImagePreprocessor.preprocess(input, config)
        assertNotSame(input, out)
        assertEquals(300, out.width)
        assertEquals(120, out.height)
        assertFalse(input.isRecycled)
        assertArrayEquals(before, pixelsOf(input))
        // Gray: R = G = B
        val p = pixelsOf(out)[60 * 300 + 36]
        assertEquals((p shr 16) and 0xFF, p and 0xFF)
    }

    @Test
    fun preprocess_lowBand_isEnlargedTwice() {
        val input = bitmapOf(200, 40)
        val out = CardImagePreprocessor.preprocess(input, config)
        assertEquals(400, out.width)
        assertEquals(80, out.height)
    }

    @Test
    fun preprocess_writesNoFiles() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        fun listing(): List<String> = listOf(context.filesDir, context.cacheDir, context.codeCacheDir)
            .flatMap { dir -> dir.walkTopDown().filter(File::isFile).map { it.path }.toList() }
        val before = listing()
        CardImagePreprocessor.preprocess(bitmapOf(200, 40), config)
        assertEquals(before, listing())
    }

    // ---- Relief filter (embossed silver digits) ----

    /**
     * Embossed "strokes" with the same brightness as the card inside: only a bright edge (light side)
     * and a dark edge (shadow side) show the digit. [background] is the card colour.
     */
    private fun embossedBand(width: Int, height: Int, background: Int): IntArray = IntArray(width * height) { i ->
        val x = i % width
        val y = i / width
        val inRow = y in height / 4 until height * 3 / 4
        val pos = x % 24 // a stroke 8 px wide every 24 px
        when {
            !inRow -> background
            pos in 4..5 -> (background + 50).coerceAtMost(255)
            pos in 10..11 -> (background - 50).coerceAtLeast(0)
            else -> background
        }
    }

    private fun mean(values: IntArray, width: Int, xs: IntRange, ys: IntRange): Double =
        ys.flatMap { y -> xs.map { x -> values[y * width + x] } }.average()

    @Test
    fun relief_fillsEmbossedStrokesDark_onAnyCardColour() {
        val width = 120
        val height = 48
        for (background in listOf(40, 128, 215)) {
            val gray = embossedBand(width, height, background)
            val copy = gray.copyOf()
            val out = CardImagePreprocessor.reliefToStrokes(gray, width, height)
            assertArrayEquals(copy, gray)
            assertEquals(gray.size, out.size)
            // Inside the stroke (same colour as the card in the input) becomes dark ...
            val inside = mean(out, width, 7..8, 20..27)
            // ... the card between strokes and above the row stays light.
            val between = mean(out, width, 17..20, 20..27)
            val above = mean(out, width, 30..90, 0..6)
            assertTrue("bg=$background inside=$inside", inside < 80)
            assertTrue("bg=$background between=$between", between > 170)
            assertTrue("bg=$background above=$above", above > 200)
        }
    }

    @Test
    fun relief_flatBand_staysWhite() {
        val out = CardImagePreprocessor.reliefToStrokes(IntArray(60 * 30) { 120 + (it % 3) }, 60, 30)
        assertTrue(out.all { it > 200 })
    }

    @Test
    fun preprocess_relief_keepsSizeRules() {
        val source = Bitmap.createBitmap(200, 40, Bitmap.Config.ARGB_8888)
        val out = CardImagePreprocessor.preprocess(source, config, EmbossFilter.RELIEF)
        assertNotSame(source, out)
        assertEquals(400, out.width)
        assertEquals(80, out.height)
    }
}
