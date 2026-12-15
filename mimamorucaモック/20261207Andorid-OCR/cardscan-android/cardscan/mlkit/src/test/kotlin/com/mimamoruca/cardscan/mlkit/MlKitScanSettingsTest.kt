package com.mimamoruca.cardscan.mlkit

import com.mimamoruca.cardscan.core.CardScanConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MlKitScanSettingsTest {

    @Test
    fun defaultSettings_areTheNewProductionBehaviour() {
        val base = CardScanConfig()
        assertEquals(base, MlKitScanSettings.DEFAULT.applyTo(base))
        assertTrue(MlKitScanSettings.DEFAULT.flagSecure)
        assertEquals(AnalysisResolution.DEFAULT, MlKitScanSettings.DEFAULT.analysisResolution)
        assertEquals(AnalysisRegion.GUIDE_BAND, MlKitScanSettings.DEFAULT.region)
        assertEquals(NumberReading.GROUP_VOTE, MlKitScanSettings.DEFAULT.numberReading)
        assertTrue(MlKitScanSettings.DEFAULT.usesCrop)
    }

    @Test
    fun requiredFramesOverride_appliesToVotesAndConsecutiveFrames() {
        val applied = MlKitScanSettings(requiredFrames = RequiredFrames.ONE).applyTo(CardScanConfig())
        assertEquals(1, applied.requiredConsecutiveMatches)
        assertEquals(1, applied.requiredGroupVotes)
    }

    @Test
    fun fillCenter_mapsImageToViewAndBack() {
        // 480x640 upright image shown on a 1080x2400 view: scale by height (2400/640 = 3.75),
        // width 480*3.75 = 1800 → 360px cropped on each side.
        val mapping = FillCenterMapping(480f, 640f, 1080f, 2400f)
        assertEquals(3.75f, mapping.scale, 0.0001f)
        val view = mapping.imageToView(FloatBox(96f, 0f, 384f, 640f))
        assertEquals(0f, view.left, 0.01f)
        assertEquals(1080f, view.right, 0.01f)
        assertEquals(0f, view.top, 0.01f)
        assertEquals(2400f, view.bottom, 0.01f)
        val back = mapping.viewToImage(view)
        assertEquals(96f, back.left, 0.01f)
        assertEquals(384f, back.right, 0.01f)
    }

    @Test
    fun guideRegion_isMappedIntoImageWithMarginAndClamped() {
        val geometry = GuideGeometry(
            viewWidth = 1080f,
            viewHeight = 2400f,
            guide = FloatBox(60f, 860f, 1020f, 1465f),
        )
        val region = geometry.guideRegionInImage(480, 640, margin = 0f)
        assertNotNull(region)
        region!!
        assertEquals(112f, region.left, 0.5f)
        assertEquals(368f, region.right, 0.5f)
        assertEquals(229.33f, region.top, 0.5f)
        assertEquals(390.67f, region.bottom, 0.5f)

        val wide = GuideGeometry(1080f, 2400f, FloatBox(-500f, 0f, 2000f, 2400f)).guideRegionInImage(480, 640)!!
        assertEquals(0f, wide.left, 0.01f)
        assertEquals(480f, wide.right, 0.01f)
    }

    @Test
    fun guideRegion_isNullBeforeLayout() {
        assertNull(GuideGeometry(0f, 0f, FloatBox(0f, 0f, 0f, 0f)).guideRegionInImage(480, 640))
    }

    @Test
    fun bandTracker_narrowsToNumberRowAndFallsBackAfterMisses() {
        val tracker = NumberBandTracker(maxMisses = 2)
        val guide = FloatBox(20f, 200f, 460f, 480f)
        tracker.onNumberRow(FloatBox(40f, 340f, 440f, 370f), guide)
        val band = tracker.band!!
        assertEquals(20f, band.left, 0.01f)
        assertEquals(460f, band.right, 0.01f)
        assertEquals(310f, band.top, 0.01f) // one row height above the number
        assertEquals(480f, band.bottom, 0.01f) // down to the guide bottom (expiry, name)
        tracker.onMiss()
        assertNotNull(tracker.band)
        tracker.onMiss()
        assertNull(tracker.band)
    }

    @Test
    fun rowBuilder_joinsGroupsFromSeparateLinesIntoOneRowLeftToRight() {
        fun word(text: String, left: Float, top: Float) = OcrWord(text, FloatBox(left, top, left + 80f, top + 30f))
        val rows = NumberRowBuilder.build(
            listOf(
                word("1111", 300f, 102f), // ML Kit returned the groups out of order / as separate lines
                word("4111", 20f, 100f),
                word("1111", 400f, 98f),
                word("1111", 120f, 101f),
                word("VALID", 20f, 160f), // not digits: dropped
                word("12/28", 120f, 160f), // not digits: dropped
                word("TARO", 20f, 220f),
            ),
        )
        assertEquals(1, rows.size)
        assertEquals(listOf("4111", "1111", "1111", "1111"), rows[0].tokens)
    }

    @Test
    fun frameProcessor_groupVote_confirmsWithExpiryAndLatestNameWithoutWaitingForName() {
        val processor = CardFrameProcessor(CardScanConfig(), NumberReading.GROUP_VOTE)
        val row = NumberRow(listOf("4111", "1111", "1111", "1111"), FloatBox(0f, 0f, 400f, 30f))
        val first = processor.process("4111 1111 1111 1111\nVALID THRU 12/28\nTARO YAMADA", listOf(row))
        assertNull(first.card)
        assertNotNull(first.numberRowBox)
        assertNull(processor.process("4111 1111 1111 1111", listOf(row)).card) // 2 votes are not enough
        val third = processor.process("4111 1111 1111 1111\nHANAKO YAMADA", listOf(row))
        val card = third.card!!
        assertEquals("4111111111111111", card.number)
        assertEquals(12, card.expiryDate?.month)
        assertEquals("HANAKO YAMADA", card.cardholderName) // latest read; may be wrong, fixed on the confirmation screen
    }

    @Test
    fun frameProcessor_groupVote_startsOverOnImplausibleNumber() {
        val processor = CardFrameProcessor(CardScanConfig(), NumberReading.GROUP_VOTE)
        val bad = NumberRow(listOf("4111", "1111", "1111", "1112"), FloatBox(0f, 0f, 400f, 30f))
        processor.process("", listOf(bad))
        processor.process("", listOf(bad))
        val rejected = processor.process("", listOf(bad))
        assertNull(rejected.card)
        assertEquals(1, rejected.diagnostics.groupProgress?.retries)
        assertNotNull(rejected.diagnostics.lastReject)
    }

    @Test
    fun frameProcessor_partialRowsVoteByTheirPositionOnTheCard() {
        val processor = CardFrameProcessor(CardScanConfig(), NumberReading.GROUP_VOTE)
        val card = FloatBox(100f, 50f, 1100f, 680f) // 1000 px wide
        // Centres from CardNumberGroupVoter.slotCenters(4-4-4-4) ≈ 0.18, 0.40, 0.60, 0.82 of the card width
        fun token(x: Float) = FloatBox(100f + 1000f * x - 60f, 400f, 100f + 1000f * x + 60f, 440f)
        val front = NumberRow(listOf("5555", "5555"), FloatBox(220f, 400f, 560f, 440f), listOf(token(0.18f), token(0.40f)))
        val back = NumberRow(listOf("5555", "4444"), FloatBox(640f, 400f, 980f, 440f), listOf(token(0.60f), token(0.82f)))
        repeat(2) {
            assertNull(processor.process("", listOf(front), card).card)
            assertNull(processor.process("", listOf(back), card).card)
        }
        assertNull(processor.process("", listOf(front), card).card)
        assertEquals("5555555555554444", processor.process("", listOf(back), card).card?.number)
    }

    @Test
    fun frameProcessor_partialRowsWithoutCardPosition_doNotVote() {
        val processor = CardFrameProcessor(CardScanConfig(requiredGroupVotes = 1), NumberReading.GROUP_VOTE)
        val front = NumberRow(listOf("5555", "5555"), FloatBox(0f, 0f, 100f, 10f), listOf(FloatBox(0f, 0f, 40f, 10f), FloatBox(60f, 0f, 100f, 10f)))
        val outcome = processor.process("", listOf(front), card = null)
        assertNull(outcome.numberRowBox)
    }

    @Test
    fun framesAlternateBetweenPlainImageAndPreprocessedBand() {
        val config = CardScanConfig()
        val settings = MlKitScanSettings.DEFAULT
        assertEquals(listOf(false, true, false, true), (0L..3L).map { settings.preprocessesFrame(it, config) })
        // Turned off in the config, or analysing the whole frame (the earlier method): never preprocessed
        assertTrue((0L..3L).none { settings.preprocessesFrame(it, config.copy(bandPreprocessingEnabled = false)) })
        assertTrue((0L..3L).none { settings.copy(region = AnalysisRegion.FULL_FRAME).preprocessesFrame(it, config) })
        // Debug switches
        val only = settings.copy(preprocessing = Preprocessing.ONLY)
        assertTrue((0L..3L).all { only.preprocessesFrame(it, only.applyTo(config)) })
        val off = settings.copy(preprocessing = Preprocessing.OFF)
        assertTrue((0L..3L).none { off.preprocessesFrame(it, off.applyTo(config)) })
    }

    @Test
    fun numberStrip_usesConfiguredBandUntilTheNumberIsFound_thenTheRow() {
        val config = CardScanConfig()
        val card = FloatBox(0f, 0f, 1000f, 600f)
        val tracker = NumberBandTracker()
        val band = tracker.numberStrip(card, config)!!
        // 55–70% of the card height, plus a quarter of the band height above and below
        assertEquals(330f - 22.5f, band.top, 0.5f)
        assertEquals(420f + 22.5f, band.bottom, 0.5f)

        val row = FloatBox(100f, 300f, 900f, 340f)
        tracker.onNumberRow(row, card)
        val strip = tracker.numberStrip(card, config)!!
        assertEquals(300f - 24f, strip.top, 0.5f)
        assertEquals(340f + 24f, strip.bottom, 0.5f)
        assertEquals(0f, strip.left, 0f)
        assertEquals(1000f, strip.right, 0f)

        repeat(NumberBandTracker.DEFAULT_MAX_MISSES) { tracker.onMiss() }
        assertNull(tracker.numberRow)
        assertNull(tracker.numberStrip(null, config))
    }
}
