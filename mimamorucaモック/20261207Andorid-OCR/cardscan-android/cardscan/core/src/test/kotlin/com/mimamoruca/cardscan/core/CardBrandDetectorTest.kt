package com.mimamoruca.cardscan.core

import org.junit.Assert.assertEquals
import org.junit.Test

class CardBrandDetectorTest {

    @Test
    fun detectsVisa() {
        assertEquals(CardBrand.VISA, CardBrandDetector.detect("4111111111111111"))
        assertEquals(CardBrand.VISA, CardBrandDetector.detect("4000000000000002"))
    }

    @Test
    fun detectsMastercardIncludingBoundaryValues() {
        // 51..55
        assertEquals(CardBrand.UNKNOWN, CardBrandDetector.detect("5099999999999999"))
        assertEquals(CardBrand.MASTERCARD, CardBrandDetector.detect("5100000000000000"))
        assertEquals(CardBrand.MASTERCARD, CardBrandDetector.detect("5555555555554444"))
        assertEquals(CardBrand.UNKNOWN, CardBrandDetector.detect("5600000000000000"))

        // 2221..2720
        assertEquals(CardBrand.UNKNOWN, CardBrandDetector.detect("2220999999999999"))
        assertEquals(CardBrand.MASTERCARD, CardBrandDetector.detect("2221000000000000"))
        assertEquals(CardBrand.MASTERCARD, CardBrandDetector.detect("2720999999999999"))
        assertEquals(CardBrand.UNKNOWN, CardBrandDetector.detect("2721000000000000"))
    }

    @Test
    fun detectsJcbIncludingBoundaryValues() {
        assertEquals(CardBrand.UNKNOWN, CardBrandDetector.detect("3527999999999999"))
        assertEquals(CardBrand.JCB, CardBrandDetector.detect("3528000000000000"))
        assertEquals(CardBrand.JCB, CardBrandDetector.detect("3530111333300000"))
        assertEquals(CardBrand.JCB, CardBrandDetector.detect("3589999999999999"))
        assertEquals(CardBrand.UNKNOWN, CardBrandDetector.detect("3590000000000000"))
    }

    @Test
    fun detectsAmexIncludingBoundaryValues() {
        assertEquals(CardBrand.UNKNOWN, CardBrandDetector.detect("330000000000000"))
        assertEquals(CardBrand.AMEX, CardBrandDetector.detect("340000000000009"))
        assertEquals(CardBrand.AMEX, CardBrandDetector.detect("378282246310005"))
    }

    @Test
    fun detectsDinersIncludingBoundaryValues() {
        assertEquals(CardBrand.UNKNOWN, CardBrandDetector.detect("29999999999999"))
        assertEquals(CardBrand.DINERS, CardBrandDetector.detect("30000000000004"))
        assertEquals(CardBrand.DINERS, CardBrandDetector.detect("30569309025904"))
        assertEquals(CardBrand.UNKNOWN, CardBrandDetector.detect("30600000000000"))
        assertEquals(CardBrand.DINERS, CardBrandDetector.detect("30950000000000"))
        assertEquals(CardBrand.DINERS, CardBrandDetector.detect("36000000000008"))
        assertEquals(CardBrand.DINERS, CardBrandDetector.detect("38520000023237"))
    }

    @Test
    fun returnsUnknownWithoutErrorForUnrecognizedOrEmptyNumbers() {
        assertEquals(CardBrand.UNKNOWN, CardBrandDetector.detect("6011000990139424"))
        assertEquals(CardBrand.UNKNOWN, CardBrandDetector.detect("9999999999999999"))
        assertEquals(CardBrand.UNKNOWN, CardBrandDetector.detect(""))
    }
}
