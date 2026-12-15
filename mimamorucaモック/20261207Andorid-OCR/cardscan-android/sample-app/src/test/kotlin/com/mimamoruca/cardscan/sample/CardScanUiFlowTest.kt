package com.mimamoruca.cardscan.sample

import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ApplicationProvider
import com.mimamoruca.cardscan.core.CardBrand
import com.mimamoruca.cardscan.core.CardScanConfig
import com.mimamoruca.cardscan.core.CardScanHost
import com.mimamoruca.cardscan.core.CardScanResult
import com.mimamoruca.cardscan.core.CardScanner
import com.mimamoruca.cardscan.core.CardScannerMethod
import com.mimamoruca.cardscan.core.ExpiryDate
import com.mimamoruca.cardscan.core.ScannedCard
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CardScanUiFlowTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val fixedClock: Clock = Clock.fixed(
        Instant.parse("2026-12-14T00:00:00Z"),
        ZoneOffset.UTC,
    )

    private val dummyHost = object : CardScanHost {
        override val platformHost: Any = Unit
    }

    @After
    fun tearDown() {
        MainActivity.testScannerFactoryOverride = null
    }

    @Test
    fun factoryUsesMlKitByDefaultAndGooglePayOnlyWhenEnabled() = runTest {
        val gpayOn = FakeCardScanner(CardScannerMethod.GOOGLE_PAY, available = true)
        val gpayOff = FakeCardScanner(CardScannerMethod.GOOGLE_PAY, available = false)
        val mlkitOn = FakeCardScanner(CardScannerMethod.ML_KIT, available = true)
        val mlkitOff = FakeCardScanner(CardScannerMethod.ML_KIT, available = false)
        fun factory(gpay: CardScanner, mlkit: CardScanner, enabled: Boolean) =
            CardScannerFactory(gpay, mlkit, googlePayEnabled = enabled)

        // Google Pay disabled (the default): ML Kit, even when Google Pay is available
        assertEquals(CardScannerMethod.ML_KIT, CardScannerFactory(gpayOn, mlkitOn).resolveScanner().method)
        assertEquals(CardScannerMethod.ML_KIT, factory(gpayOn, mlkitOn, enabled = false).resolveScanner().method)
        // Enabled and available: Google Pay
        assertEquals(CardScannerMethod.GOOGLE_PAY, factory(gpayOn, mlkitOn, enabled = true).resolveScanner().method)
        // Enabled but unavailable: ML Kit
        assertEquals(CardScannerMethod.ML_KIT, factory(gpayOff, mlkitOn, enabled = true).resolveScanner().method)
        // Neither usable: manual entry
        assertEquals(CardScannerMethod.MANUAL_ENTRY, factory(gpayOff, mlkitOff, enabled = true).resolveScanner().method)
        assertEquals(CardScannerMethod.MANUAL_ENTRY, factory(gpayOn, mlkitOff, enabled = false).resolveScanner().method)
        // The default config keeps Google Pay off
        assertFalse(CardScanConfig().googlePayEnabled)
    }

    @Test
    fun scanSuccessShowsFullNumberExpiryAndNameAndRequiresCvcAndPhoneToConfirm() {
        val fakeCard = ScannedCard(
            number = "4111111111111111",
            expiryDate = ExpiryDate(12, 2028),
            brand = CardBrand.VISA,
            cardholderName = "TARO YAMADA",
        )
        val fakeScanner = FakeCardScanner(
            method = CardScannerMethod.ML_KIT,
            available = true,
            result = CardScanResult.Success(fakeCard),
        )
        val viewModel = createViewModel(googlePay = null, mlKit = fakeScanner)

        setAppContent(viewModel)

        composeRule.onNodeWithTag(SampleTestTags.START_SCAN_BUTTON).performClick()
        composeRule.waitForIdle()

        // Confirmation screen shows the full number (grouped) so a misread digit can be corrected
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_NUMBER_INPUT)
            .assertIsDisplayed()
            .assertTextContains("4111 1111 1111 1111", substring = true)
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_EXPIRY_INPUT)
            .assertTextContains("12/28")
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_NAME_INPUT)
            .assertTextContains("TARO YAMADA")

        // Confirm button stays disabled until required CVC and phone number are entered
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_SUBMIT_BUTTON)
            .performScrollTo()
            .assertIsNotEnabled()

        // Edit expiry on confirmation screen
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_EXPIRY_INPUT)
            .performScrollTo()
            .performTextClearance()
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_EXPIRY_INPUT)
            .performTextInput("08/29")

        // Enter required CVC (3 digits for Visa) and phone number
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_SECURITY_CODE_INPUT)
            .performScrollTo()
            .performTextInput("123")
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_PHONE_INPUT)
            .performScrollTo()
            .performTextInput("090-1234-5678")
        composeRule.waitForIdle()

        // Now confirm button is enabled
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_SUBMIT_BUTTON)
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        composeRule.waitForIdle()

        assertEquals(AppScreen.COMPLETED, viewModel.uiState.value.screen)
        assertEquals(ExpiryDate(8, 2029), viewModel.uiState.value.scannedCard?.expiryDate)
        assertEquals("TARO YAMADA", viewModel.uiState.value.scannedCard?.cardholderName)
        // Raw CVC and raw phone are cleared from UI state on completion
        assertEquals("", viewModel.uiState.value.securityCodeInput)
        assertEquals("", viewModel.uiState.value.phoneNumberInput)

        composeRule.onNodeWithTag(SampleTestTags.COMPLETED_MASKED_NUMBER)
            .assertTextContains("**** **** **** 1111", substring = true)
        composeRule.onNodeWithTag(SampleTestTags.COMPLETED_CARDHOLDER_NAME)
            .assertTextContains("TARO YAMADA", substring = true)
        composeRule.onNodeWithTag(SampleTestTags.COMPLETED_PHONE_NUMBER)
            .assertTextContains("*******5678", substring = true)
    }

    @Test
    fun googlePayResultWithoutExpiryOrNamePromptsAndEnablesConfirmOnlyWhenAllFilled() {
        val cardWithoutExpiryOrName = ScannedCard(
            number = "5555555555554444",
            expiryDate = null,
            brand = CardBrand.MASTERCARD,
            cardholderName = null,
        )
        val fakeScanner = FakeCardScanner(
            method = CardScannerMethod.GOOGLE_PAY,
            available = true,
            result = CardScanResult.Success(cardWithoutExpiryOrName),
        )
        val viewModel = createViewModel(googlePay = fakeScanner, mlKit = null)

        setAppContent(viewModel)

        composeRule.onNodeWithTag(SampleTestTags.START_SCAN_BUTTON).performClick()
        composeRule.waitForIdle()

        // Prompts asking for expiration date and cardholder name are visible
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_EXPIRY_PROMPT).assertIsDisplayed()
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_NAME_PROMPT)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_SUBMIT_BUTTON)
            .performScrollTo()
            .assertIsNotEnabled()

        // Fill all required fields
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_EXPIRY_INPUT)
            .performScrollTo()
            .performTextInput("05/29")
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_NAME_INPUT)
            .performScrollTo()
            .performTextInput("hanako sato")
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_SECURITY_CODE_INPUT)
            .performScrollTo()
            .performTextInput("456")
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_PHONE_INPUT)
            .performScrollTo()
            .performTextInput("08011112222")
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_SUBMIT_BUTTON)
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        composeRule.waitForIdle()

        assertEquals(AppScreen.COMPLETED, viewModel.uiState.value.screen)
        assertEquals(ExpiryDate(5, 2029), viewModel.uiState.value.scannedCard?.expiryDate)
        assertEquals("HANAKO SATO", viewModel.uiState.value.scannedCard?.cardholderName)
    }

    @Test
    fun manualEntryRequiresAllFieldsAndNavigatesToConfirmation() {
        val viewModel = createViewModel(
            googlePay = FakeCardScanner(CardScannerMethod.GOOGLE_PAY, available = false),
            mlKit = FakeCardScanner(CardScannerMethod.ML_KIT, available = true),
        )

        setAppContent(viewModel)

        composeRule.onNodeWithTag(SampleTestTags.START_MANUAL_BUTTON).performClick()
        composeRule.waitForIdle()

        assertEquals(AppScreen.MANUAL_ENTRY, viewModel.uiState.value.screen)
        composeRule.onNodeWithTag(SampleTestTags.MANUAL_SUBMIT_BUTTON)
            .performScrollTo()
            .assertIsNotEnabled()

        // Fill Amex 15-digit test card + 4-digit CVC + name + expiry + phone
        composeRule.onNodeWithTag(SampleTestTags.MANUAL_NUMBER_INPUT)
            .performScrollTo()
            .performTextInput("378282246310005")
        composeRule.onNodeWithTag(SampleTestTags.MANUAL_EXPIRY_INPUT)
            .performScrollTo()
            .performTextInput("11/28")
        composeRule.onNodeWithTag(SampleTestTags.MANUAL_NAME_INPUT)
            .performScrollTo()
            .performTextInput("TARO YAMADA")
        // 3 digits is not enough for Amex -> button stays disabled
        composeRule.onNodeWithTag(SampleTestTags.MANUAL_SECURITY_CODE_INPUT)
            .performScrollTo()
            .performTextInput("123")
        composeRule.onNodeWithTag(SampleTestTags.MANUAL_PHONE_INPUT)
            .performScrollTo()
            .performTextInput("03-1234-5678")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(SampleTestTags.MANUAL_SUBMIT_BUTTON)
            .performScrollTo()
            .assertIsNotEnabled()

        // 4th digit makes Amex CVC valid -> button enabled
        composeRule.onNodeWithTag(SampleTestTags.MANUAL_SECURITY_CODE_INPUT)
            .performScrollTo()
            .performTextInput("4")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(SampleTestTags.MANUAL_SUBMIT_BUTTON)
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        composeRule.waitForIdle()

        assertEquals(AppScreen.CONFIRMATION, viewModel.uiState.value.screen)
        assertTrue(viewModel.uiState.value.canConfirm)
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_NUMBER_INPUT)
            .assertTextContains("3782 822463 10005", substring = true)
    }

    @Test
    fun deniedCameraPermissionGuidesToManualEntry() {
        val mlKitScanner = FakeCardScanner(
            method = CardScannerMethod.ML_KIT,
            available = true,
            result = CardScanResult.Cancelled,
        )
        val viewModel = createViewModel(
            googlePay = FakeCardScanner(CardScannerMethod.GOOGLE_PAY, available = false),
            mlKit = mlKitScanner,
        )

        setAppContent(
            viewModel = viewModel,
            hasCameraPermission = { false },
            onRequestCameraPermission = {
                viewModel.onCameraPermissionResult(granted = false, host = dummyHost)
            },
        )

        composeRule.onNodeWithTag(SampleTestTags.START_SCAN_BUTTON).performClick()
        composeRule.waitForIdle()

        assertEquals(AppScreen.MANUAL_ENTRY, viewModel.uiState.value.screen)
        composeRule.onNodeWithTag(SampleTestTags.MANUAL_BANNER).assertIsDisplayed()
    }

    @Test
    fun cancellingScanReturnsToStartWithoutKeepingAnyCardData() {
        val cancellingScanner = FakeCardScanner(
            method = CardScannerMethod.ML_KIT,
            available = true,
            result = CardScanResult.Cancelled,
        )
        val viewModel = createViewModel(
            googlePay = FakeCardScanner(CardScannerMethod.GOOGLE_PAY, available = false),
            mlKit = cancellingScanner,
        )

        setAppContent(viewModel = viewModel, hasCameraPermission = { true })

        composeRule.onNodeWithTag(SampleTestTags.START_SCAN_BUTTON).performClick()
        composeRule.waitForIdle()

        assertEquals(AppScreen.START, viewModel.uiState.value.screen)
        assertNull(viewModel.uiState.value.scannedCard)
        assertEquals("", viewModel.uiState.value.expiryInput)
        assertEquals("", viewModel.uiState.value.cardholderNameInput)
        assertEquals("", viewModel.uiState.value.securityCodeInput)
        assertEquals("", viewModel.uiState.value.phoneNumberInput)
    }

    @Test
    fun mainActivitySetsFlagSecureAndDoesNotSaveCardNumberInInstanceStateOnRotation() {
        val fakeCard = ScannedCard(
            number = "4242424242424242",
            expiryDate = ExpiryDate(12, 2028),
            brand = CardBrand.VISA,
            cardholderName = "TARO YAMADA",
        )
        MainActivity.testScannerFactoryOverride = CardScannerFactory(
            googlePayScanner = FakeCardScanner(
                method = CardScannerMethod.GOOGLE_PAY,
                available = true,
                result = CardScanResult.Success(fakeCard),
            ),
            mlKitScanner = null,
            googlePayEnabled = true,
        )

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val flags = activity.window.attributes.flags
            assertTrue(
                "MainActivity must have FLAG_SECURE set",
                (flags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
            )

            val savedBundle = Bundle()
            controller.saveInstanceState(savedBundle)
            val serialized = dumpBundleToString(savedBundle)
            assertFalse(
                "Saved instance state must never contain full card number",
                serialized.contains("4242424242424242"),
            )

            val recreatedController = Robolectric.buildActivity(MainActivity::class.java)
                .create(savedBundle)
                .start()
                .resume()
            try {
                val recreatedActivity = recreatedController.get()
                val recreatedFlags = recreatedActivity.window.attributes.flags
                assertTrue(
                    "Recreated MainActivity must still have FLAG_SECURE set",
                    (recreatedFlags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
                )
                val postRotationBundle = Bundle()
                recreatedController.saveInstanceState(postRotationBundle)
                assertFalse(
                    "Saved instance state after rotation must never contain card number",
                    dumpBundleToString(postRotationBundle).contains("4242424242424242"),
                )
            } finally {
                recreatedController.pause().stop().destroy()
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun sampleAppMergedManifestHasNoInternetPermission() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val packageInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS,
        )
        val permissions = packageInfo.requestedPermissions?.toList().orEmpty()
        assertFalse(
            "Sample app merged manifest must not contain INTERNET permission, found: $permissions",
            permissions.contains(android.Manifest.permission.INTERNET),
        )
    }

    @Test
    fun misreadNumberCanBeCorrectedOnConfirmationScreen() {
        // The scanner may assemble a wrong number; the user compares it with the card and fixes it.
        val fakeCard = ScannedCard(
            number = "4111111111111111",
            expiryDate = ExpiryDate(month = 12, year = 2028),
            brand = CardBrand.VISA,
            cardholderName = "TARO YAMADA",
        )
        val viewModel = createViewModel(
            googlePay = null,
            mlKit = FakeCardScanner(CardScannerMethod.ML_KIT, available = true, result = CardScanResult.Success(fakeCard)),
        )
        setAppContent(viewModel)
        composeRule.onNodeWithTag(SampleTestTags.START_SCAN_BUTTON).performClick()
        composeRule.waitForIdle()

        // A typo (fails Luhn) shows an error and blocks confirmation.
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_NUMBER_INPUT).performTextClearance()
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_NUMBER_INPUT).performTextInput("4111111111111112")
        composeRule.waitForIdle()
        assertEquals("カード番号が正しくありません。カードと見比べて直してください", viewModel.uiState.value.cardNumberError)
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_SECURITY_CODE_INPUT).performScrollTo().performTextInput("123")
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_PHONE_INPUT).performScrollTo().performTextInput("090-1234-5678")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_SUBMIT_BUTTON).performScrollTo().assertIsNotEnabled()

        // The corrected number is accepted; the brand follows the number.
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_NUMBER_INPUT).performScrollTo().performTextClearance()
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_NUMBER_INPUT).performTextInput("5555 5555 5555 4444")
        composeRule.waitForIdle()
        assertNull(viewModel.uiState.value.cardNumberError)
        assertEquals("5555555555554444", viewModel.uiState.value.cardNumberInput)
        assertEquals(CardBrand.MASTERCARD, viewModel.uiState.value.scannedCard?.brand)
        composeRule.onNodeWithTag(SampleTestTags.CONFIRM_SUBMIT_BUTTON).performScrollTo().assertIsEnabled().performClick()
        composeRule.waitForIdle()

        assertEquals(AppScreen.COMPLETED, viewModel.uiState.value.screen)
        assertEquals("5555555555554444", viewModel.uiState.value.scannedCard?.number)
        assertEquals("", viewModel.uiState.value.cardNumberInput)
        composeRule.onNodeWithTag(SampleTestTags.COMPLETED_MASKED_NUMBER)
            .assertTextContains("4444", substring = true)
    }

    @Test
    fun cardNumberIsShownInCardGroups() {
        assertEquals("4111 1111 1111 1111", CardNumberVisualTransformation.format("4111111111111111"))
        assertEquals("3782 822463 10005", CardNumberVisualTransformation.format("378282246310005"))
        assertEquals("3056 930902 5904", CardNumberVisualTransformation.format("30569309025904"))
        assertEquals("4111 11", CardNumberVisualTransformation.format("411111"))
        val transformed = CardNumberVisualTransformation.filter(androidx.compose.ui.text.AnnotatedString("41111111"))
        assertEquals("4111 1111", transformed.text.text)
        assertEquals(5, transformed.offsetMapping.originalToTransformed(4))
        assertEquals(9, transformed.offsetMapping.originalToTransformed(8))
        assertEquals(4, transformed.offsetMapping.transformedToOriginal(5))
    }

    private fun createViewModel(
        googlePay: CardScanner?,
        mlKit: CardScanner?,
    ): CardScanViewModel {
        // Tests that pass a Google Pay scanner exercise the Google Pay path, so it is enabled for them.
        val factory = CardScannerFactory(googlePay, mlKit, googlePayEnabled = googlePay != null)
        return CardScanViewModel(
            scannerResolver = { factory.resolveScanner() },
            fallbackAfterGooglePayResolver = { factory.resolveFallbackAfterGooglePay() },
            config = CardScanConfig(),
            clock = fixedClock,
        )
    }

    private fun setAppContent(
        viewModel: CardScanViewModel,
        hasCameraPermission: () -> Boolean = { true },
        onRequestCameraPermission: () -> Unit = {},
    ) {
        composeRule.setContent {
            val state by viewModel.uiState.collectAsStateWithLifecycle()
            CardScanAppContent(
                uiState = state,
                onStartScan = {
                    viewModel.onStartScanClicked(
                        host = dummyHost,
                        hasCameraPermission = hasCameraPermission,
                        requestCameraPermission = onRequestCameraPermission,
                    )
                },
                onOpenManualEntry = { viewModel.openManualEntry() },
                onConfirmationCardNumberChanged = viewModel::onConfirmationCardNumberChanged,
                onConfirmationExpiryChanged = viewModel::onConfirmationExpiryChanged,
                onConfirmationCardholderNameChanged = viewModel::onConfirmationCardholderNameChanged,
                onConfirmationSecurityCodeChanged = viewModel::onConfirmationSecurityCodeChanged,
                onConfirmationPhoneNumberChanged = viewModel::onConfirmationPhoneNumberChanged,
                onConfirmCard = viewModel::onConfirmCardClicked,
                onManualCardNumberChanged = viewModel::onManualCardNumberChanged,
                onManualExpiryChanged = viewModel::onManualExpiryChanged,
                onManualCardholderNameChanged = viewModel::onManualCardholderNameChanged,
                onManualSecurityCodeChanged = viewModel::onManualSecurityCodeChanged,
                onManualPhoneNumberChanged = viewModel::onManualPhoneNumberChanged,
                onSubmitManualEntry = viewModel::onSubmitManualEntry,
                onResetToStart = viewModel::onResetToStart,
            )
        }
    }

    private fun dumpBundleToString(bundle: Bundle): String {
        val sb = StringBuilder()
        for (key in bundle.keySet()) {
            @Suppress("DEPRECATION")
            val value = bundle.get(key)
            sb.append(key).append('=').append(value).append('\n')
            if (value is Bundle) {
                sb.append(dumpBundleToString(value))
            }
        }
        return sb.toString()
    }

    private class FakeCardScanner(
        override val method: CardScannerMethod,
        private val available: Boolean,
        private val result: CardScanResult = CardScanResult.Cancelled,
    ) : CardScanner {
        override val requiresCameraPermission: Boolean = method == CardScannerMethod.ML_KIT
        override suspend fun isAvailable(): Boolean = available
        override suspend fun scan(host: CardScanHost): CardScanResult = result
    }
}
