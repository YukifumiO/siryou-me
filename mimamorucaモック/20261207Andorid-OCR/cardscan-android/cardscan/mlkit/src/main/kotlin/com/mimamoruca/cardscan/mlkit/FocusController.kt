package com.mimamoruca.cardscan.mlkit

import android.annotation.SuppressLint
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.MeteringPointFactory

/**
 * Latest auto-focus / auto-exposure state of the camera, from the capture results (for the focus decisions
 * and the debug log). Written by the camera thread, read by the analysis thread.
 */
internal class CameraStateMonitor : CameraCaptureSession.CaptureCallback() {
    @Volatile var afState: Int? = null
        private set
    @Volatile var aeState: Int? = null
        private set
    /** Current focus distance in diopters (1 / metres; larger = nearer), if reported. */
    @Volatile var focusDistance: Float? = null
        private set

    override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
        afState = result.get(CaptureResult.CONTROL_AF_STATE)
        aeState = result.get(CaptureResult.CONTROL_AE_STATE)
        focusDistance = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
    }

    companion object {
        fun afLabel(state: Int?): String = when (state) {
            null -> "-"
            CaptureResult.CONTROL_AF_STATE_INACTIVE -> "INACTIVE"
            CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN -> "PASSIVE_SCAN"
            CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "PASSIVE_FOCUSED"
            CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> "PASSIVE_UNFOCUSED"
            CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN -> "ACTIVE_SCAN"
            CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> "FOCUSED_LOCKED"
            CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> "NOT_FOCUSED_LOCKED"
            else -> state.toString()
        }

        fun aeLabel(state: Int?): String = when (state) {
            null -> "-"
            CaptureResult.CONTROL_AE_STATE_INACTIVE -> "INACTIVE"
            CaptureResult.CONTROL_AE_STATE_SEARCHING -> "SEARCHING"
            CaptureResult.CONTROL_AE_STATE_CONVERGED -> "CONVERGED"
            CaptureResult.CONTROL_AE_STATE_LOCKED -> "LOCKED"
            CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED -> "FLASH_REQUIRED"
            CaptureResult.CONTROL_AE_STATE_PRECAPTURE -> "PRECAPTURE"
            else -> state.toString()
        }
    }
}

/**
 * Pure decisions of [FocusController] (unit-tested): when to focus again and when the card is too close.
 */
internal class FocusPolicy(
    private val refocusAfterBlurredFrames: Int = 5,
    private val minRefocusIntervalMs: Long = 2_500,
    private val tooCloseAfterMs: Long = 1_500,
) {
    private var blurredFrames = 0
    private var lastFocusAt = Long.MIN_VALUE / 2
    private var nearLimitSince: Long? = null

    /** The last decision: the card is probably nearer than the lens can focus. */
    var tooClose: Boolean = false
        private set

    fun onFocusRequested(now: Long) {
        lastFocusAt = now
        blurredFrames = 0
    }

    /**
     * @param atNearLimit the lens is at (or almost at) its nearest focus distance.
     * @return true when the camera should focus on the guide again.
     */
    fun onFrame(now: Long, blurred: Boolean, cardChanged: Boolean, atNearLimit: Boolean): Boolean {
        blurredFrames = if (blurred) blurredFrames + 1 else 0
        nearLimitSince = if (blurred && atNearLimit) (nearLimitSince ?: now) else null
        tooClose = nearLimitSince?.let { now - it >= tooCloseAfterMs } ?: false
        val due = now - lastFocusAt >= minRefocusIntervalMs
        return due && (cardChanged || blurredFrames >= refocusAfterBlurredFrames)
    }
}

/**
 * Focuses the back camera on the guide frame (CameraX [FocusMeteringAction]); never every frame.
 * The focus is held (no auto-cancel) and requested again only when frames stay blurred, when the card
 * changes, or when the user taps the preview. Fixed-focus cameras are left alone.
 */
@SuppressLint("UnsafeOptInUsageError")
@OptIn(ExperimentalCamera2Interop::class)
internal class FocusController(
    private val camera: Camera,
    private val monitor: CameraStateMonitor,
    /** Read on the main thread only (PreviewView). */
    private val pointFactory: () -> MeteringPointFactory?,
    private val clock: () -> Long,
    private val runOnMain: (Runnable) -> Unit,
) {
    private val policy = FocusPolicy()

    /** Nearest focus distance in diopters; 0 = fixed focus; null = unknown. */
    val minFocusDistance: Float? = runCatching {
        Camera2CameraInfo.from(camera.cameraInfo).getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
    }.getOrNull()

    val hasAutoFocus: Boolean get() = (minFocusDistance ?: 1f) > 0f

    @Volatile var lastReason: String = "-"
        private set
    @Volatile var requests: Int = 0
        private set

    val tooClose: Boolean get() = policy.tooClose

    /** Focus on ([x], [y]) in preview view coordinates. Main thread. */
    fun focusAt(x: Float, y: Float, reason: String) {
        if (!hasAutoFocus) return
        val factory = pointFactory() ?: return
        val point = factory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .disableAutoCancel()
            .build()
        runCatching {
            if (camera.cameraInfo.isFocusMeteringSupported(action)) {
                camera.cameraControl.startFocusAndMetering(action)
                policy.onFocusRequested(clock())
                lastReason = reason
                requests++
            }
        }
    }

    /** Called for every quality-checked frame (analysis thread). Returns true if a refocus was requested. */
    fun onFrame(verdict: QualityVerdict, guideCenter: Pair<Float, Float>?): Boolean {
        val min = minFocusDistance
        val distance = monitor.focusDistance
        val atNearLimit = min != null && min > 0f && distance != null && distance >= min * NEAR_LIMIT_SHARE
        val refocus = policy.onFrame(
            now = clock(),
            blurred = verdict.reject == QualityReject.BLUR,
            cardChanged = verdict.cardChanged,
            atNearLimit = atNearLimit,
        )
        if (refocus && guideCenter != null) {
            val reason = if (verdict.cardChanged) "card changed" else "blurred"
            runOnMain { focusAt(guideCenter.first, guideCenter.second, reason) }
            return true
        }
        return false
    }

    private companion object {
        const val NEAR_LIMIT_SHARE = 0.95f
    }
}
