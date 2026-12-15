package com.mimamoruca.cardscan.sample

import android.content.Context
import androidx.activity.ComponentActivity
import com.mimamoruca.cardscan.core.CardScanConfig
import com.mimamoruca.cardscan.core.CardScanHost
import com.mimamoruca.cardscan.core.CardScanner
import com.mimamoruca.cardscan.core.CardScannerSelector
import com.mimamoruca.cardscan.core.ManualEntryFallbackScanner
import com.mimamoruca.cardscan.googlepay.GooglePayCardScannerFactory
import com.mimamoruca.cardscan.mlkit.MlKitCardScannerFactory

/**
 * Wraps a ComponentActivity as a platform-neutral [CardScanHost].
 */
class ActivityCardScanHost(
    private val activity: ComponentActivity,
) : CardScanHost {
    override val platformHost: Any
        get() = activity
}

/**
 * Single composition root deciding which [CardScanner] implementation to use.
 *
 * - Standard: bundled ML Kit + CameraX (:cardscan:mlkit).
 * - Google Pay Payment Card Recognition API (:cardscan:googlepay) only when [googlePayEnabled]
 *   ([CardScanConfig.googlePayEnabled], off by default) and available; otherwise ML Kit.
 * - Manual entry when neither can be used.
 *
 * All other code in :sample-app depends ONLY on :cardscan:core's [CardScanner] interface.
 */
class CardScannerFactory(
    private val googlePayScanner: CardScanner?,
    private val mlKitScanner: CardScanner?,
    private val manualEntryScanner: CardScanner = ManualEntryFallbackScanner(),
    private val googlePayEnabled: Boolean = false,
) {
    private val selector = CardScannerSelector(
        googlePayScanner = googlePayScanner,
        mlKitScanner = mlKitScanner,
        manualEntryScanner = manualEntryScanner,
        googlePayEnabled = googlePayEnabled,
    )

    /**
     * Debug builds can force one path with the start screen switch ([SampleDebug.mode]);
     * release builds always use [ScannerMode.AUTO].
     */
    suspend fun resolveScanner(mode: ScannerMode = SampleDebug.mode): CardScanner {
        val scanner = when (mode) {
            ScannerMode.AUTO -> selector.select()
            // Returned even if unavailable, so the failure reason shows up in the debug log.
            ScannerMode.GOOGLE_ONLY -> googlePayScanner ?: manualEntryScanner
            ScannerMode.ML_KIT_ONLY -> mlKitScanner?.takeIf { it.isAvailable() } ?: manualEntryScanner
        }
        SampleDebug.log { "scanner resolved: mode=$mode googlePayEnabled=$googlePayEnabled -> ${scanner.method}" }
        return scanner
    }

    suspend fun resolveFallbackAfterGooglePay(mode: ScannerMode = SampleDebug.mode): CardScanner {
        val fallback = if (mode != ScannerMode.GOOGLE_ONLY && mlKitScanner != null && mlKitScanner.isAvailable()) {
            mlKitScanner
        } else {
            manualEntryScanner
        }
        SampleDebug.log { "Google Pay unavailable, fallback: mode=$mode -> ${fallback.method}" }
        return fallback
    }

    companion object {
        fun createDefault(
            context: Context,
            config: CardScanConfig = CardScanConfig(),
        ): CardScannerFactory {
            val appContext = context.applicationContext
            return CardScannerFactory(
                googlePayScanner = GooglePayCardScannerFactory.create(appContext, config),
                mlKitScanner = MlKitCardScannerFactory.create(appContext, config),
                googlePayEnabled = config.googlePayEnabled,
            )
        }
    }
}
