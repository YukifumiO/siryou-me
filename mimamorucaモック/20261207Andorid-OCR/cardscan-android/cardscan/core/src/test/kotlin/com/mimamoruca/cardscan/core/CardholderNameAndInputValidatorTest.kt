package com.mimamoruca.cardscan.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardholderNameAndInputValidatorTest {
    private val nameExtractor = CardholderNameExtractor()

    @Test
    fun extractsCardholderNameFromOcrTextAndIgnoresLabels() {
        val ocr = """
            SAMPLE BANK
            VISA PLATINUM
            4111 1111 1111 1111
            VALID THRU 12/28
            TARO YAMADA
        """.trimIndent()

        assertEquals("TARO YAMADA", nameExtractor.extract(ocr))
    }

    @Test
    fun handlesHyphenAndInitialsInCardholderName() {
        assertEquals("HANAKO SATO-TANAKA", nameExtractor.extract("Hanako Sato-Tanaka"))
        assertEquals("T. YAMADA", nameExtractor.extract("T. YAMADA"))
    }

    @Test
    fun rejectsLinesWithDigitsOrOnlyCardLabels() {
        assertNull(nameExtractor.extract("VALID THRU\nMEMBER SINCE\nSAMPLE BANK\nVISA CREDIT"))
        assertNull(nameExtractor.extract("4111 1111 1111 1111"))
        assertNull(nameExtractor.extract("TARO 1234"))
    }

    @Test
    fun validatesCardholderNameInput() {
        assertTrue(CardInputValidator.isValidCardholderName("TARO YAMADA"))
        assertTrue(CardInputValidator.isValidCardholderName("taro yamada"))
        assertTrue(CardInputValidator.isValidCardholderName("J. O'CONNOR-SMITH"))
        assertFalse(CardInputValidator.isValidCardholderName(""))
        assertFalse(CardInputValidator.isValidCardholderName("A"))
        assertFalse(CardInputValidator.isValidCardholderName("山田 太郎"))
        assertFalse(CardInputValidator.isValidCardholderName("TARO 123"))
    }

    @Test
    fun validatesSecurityCodeLengthPerBrand() {
        // Visa / Mastercard / JCB / Diners -> 3 digits only
        assertTrue(CardInputValidator.isValidSecurityCode("123", CardBrand.VISA))
        assertFalse(CardInputValidator.isValidSecurityCode("12", CardBrand.VISA))
        assertFalse(CardInputValidator.isValidSecurityCode("1234", CardBrand.VISA))
        assertTrue(CardInputValidator.isValidSecurityCode("456", CardBrand.MASTERCARD))
        assertTrue(CardInputValidator.isValidSecurityCode("789", CardBrand.JCB))
        assertTrue(CardInputValidator.isValidSecurityCode("321", CardBrand.DINERS))

        // Amex -> 4 digits only
        assertTrue(CardInputValidator.isValidSecurityCode("1234", CardBrand.AMEX))
        assertFalse(CardInputValidator.isValidSecurityCode("123", CardBrand.AMEX))
        assertFalse(CardInputValidator.isValidSecurityCode("12345", CardBrand.AMEX))

        // Unknown -> 3 or 4 digits
        assertTrue(CardInputValidator.isValidSecurityCode("123", CardBrand.UNKNOWN))
        assertTrue(CardInputValidator.isValidSecurityCode("1234", CardBrand.UNKNOWN))
        assertFalse(CardInputValidator.isValidSecurityCode("12a", CardBrand.UNKNOWN))
    }

    @Test
    fun validatesAndMasksJapanesePhoneNumbers() {
        assertTrue(CardInputValidator.isValidPhoneNumber("090-1234-5678"))
        assertTrue(CardInputValidator.isValidPhoneNumber("09012345678"))
        assertTrue(CardInputValidator.isValidPhoneNumber("03-1234-5678"))
        assertTrue(CardInputValidator.isValidPhoneNumber("0312345678"))

        assertFalse(CardInputValidator.isValidPhoneNumber(""))
        assertFalse(CardInputValidator.isValidPhoneNumber("190-1234-5678"))
        assertFalse(CardInputValidator.isValidPhoneNumber("090-123-456"))
        assertFalse(CardInputValidator.isValidPhoneNumber("090-1234-56789"))
        assertFalse(CardInputValidator.isValidPhoneNumber("090-abcd-5678"))

        assertEquals("*******5678", CardInputValidator.maskPhoneNumber("090-1234-5678"))
    }
}
