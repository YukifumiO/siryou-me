package com.mimamoruca.cardscan.sample

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.mimamoruca.cardscan.core.CardBrand
import com.mimamoruca.cardscan.core.CardBrandDetector
import com.mimamoruca.cardscan.core.CardInputValidator
import com.mimamoruca.cardscan.core.CardNumberGroupVoter
import com.mimamoruca.cardscan.core.CardScanConfig
import com.mimamoruca.cardscan.core.CardScanError
import com.mimamoruca.cardscan.core.CardScanHost
import com.mimamoruca.cardscan.core.CardScanResult
import com.mimamoruca.cardscan.core.CardScanner
import com.mimamoruca.cardscan.core.CardScannerMethod
import com.mimamoruca.cardscan.core.ExpiryDate
import com.mimamoruca.cardscan.core.LuhnValidator
import com.mimamoruca.cardscan.core.ManualEntryReason
import com.mimamoruca.cardscan.core.ScannedCard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Clock

enum class AppScreen {
    START,
    CONFIRMATION,
    MANUAL_ENTRY,
    COMPLETED,
}

/**
 * Ephemeral in-memory UI state.
 * Security invariant: Never persisted to instance state, local storage, or clipboard.
 */
data class CardScanUiState(
    val screen: AppScreen = AppScreen.START,
    val selectedMethod: CardScannerMethod? = null,
    val isScanning: Boolean = false,
    val scannedCard: ScannedCard? = null,
    /** Full number shown and editable on the confirmation screen (OCR may misread digits). */
    val cardNumberInput: String = "",
    val cardNumberError: String? = null,
    val expiryInput: String = "",
    val expiryRequiresInput: Boolean = false,
    val expiryError: String? = null,
    val cardholderNameInput: String = "",
    val cardholderNameRequiresInput: Boolean = false,
    val cardholderNameError: String? = null,
    val securityCodeInput: String = "",
    val securityCodeError: String? = null,
    val phoneNumberInput: String = "",
    val phoneNumberError: String? = null,
    val canConfirm: Boolean = false,
    val completedMaskedPhoneNumber: String = "",
    val manualCardNumberInput: String = "",
    val manualExpiryInput: String = "",
    val manualCardholderNameInput: String = "",
    val manualSecurityCodeInput: String = "",
    val manualPhoneNumberInput: String = "",
    val manualEntryBanner: String? = null,
    val manualNumberError: String? = null,
    val manualExpiryError: String? = null,
    val manualCardholderNameError: String? = null,
    val manualSecurityCodeError: String? = null,
    val manualPhoneNumberError: String? = null,
    val canSubmitManualEntry: Boolean = false,
    val statusMessage: String? = null,
) {
    override fun toString(): String {
        return "CardScanUiState(screen=$screen, selectedMethod=$selectedMethod, isScanning=$isScanning, " +
            "scannedCard=$scannedCard, canConfirm=$canConfirm, canSubmitManualEntry=$canSubmitManualEntry)"
    }
}

class CardScanViewModel(
    private val scannerResolver: suspend () -> CardScanner,
    private val fallbackAfterGooglePayResolver: suspend () -> CardScanner,
    private val config: CardScanConfig = CardScanConfig(),
    private val clock: Clock = Clock.systemDefaultZone(),
) : ViewModel() {

    private val _uiState = MutableStateFlow(CardScanUiState())
    val uiState: StateFlow<CardScanUiState> = _uiState.asStateFlow()

    private var activeScanner: CardScanner? = null

    init {
        refreshAvailableScanner()
    }

    fun refreshAvailableScanner() {
        viewModelScope.launch {
            val scanner = scannerResolver()
            activeScanner = scanner
            _uiState.update { it.copy(selectedMethod = scanner.method) }
        }
    }

    /**
     * Starts scanning using the resolved [CardScanner].
     * Requests camera permission ONLY when the selected scanner requires it (ML Kit).
     */
    fun onStartScanClicked(
        host: CardScanHost,
        hasCameraPermission: () -> Boolean,
        requestCameraPermission: () -> Unit,
    ) {
        viewModelScope.launch {
            val scanner = activeScanner ?: scannerResolver().also { activeScanner = it }
            _uiState.update { it.copy(selectedMethod = scanner.method, statusMessage = null) }

            if (scanner.method == CardScannerMethod.MANUAL_ENTRY) {
                openManualEntry(ManualEntryReason.SCANNER_UNAVAILABLE)
                return@launch
            }

            if (scanner.requiresCameraPermission && !hasCameraPermission()) {
                requestCameraPermission()
                return@launch
            }

            executeScan(scanner, host, hasCameraPermission, requestCameraPermission)
        }
    }

    fun onCameraPermissionResult(
        granted: Boolean,
        host: CardScanHost,
    ) {
        if (!granted) {
            openManualEntry(ManualEntryReason.CAMERA_PERMISSION_DENIED)
            return
        }

        viewModelScope.launch {
            val scanner = activeScanner ?: scannerResolver().also { activeScanner = it }
            executeScan(
                scanner = scanner,
                host = host,
                hasCameraPermission = { true },
                requestCameraPermission = {},
            )
        }
    }

    private suspend fun executeScan(
        scanner: CardScanner,
        host: CardScanHost,
        hasCameraPermission: () -> Boolean,
        requestCameraPermission: () -> Unit,
    ) {
        _uiState.update { it.copy(isScanning = true, statusMessage = null) }
        SampleDebug.log { "scan start: method=${scanner.method}" }
        val result = scanner.scan(host)
        SampleDebug.log {
            "scan finished: method=${scanner.method} result=${result::class.simpleName}" +
                ((result as? CardScanResult.Error)?.let { " error=${it.error}" } ?: "") +
                ((result as? CardScanResult.ManualEntryRequested)?.let { " reason=${it.reason}" } ?: "")
        }
        _uiState.update { it.copy(isScanning = false) }

        when (result) {
            is CardScanResult.Success -> {
                moveToConfirmation(card = result.card)
            }
            CardScanResult.Cancelled -> {
                _uiState.update {
                    CardScanUiState(
                        screen = AppScreen.START,
                        selectedMethod = it.selectedMethod,
                        statusMessage = "読み取りをキャンセルしました",
                    )
                }
            }
            is CardScanResult.ManualEntryRequested -> {
                openManualEntry(result.reason)
            }
            is CardScanResult.Error -> {
                if (scanner.method == CardScannerMethod.GOOGLE_PAY &&
                    result.error == CardScanError.API_UNAVAILABLE
                ) {
                    val fallback = fallbackAfterGooglePayResolver()
                    activeScanner = fallback
                    _uiState.update { it.copy(selectedMethod = fallback.method) }
                    if (fallback.method == CardScannerMethod.MANUAL_ENTRY) {
                        openManualEntry(ManualEntryReason.SCANNER_UNAVAILABLE)
                    } else if (fallback.requiresCameraPermission && !hasCameraPermission()) {
                        requestCameraPermission()
                    } else {
                        executeScan(fallback, host, hasCameraPermission, requestCameraPermission)
                    }
                } else {
                    openManualEntry(ManualEntryReason.SCANNER_UNAVAILABLE)
                }
            }
        }
    }

    private fun moveToConfirmation(
        card: ScannedCard,
        initialSecurityCode: String = "",
        initialPhoneNumber: String = "",
    ) {
        val expiryDate = card.expiryDate
        val formattedExpiry = expiryDate?.toFormattedMmYy().orEmpty()
        val missingExpiry = expiryDate == null
        val expiryError = when {
            expiryDate == null -> null
            expiryDate.isExpired(clock) -> "有効期限が切れています"
            else -> null
        }

        val initialName = card.cardholderName.orEmpty()
        val missingName = initialName.isBlank()
        val nameError = if (initialName.isNotBlank() && !CardInputValidator.isValidCardholderName(initialName)) {
            "名義人は半角英字（ローマ字）で入力してください"
        } else {
            null
        }

        val canConfirm = computeCanConfirm(
            card = card,
            expiryInput = formattedExpiry,
            cardholderNameInput = initialName,
            securityCodeInput = initialSecurityCode,
            phoneNumberInput = initialPhoneNumber,
        )

        _uiState.update {
            it.copy(
                screen = AppScreen.CONFIRMATION,
                scannedCard = card,
                cardNumberInput = card.number,
                cardNumberError = validateCardNumberError(card.number),
                expiryInput = formattedExpiry,
                expiryRequiresInput = missingExpiry,
                expiryError = expiryError,
                cardholderNameInput = initialName,
                cardholderNameRequiresInput = missingName,
                cardholderNameError = nameError,
                securityCodeInput = initialSecurityCode,
                securityCodeError = null,
                phoneNumberInput = initialPhoneNumber,
                phoneNumberError = null,
                canConfirm = canConfirm,
                completedMaskedPhoneNumber = "",
                manualCardNumberInput = "",
                manualExpiryInput = "",
                manualCardholderNameInput = "",
                manualSecurityCodeInput = "",
                manualPhoneNumberInput = "",
                manualEntryBanner = null,
                manualNumberError = null,
                manualExpiryError = null,
                manualCardholderNameError = null,
                manualSecurityCodeError = null,
                manualPhoneNumberError = null,
                canSubmitManualEntry = false,
                statusMessage = null,
            )
        }
    }

    /** The user corrects a misread card number on the confirmation screen. */
    fun onConfirmationCardNumberChanged(input: String) {
        val digits = input.filter { it in '0'..'9' }.take(config.maxCardNumberLength)
        val error = validateCardNumberError(digits)
        _uiState.update { state ->
            val updatedCard = state.scannedCard?.copy(
                number = digits,
                brand = CardBrandDetector.detect(digits),
            )
            state.copy(
                cardNumberInput = digits,
                cardNumberError = error,
                scannedCard = updatedCard,
                canConfirm = computeCanConfirm(
                    card = updatedCard,
                    expiryInput = state.expiryInput,
                    cardholderNameInput = state.cardholderNameInput,
                    securityCodeInput = state.securityCodeInput,
                    phoneNumberInput = state.phoneNumberInput,
                ),
            )
        }
    }

    private fun validateCardNumberError(digits: String): String? = when {
        digits.isBlank() -> "カード番号を入力してください"
        digits.length !in config.minCardNumberLength..config.maxCardNumberLength ->
            "カード番号は${config.minCardNumberLength}〜${config.maxCardNumberLength}桁です。カードと見比べて直してください"
        !CardNumberGroupVoter.isPlausibleCardNumber(digits) ->
            "カード番号が正しくありません。カードと見比べて直してください"
        else -> null
    }

    fun onConfirmationExpiryChanged(input: String) {
        val sanitized = input.filter { it.isDigit() || it == '/' || it == '-' }.take(7)
        val parsed = ExpiryDate.parseUserInput(sanitized)
        val error = when {
            sanitized.isBlank() -> "有効期限（MM/YY）を入力してください"
            parsed == null -> "MM/YY の形式で正しく入力してください"
            parsed.isExpired(clock) -> "有効期限が切れています"
            else -> null
        }
        _uiState.update { state ->
            val updatedCard = state.scannedCard?.copy(expiryDate = parsed)
            state.copy(
                expiryInput = sanitized,
                expiryRequiresInput = sanitized.isBlank(),
                expiryError = error,
                scannedCard = updatedCard,
                canConfirm = computeCanConfirm(
                    card = updatedCard,
                    expiryInput = sanitized,
                    cardholderNameInput = state.cardholderNameInput,
                    securityCodeInput = state.securityCodeInput,
                    phoneNumberInput = state.phoneNumberInput,
                ),
            )
        }
    }

    fun onConfirmationCardholderNameChanged(input: String) {
        val sanitized = input.filter { it in 'A'..'Z' || it in 'a'..'z' || it == ' ' || it == '-' || it == '.' || it == '\'' }
            .uppercase()
            .take(50)
        val error = when {
            sanitized.isBlank() -> "カード名義人（ローマ字）を入力してください"
            !CardInputValidator.isValidCardholderName(sanitized) ->
                "名義人は2文字以上の半角英字（ローマ字）で入力してください"
            else -> null
        }
        _uiState.update { state ->
            val normalized = sanitized.takeIf { CardInputValidator.isValidCardholderName(it) }
                ?.let { CardInputValidator.normalizeCardholderName(it) }
            val updatedCard = state.scannedCard?.copy(cardholderName = normalized)
            state.copy(
                cardholderNameInput = sanitized,
                cardholderNameRequiresInput = sanitized.isBlank(),
                cardholderNameError = error,
                scannedCard = updatedCard,
                canConfirm = computeCanConfirm(
                    card = updatedCard,
                    expiryInput = state.expiryInput,
                    cardholderNameInput = sanitized,
                    securityCodeInput = state.securityCodeInput,
                    phoneNumberInput = state.phoneNumberInput,
                ),
            )
        }
    }

    fun onConfirmationSecurityCodeChanged(input: String) {
        val brand = _uiState.value.scannedCard?.brand ?: CardBrand.UNKNOWN
        val maxLen = CardInputValidator.expectedSecurityCodeLengthRange(brand).last
        val digits = input.filter { it in '0'..'9' }.take(maxLen)
        val error = validateSecurityCodeError(digits, brand)
        _uiState.update { state ->
            state.copy(
                securityCodeInput = digits,
                securityCodeError = error,
                canConfirm = computeCanConfirm(
                    card = state.scannedCard,
                    expiryInput = state.expiryInput,
                    cardholderNameInput = state.cardholderNameInput,
                    securityCodeInput = digits,
                    phoneNumberInput = state.phoneNumberInput,
                ),
            )
        }
    }

    fun onConfirmationPhoneNumberChanged(input: String) {
        val sanitized = input.filter { it in '0'..'9' || it == '-' || it == ' ' }.take(15)
        val error = when {
            sanitized.isBlank() -> "電話番号を入力してください"
            !CardInputValidator.isValidPhoneNumber(sanitized) ->
                "0から始まる10〜11桁の電話番号を入力してください"
            else -> null
        }
        _uiState.update { state ->
            state.copy(
                phoneNumberInput = sanitized,
                phoneNumberError = error,
                canConfirm = computeCanConfirm(
                    card = state.scannedCard,
                    expiryInput = state.expiryInput,
                    cardholderNameInput = state.cardholderNameInput,
                    securityCodeInput = state.securityCodeInput,
                    phoneNumberInput = sanitized,
                ),
            )
        }
    }

    fun onConfirmCardClicked() {
        val state = _uiState.value
        val card = state.scannedCard ?: return

        val numberError = validateCardNumberError(card.number)
        val parsedExpiry = ExpiryDate.parseUserInput(state.expiryInput)
        val expiryError = when {
            state.expiryInput.isBlank() -> "有効期限（MM/YY）を入力してください"
            parsedExpiry == null -> "MM/YY の形式で正しく入力してください"
            parsedExpiry.isExpired(clock) -> "有効期限が切れています"
            else -> null
        }
        val nameError = when {
            state.cardholderNameInput.isBlank() -> "カード名義人（ローマ字）を入力してください"
            !CardInputValidator.isValidCardholderName(state.cardholderNameInput) ->
                "名義人は2文字以上の半角英字（ローマ字）で入力してください"
            else -> null
        }
        val securityCodeError = validateSecurityCodeError(state.securityCodeInput, card.brand)
        val phoneError = when {
            state.phoneNumberInput.isBlank() -> "電話番号を入力してください"
            !CardInputValidator.isValidPhoneNumber(state.phoneNumberInput) ->
                "0から始まる10〜11桁の電話番号を入力してください"
            else -> null
        }

        if (numberError != null || expiryError != null || nameError != null || securityCodeError != null ||
            phoneError != null || parsedExpiry == null
        ) {
            _uiState.update {
                it.copy(
                    cardNumberError = numberError,
                    expiryRequiresInput = state.expiryInput.isBlank(),
                    expiryError = expiryError,
                    cardholderNameRequiresInput = state.cardholderNameInput.isBlank(),
                    cardholderNameError = nameError,
                    securityCodeError = securityCodeError,
                    phoneNumberError = phoneError,
                    canConfirm = false,
                )
            }
            return
        }

        val normalizedName = CardInputValidator.normalizeCardholderName(state.cardholderNameInput)
        val maskedPhone = CardInputValidator.maskPhoneNumber(state.phoneNumberInput)

        // Clear raw security code and raw phone number from UI state upon completion
        _uiState.update {
            it.copy(
                screen = AppScreen.COMPLETED,
                cardNumberInput = "",
                scannedCard = card.copy(
                    expiryDate = parsedExpiry,
                    cardholderName = normalizedName,
                ),
                expiryError = null,
                cardholderNameError = null,
                securityCodeInput = "",
                securityCodeError = null,
                phoneNumberInput = "",
                phoneNumberError = null,
                completedMaskedPhoneNumber = maskedPhone,
            )
        }
    }

    fun openManualEntry(reason: ManualEntryReason = ManualEntryReason.USER_SELECTED) {
        val banner = when (reason) {
            ManualEntryReason.CAMERA_PERMISSION_DENIED ->
                "カメラの権限が許可されませんでした。カード情報を手で入力してください。"
            ManualEntryReason.SCANNER_UNAVAILABLE ->
                "カメラでの読み取りを利用できないため、手で入力してください。"
            ManualEntryReason.TIMEOUT ->
                "読み取りに時間がかかったため、手入力画面を開きました。"
            ManualEntryReason.USER_SELECTED -> null
        }
        _uiState.update {
            CardScanUiState(
                screen = AppScreen.MANUAL_ENTRY,
                selectedMethod = it.selectedMethod,
                manualEntryBanner = banner,
            )
        }
    }

    fun onManualCardNumberChanged(input: String) {
        val digits = input.filter { it in '0'..'9' }.take(config.maxCardNumberLength)
        val brand = CardBrandDetector.detect(digits)
        val numberError = when {
            digits.isEmpty() -> null
            digits.length !in config.minCardNumberLength..config.maxCardNumberLength ->
                "カード番号は${config.minCardNumberLength}〜${config.maxCardNumberLength}桁で入力してください"
            !LuhnValidator.isValid(digits) ->
                "カード番号が正しくありません。もう一度ご確認ください"
            else -> null
        }
        _uiState.update { state ->
            val maxCvc = CardInputValidator.expectedSecurityCodeLengthRange(brand).last
            val trimmedCvc = state.manualSecurityCodeInput.take(maxCvc)
            val cvcError = if (trimmedCvc.isEmpty()) null else validateSecurityCodeError(trimmedCvc, brand)
            state.copy(
                manualCardNumberInput = digits,
                manualNumberError = numberError,
                manualSecurityCodeInput = trimmedCvc,
                manualSecurityCodeError = cvcError,
                canSubmitManualEntry = computeCanSubmitManualEntry(
                    numberInput = digits,
                    expiryInput = state.manualExpiryInput,
                    nameInput = state.manualCardholderNameInput,
                    securityCodeInput = trimmedCvc,
                    phoneInput = state.manualPhoneNumberInput,
                ),
            )
        }
    }

    fun onManualExpiryChanged(input: String) {
        val sanitized = input.filter { it.isDigit() || it == '/' || it == '-' }.take(7)
        val parsed = ExpiryDate.parseUserInput(sanitized)
        val expiryError = when {
            sanitized.isBlank() -> null
            parsed == null -> "MM/YY の形式で正しく入力してください"
            parsed.isExpired(clock) -> "有効期限が切れています"
            else -> null
        }
        _uiState.update { state ->
            state.copy(
                manualExpiryInput = sanitized,
                manualExpiryError = expiryError,
                canSubmitManualEntry = computeCanSubmitManualEntry(
                    numberInput = state.manualCardNumberInput,
                    expiryInput = sanitized,
                    nameInput = state.manualCardholderNameInput,
                    securityCodeInput = state.manualSecurityCodeInput,
                    phoneInput = state.manualPhoneNumberInput,
                ),
            )
        }
    }

    fun onManualCardholderNameChanged(input: String) {
        val sanitized = input.filter { it in 'A'..'Z' || it in 'a'..'z' || it == ' ' || it == '-' || it == '.' || it == '\'' }
            .uppercase()
            .take(50)
        val nameError = when {
            sanitized.isBlank() -> null
            !CardInputValidator.isValidCardholderName(sanitized) ->
                "名義人は2文字以上の半角英字（ローマ字）で入力してください"
            else -> null
        }
        _uiState.update { state ->
            state.copy(
                manualCardholderNameInput = sanitized,
                manualCardholderNameError = nameError,
                canSubmitManualEntry = computeCanSubmitManualEntry(
                    numberInput = state.manualCardNumberInput,
                    expiryInput = state.manualExpiryInput,
                    nameInput = sanitized,
                    securityCodeInput = state.manualSecurityCodeInput,
                    phoneInput = state.manualPhoneNumberInput,
                ),
            )
        }
    }

    fun onManualSecurityCodeChanged(input: String) {
        val brand = CardBrandDetector.detect(_uiState.value.manualCardNumberInput)
        val maxLen = CardInputValidator.expectedSecurityCodeLengthRange(brand).last
        val digits = input.filter { it in '0'..'9' }.take(maxLen)
        val error = if (digits.isEmpty()) null else validateSecurityCodeError(digits, brand)
        _uiState.update { state ->
            state.copy(
                manualSecurityCodeInput = digits,
                manualSecurityCodeError = error,
                canSubmitManualEntry = computeCanSubmitManualEntry(
                    numberInput = state.manualCardNumberInput,
                    expiryInput = state.manualExpiryInput,
                    nameInput = state.manualCardholderNameInput,
                    securityCodeInput = digits,
                    phoneInput = state.manualPhoneNumberInput,
                ),
            )
        }
    }

    fun onManualPhoneNumberChanged(input: String) {
        val sanitized = input.filter { it in '0'..'9' || it == '-' || it == ' ' }.take(15)
        val error = when {
            sanitized.isBlank() -> null
            !CardInputValidator.isValidPhoneNumber(sanitized) ->
                "0から始まる10〜11桁の電話番号を入力してください"
            else -> null
        }
        _uiState.update { state ->
            state.copy(
                manualPhoneNumberInput = sanitized,
                manualPhoneNumberError = error,
                canSubmitManualEntry = computeCanSubmitManualEntry(
                    numberInput = state.manualCardNumberInput,
                    expiryInput = state.manualExpiryInput,
                    nameInput = state.manualCardholderNameInput,
                    securityCodeInput = state.manualSecurityCodeInput,
                    phoneInput = sanitized,
                ),
            )
        }
    }

    fun onSubmitManualEntry() {
        val state = _uiState.value
        val digits = state.manualCardNumberInput.filter { it in '0'..'9' }
        val brand: CardBrand = CardBrandDetector.detect(digits)

        val numberError = when {
            digits.length !in config.minCardNumberLength..config.maxCardNumberLength ->
                "カード番号は${config.minCardNumberLength}〜${config.maxCardNumberLength}桁で入力してください"
            !LuhnValidator.isValid(digits) ->
                "カード番号が正しくありません。もう一度ご確認ください"
            else -> null
        }

        val parsedExpiry = ExpiryDate.parseUserInput(state.manualExpiryInput)
        val expiryError = when {
            state.manualExpiryInput.isBlank() -> "有効期限（MM/YY）を入力してください"
            parsedExpiry == null -> "MM/YY の形式で正しく入力してください"
            parsedExpiry.isExpired(clock) -> "有効期限が切れています"
            else -> null
        }

        val nameError = when {
            state.manualCardholderNameInput.isBlank() -> "カード名義人（ローマ字）を入力してください"
            !CardInputValidator.isValidCardholderName(state.manualCardholderNameInput) ->
                "名義人は2文字以上の半角英字（ローマ字）で入力してください"
            else -> null
        }

        val securityCodeError = validateSecurityCodeError(state.manualSecurityCodeInput, brand)

        val phoneError = when {
            state.manualPhoneNumberInput.isBlank() -> "電話番号を入力してください"
            !CardInputValidator.isValidPhoneNumber(state.manualPhoneNumberInput) ->
                "0から始まる10〜11桁の電話番号を入力してください"
            else -> null
        }

        if (numberError != null || expiryError != null || nameError != null ||
            securityCodeError != null || phoneError != null || parsedExpiry == null
        ) {
            _uiState.update {
                it.copy(
                    manualNumberError = numberError,
                    manualExpiryError = expiryError,
                    manualCardholderNameError = nameError,
                    manualSecurityCodeError = securityCodeError,
                    manualPhoneNumberError = phoneError,
                    canSubmitManualEntry = false,
                )
            }
            return
        }

        val card = ScannedCard(
            number = digits,
            expiryDate = parsedExpiry,
            brand = brand,
            cardholderName = CardInputValidator.normalizeCardholderName(state.manualCardholderNameInput),
        )
        moveToConfirmation(
            card = card,
            initialSecurityCode = state.manualSecurityCodeInput,
            initialPhoneNumber = state.manualPhoneNumberInput,
        )
    }

    fun onResetToStart() {
        _uiState.update {
            CardScanUiState(
                screen = AppScreen.START,
                selectedMethod = it.selectedMethod,
            )
        }
    }

    private fun validateSecurityCodeError(input: String, brand: CardBrand): String? {
        val range = CardInputValidator.expectedSecurityCodeLengthRange(brand)
        return when {
            input.isBlank() -> "セキュリティコードを入力してください"
            !CardInputValidator.isValidSecurityCode(input, brand) -> {
                if (range.first == range.last) {
                    "セキュリティコードは${range.first}桁の数字で入力してください"
                } else {
                    "セキュリティコードは${range.first}〜${range.last}桁の数字で入力してください"
                }
            }
            else -> null
        }
    }

    private fun computeCanConfirm(
        card: ScannedCard?,
        expiryInput: String,
        cardholderNameInput: String,
        securityCodeInput: String,
        phoneNumberInput: String,
    ): Boolean {
        if (card == null) return false
        if (validateCardNumberError(card.number) != null) return false
        val parsedExpiry = ExpiryDate.parseUserInput(expiryInput) ?: return false
        if (parsedExpiry.isExpired(clock)) return false
        if (!CardInputValidator.isValidCardholderName(cardholderNameInput)) return false
        if (!CardInputValidator.isValidSecurityCode(securityCodeInput, card.brand)) return false
        if (!CardInputValidator.isValidPhoneNumber(phoneNumberInput)) return false
        return true
    }

    private fun computeCanSubmitManualEntry(
        numberInput: String,
        expiryInput: String,
        nameInput: String,
        securityCodeInput: String,
        phoneInput: String,
    ): Boolean {
        val digits = numberInput.filter { it in '0'..'9' }
        if (digits.length !in config.minCardNumberLength..config.maxCardNumberLength) return false
        if (!LuhnValidator.isValid(digits)) return false
        val brand = CardBrandDetector.detect(digits)
        val parsedExpiry = ExpiryDate.parseUserInput(expiryInput) ?: return false
        if (parsedExpiry.isExpired(clock)) return false
        if (!CardInputValidator.isValidCardholderName(nameInput)) return false
        if (!CardInputValidator.isValidSecurityCode(securityCodeInput, brand)) return false
        if (!CardInputValidator.isValidPhoneNumber(phoneInput)) return false
        return true
    }

    companion object {
        fun provideFactory(
            scannerFactory: CardScannerFactory,
            config: CardScanConfig = CardScanConfig(),
            clock: Clock = Clock.systemDefaultZone(),
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return CardScanViewModel(
                    scannerResolver = { scannerFactory.resolveScanner() },
                    fallbackAfterGooglePayResolver = { scannerFactory.resolveFallbackAfterGooglePay() },
                    config = config,
                    clock = clock,
                ) as T
            }
        }
    }
}
