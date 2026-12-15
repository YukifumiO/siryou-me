package com.mimamoruca.cardscan.core

enum class CardScannerMethod {
    GOOGLE_PAY,
    ML_KIT,
    MANUAL_ENTRY,
}

enum class ManualEntryReason {
    USER_SELECTED,
    SCANNER_UNAVAILABLE,
    CAMERA_PERMISSION_DENIED,
    TIMEOUT,
}

enum class CardScanError {
    API_UNAVAILABLE,
    CAMERA_UNAVAILABLE,
    INVALID_HOST,
    SCAN_FAILED,
}

sealed interface CardScanResult {
    data class Success(val card: ScannedCard) : CardScanResult
    data object Cancelled : CardScanResult
    data class ManualEntryRequested(val reason: ManualEntryReason) : CardScanResult
    data class Error(val error: CardScanError) : CardScanResult
}

/**
 * Platform-neutral host handle passed to [CardScanner.scan].
 * Android callers wrap a ComponentActivity without forcing :cardscan:core to depend on Android.
 */
interface CardScanHost {
    val platformHost: Any
}

/**
 * Public abstraction for payment card scanning implementations.
 */
interface CardScanner {
    val method: CardScannerMethod
    val requiresCameraPermission: Boolean

    suspend fun isAvailable(): Boolean

    suspend fun scan(host: CardScanHost): CardScanResult
}

/**
 * Fallback scanner representing direct manual entry when neither Google Pay nor ML Kit is available.
 */
class ManualEntryFallbackScanner : CardScanner {
    override val method: CardScannerMethod = CardScannerMethod.MANUAL_ENTRY
    override val requiresCameraPermission: Boolean = false

    override suspend fun isAvailable(): Boolean = true

    override suspend fun scan(host: CardScanHost): CardScanResult {
        return CardScanResult.ManualEntryRequested(ManualEntryReason.SCANNER_UNAVAILABLE)
    }
}

/**
 * Selects the [CardScanner] to use:
 * 1. Google Pay Payment Card Recognition API — only when [googlePayEnabled] and available
 * 2. On-device ML Kit + CameraX (the standard)
 * 3. Manual entry fallback
 */
class CardScannerSelector(
    private val googlePayScanner: CardScanner?,
    private val mlKitScanner: CardScanner?,
    private val manualEntryScanner: CardScanner = ManualEntryFallbackScanner(),
    private val googlePayEnabled: Boolean = false,
) {
    suspend fun select(): CardScanner {
        if (googlePayEnabled && googlePayScanner != null && googlePayScanner.isAvailable()) {
            return googlePayScanner
        }
        if (mlKitScanner != null && mlKitScanner.isAvailable()) {
            return mlKitScanner
        }
        return manualEntryScanner
    }
}
