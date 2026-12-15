package com.mimamoruca.cardscan.sample

import android.view.WindowManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mimamoruca.cardscan.core.CardBrand
import com.mimamoruca.cardscan.core.CardScanHost
import com.mimamoruca.cardscan.core.CardScanResult
import com.mimamoruca.cardscan.core.CardScanner
import com.mimamoruca.cardscan.core.CardScannerMethod
import com.mimamoruca.cardscan.core.ExpiryDate
import com.mimamoruca.cardscan.core.ScannedCard
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith

/**
 * Instrumented UI and FLAG_SECURE verification on a real Android device or emulator.
 */
@RunWith(AndroidJUnit4::class)
class MainActivityInstrumentedTest {

    /**
     * Installs the fake scanner BEFORE the activity starts. (With @Before it was installed after
     * createAndroidComposeRule had already launched MainActivity, so the real scanners were used.)
     */
    @get:Rule(order = 0)
    val fakeScannerRule = object : ExternalResource() {
        override fun before() {
            MainActivity.testScannerFactoryOverride = CardScannerFactory(
                googlePayScanner = object : CardScanner {
                    override val method: CardScannerMethod = CardScannerMethod.GOOGLE_PAY
                    override val requiresCameraPermission: Boolean = false
                    override suspend fun isAvailable(): Boolean = true
                    override suspend fun scan(host: CardScanHost): CardScanResult {
                        return CardScanResult.Success(
                            ScannedCard(
                                number = "4111111111111111",
                                expiryDate = ExpiryDate(12, 2028),
                                brand = CardBrand.VISA,
                            ),
                        )
                    }
                },
                mlKitScanner = null,
                googlePayEnabled = true,
            )
        }

        override fun after() {
            MainActivity.testScannerFactoryOverride = null
        }
    }

    @get:Rule(order = 1)
    val composeTestRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun mainActivityHasFlagSecureOnStartAndConfirmationScreens() {
        composeTestRule.activityRule.scenario.onActivity { activity ->
            val flags = activity.window.attributes.flags
            assertTrue(
                "MainActivity must set FLAG_SECURE on start screen",
                (flags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
            )
        }

        composeTestRule.onNodeWithTag(SampleTestTags.START_SCAN_BUTTON).performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag(SampleTestTags.CONFIRM_NUMBER_INPUT)
            .assertIsDisplayed()
            .assertTextContains("4111 1111 1111 1111", substring = true)

        composeTestRule.activityRule.scenario.onActivity { activity ->
            val flags = activity.window.attributes.flags
            assertTrue(
                "MainActivity must retain FLAG_SECURE on confirmation screen",
                (flags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
            )
        }
    }
}
