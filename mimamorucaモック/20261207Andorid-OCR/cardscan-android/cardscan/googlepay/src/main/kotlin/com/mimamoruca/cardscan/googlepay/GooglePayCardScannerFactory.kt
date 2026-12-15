package com.mimamoruca.cardscan.googlepay

import android.content.Context
import com.mimamoruca.cardscan.core.CardScanConfig
import com.mimamoruca.cardscan.core.CardScanner

/**
 * Public entry point for the Google Pay Payment Card Recognition API scanner.
 * All implementation classes in this module are internal.
 */
object GooglePayCardScannerFactory {
    fun create(
        context: Context,
        config: CardScanConfig = CardScanConfig(),
    ): CardScanner {
        val appContext = context.applicationContext
        val clientProvider = PlayServicesWalletClientProvider(appContext, config)
        return GooglePayCardScanner(
            config = config,
            availabilityChecker = PlayServicesGooglePayAvailabilityChecker(appContext, clientProvider),
            intentRequester = clientProvider,
        )
    }
}
