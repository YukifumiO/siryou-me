package com.mimamoruca.cardscan.googlepay

/** Release build: no logging. The message lambdas are never built, so their text is not in the APK. */
@Suppress("UNUSED_PARAMETER")
internal object GooglePayDebugLog {
    inline fun d(message: () -> String) = Unit

    inline fun w(error: Throwable, message: () -> String) = Unit
}
