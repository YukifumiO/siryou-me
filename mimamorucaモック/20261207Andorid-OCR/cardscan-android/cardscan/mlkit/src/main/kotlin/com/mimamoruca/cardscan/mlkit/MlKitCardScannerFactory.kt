package com.mimamoruca.cardscan.mlkit

import android.content.Context
import com.mimamoruca.cardscan.core.CardScanConfig
import com.mimamoruca.cardscan.core.CardScanner

/**
 * Public entry point for the CameraX + bundled ML Kit card scanner.
 * All implementation classes in this module are internal.
 */
object MlKitCardScannerFactory {
    fun create(
        context: Context,
        config: CardScanConfig = CardScanConfig(),
    ): CardScanner {
        val appContext = context.applicationContext
        return MlKitCardScanner(
            config = config,
            availabilityChecker = AndroidCameraAvailabilityChecker(appContext),
        )
    }
}
