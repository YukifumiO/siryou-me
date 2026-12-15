package com.mimamoruca.cardscan.mlkit

import com.mimamoruca.cardscan.core.CardScanConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/** Quality check, focus decisions, stable band and new settings. Synthetic images only, no card data. */
class FrameQualityTest {

    private val w = 64
    private val h = 40

    /** Sharp vertical stripes ("printed digits"). */
    private fun sharp(level: Int = 128, amplitude: Int = 80) = IntArray(w * h) { i -> if ((i % w / 3) % 2 == 0) level - amplitude else level + amplitude }

    /** The same stripes, smoothed (out of focus). */
    private fun blurred(): IntArray {
        val s = sharp()
        return IntArray(w * h) { i ->
            val x = i % w
            val row = i - x
            (-3..3).map { s[row + (x + it).coerceIn(0, w - 1)] }.average().toInt()
        }
    }

    @Test
    fun laplacianVariance_isHigherForSharpImages() {
        assertTrue(QualityMath.laplacianVariance(sharp(), w, h) > 10 * QualityMath.laplacianVariance(blurred(), w, h))
    }

    private class Clock(var now: Long = 0) : () -> Long {
        override fun invoke() = now
    }

    @Test
    fun gate_waitsForWarmUp_thenRejectsBlurRelativeToRecentSharpness() {
        val clock = Clock()
        val gate = FrameQualityGate(QualitySettings(enabled = true, maxMotion = 999f, cardChangeMotion = 999f), clock)
        assertEquals(QualityReject.WARM_UP, gate.evaluate(sharp(), w, h).reject)
        clock.now = 500
        assertNull(gate.evaluate(sharp(), w, h).reject)
        clock.now = 600
        val blur = gate.evaluate(blurred(), w, h)
        assertEquals(QualityReject.BLUR, blur.reject)
        assertFalse(blur.accepted)
    }

    @Test
    fun gate_rejectsDarkBrightGlareAndMotion() {
        val clock = Clock(1_000)
        val settings = QualitySettings(enabled = true, warmUpMs = 0, minSharpness = 0f, minSharpnessRatio = 0f, cardChangeMotion = 999f)
        assertEquals(QualityReject.TOO_DARK, FrameQualityGate(settings, clock).evaluate(sharp(level = 25, amplitude = 5), w, h).reject)
        assertEquals(QualityReject.TOO_BRIGHT, FrameQualityGate(settings, clock).evaluate(sharp(level = 240, amplitude = 5), w, h).reject)
        val glare = IntArray(w * h) { i -> if (i % 4 == 0) 255 else 120 + (i % 3) * 20 }
        assertEquals(QualityReject.GLARE, FrameQualityGate(settings, clock).evaluate(glare, w, h).reject)
        val moving = FrameQualityGate(settings, clock)
        moving.evaluate(sharp(), w, h)
        assertEquals(QualityReject.MOTION, moving.evaluate(sharp(level = 160), w, h).reject)
    }

    @Test
    fun gate_neverWaitsForever_andDetectsCardChange() {
        val clock = Clock(1_000)
        val gate = FrameQualityGate(QualitySettings(enabled = true, warmUpMs = 0, maxWaitMs = 1_500, minSharpness = 1e9f), clock)
        assertFalse(gate.evaluate(sharp(), w, h).accepted) // first bad frame: wait
        clock.now = 2_600
        val forced = gate.evaluate(sharp(), w, h)
        assertTrue(forced.forced)
        assertTrue(forced.accepted)

        val change = FrameQualityGate(QualitySettings(enabled = true, warmUpMs = 0, cardChangeMotion = 45f, cardChangeFrames = 2), clock)
        change.evaluate(sharp(level = 60, amplitude = 10), w, h)
        assertFalse(change.evaluate(sharp(level = 190, amplitude = 10), w, h).cardChanged) // 1st big change
        assertTrue(change.evaluate(sharp(level = 60, amplitude = 10), w, h).cardChanged) // 2nd in a row
        assertFalse(change.evaluate(sharp(level = 190, amplitude = 10), w, h).cardChanged) // reported once
    }

    @Test
    fun sampleGray_readsRgbaRowsWithPadding() {
        val width = 8
        val height = 4
        val rowStride = width * 4 + 16 // padded rows
        val buffer = ByteBuffer.allocate(rowStride * height)
        for (y in 0 until height) for (x in 0 until width) {
            val v = (x * 30).toByte()
            val i = y * rowStride + x * 4
            buffer.put(i, v); buffer.put(i + 1, v); buffer.put(i + 2, v); buffer.put(i + 3, 255.toByte())
        }
        val (gray, gw, gh) = QualityMath.sampleGray(buffer, rowStride, 4, IntRect(2, 1, 4, 2), longSide = 64)
        assertEquals(4, gw)
        assertEquals(2, gh)
        assertEquals(listOf(60, 90, 120, 150), gray.take(4))
    }

    // ---- Focus ----

    @Test
    fun focusPolicy_refocusesAfterBlurredFrames_notEveryFrame() {
        val policy = FocusPolicy(refocusAfterBlurredFrames = 5, minRefocusIntervalMs = 2_500, tooCloseAfterMs = 1_500)
        policy.onFocusRequested(0)
        assertFalse((1..10).any { policy.onFrame(it * 100L, blurred = true, cardChanged = false, atNearLimit = false) })
        assertTrue(policy.onFrame(2_600, blurred = true, cardChanged = false, atNearLimit = false))
        policy.onFocusRequested(2_600)
        assertFalse(policy.onFrame(2_700, blurred = false, cardChanged = true, atNearLimit = false)) // too soon
        assertTrue(policy.onFrame(5_200, blurred = false, cardChanged = true, atNearLimit = false))
    }

    @Test
    fun focusPolicy_tooCloseOnlyWhenBlurredAtTheNearLimitForAWhile() {
        val policy = FocusPolicy(tooCloseAfterMs = 1_500)
        policy.onFrame(0, blurred = true, cardChanged = false, atNearLimit = true)
        assertFalse(policy.tooClose)
        policy.onFrame(1_600, blurred = true, cardChanged = false, atNearLimit = true)
        assertTrue(policy.tooClose)
        policy.onFrame(1_700, blurred = false, cardChanged = false, atNearLimit = true)
        assertFalse(policy.tooClose)
    }

    // ---- Stable band ----

    private val guide = FloatBox(100f, 100f, 900f, 604f)
    private fun numberRow(cy: Float = 420f) = FloatBox(160f, cy - 20f, 840f, cy + 20f)

    @Test
    fun stableRoi_switchesToBandOnlyAfterThreeWholeRowsAtTheSamePlace() {
        val roi = StableNumberRoi()
        roi.onFrame(numberRow(), wholeNumber = true, guide = guide, now = 0, lastProgressAt = 0, cardChanged = false)
        roi.onFrame(FloatBox(160f, 400f, 400f, 440f), wholeNumber = false, guide = guide, now = 0, lastProgressAt = 0, cardChanged = false)
        roi.onFrame(numberRow(), wholeNumber = true, guide = guide, now = 0, lastProgressAt = 0, cardChanged = false)
        assertEquals(StableNumberRoi.Mode.FIXED, roi.mode) // a partial row does not count
        roi.onFrame(numberRow(422f), wholeNumber = true, guide = guide, now = 0, lastProgressAt = 0, cardChanged = false)
        assertEquals(StableNumberRoi.Mode.BAND, roi.mode)
        val band = roi.band!!
        assertEquals(guide.left, band.left, 0f) // full guide width, never a few digits
        assertEquals(guide.right, band.right, 0f)
        assertTrue(band.top <= 380f && band.bottom >= 460f)
    }

    private fun lockedRoi(): StableNumberRoi = StableNumberRoi().also { roi ->
        repeat(3) { roi.onFrame(numberRow(), wholeNumber = true, guide = guide, now = 0, lastProgressAt = 0, cardChanged = false) }
    }

    @Test
    fun stableRoi_goesBackToTheGuide() {
        val misses = lockedRoi()
        repeat(3) { misses.onFrame(null, false, guide, 100, 100, false) }
        assertEquals("MISSES", misses.lastResetReason)

        val moved = lockedRoi()
        moved.onFrame(numberRow(480f), true, guide, 100, 100, false)
        assertEquals("MOVED", moved.lastResetReason)

        val stalled = lockedRoi()
        stalled.onFrame(numberRow(), true, guide, 5_000, 0, false)
        assertEquals("STALLED", stalled.lastResetReason)

        val changed = lockedRoi()
        changed.onFrame(numberRow(), true, guide, 100, 100, cardChanged = true)
        assertEquals("CARD_CHANGED", changed.lastResetReason)
        assertEquals(StableNumberRoi.Mode.FIXED, changed.mode)
        assertNull(changed.band)
    }

    // ---- Settings ----

    @Test
    fun productionDefaults_areUnchanged_andRecommendedIsOnlyForDebug() {
        val d = MlKitScanSettings.DEFAULT
        assertEquals(AnalysisResolution.DEFAULT, d.analysisResolution)
        assertEquals(AnalysisRegion.GUIDE_BAND, d.region)
        assertEquals(NumberReading.GROUP_VOTE, d.numberReading)
        assertEquals(Preprocessing.CONFIG, d.preprocessing)
        assertFalse(d.focusControl)
        assertFalse(d.quality.enabled)
        assertFalse(d.keepNumberLayout)
        assertFalse(d.cardChangeReset)
        assertNull(d.voteWindowFrames)
        assertTrue(d.flagSecure)

        val r = MlKitScanSettings.RECOMMENDED
        assertEquals(AnalysisResolution.HD_4_3, r.analysisResolution)
        assertEquals(AnalysisRegion.GUIDE_ONLY, r.region)
        assertEquals(NumberReading.FULL_FIRST, r.numberReading)
        assertEquals(Preprocessing.ON_FAILURE, r.preprocessing)
        assertTrue(r.focusControl && r.quality.enabled && r.keepNumberLayout && r.cardChangeReset)
        assertTrue(r.flagSecure)
        assertTrue(r.applyTo(CardScanConfig()).keepNumberLayout)
    }

    @Test
    fun preprocessOnFailure_usesPlainFramesUntilReadingStalls() {
        val s = MlKitScanSettings.RECOMMENDED
        val config = s.applyTo(CardScanConfig())
        assertTrue((0L..5L).none { s.preprocessesFrame(it, config, stalled = false) })
        assertEquals(listOf(false, true, false, true), (0L..3L).map { s.preprocessesFrame(it, config, stalled = true) })
    }

    @Test
    fun recommendedProcessor_confirmsWholeNumberInTwoFrames_andForgetsItOnCardChange() {
        val processor = CardFrameProcessor(CardScanConfig(), NumberReading.FULL_FIRST, fullNumberFrames = 2)
        fun row(vararg t: String): NumberRow {
            var x = 160f
            val boxes = t.map { token -> FloatBox(x, 400f, x + token.length * 30f, 440f).also { x += token.length * 30f + 30f } }
            return NumberRow(t.toList(), FloatBox(boxes.first().left, 400f, boxes.last().right, 440f), boxes)
        }
        val card = FloatBox(100f, 100f, 900f, 604f)
        val first = processor.process("4111 1111 1111 1111", listOf(row("4111", "1111", "1111", "1111")), card)
        assertNull(first.card) // one frame never confirms
        assertTrue(first.progressed)
        assertTrue(first.wholeNumberRow)
        processor.reset("CARD_CHANGED")
        assertNull(processor.process("4111 1111 1111 1111", listOf(row("4111", "1111", "1111", "1111")), card).card)
        val second = processor.process("4111 1111 1111 1111", listOf(row("4111", "1111", "1111", "1111")), card)
        assertEquals("4111111111111111", second.card?.number)
        assertEquals("FULL", second.diagnostics.confirmedBy)
        assertNotNull(second.diagnostics.fullNumber)
    }
}
