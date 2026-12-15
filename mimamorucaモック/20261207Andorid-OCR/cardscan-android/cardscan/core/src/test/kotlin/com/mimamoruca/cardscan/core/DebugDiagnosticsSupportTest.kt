package com.mimamoruca.cardscan.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the pieces added for on-device debugging (docs/指示文_Android_デバッグ.md, 3).
 * Only public test card numbers are used.
 */
class DebugDiagnosticsSupportTest {

    private val perLine = CardNumberExtractor(searchMode = CardNumberSearchMode.PER_LINE)
    private val acrossLines = CardNumberExtractor(searchMode = CardNumberSearchMode.ACROSS_LINES)

    // --- Number split over two lines (hypothesis H4) ---

    @Test
    fun perLine_cannotFindNumberSplitOverTwoLines_currentBehaviour() {
        assertNull(perLine.extract("4111 1111\n1111 1111"))
    }

    @Test
    fun acrossLines_findsNumberSplitOverTwoLines() {
        assertEquals("4111111111111111", acrossLines.extract("4111 1111\n1111 1111"))
        assertTrue(acrossLines.inspect("4111 1111\n1111 1111").usedAcrossLines)
    }

    @Test
    fun acrossLines_findsNumberSplitIntoFourLines() {
        assertEquals("4111111111111111", acrossLines.extract("4111\n1111\n1111\n1111"))
    }

    @Test
    fun acrossLines_findsNumberSplitOverLinesWithSurroundingNoise() {
        val text = "TEST CARD\n5555 5555\n5555 4444\nVALID THRU 12/28\nTARO YAMADA"
        assertEquals("5555555555554444", acrossLines.extract(text))
    }

    @Test
    fun acrossLines_prefersSingleLineResultWithoutJoining() {
        val text = "4111 1111 1111 1111\n12/28"
        assertEquals("4111111111111111", acrossLines.extract(text))
        assertFalse(acrossLines.inspect(text).usedAcrossLines)
    }

    @Test
    fun defaultConfig_usesPerLineSearch() {
        assertEquals(CardNumberSearchMode.PER_LINE, CardScanConfig().numberSearchMode)
        val parser = CardTextParser(CardScanConfig())
        assertNull(parser.parse("4111 1111\n1111 1111").cardNumber)
        val acrossParser = CardTextParser(CardScanConfig(numberSearchMode = CardNumberSearchMode.ACROSS_LINES))
        assertEquals("4111111111111111", acrossParser.parse("4111 1111\n1111 1111").cardNumber)
    }

    // --- Two Luhn-valid numbers on screen (hypothesis H9) ---

    @Test
    fun twoLuhnValidNumbers_areAmbiguousAndNotConfirmed() {
        val text = "4111 1111 1111 1111\n5555 5555 5555 4444"
        assertNull(perLine.extract(text))
        val inspection = perLine.inspect(text)
        assertEquals(2, inspection.luhnValidCount)
        assertTrue(inspection.isAmbiguous)

        val tracker = FrameConsensusTracker(requiredConsecutiveMatches = 3)
        val parser = CardTextParser()
        repeat(5) { assertNull(tracker.onFrame(parser.parse(text))) }
        assertEquals(0, tracker.currentStreak)
    }

    // --- Inspection counts ---

    @Test
    fun inspect_countsSpansLengthAndLuhn() {
        val text = "TEL 03 1234 5678\n4111 1111 1111 1112\n4111 1111 1111 1111"
        val inspection = perLine.inspect(text)
        assertEquals(3, inspection.digitSpanCount)
        assertEquals(2, inspection.lengthMatchedCount)
        assertEquals(1, inspection.luhnValidCount)
    }

    @Test
    fun inspect_blankText_isEmpty() {
        assertEquals(CardNumberInspection.EMPTY, perLine.inspect("   "))
    }

    @Test
    fun inspectionToString_containsNoDigitsOfCardNumber() {
        val inspection = perLine.inspect("4111 1111 1111 1111")
        assertFalse(inspection.toString().contains("4111"))
    }

    // --- Streak ---

    @Test
    fun tracker_reportsCurrentStreak() {
        val tracker = FrameConsensusTracker(requiredConsecutiveMatches = 3)
        val parser = CardTextParser()
        tracker.onFrame(parser.parse("4111 1111 1111 1111"))
        assertEquals(1, tracker.currentStreak)
        tracker.onFrame(parser.parse("4111 1111 1111 1111"))
        assertEquals(2, tracker.currentStreak)
    }

    // --- Masking of raw OCR text ---

    @Test
    fun masker_keepsOnlyLastFourDigitsOfLongRuns() {
        assertEquals("#### #### #### 1111", SensitiveTextMasker.maskDigits("4111 1111 1111 1111"))
        assertEquals("############1111", SensitiveTextMasker.maskDigits("4111111111111111"))
        assertEquals("####-######-#0005", SensitiveTextMasker.maskDigits("3782-822463-10005"))
    }

    @Test
    fun masker_leavesShortRunsAndLettersReadable() {
        assertEquals("VALID THRU 12/28", SensitiveTextMasker.maskDigits("VALID THRU 12/28"))
        assertEquals("TARO YAMADA", SensitiveTextMasker.maskDigits("TARO YAMADA"))
    }

    @Test
    fun masker_masksEachRunSeparately() {
        val masked = SensitiveTextMasker.maskDigits("4111 1111\n1111 1111")
        assertEquals("#### 1111\n#### 1111", masked)
    }
}
