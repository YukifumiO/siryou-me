package com.mimamoruca.cardscan.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class ExpiryDateExtractorTest {
    private val extractor = ExpiryDateExtractor()

    @Test
    fun extractsSupportedDateFormats() {
        assertEquals(ExpiryDate(12, 2028), extractor.extract("12/28"))
        assertEquals(ExpiryDate(12, 2028), extractor.extract("12/2028"))
        assertEquals(ExpiryDate(12, 2028), extractor.extract("12-28"))
        assertEquals(ExpiryDate(12, 2028), extractor.extract("VALID THRU 12/28"))
        assertEquals(ExpiryDate(1, 2029), extractor.extract("GOOD THRU 01/2029"))
    }

    @Test
    fun rejectsOutOfRangeMonths() {
        assertNull(extractor.extract("00/28"))
        assertNull(extractor.extract("13/28"))
        assertNull(extractor.extract("99/28"))
    }

    @Test
    fun determinesExpirationUsingInjectedClock() {
        val fixedMidYearClock = Clock.fixed(Instant.parse("2026-06-15T00:00:00Z"), ZoneOffset.UTC)

        // Current month is still valid
        assertFalse(ExpiryDate(6, 2026).isExpired(fixedMidYearClock))
        // Next month is valid
        assertFalse(ExpiryDate(7, 2026).isExpired(fixedMidYearClock))
        // Previous month is expired
        assertTrue(ExpiryDate(5, 2026).isExpired(fixedMidYearClock))

        // Year boundary: January 2027 -> Dec 2026 is expired, Jan 2027 is valid
        val fixedJanClock = Clock.fixed(Instant.parse("2027-01-01T00:00:00Z"), ZoneOffset.UTC)
        assertTrue(ExpiryDate(12, 2026).isExpired(fixedJanClock))
        assertFalse(ExpiryDate(1, 2027).isExpired(fixedJanClock))

        // Year boundary: December 2026 -> Dec 2026 is valid, Nov 2026 is expired, Jan 2027 is valid
        val fixedDecClock = Clock.fixed(Instant.parse("2026-12-31T23:59:59Z"), ZoneOffset.UTC)
        assertTrue(ExpiryDate(11, 2026).isExpired(fixedDecClock))
        assertFalse(ExpiryDate(12, 2026).isExpired(fixedDecClock))
        assertFalse(ExpiryDate(1, 2027).isExpired(fixedDecClock))
    }

    @Test
    fun choosesLatestDateWhenMultipleDatesAppear() {
        val ocrText = """
            MEMBER FROM 05/23
            VALID THRU 05/28
        """.trimIndent()

        assertEquals(ExpiryDate(5, 2028), extractor.extract(ocrText))

        // Reverse order should also choose the later date
        val reversedText = "EXP 11/29 ISSUED 11/24"
        assertEquals(ExpiryDate(11, 2029), extractor.extract(reversedText))
    }

    @Test
    fun prefersExpiryLabels_andDropsMemberSinceAndValidFrom() {
        // MEMBER SINCE is later than the expiry here: the label decides, not the date.
        assertEquals(ExpiryDate(5, 2028), extractor.extract("MEMBER SINCE 05/31\nVALID THRU 05/28"))
        assertEquals(ExpiryDate(1, 2029), extractor.extract("VALID FROM 01/24 VALID THRU 01/29"))
        assertEquals(ExpiryDate(12, 2028), extractor.extract("VALID\nTHRU 12/28"))
        assertEquals(ExpiryDate(3, 2030), extractor.extract("有効期限 03/30"))
        // Only a non-expiry date: nothing.
        assertNull(extractor.extract("MEMBER SINCE 05/20"))
    }

    @Test
    fun correctsOcrLettersOnlyInsideTheDate() {
        assertEquals(ExpiryDate(1, 2028), extractor.extract("VALID THRU O1/28"))
        assertEquals(ExpiryDate(11, 2029), extractor.extract("EXP l1/2O29"))
        assertNull(extractor.extract("OO/OO"))
    }
}
