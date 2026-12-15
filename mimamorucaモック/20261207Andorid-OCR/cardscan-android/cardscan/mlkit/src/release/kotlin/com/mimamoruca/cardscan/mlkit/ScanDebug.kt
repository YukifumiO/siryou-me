package com.mimamoruca.cardscan.mlkit

import android.util.Size
import androidx.compose.runtime.Composable
import com.mimamoruca.cardscan.core.CardScanConfig
import com.mimamoruca.cardscan.core.ScannedCard

/**
 * Release build: every debug hook is a no-op and [ENABLED] is a compile-time false,
 * so callers guarded by `if (ScanDebug.ENABLED)` are removed.
 * No logging, no overlay, no debug image input, settings fixed to [MlKitScanSettings.DEFAULT].
 */
@Suppress("UNUSED_PARAMETER")
internal object ScanDebug {
    const val ENABLED: Boolean = false

    val settings: MlKitScanSettings
        get() = MlKitScanSettings.DEFAULT

    fun onScreenStart(settings: MlKitScanSettings) = Unit

    fun onCameraBound(previewResolution: () -> Size?, analysisResolution: () -> Size?) = Unit

    fun onCameraError(error: Throwable) = Unit

    fun onRecognitionEvent(event: RecognitionEvent) = Unit

    fun onFrameProcessed(
        event: RecognitionEvent.Recognized,
        diagnostics: FrameDiagnostics,
        numberRow: FloatBox?,
        band: FloatBox?,
        context: FrameContext? = null,
    ) = Unit

    fun onScanStop(reason: String) = Unit

    fun applyEmbossFilter(filter: EmbossFilter, gray: IntArray, width: Int, height: Int, charHeightPx: Float, invert: Boolean): IntArray? = null

    fun wantsFrame(): Boolean = false

    fun offerFrame(bitmap: android.graphics.Bitmap) = Unit

    fun wantsFusionFrame(): Boolean = false

    fun offerFusionFrame(imageProxy: androidx.camera.core.ImageProxy, geometry: GuideGeometry?) = Unit

    fun onGuideGeometry(geometry: GuideGeometry) = Unit

    fun onLocator(info: LocatorDebugInfo) = Unit

    @Composable
    fun Controls(
        config: CardScanConfig,
        recognizerClient: MlKitTextRecognizerClient,
        onCardScanned: (ScannedCard) -> Unit,
    ) {
        // Intentionally empty in release builds.
    }

    @Composable
    fun Overlay() {
        // Intentionally empty in release builds.
    }
}
