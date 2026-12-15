package com.mimamoruca.cardscan.mlkit

import android.util.Log

/**
 * The only place in :cardscan:mlkit that writes to logcat. Debug source set only.
 * Callers must pass counts / error messages only — never OCR text or card digits.
 * Filter with: adb logcat -s CardScanDebug
 */
internal object CardScanDebugLog {
    const val TAG = "CardScanDebug"

    fun d(message: String) {
        Log.d(TAG, message)
    }

    fun w(message: String, error: Throwable? = null) {
        if (error == null) Log.w(TAG, message) else Log.w(TAG, message, error)
    }
}
