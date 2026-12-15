package com.mimamoruca.cardscan.mlkit

import com.mimamoruca.cardscan.core.CardScanConfig
import com.mimamoruca.cardscan.core.CardScanResult
import com.mimamoruca.cardscan.core.CardScannerMethod
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MlKitCardScannerTest {

    @Test
    fun requiresCameraPermissionAndDelegatesAvailability() = runTest {
        val availableScanner = MlKitCardScanner(
            config = CardScanConfig(),
            availabilityChecker = object : MlKitAvailabilityChecker {
                override suspend fun isAvailable(): Boolean = true
            },
        )
        val unavailableScanner = MlKitCardScanner(
            config = CardScanConfig(),
            availabilityChecker = object : MlKitAvailabilityChecker {
                override suspend fun isAvailable(): Boolean = false
            },
        )

        assertEquals(CardScannerMethod.ML_KIT, availableScanner.method)
        assertTrue(availableScanner.requiresCameraPermission)
        assertTrue(availableScanner.isAvailable())
        assertFalse(unavailableScanner.isAvailable())
    }

    @Test
    fun sessionStoreCompletesAndRemovesEphemeralSession() = runTest {
        val (sessionId, session) = MlKitScanSessionStore.create(CardScanConfig())
        assertEquals(CardScanConfig(), MlKitScanSessionStore.getConfig(sessionId))

        MlKitScanSessionStore.cancelIfPending(sessionId)

        assertEquals(CardScanResult.Cancelled, session.deferred.await())
        assertNull(MlKitScanSessionStore.getConfig(sessionId))
    }
}
