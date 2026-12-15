package com.mimamoruca.cardscan.googlepay

import android.util.Log

/**
 * Debug source set only: why the Google Pay Payment Card Recognition path was or was not used.
 * Never pass card data. Filter with: adb logcat -s CardScanDebug
 */
internal object GooglePayDebugLog {
    private const val TAG = "CardScanDebug"

    inline fun d(message: () -> String) {
        Log.d(TAG, "[googlepay] " + message())
    }

    inline fun w(error: Throwable, message: () -> String) {
        Log.w(TAG, "[googlepay] " + message(), error)
    }
}
