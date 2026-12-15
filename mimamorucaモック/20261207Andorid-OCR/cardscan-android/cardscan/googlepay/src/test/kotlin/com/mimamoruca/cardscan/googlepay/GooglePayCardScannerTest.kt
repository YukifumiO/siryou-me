package com.mimamoruca.cardscan.googlepay

import android.app.PendingIntent
import com.mimamoruca.cardscan.core.CardBrand
import com.mimamoruca.cardscan.core.CardScanConfig
import com.mimamoruca.cardscan.core.CardScannerMethod
import com.mimamoruca.cardscan.core.ExpiryDate
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GooglePayCardScannerTest {

    @Test
    fun mapsValidResultWithExpiry() {
        val card = PaymentCardResultMapper.map(
            pan = "4111 1111 1111 1111",
            expirationMonth = 12,
            expirationYear = 2028,
        )

        assertNotNull(card)
        assertEquals("4111111111111111", card?.number)
        assertEquals(ExpiryDate(12, 2028), card?.expiryDate)
        assertEquals(CardBrand.VISA, card?.brand)
    }

    @Test
    fun mapsResultWhenExpiryIsMissing() {
        val card = PaymentCardResultMapper.map(
            pan = "5555555555554444",
            expirationMonth = null,
            expirationYear = null,
        )

        assertNotNull(card)
        assertEquals("5555555555554444", card?.number)
        assertNull(card?.expiryDate)
        assertEquals(CardBrand.MASTERCARD, card?.brand)
    }

    @Test
    fun rejectsInvalidLuhnPan() {
        val card = PaymentCardResultMapper.map(
            pan = "4111111111111112",
            expirationMonth = 12,
            expirationYear = 2028,
        )
        assertNull(card)
    }

    @Test
    fun scannerDoesNotRequireCameraPermissionAndChecksAvailability() = runTest {
        val availableScanner = GooglePayCardScanner(
            config = CardScanConfig(),
            availabilityChecker = object : GooglePayAvailabilityChecker {
                override suspend fun isAvailable(): Boolean = true
            },
            intentRequester = object : PaymentCardRecognitionIntentRequester {
                override suspend fun requestPendingIntent(): PendingIntent? = null
            },
        )

        assertEquals(CardScannerMethod.GOOGLE_PAY, availableScanner.method)
        assertFalse(availableScanner.requiresCameraPermission)
        assertTrue(availableScanner.isAvailable())
    }
}
