package com.mimamoruca.cardscan.sample

import android.content.Context
import androidx.compose.runtime.Composable

/** Release build: no debug switch, no logging. Mode is always AUTO. */
@Suppress("UNUSED_PARAMETER")
internal object SampleDebug {
    const val ENABLED: Boolean = false

    val mode: ScannerMode
        get() = ScannerMode.AUTO

    fun onAppStart(context: Context) = Unit

    inline fun log(message: () -> String) = Unit

    @Composable
    fun StartScreenControls(onModeChanged: () -> Unit) {
        // Intentionally empty in release builds.
    }
}
