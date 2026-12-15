package com.mimamoruca.cardscan.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CardNumberExtractorTest {
    private val extractor = CardNumberExtractor()

    // Public test card numbers only (never real cards)
    private val visa16 = "4111111111111111"
    private val visa16Alt = "4242424242424242"
    private val visa19 = "4000000000000000006"
    private val mastercard16 = "5555555555554444"
    private val jcb16 = "3530111333300000"
    private val amex15 = "378282246310005"
    private val diners14 = "30569309025904"

    @Test
    fun extractsValidLengths14_15_16_19() {
        assertEquals(diners14, extractor.extract(diners14))
        assertEquals(amex15, extractor.extract(amex15))
        assertEquals(visa16, extractor.extract(visa16))
        assertEquals(mastercard16, extractor.extract(mastercard16))
        assertEquals(jcb16, extractor.extract(jcb16))
        assertEquals(visa19, extractor.extract(visa19))
    }

    @Test
    fun rejects12OrFewerAnd20OrMoreDigits() {
        // 12 digits (Luhn valid: 400000000002 -> sum: 4*2=8 + 2 = 10)
        assertNull(extractor.extract("400000000002"))
        assertNull(extractor.extract("4000 0000 0002"))

        // 20 digits (Luhn valid: 40000000000000000002 -> 4*2=8 + 2 = 10)
        assertNull(extractor.extract("40000000000000000002"))
        assertNull(extractor.extract("4000 0000 0000 0000 0002"))
    }

    @Test
    fun handlesDifferentSeparatorFormatsEqually() {
        assertEquals(visa16, extractor.extract("4111 1111 1111 1111"))
        assertEquals(visa16, extractor.extract("4111-1111-1111-1111"))
        assertEquals(visa16, extractor.extract("4111111111111111"))
        assertEquals(amex15, extractor.extract("3782-822463-10005"))
        assertEquals(amex15, extractor.extract("3782 822463 10005"))
    }

    @Test
    fun validatesLuhnChecksum() {
        assertEquals(visa16, extractor.extract("4111 1111 1111 1111"))
        // 1 digit off
        assertNull(extractor.extract("4111 1111 1111 1112"))
        assertNull(extractor.extract("5555 5555 5555 4445"))
    }

    @Test
    fun correctsCommonOcrMisreadsAndValidatesLuhn() {
        // O -> 0, I -> 1, l -> 1, S -> 5, B -> 8
        assertEquals(jcb16, extractor.extract("3S3O Il13 3330 0000"))
        assertEquals(amex15, extractor.extract("37B2 822463 I00OS"))
        assertEquals(visa16, extractor.extract("4I11 11l1 1111 1111"))

        // Still fails Luhn after correction -> rejected
        assertNull(extractor.extract("4I11 11l1 1111 1112"))
        assertNull(extractor.extract("3S3O Il13 3330 0001"))
    }

    @Test
    fun extractsCardNumberAmidstNoiseText() {
        val noisyOcr = """
            SAMPLE BANK
            TEL 03-1234-5678
            MEMBER NO 9876543210
            4111 1111 1111 1111
            VALID THRU 12/28
            TARO YAMADA
        """.trimIndent()

        assertEquals(visa16, extractor.extract(noisyOcr))
    }

    @Test
    fun picksLuhnValidCandidateWhenAnotherFailsLuhn() {
        val text = """
            4111 1111 1111 1112
            4242 4242 4242 4242
        """.trimIndent()

        assertEquals(visa16Alt, extractor.extract(text))
    }

    @Test
    fun returnsNullWhenTwoDistinctCandidatesBothPassLuhn() {
        val text = """
            4111 1111 1111 1111
            4242 4242 4242 4242
        """.trimIndent()

        assertNull(extractor.extract(text))
    }

    @Test
    fun acceptsDuplicateOccurrencesOfSameValidNumber() {
        val text = """
            4111 1111 1111 1111
            4111-1111-1111-1111
        """.trimIndent()

        assertEquals(visa16, extractor.extract(text))
    }
}
