package com.mimamoruca.cardscan.sample

import android.content.Context
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Debug source set only (docs/指示文_Android_デバッグ.md, 3-1 and 3-3).
 * - Start screen switch: 自動 / Google だけ / ML Kit だけ (in memory, not persisted).
 * - Logs which scanner was chosen and device info once per process. Tag: CardScanDebug.
 * Never log card data.
 */
internal object SampleDebug {
    const val ENABLED: Boolean = true
    private const val TAG = "CardScanDebug"

    var mode by mutableStateOf(ScannerMode.AUTO)
        private set

    private val deviceInfoLogged = AtomicBoolean(false)

    inline fun log(message: () -> String) {
        Log.d("CardScanDebug", "[sample] " + message())
    }

    fun onAppStart(context: Context) {
        if (!deviceInfoLogged.compareAndSet(false, true)) return
        val pageSize = try {
            Os.sysconf(OsConstants._SC_PAGESIZE).toString()
        } catch (error: Exception) {
            "unknown(${error.javaClass.simpleName})"
        }
        val gms = try {
            val info = context.packageManager.getPackageInfo("com.google.android.gms", 0)
            "${info.versionName} (${info.longVersionCode})"
        } catch (error: Exception) {
            "not found (${error.javaClass.simpleName})"
        }
        Log.d(
            TAG,
            "[device] model=${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}) " +
                "android=${Build.VERSION.RELEASE} api=${Build.VERSION.SDK_INT} " +
                "abi=${Build.SUPPORTED_ABIS.joinToString("/")} pageSize=$pageSize " +
                "gms=$gms mlkitTextRecognition=${BuildConfig.MLKIT_TEXT_RECOGNITION_VERSION} " +
                "camerax=${BuildConfig.CAMERAX_VERSION} playServicesWallet=${BuildConfig.PLAY_SERVICES_WALLET_VERSION} " +
                "app=${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE})",
        )
    }

    @Composable
    fun StartScreenControls(onModeChanged: () -> Unit) {
        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF7ED))) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("読み取り方を選ぶ（Debug）", fontSize = 14.sp, color = Color(0xFF9A3412))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ScannerMode.entries.forEach { option ->
                        val onClick = {
                            if (mode != option) {
                                mode = option
                                log { "scanner mode changed: $option" }
                                onModeChanged()
                            }
                        }
                        if (mode == option) {
                            Button(onClick = onClick) { Text(option.label, fontSize = 13.sp) }
                        } else {
                            OutlinedButton(onClick = onClick) { Text(option.label, fontSize = 13.sp) }
                        }
                    }
                }
            }
        }
    }
}
