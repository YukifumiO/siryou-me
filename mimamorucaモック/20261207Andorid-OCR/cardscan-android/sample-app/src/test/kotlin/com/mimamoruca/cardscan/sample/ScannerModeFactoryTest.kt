package com.mimamoruca.cardscan.sample

import com.mimamoruca.cardscan.core.CardScanHost
import com.mimamoruca.cardscan.core.CardScanResult
import com.mimamoruca.cardscan.core.CardScanner
import com.mimamoruca.cardscan.core.CardScannerMethod
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Debug start-screen switch: 自動 / Google だけ / ML Kit だけ (docs/指示文_Android_デバッグ.md, 3-1). */
// Robolectric: the debug build logs the chosen scanner with android.util.Log.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScannerModeFactoryTest {

    private class FakeScanner(
        override val method: CardScannerMethod,
        private val available: Boolean,
    ) : CardScanner {
        override val requiresCameraPermission: Boolean = method == CardScannerMethod.ML_KIT
        override suspend fun isAvailable(): Boolean = available
        override suspend fun scan(host: CardScanHost): CardScanResult = CardScanResult.Cancelled
    }

    private fun factory(
        googleAvailable: Boolean,
        mlKitAvailable: Boolean,
        googlePayEnabled: Boolean = false,
    ) = CardScannerFactory(
        googlePayScanner = FakeScanner(CardScannerMethod.GOOGLE_PAY, googleAvailable),
        mlKitScanner = FakeScanner(CardScannerMethod.ML_KIT, mlKitAvailable),
        googlePayEnabled = googlePayEnabled,
    )

    @Test
    fun auto_usesMlKit_unlessGooglePayIsEnabled() = runTest {
        assertEquals(CardScannerMethod.ML_KIT, factory(true, true).resolveScanner(ScannerMode.AUTO).method)
        assertEquals(CardScannerMethod.GOOGLE_PAY, factory(true, true, googlePayEnabled = true).resolveScanner(ScannerMode.AUTO).method)
        assertEquals(CardScannerMethod.ML_KIT, factory(false, true, googlePayEnabled = true).resolveScanner(ScannerMode.AUTO).method)
        assertEquals(CardScannerMethod.MANUAL_ENTRY, factory(false, false).resolveScanner(ScannerMode.AUTO).method)
    }

    @Test
    fun mlKitOnly_skipsGooglePayEvenWhenAvailable() = runTest {
        assertEquals(CardScannerMethod.ML_KIT, factory(true, true).resolveScanner(ScannerMode.ML_KIT_ONLY).method)
        assertEquals(CardScannerMethod.MANUAL_ENTRY, factory(true, false).resolveScanner(ScannerMode.ML_KIT_ONLY).method)
    }

    @Test
    fun googleOnly_usesGooglePayEvenWhenUnavailable_andNeverFallsBackToMlKit() = runTest {
        val f = factory(false, true)
        assertEquals(CardScannerMethod.GOOGLE_PAY, f.resolveScanner(ScannerMode.GOOGLE_ONLY).method)
        assertEquals(CardScannerMethod.MANUAL_ENTRY, f.resolveFallbackAfterGooglePay(ScannerMode.GOOGLE_ONLY).method)
        assertEquals(CardScannerMethod.ML_KIT, f.resolveFallbackAfterGooglePay(ScannerMode.AUTO).method)
    }

    @Test
    fun defaultMode_isAuto() {
        assertEquals(ScannerMode.AUTO, SampleDebug.mode)
    }
}
