package com.mimamoruca.cardscan.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameConsensusTrackerTest {
    private val visa16 = "4111111111111111"
    private val mastercard16 = "5555555555554444"
    private val expiry = ExpiryDate(12, 2028)

    @Test
    fun confirmsOnThirdConsecutiveMatchAndNotOnSecond() {
        val tracker = FrameConsensusTracker(requiredConsecutiveMatches = 3)
        val frame1 = ParsedCardFrame(visa16, expiry, CardBrand.VISA, cardholderName = "TARO YAMADA")
        val frameNoName = ParsedCardFrame(visa16, expiry, CardBrand.VISA, cardholderName = null)

        assertNull(tracker.onFrame(frame1))
        assertFalse(tracker.isConfirmed)

        assertNull(tracker.onFrame(frameNoName))
        assertFalse(tracker.isConfirmed)

        val confirmed = tracker.onFrame(frameNoName)
        assertTrue(tracker.isConfirmed)
        assertEquals(ScannedCard(visa16, expiry, CardBrand.VISA, "TARO YAMADA"), confirmed)
    }

    @Test
    fun resetsStreakWhenDifferentCardNumberArrives() {
        val tracker = FrameConsensusTracker(requiredConsecutiveMatches = 3)
        val visaFrame = ParsedCardFrame(visa16, expiry, CardBrand.VISA)
        val mcFrame = ParsedCardFrame(mastercard16, ExpiryDate(8, 2029), CardBrand.MASTERCARD)

        assertNull(tracker.onFrame(visaFrame))
        assertNull(tracker.onFrame(visaFrame))
        // Interrupted by a different number -> count resets for Mastercard
        assertNull(tracker.onFrame(mcFrame))
        // Switching back to Visa must start from 1 again
        assertNull(tracker.onFrame(visaFrame))
        assertNull(tracker.onFrame(visaFrame))
        val confirmed = tracker.onFrame(visaFrame)

        assertEquals(ScannedCard(visa16, expiry, CardBrand.VISA), confirmed)
    }

    @Test
    fun ignoresSubsequentFramesAfterConfirmation() {
        val tracker = FrameConsensusTracker(requiredConsecutiveMatches = 3)
        val visaFrame = ParsedCardFrame(visa16, expiry, CardBrand.VISA)
        val mcFrame = ParsedCardFrame(mastercard16, ExpiryDate(8, 2029), CardBrand.MASTERCARD)

        tracker.onFrame(visaFrame)
        tracker.onFrame(visaFrame)
        val confirmed = tracker.onFrame(visaFrame)
        assertEquals(visa16, confirmed?.number)

        // All frames arriving after confirmation are ignored
        assertNull(tracker.onFrame(visaFrame))
        assertNull(tracker.onFrame(mcFrame))
        assertNull(tracker.onFrame(mcFrame))
        assertNull(tracker.onFrame(mcFrame))
        assertEquals(visa16, tracker.confirmedCard?.number)
    }
}
