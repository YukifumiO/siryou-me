package com.mimamoruca.cardscan.core

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Serializable

class ScannedCardAndSelectorTest {

    @Test
    fun masksAllDigitsExceptLast4InToStringAndTemplates() {
        val card16 = ScannedCard(
            number = "4242424242424242",
            expiryDate = ExpiryDate(12, 2028),
            brand = CardBrand.VISA,
            cardholderName = "TARO YAMADA",
        )

        val toStringOutput = card16.toString()
        val templateOutput = "card=$card16"

        assertFalse(toStringOutput.contains("42424242"))
        assertFalse(templateOutput.contains("42424242"))
        assertFalse(toStringOutput.contains("TARO YAMADA"))
        assertTrue(toStringOutput.contains("4242"))
        assertEquals("**** **** **** 4242", card16.maskedNumber)

        // Extract only the number section from toString and verify no other digits leak
        val digitsInMasked = card16.maskedNumber.filter { it in '0'..'9' }
        assertEquals("4242", digitsInMasked)
    }

    @Test
    fun masksShort14DigitCardKeepingOnlyLast4() {
        val diners14 = ScannedCard(
            number = "30569309025904",
            expiryDate = ExpiryDate(8, 2029),
            brand = CardBrand.DINERS,
        )

        assertEquals("** **** **** 5904", diners14.maskedNumber)
        assertEquals("5904", diners14.maskedNumber.filter { it in '0'..'9' })
        assertFalse(diners14.toString().contains("3056"))
        assertFalse(diners14.toString().contains("9309"))
        assertTrue(diners14.toString().contains("5904"))
    }

    @Test
    fun scannedCardIsNotSerializable() {
        val card: Any = ScannedCard("4111111111111111", ExpiryDate(12, 2028), CardBrand.VISA)
        assertFalse(card is Serializable)
    }

    @Test
    fun selectorUsesMlKitByDefault_andGooglePayOnlyWhenEnabled() = runTest {
        val googlePayAvailable = FakeScanner(CardScannerMethod.GOOGLE_PAY, available = true)
        val googlePayUnavailable = FakeScanner(CardScannerMethod.GOOGLE_PAY, available = false)
        val mlKitAvailable = FakeScanner(CardScannerMethod.ML_KIT, available = true)
        val mlKitUnavailable = FakeScanner(CardScannerMethod.ML_KIT, available = false)

        // Google Pay disabled (default) -> ML Kit, even if Google Pay is available
        assertEquals(CardScannerMethod.ML_KIT, CardScannerSelector(googlePayAvailable, mlKitAvailable).select().method)

        // Enabled and available -> Google Pay
        val s1 = CardScannerSelector(googlePayAvailable, mlKitAvailable, googlePayEnabled = true).select()
        assertEquals(CardScannerMethod.GOOGLE_PAY, s1.method)

        // Enabled but unavailable, ML Kit available -> ML Kit
        val s2 = CardScannerSelector(googlePayUnavailable, mlKitAvailable, googlePayEnabled = true).select()
        assertEquals(CardScannerMethod.ML_KIT, s2.method)

        // Both unavailable -> Manual Entry
        val s3 = CardScannerSelector(googlePayUnavailable, mlKitUnavailable, googlePayEnabled = true).select()
        assertEquals(CardScannerMethod.MANUAL_ENTRY, s3.method)
    }

    private class FakeScanner(
        override val method: CardScannerMethod,
        private val available: Boolean,
    ) : CardScanner {
        override val requiresCameraPermission: Boolean = method == CardScannerMethod.ML_KIT
        override suspend fun isAvailable(): Boolean = available
        override suspend fun scan(host: CardScanHost): CardScanResult = CardScanResult.Cancelled
    }
}
