package com.mimamoruca.cardscan.mlkit

import android.content.Intent
import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mimamoruca.cardscan.core.CardBrand
import com.mimamoruca.cardscan.core.CardScanConfig
import com.mimamoruca.cardscan.core.ExpiryDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented tests verifying on-device bundled ML Kit OCR against a synthetic test card image
 * and verifying FLAG_SECURE on the ML Kit scanning Activity.
 */
@RunWith(AndroidJUnit4::class)
class MlKitInstrumentedTest {

    @Test
    fun debugImageInputRecognizesSyntheticTestCardWithMlKit() = runBlocking {
        val bitmap = DebugTestCardBitmapGenerator.createTestCardBitmap(
            cardNumberText = "4111 1111 1111 1111",
            expiryText = "VALID THRU 12/28",
            cardholderNameText = "TARO YAMADA",
        )

        val scanned = DebugMlKitImageScanner.scanBitmap(
            bitmap = bitmap,
            config = CardScanConfig(requiredConsecutiveMatches = 3),
            recycleAfterScan = true,
        )

        assertNotNull("ML Kit should recognize the synthetic test card bitmap", scanned)
        assertEquals("4111111111111111", scanned?.number)
        assertEquals(ExpiryDate(12, 2028), scanned?.expiryDate)
        assertEquals(CardBrand.VISA, scanned?.brand)
        assertEquals("TARO YAMADA", scanned?.cardholderName)
    }

    @Test
    fun groupVoting_readsEmbossedStyleTestCard() = runBlocking {
        val scanned = DebugMlKitImageScanner.scanBitmap(
            bitmap = DebugTestCardBitmapGenerator.create(DebugTestCardBitmapGenerator.Kind.EMBOSSED),
            recycleAfterScan = true,
        )
        assertEquals("4111111111111111", scanned?.number)
    }

    @Test
    fun wholeLineReading_stillWorksForComparison() = runBlocking {
        val scanned = DebugMlKitImageScanner.scanBitmap(
            bitmap = DebugTestCardBitmapGenerator.create(DebugTestCardBitmapGenerator.Kind.PRINTED),
            recycleAfterScan = true,
            reading = NumberReading.WHOLE_LINE,
        )
        assertEquals("4111111111111111", scanned?.number)
    }

    @Test
    fun preprocessedBandOnly_readsEmbossedStyleTestCard() = runBlocking {
        val scanned = DebugMlKitImageScanner.scanBitmap(
            bitmap = DebugTestCardBitmapGenerator.create(DebugTestCardBitmapGenerator.Kind.EMBOSSED),
            recycleAfterScan = true,
            settings = MlKitScanSettings(preprocessing = Preprocessing.ONLY),
        )
        assertEquals("4111111111111111", scanned?.number)
    }

    @Test
    fun preprocessedBandOnly_readsPrintedTestCard() = runBlocking {
        val scanned = DebugMlKitImageScanner.scanBitmap(
            bitmap = DebugTestCardBitmapGenerator.create(DebugTestCardBitmapGenerator.Kind.PRINTED),
            recycleAfterScan = true,
            settings = MlKitScanSettings(preprocessing = Preprocessing.ONLY),
        )
        assertEquals("4111111111111111", scanned?.number)
    }

    @Test
    fun mlKitScanActivitySetsFlagSecure() {
        val intent = Intent(ApplicationProvider.getApplicationContext(), MlKitScanActivity::class.java)
        ActivityScenario.launch<MlKitScanActivity>(intent).use { scenario ->
            scenario.onActivity { activity ->
                val flags = activity.window.attributes.flags
                assertTrue(
                    "MlKitScanActivity must set FLAG_SECURE",
                    (flags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
                )
            }
        }
    }
}
