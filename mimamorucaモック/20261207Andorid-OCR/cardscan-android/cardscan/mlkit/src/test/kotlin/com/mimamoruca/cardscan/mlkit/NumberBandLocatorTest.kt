package com.mimamoruca.cardscan.mlkit

import com.mimamoruca.cardscan.core.CardScanConfig
import com.mimamoruca.cardscan.mlkit.NumberBandLocator.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [NumberBandLocator] with made-up boxes in guide coordinates (0..1), one list per stage-1 frame,
 * 10 frames per second. Only the public test number 4111 1111 1111 1111 is used.
 */
class NumberBandLocatorTest {

    private val settings = LocatorSettings()

    private fun box(text: String, left: Float, right: Float, centerY: Float, height: Float) =
        OcrWord(text, FloatBox(left, centerY - height / 2f, right, centerY + height / 2f))

    /** Groups of the number at the ISO 7811 position (centre 60 %, 8 % high); [groups] = which of the 4 were boxed. */
    private fun numberRow(groups: List<Int> = listOf(0, 1, 2, 3), text: String = "4111", centerY: Float = 0.60f) =
        groups.map { g ->
            val center = listOf(0.18f, 0.40f, 0.60f, 0.82f)[g]
            box(text, center - 0.085f, center + 0.085f, centerY, 0.08f)
        }

    private val expiryRow = listOf(
        box("VALID", 0.08f, 0.20f, 0.74f, 0.05f),
        box("THRU", 0.22f, 0.32f, 0.74f, 0.05f),
        box("12/28", 0.42f, 0.55f, 0.74f, 0.05f),
    )

    private val nameRow = listOf(
        box("TARO", 0.08f, 0.25f, 0.88f, 0.06f),
        box("YAMADA", 0.28f, 0.50f, 0.88f, 0.06f),
    )

    /** Feeds [frames] at 100 ms intervals starting at [startMs]; returns the time after the last frame. */
    private fun NumberBandLocator.feed(frames: List<List<OcrWord>>, startMs: Long = 0L): Long {
        var t = startMs
        frames.forEach { words ->
            onSearchFrame(words, t)
            t += 100
        }
        return t
    }

    @Test
    fun locks_whenTheNumberRowIsBoxedOnlyEveryOtherFrame_andStaysLockedThroughEmptyFrames() {
        val locator = NumberBandLocator(settings)
        // Number boxed in frames 0, 2, 4, 6 (4–5 out of 10, as seen on silver embossed cards); other frames see only the name.
        val frames = (0 until 8).map { i -> if (i % 2 == 0) numberRow() + nameRow else nameRow }
        var t = locator.feed(frames)
        val locked = locator.snapshot()
        assertEquals(State.LOCKED, locked.state)
        assertTrue("locks in about a second", locked.secondsToLock!! <= 1.0f)
        assertTrue(0.60f in locked.band!!)

        // No boxes at all for 2 s: the lock is kept (the current tracker would fall back after 6 frames).
        t = locator.feed(List(20) { emptyList() }, t)
        assertEquals(State.LOCKED, locator.snapshot().state)
        assertEquals(0.60f, locator.snapshot().band!!.center, 0.01f)

        // Once votes come in, long stretches without boxes still do not release it.
        locator.onVote()
        locator.feed(List(50) { emptyList() }, t)
        assertEquals(State.LOCKED, locator.snapshot().state)
        assertEquals(0, locator.snapshot().unlocks)
    }

    @Test
    fun doesNotLockOnTheExpiryRow_evenWhenItIsBoxedEveryFrame() {
        val locator = NumberBandLocator(settings)
        locator.feed(List(30) { expiryRow + nameRow })
        val snap = locator.snapshot()
        assertNotEquals(State.LOCKED, snap.state)
        assertEquals(State.PROVISIONAL, snap.state) // after 2 s: the fixed embossing position, not the expiry row

        // With the number boxed now and then as well, the number row is chosen.
        val mixed = NumberBandLocator(settings)
        mixed.feed((0 until 12).map { i -> if (i % 3 == 0) numberRow() + expiryRow + nameRow else expiryRow + nameRow })
        val chosen = mixed.snapshot()
        assertEquals(State.LOCKED, chosen.state)
        assertTrue(0.60f in chosen.band!!)
        assertFalse(0.74f in chosen.band!!)
    }

    @Test
    fun twoClustersOnly_stillLock_andTheBandIsTheFullGuideWidth() {
        val locator = NumberBandLocator(settings)
        locator.feed(List(6) { numberRow(groups = listOf(0, 1)) + nameRow })
        val snap = locator.snapshot()
        assertEquals(State.LOCKED, snap.state)

        val guide = FloatBox(100f, 200f, 1100f, 830f)
        val guideWithMargin = FloatBox(20f, 150f, 1180f, 880f)
        val region = TwoStageFramePlanner.bandRegion(snap.band!!, guide, guideWithMargin)
        assertEquals(guideWithMargin.left, region.left, 0f)
        assertEquals(guideWithMargin.right, region.right, 0f)
        // 60 % down the guide, digits 8 % high plus 30 % of that above and below.
        assertEquals(200f + 630f * (0.60f - 0.04f - 0.024f), region.top, 1f)
        assertEquals(200f + 630f * (0.60f + 0.04f + 0.024f), region.bottom, 1f)
    }

    @Test
    fun noBoxes_givesTheProvisionalBandAfterTwoSeconds_thenLocksWhenTheNumberIsFound() {
        val locator = NumberBandLocator(settings)
        var t = locator.feed(List(20) { emptyList() }) // 0..1900 ms
        assertEquals(State.SEARCHING, locator.snapshot().state)
        assertNull(locator.snapshot().band)
        locator.tick(t) // 2000 ms
        val provisional = locator.snapshot()
        assertEquals(State.PROVISIONAL, provisional.state)
        assertEquals(0.50f, provisional.band!!.top, 0f)
        assertEquals(0.70f, provisional.band!!.bottom, 0f)

        t = locator.feed(List(4) { numberRow(text = "####", centerY = 0.57f) }, t) // text not readable: position is enough
        val locked = locator.snapshot()
        assertEquals(State.LOCKED, locked.state)
        assertEquals(0.57f, locked.band!!.center, 0.01f)
        assertTrue(t > 0)
    }

    @Test
    fun releasesTheLock_whenNoVoteCameInThreeSeconds() {
        val locator = NumberBandLocator(settings)
        val t = locator.feed(List(4) { numberRow() })
        val lockedAt = t - 100
        assertEquals(State.LOCKED, locator.snapshot().state)
        locator.tick(lockedAt + 2_900)
        assertEquals(State.LOCKED, locator.snapshot().state)
        locator.tick(lockedAt + 3_000)
        val released = locator.snapshot()
        assertEquals(State.SEARCHING, released.state)
        assertNull(released.band)
        assertEquals(1, released.unlocks)
    }

    @Test
    fun movesToAnotherRow_onlyAfterItClearlyScoresHigherTenTimesInARow() {
        val locator = NumberBandLocator(settings)
        // Lock on a weak row (2 groups, digits) first.
        var t = locator.feed(List(4) { numberRow(groups = listOf(0, 1, 2), text = "####", centerY = 0.40f) })
        locator.onVote()
        assertEquals(0.40f, locator.snapshot().band!!.center, 0.01f)
        // A clearly better row appears below: 9 frames are not enough, the 10th moves the lock.
        t = locator.feed(List(9) { numberRow(centerY = 0.62f) }, t)
        assertEquals(0.40f, locator.snapshot().band!!.center, 0.01f)
        locator.feed(List(1) { numberRow(centerY = 0.62f) }, t)
        assertEquals(0.62f, locator.snapshot().band!!.center, 0.01f)
        assertEquals(1, locator.snapshot().unlocks)
    }

    @Test
    fun clearWords_areNamesNotGarbledDigits() {
        assertTrue(NumberBandLocator.isClearWord("TARO"))
        assertTrue(NumberBandLocator.isClearWord("VALID"))
        assertFalse(NumberBandLocator.isClearWord("SIIO")) // embossed 5110 read as letters
        assertFalse(NumberBandLocator.isClearWord("4111"))
        assertFalse(NumberBandLocator.isClearWord("AB"))
    }

    @Test
    fun planner_searchesUntilABand_thenReadsTheBandAtFullResolutionWithSearchFramesInBetween() {
        val config = CardScanConfig()
        val settings = MlKitScanSettings(bandMethod = BandMethod.LOCATOR)
        assertTrue(settings.usesLocator)
        var now = 0L
        val locator = NumberBandLocator(settings.locator)
        val planner = TwoStageFramePlanner(settings, config, locator) { now }
        // 1280×960 frame shown upright as 960×1280 on a 1080×2400 screen.
        val geometry = GuideGeometry(1080f, 2400f, FloatBox(60f, 860f, 1020f, 1465f))

        val first = planner.plan(960, 1280, geometry)
        assertEquals(FrameStage.SEARCH, first.stage)
        assertEquals(0.5f, first.scale, 0.001f) // reduced to the 640×480 equivalent
        assertFalse(first.preprocess)

        locator.feed(List(4) { numberRow() })
        now = 500
        val plans = (0 until 8).map { planner.plan(960, 1280, geometry) }
        assertEquals(
            listOf(FrameStage.SEARCH, FrameStage.BAND, FrameStage.BAND, FrameStage.BAND),
            plans.take(4).map { it.stage },
        )
        val band = plans.filter { it.stage == FrameStage.BAND }
        assertTrue(band.all { it.scale >= 1f })
        // Band images alternate plain / preprocessed, as in the current method.
        assertEquals(listOf(false, true, false, true), band.take(4).map { it.preprocess })
        // The guide is about 323 px high in this frame: digits 8 % ≈ 26 px, enlarged to 32 px.
        assertEquals(32f / (0.08f * 322.67f), band.first().scale, 0.01f)
        assertEquals(32f, planner.lastBandCharHeightPx!!, 0.5f)

        // On a 640×480 frame the digits are half as high and are enlarged twice as much (the current method's input).
        planner.plan(480, 640, geometry) // stage-1 frame
        val small = planner.plan(480, 640, geometry)
        assertEquals(FrameStage.BAND, small.stage)
        assertEquals(2 * band.first().scale, small.scale, 0.02f)
        assertEquals(32f, planner.lastBandCharHeightPx!!, 0.5f)
    }

    @Test
    fun switchOff_keepsTheCurrentMethod() {
        val defaults = MlKitScanSettings.DEFAULT
        assertEquals(BandMethod.TRACKER, defaults.bandMethod)
        assertFalse(defaults.usesLocator)
        assertEquals(CardScanConfig(), defaults.applyTo(CardScanConfig()))
        // The earlier crop path is taken for every plan without a stage.
        assertNull(FramePlan(FloatBox(0f, 0f, 1f, 1f)).stage)
        assertEquals(1f, FramePlan(null).scale, 0f)
        // The whole frame (earlier method) never uses the locator, even when switched on.
        assertFalse(defaults.copy(bandMethod = BandMethod.LOCATOR, region = AnalysisRegion.FULL_FRAME).usesLocator)
    }

    @Test
    fun switchOff_frameProcessorReadsAsBefore() {
        // readDetails defaults to true: the same name and expiry as before for the current method.
        val processor = CardFrameProcessor(CardScanConfig(), NumberReading.GROUP_VOTE)
        val row = NumberRow(listOf("4111", "1111", "1111", "1111"), FloatBox(0f, 0f, 400f, 30f))
        repeat(2) { processor.process("4111 1111 1111 1111\nVALID THRU 12/28\nTARO YAMADA", listOf(row)) }
        val card = processor.process("4111 1111 1111 1111", listOf(row)).card!!
        assertEquals(12, card.expiryDate?.month)
        assertEquals("TARO YAMADA", card.cardholderName)

        // Band frames of the two-stage method do not read name / expiry.
        val bandOnly = CardFrameProcessor(CardScanConfig(), NumberReading.GROUP_VOTE)
        repeat(2) { bandOnly.process("4111 1111 1111 1111\nTARO YAMADA", listOf(row), readDetails = false) }
        val fromBand = bandOnly.process("4111 1111 1111 1111\nTARO YAMADA", listOf(row), readDetails = false).card
        assertNotNull(fromBand)
        assertNull(fromBand!!.cardholderName)
    }

    @Test
    fun uprightRectToRaw_matchesRotatingTheWholeFrame() {
        val rawW = 7
        val rawH = 5
        val raw = IntArray(rawW * rawH) { it }
        for (rotation in listOf(0, 90, 180, 270)) {
            val (uw, uh, upright) = rotate(raw, rawW, rawH, rotation)
            val crop = IntRect(1, 2, 3, 2).let { if (it.left + it.width > uw || it.top + it.height > uh) IntRect(0, 0, 2, 2) else it }
            val expected = cut(upright, uw, crop)
            val rawRect = uprightRectToRaw(crop, rotation, rawW, rawH)
            val (_, _, rotatedCut) = rotate(cut(raw, rawW, rawRect), rawRect.width, rawRect.height, rotation)
            assertEquals("rotation $rotation", expected.toList(), rotatedCut.toList())
        }
    }

    /** Clockwise rotation like Matrix.postRotate. Returns width, height, pixels. */
    private fun rotate(src: IntArray, w: Int, h: Int, rotation: Int): Triple<Int, Int, IntArray> = when (rotation) {
        0 -> Triple(w, h, src.copyOf())
        90 -> Triple(h, w, IntArray(w * h) { i -> val u = i % h; val v = i / h; src[(h - 1 - u) * w + v] })
        180 -> Triple(w, h, IntArray(w * h) { i -> src[w * h - 1 - i] })
        270 -> Triple(h, w, IntArray(w * h) { i -> val u = i % h; val v = i / h; src[u * w + (w - 1 - v)] })
        else -> error("rotation")
    }

    private fun cut(src: IntArray, w: Int, r: IntRect): IntArray =
        IntArray(r.width * r.height) { i -> src[(r.top + i / r.width) * w + r.left + i % r.width] }
}
