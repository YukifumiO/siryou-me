package com.mimamoruca.cardscan.mlkit

import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.mimamoruca.cardscan.core.CardScanConfig
import com.mimamoruca.cardscan.core.CardScanResult
import com.mimamoruca.cardscan.core.ManualEntryReason
import com.mimamoruca.cardscan.core.ScannedCard
import kotlinx.coroutines.delay
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Embossed digits are about 4.3 mm high on a 54 mm card (ISO/IEC 7811): kernel sizes of the filters follow this. */
private const val EMBOSSED_DIGIT_HEIGHT_OF_CARD = 0.08f

/** Plain frames only until reading makes no progress for this long ([Preprocessing.ON_FAILURE]). */
private const val PREPROCESS_AFTER_NO_PROGRESS_MS = 3_000L

internal class MlKitScanActivity : ComponentActivity() {

    private var sessionId: String? = null
    private val finishedWithResult = AtomicBoolean(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Security: Prevent screenshots and hide content from Recents snapshot.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        val currentSessionId = intent.getStringExtra(EXTRA_SESSION_ID)
        sessionId = currentSessionId
        val config = currentSessionId?.let { MlKitScanSessionStore.getConfig(it) } ?: CardScanConfig()

        setContent {
            MaterialTheme {
                // Debug builds can change these from the on-screen panel; release always uses DEFAULT.
                val debugSettings = ScanDebug.settings
                if (ScanDebug.ENABLED) {
                    LaunchedEffect(debugSettings.flagSecure) {
                        if (debugSettings.flagSecure) {
                            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                        } else {
                            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                        }
                    }
                }
                val effectiveConfig = remember(debugSettings) { debugSettings.applyTo(config) }
                // Re-create the screen (and re-bind the camera) when a debug switch changes.
                key(debugSettings.copy(flagSecure = true)) {
                    MlKitScanScreen(
                        config = effectiveConfig,
                        debugSettings = debugSettings,
                        onCardScanned = { card ->
                            finishWithResult(CardScanResult.Success(card))
                        },
                        onManualEntryRequested = { reason ->
                            finishWithResult(CardScanResult.ManualEntryRequested(reason))
                        },
                        onCancel = {
                            finishWithResult(CardScanResult.Cancelled)
                        },
                    )
                }
            }
        }
    }

    private fun finishWithResult(result: CardScanResult) {
        if (finishedWithResult.compareAndSet(false, true)) {
            if (ScanDebug.ENABLED) ScanDebug.onScanStop(result.javaClass.simpleName)
            sessionId?.let { MlKitScanSessionStore.complete(it, result) }
            finish()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!isChangingConfigurations && !finishedWithResult.get()) {
            sessionId?.let { MlKitScanSessionStore.cancelIfPending(it) }
        }
    }

    companion object {
        const val EXTRA_SESSION_ID = "com.mimamoruca.cardscan.mlkit.SESSION_ID"
    }
}

@Composable
private fun MlKitScanScreen(
    config: CardScanConfig,
    debugSettings: MlKitScanSettings,
    onCardScanned: (ScannedCard) -> Unit,
    onManualEntryRequested: (ManualEntryReason) -> Unit,
    onCancel: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val processor = remember(config, debugSettings) {
        CardFrameProcessor(config, debugSettings.numberReading, debugSettings.fullNumberFrames, debugSettings.voteWindowFrames)
    }
    val recognizerClient = remember { MlKitTextRecognizerClient() }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }

    var showTimeoutHint by remember { mutableStateOf(false) }
    var showLightHint by remember { mutableStateOf(false) }
    var hasTorch by remember { mutableStateOf(false) }
    var torchOn by remember { mutableStateOf(false) }
    val cameraRef = remember { AtomicReference<Camera?>(null) }
    var cameraError by remember { mutableStateOf(false) }
    val confirmed = remember { AtomicBoolean(false) }

    // Guide frame position on screen. Analysis is limited to it (and to the number band once found).
    val guideGeometry = remember { AtomicReference<GuideGeometry?>(null) }
    val bandTracker = remember { NumberBandTracker() }
    val analysisRef = remember { AtomicReference<ImageAnalysis?>(null) }
    // Frames alternate: plain image of the guide / band, then the preprocessed number band.
    val frameCounter = remember { AtomicLong(0) }
    // Whole guide first, a band only once the number row is stable ([AnalysisRegion.GUIDE_THEN_STABLE_BAND]).
    val stableRoi = remember { StableNumberRoi() }
    // Last time reading made progress (new votes / a valid whole number); drives "preprocess only on failure".
    val lastProgressAt = remember { AtomicLong(SystemClock.elapsedRealtime()) }
    fun stalled(): Boolean = SystemClock.elapsedRealtime() - lastProgressAt.get() > PREPROCESS_AFTER_NO_PROGRESS_MS
    // Focus and frame quality ([FocusController], [FrameQualityGate]).
    val cameraState = remember { CameraStateMonitor() }
    val focusRef = remember { AtomicReference<FocusController?>(null) }
    // Also runs (without dropping frames) when only the card-change detection is on.
    val qualityGate = remember(debugSettings) {
        if (debugSettings.quality.enabled || debugSettings.cardChangeReset || debugSettings.focusControl) {
            FrameQualityGate(debugSettings.quality) { SystemClock.elapsedRealtime() }
        } else {
            null
        }
    }
    // Two-stage method (debug switch; production keeps the band tracker above).
    val locator = remember(debugSettings) { NumberBandLocator(debugSettings.locator) }
    val twoStagePlanner = remember(debugSettings, config) {
        if (debugSettings.usesLocator) {
            TwoStageFramePlanner(debugSettings, config, locator) { SystemClock.elapsedRealtime() }
        } else {
            null
        }
    }
    val framePlan: ((Int, Int) -> FramePlan)? = remember(debugSettings, config) {
        if (!debugSettings.usesCrop) {
            null
        } else if (twoStagePlanner != null) {
            { width, height -> twoStagePlanner.plan(width, height, guideGeometry.get()) }
        } else {
            { width, height ->
                val guide = guideGeometry.get()
                val plain = when (debugSettings.region) {
                    AnalysisRegion.GUIDE_BAND -> bandTracker.band?.clampedTo(width.toFloat(), height.toFloat())
                        ?: guide?.guideRegionInImage(width, height)
                    AnalysisRegion.GUIDE_THEN_STABLE_BAND -> stableRoi.band?.clampedTo(width.toFloat(), height.toFloat())
                        ?.takeIf { it.width >= 1f && it.height >= 1f }
                        ?: guide?.guideRegionInImage(width, height)
                    else -> guide?.guideRegionInImage(width, height)
                }
                val preprocess = debugSettings.preprocessesFrame(frameCounter.getAndIncrement(), config, stalled())
                val card = guide?.guideRegionInImage(width, height, margin = 0f)
                if (preprocess && debugSettings.preprocessing == Preprocessing.ON_FAILURE && plain != null && card != null) {
                    // Embossed-digit assist: the same region and resolution as the plain frame, only filtered.
                    FramePlan(
                        plain, preprocess = true, filter = debugSettings.embossFilter, invert = debugSettings.embossInvert,
                        charHeightPx = card.height * EMBOSSED_DIGIT_HEIGHT_OF_CARD, keepSize = true,
                    )
                } else {
                    val strip = if (preprocess) {
                        bandTracker.numberStrip(card, config)
                            ?.clampedTo(width.toFloat(), height.toFloat())
                            ?.takeIf { it.width >= 1f && it.height >= 1f }
                    } else {
                        null
                    }
                    if (strip != null) {
                        FramePlan(strip, preprocess = true, filter = debugSettings.embossFilter, invert = debugSettings.embossInvert)
                    } else {
                        FramePlan(plain)
                    }
                }
            }
        }
    }
    val preprocessor: (android.graphics.Bitmap, FramePlan) -> android.graphics.Bitmap = remember(config, twoStagePlanner) {
        // The two-stage planner already enlarged the band to the digit height it needs.
        val bandConfig = if (twoStagePlanner != null) config.copy(upscaleBandBelowHeightPx = 0) else config
        val sameSizeConfig = config.copy(upscaleBandBelowHeightPx = 0);
        { bitmap: android.graphics.Bitmap, plan: FramePlan ->
            CardImagePreprocessor.preprocess(
                bitmap, if (plan.keepSize) sameSizeConfig else bandConfig, plan.filter, plan.invert, plan.charHeightPx,
            )
        }
    }
    val onRecognitionEvent: ((RecognitionEvent) -> Unit)? =
        if (ScanDebug.ENABLED) ScanDebug::onRecognitionEvent else null

    // Another card in the guide: forget number, name, expiry and band (main thread, where the processor runs).
    val resetForNewCard: () -> Unit = {
        processor.reset("CARD_CHANGED")
        bandTracker.reset()
        stableRoi.reset("CARD_CHANGED")
        locator.reset()
        lastProgressAt.set(SystemClock.elapsedRealtime())
    }

    // Quality check before OCR, on a small gray copy of the guide area of the RGBA camera buffer.
    val frameGate: ((androidx.camera.core.ImageProxy, Int, Int, Int) -> QualityVerdict?)? =
        if (qualityGate == null) {
            null
        } else {
            { imageProxy, rotation, uprightWidth, uprightHeight ->
                val geometry = guideGeometry.get()
                val guide = geometry?.guideRegionInImage(uprightWidth, uprightHeight, margin = 0f)
                val plane = imageProxy.planes.firstOrNull()
                if (geometry == null || guide == null || plane == null) {
                    null
                } else {
                    val upright = IntRect.inside(guide, uprightWidth, uprightHeight)
                    val raw = uprightRectToRaw(upright, rotation, imageProxy.width, imageProxy.height)
                    val (gray, w, h) = QualityMath.sampleGray(
                        plane.buffer, plane.rowStride, plane.pixelStride, raw, debugSettings.quality.sampleLongSidePx,
                    )
                    val verdict = qualityGate.evaluate(gray, w, h)
                    if (verdict.cardChanged && debugSettings.cardChangeReset) {
                        ContextCompat.getMainExecutor(context).execute { if (!confirmed.get()) resetForNewCard() }
                    }
                    val viewGuide = geometry.guide
                    focusRef.get()?.onFrame(verdict, (viewGuide.left + viewGuide.right) / 2f to (viewGuide.top + viewGuide.bottom) / 2f)
                    // Quality check off: the verdict only serves card-change detection and focus; no frame is dropped.
                    if (debugSettings.quality.enabled) verdict else verdict.copy(reject = null, forced = false)
                }
            }
        }

    val handleTwoStage: (RecognitionEvent.Recognized) -> CardFrameProcessor.Outcome = { event ->
        val now = SystemClock.elapsedRealtime()
        val words = NumberRowBuilder.wordsOf(event)
        val geometry = guideGeometry.get()
        val cardBox = geometry?.guideRegionInImage(event.uprightWidth, event.uprightHeight, margin = 0f)
        if (event.stage == FrameStage.SEARCH && cardBox != null) {
            locator.onSearchFrame(normalizeToGuide(words, cardBox), now)
        }
        val snap = locator.snapshot()
        val band = snap.band
        fun inBand(box: FloatBox): Boolean =
            cardBox != null && band != null && ((box.top + box.bottom) / 2f - cardBox.top) / cardBox.height in band
        var rows = NumberRowBuilder.build(words)
        if (snap.state == NumberBandLocator.State.LOCKED) {
            // Only digits inside the locked band vote.
            rows = rows.filter { inBand(it.box) }
        }
        val outcome = processor.process(event.text.text, rows, cardBox, readDetails = event.stage != FrameStage.BAND)
        if (outcome.progressed) lastProgressAt.set(now)
        outcome.numberRowBox?.let { if (inBand(it)) locator.onVote() }
        locator.tick(now)
        if (ScanDebug.ENABLED) {
            val after = locator.snapshot()
            val bandInImage = if (after.band != null && cardBox != null) {
                geometry?.guideRegionInImage(event.uprightWidth, event.uprightHeight)
                    ?.let { TwoStageFramePlanner.bandRegion(after.band, cardBox, it) }
            } else {
                null
            }
            ScanDebug.onFrameProcessed(event, outcome.diagnostics, outcome.numberRowBox, bandInImage)
            ScanDebug.onLocator(
                LocatorDebugInfo(
                    snapshot = after,
                    bandInImage = bandInImage,
                    bandCharHeightPx = twoStagePlanner?.lastBandCharHeightPx,
                    stage = event.stage,
                ),
            )
        }
        outcome
    }

    val handleRecognized: (RecognitionEvent.Recognized) -> Unit = remember(processor) {
        { event ->
            if (!confirmed.get() && twoStagePlanner != null) {
                val card = handleTwoStage(event).card
                if (card != null && confirmed.compareAndSet(false, true)) {
                    ContextCompat.getMainExecutor(context).execute {
                        onCardScanned(card)
                    }
                }
            } else if (!confirmed.get()) {
                val postStart = SystemClock.elapsedRealtime()
                val rows = NumberRowBuilder.fromRecognized(event)
                val geometry = guideGeometry.get()
                val cardBox = geometry?.guideRegionInImage(event.uprightWidth, event.uprightHeight, margin = 0f)
                val outcome = processor.process(event.text.text, rows, cardBox)
                if (outcome.progressed) lastProgressAt.set(postStart)
                if (debugSettings.region == AnalysisRegion.GUIDE_THEN_STABLE_BAND) {
                    stableRoi.onFrame(
                        row = outcome.numberRowBox,
                        wholeNumber = outcome.wholeNumberRow,
                        guide = cardBox,
                        now = postStart,
                        lastProgressAt = lastProgressAt.get(),
                        cardChanged = false,
                    )
                }

                if (debugSettings.usesCrop) {
                    val rowBox = outcome.numberRowBox
                    if (rowBox != null) {
                        val guide = geometry?.guideRegionInImage(event.uprightWidth, event.uprightHeight)
                        bandTracker.onNumberRow(rowBox, guide)
                    } else {
                        bandTracker.onMiss()
                    }
                }
                if (ScanDebug.ENABLED) {
                    val focus = focusRef.get()
                    val roiBand = when (debugSettings.region) {
                        AnalysisRegion.GUIDE_BAND -> bandTracker.band
                        AnalysisRegion.GUIDE_THEN_STABLE_BAND -> stableRoi.band
                        else -> null
                    }
                    ScanDebug.onFrameProcessed(
                        event, outcome.diagnostics, outcome.numberRowBox, roiBand,
                        FrameContext(
                            roiMode = when (debugSettings.region) {
                                AnalysisRegion.GUIDE_THEN_STABLE_BAND -> if (stableRoi.band != null) "STABLE_BAND" else "FIXED"
                                AnalysisRegion.GUIDE_BAND -> if (bandTracker.band != null) "TRACKED_BAND" else "FIXED"
                                AnalysisRegion.GUIDE_ONLY -> "FIXED"
                                AnalysisRegion.FULL_FRAME -> "FULL_FRAME"
                            },
                            roiResetReason = stableRoi.lastResetReason,
                            postprocessMs = SystemClock.elapsedRealtime() - postStart,
                            afState = cameraState.afState,
                            aeState = cameraState.aeState,
                            focusRequests = focus?.requests ?: 0,
                            focusReason = focus?.lastReason,
                            tooClose = focus?.tooClose ?: false,
                            stalled = stalled(),
                            torchOn = cameraRef.get()?.cameraInfo?.torchState?.value?.let { it == androidx.camera.core.TorchState.ON },
                            exposureIndex = cameraRef.get()?.cameraInfo?.exposureState?.exposureCompensationIndex ?: 0,
                        ),
                    )
                }

                val card = outcome.card
                if (card != null && confirmed.compareAndSet(false, true)) {
                    ContextCompat.getMainExecutor(context).execute {
                        onCardScanned(card)
                    }
                }
            }
        }
    }

    BackHandler(onBack = onCancel)

    var showTooClose by remember { mutableStateOf(false) }
    if (debugSettings.focusControl) {
        LaunchedEffect(Unit) {
            while (true) {
                showTooClose = focusRef.get()?.tooClose == true && !confirmed.get()
                delay(300)
            }
        }
    }

    LaunchedEffect(config.lightHintDelaySeconds) {
        delay(config.lightHintDelaySeconds * 1000L)
        if (!confirmed.get()) {
            showLightHint = true
        }
    }

    LaunchedEffect(config.manualEntryHintDelaySeconds) {
        if (config.manualEntryHintDelaySeconds > 0) {
            delay(config.manualEntryHintDelaySeconds * 1000L)
        }
        if (!confirmed.get()) {
            showTimeoutHint = true
        }
    }

    DisposableEffect(Unit) {
        if (ScanDebug.ENABLED) ScanDebug.onScreenStart(debugSettings)
        onDispose {
            if (ScanDebug.ENABLED) ScanDebug.onScanStop("screen closed")
            // Stop delivering frames before the executor goes away (the screen is re-created
            // when a debug switch changes, so the camera may be re-bound right after this).
            analysisRef.getAndSet(null)?.clearAnalyzer()
            recognizerClient.close()
            analysisExecutor.shutdown()
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color.Black,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(debugSettings.focusControl) {
                    // Tap to focus (buttons consume their own taps). Box and preview both fill the screen.
                    if (debugSettings.focusControl) {
                        detectTapGestures { offset -> focusRef.get()?.focusAt(offset.x, offset.y, "tap") }
                    }
                },
        ) {
            if (!cameraError) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { viewContext ->
                        val previewView = PreviewView(viewContext).apply {
                            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                        }
                        val cameraProviderFuture = ProcessCameraProvider.getInstance(viewContext)
                        cameraProviderFuture.addListener(
                            {
                                try {
                                    val cameraProvider = cameraProviderFuture.get()
                                    val previewBuilder = Preview.Builder()
                                    val analysisBuilder = ImageAnalysis.Builder()
                                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                    if (framePlan != null) {
                                        // Frames are copied to a bitmap and cut to the guide: RGBA avoids a YUV conversion.
                                        analysisBuilder.setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                                    }
                                    val targetResolution = debugSettings.analysisResolution
                                    if (targetResolution.width == null || targetResolution.height == null) {
                                        // Default: 640×480 analysis. Preview gets the same 4:3 aspect ratio so the
                                        // guide frame on screen maps correctly onto the analysed image.
                                        // Two-stage method: 1280×960 (the band is read at full resolution,
                                        // stage-1 frames are reduced to the 640×480 equivalent).
                                        val analysisSize = if (twoStagePlanner != null) {
                                            Size(debugSettings.locator.analysisWidth, debugSettings.locator.analysisHeight)
                                        } else {
                                            Size(640, 480)
                                        }
                                        val aspect = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
                                        analysisBuilder.setResolutionSelector(
                                            ResolutionSelector.Builder()
                                                .setAspectRatioStrategy(aspect)
                                                .setResolutionStrategy(
                                                    ResolutionStrategy(
                                                        analysisSize,
                                                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                                                    ),
                                                )
                                                .build(),
                                        )
                                        previewBuilder.setResolutionSelector(
                                            ResolutionSelector.Builder().setAspectRatioStrategy(aspect).build(),
                                        )
                                    } else if (ScanDebug.ENABLED) {
                                        // Debug switch: request a larger analysis frame. Give the preview the same
                                        // aspect ratio so the debug overlay boxes line up with the preview.
                                        val aspect = if (targetResolution.width * 3 == targetResolution.height * 4) {
                                            AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
                                        } else {
                                            AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
                                        }
                                        analysisBuilder.setResolutionSelector(
                                            ResolutionSelector.Builder()
                                                .setAspectRatioStrategy(aspect)
                                                .setResolutionStrategy(
                                                    ResolutionStrategy(
                                                        Size(targetResolution.width, targetResolution.height),
                                                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                                                    ),
                                                )
                                                .build(),
                                        )
                                        previewBuilder.setResolutionSelector(
                                            ResolutionSelector.Builder().setAspectRatioStrategy(aspect).build(),
                                        )
                                    }
                                    if (debugSettings.focusControl || ScanDebug.ENABLED) {
                                        // AF / AE state of every capture result (focus decisions, debug log).
                                        androidx.camera.camera2.interop.Camera2Interop.Extender(previewBuilder)
                                            .setSessionCaptureCallback(cameraState)
                                    }
                                    val preview = previewBuilder.build().also {
                                        it.surfaceProvider = previewView.surfaceProvider
                                    }
                                    val imageAnalysis = analysisBuilder
                                        .build()
                                        .also { analysis ->
                                            analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                                                if (confirmed.get()) {
                                                    imageProxy.close()
                                                } else {
                                                    // Debug only (absent from release): the multi-frame fusion lab copies the
                                                    // guide area of some frames. Normal reading below is unchanged.
                                                    if (ScanDebug.ENABLED && ScanDebug.wantsFusionFrame()) {
                                                        ScanDebug.offerFusionFrame(imageProxy, guideGeometry.get())
                                                    }
                                                    recognizerClient.analyzeImageProxy(
                                                        imageProxy = imageProxy,
                                                        onRecognized = handleRecognized,
                                                        framePlan = framePlan,
                                                        preprocessor = preprocessor,
                                                        onEvent = onRecognitionEvent,
                                                        frameGate = frameGate,
                                                    )
                                                }
                                            }
                                        }
                                    analysisRef.set(imageAnalysis)
                                    cameraProvider.unbindAll()
                                    val camera = cameraProvider.bindToLifecycle(
                                        lifecycleOwner,
                                        CameraSelector.DEFAULT_BACK_CAMERA,
                                        preview,
                                        imageAnalysis,
                                    )
                                    cameraRef.set(camera)
                                    if (debugSettings.exposureIndex != 0) {
                                        // Debug comparison: silver digits may blow out; a darker exposure keeps their shading.
                                        val exposure = camera.cameraInfo.exposureState
                                        if (exposure.isExposureCompensationSupported) {
                                            val range = exposure.exposureCompensationRange
                                            camera.cameraControl.setExposureCompensationIndex(
                                                debugSettings.exposureIndex.coerceIn(range.lower, range.upper),
                                            )
                                        }
                                    }
                                    if (debugSettings.focusControl) {
                                        val focus = FocusController(
                                            camera = camera,
                                            monitor = cameraState,
                                            pointFactory = { previewView.meteringPointFactory },
                                            clock = { SystemClock.elapsedRealtime() },
                                            runOnMain = { ContextCompat.getMainExecutor(viewContext).execute(it) },
                                        )
                                        focusRef.set(focus)
                                        // First focus on the guide once the preview has its size.
                                        previewView.post {
                                            val guide = guideGeometry.get()?.guide
                                            val x = guide?.let { (it.left + it.right) / 2f } ?: (previewView.width / 2f)
                                            val y = guide?.let { (it.top + it.bottom) / 2f } ?: (previewView.height / 2f)
                                            focus.focusAt(x, y, "start")
                                        }
                                    }
                                    hasTorch = camera.cameraInfo.hasFlashUnit()
                                    torchOn = false
                                    if (ScanDebug.ENABLED) {
                                        ScanDebug.onCameraBound(
                                            previewResolution = { preview.resolutionInfo?.resolution },
                                            analysisResolution = { imageAnalysis.resolutionInfo?.resolution },
                                        )
                                    }
                                } catch (error: Exception) {
                                    if (ScanDebug.ENABLED) ScanDebug.onCameraError(error)
                                    cameraError = true
                                }
                            },
                            ContextCompat.getMainExecutor(viewContext),
                        )
                        previewView
                    },
                )
            }

            // Overlay guide + controls
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x66000000))
                    .safeDrawingPadding()
                    .padding(20.dp),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    OutlinedButton(
                        onClick = onCancel,
                        border = BorderStroke(1.dp, Color.White),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                        modifier = Modifier.height(48.dp),
                    ) {
                        Text(text = "戻る", fontSize = 16.sp)
                    }
                    if (hasTorch) {
                        val toggleTorch = {
                            cameraRef.get()?.let { camera ->
                                val next = !torchOn
                                camera.cameraControl.enableTorch(next)
                                torchOn = next
                            }
                        }
                        if (torchOn) {
                            Button(
                                onClick = { toggleTorch() },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Color(0xFFFDE68A),
                                    contentColor = Color(0xFF111827),
                                ),
                                modifier = Modifier.height(48.dp),
                            ) {
                                Text(text = "ライトを消す", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                            }
                        } else {
                            OutlinedButton(
                                onClick = { toggleTorch() },
                                border = BorderStroke(1.dp, Color.White),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                                modifier = Modifier.height(48.dp),
                            ) {
                                Text(text = "ライトをつける", fontSize = 16.sp)
                            }
                        }
                    }
                }

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "カードを枠に合わせてください",
                        color = Color.White,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(bottom = 16.dp),
                    )

                    // Standard ISO/IEC 7810 ID-1 credit card aspect ratio (85.60 / 53.98 ≈ 1.586)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(1.586f)
                            .onGloballyPositioned { coordinates ->
                                val bounds = coordinates.boundsInRoot()
                                val root = coordinates.findRootCoordinates().size
                                val geometry = GuideGeometry(
                                    viewWidth = root.width.toFloat(),
                                    viewHeight = root.height.toFloat(),
                                    guide = FloatBox(bounds.left, bounds.top, bounds.right, bounds.bottom),
                                )
                                guideGeometry.set(geometry)
                                if (ScanDebug.ENABLED) ScanDebug.onGuideGeometry(geometry)
                            }
                            .border(
                                width = 3.dp,
                                color = Color(0xFF4ADE80),
                                shape = RoundedCornerShape(16.dp),
                            )
                            .semantics {
                                contentDescription = "カード読み取りガイド枠。カードの表面または番号の印字面を枠内に合わせてください。"
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (cameraError) {
                            Text(
                                text = "カメラを起動できませんでした。\n下の「手で入力する」からご入力ください。",
                                color = Color.White,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Text(
                        text = "番号・有効期限・名義人を自動で読み取ります\n名義人は確認画面で直せます（セキュリティコードは読み取りません）",
                        color = Color(0xFFE5E7EB),
                        fontSize = 14.sp,
                        textAlign = TextAlign.Center,
                    )
                }

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (showLightHint) {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = Color(0xFFE0F2FE)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = if (hasTorch) {
                                    "読み取れないときは、ライトをつけて、カードを少し傾けてください"
                                } else {
                                    "読み取れないときは、明るい場所で、カードを少し傾けてください"
                                },
                                color = Color(0xFF0C4A6E),
                                fontWeight = FontWeight.Bold,
                                fontSize = 16.sp,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }

                    if (showTooClose) {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = Color(0xFFFEF3C7)),
                            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        ) {
                            Text(
                                text = "近すぎてピントが合いません。カードを少し離してください",
                                color = Color(0xFF78350F),
                                fontWeight = FontWeight.Bold,
                                fontSize = 16.sp,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }

                    if (showTimeoutHint) {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = Color(0xFFFEF3C7)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                Text(
                                    text = "うまく読み取れない場合は、手で入力できます",
                                    color = Color(0xFF78350F),
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 16.sp,
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Button(
                                    onClick = { onManualEntryRequested(ManualEntryReason.TIMEOUT) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("手で入力するへ進む", fontSize = 16.sp)
                                }
                            }
                        }
                    }

                    ScanDebug.Controls(
                        config = config,
                        recognizerClient = recognizerClient,
                        onCardScanned = { card ->
                            if (confirmed.compareAndSet(false, true)) {
                                onCardScanned(card)
                            }
                        },
                    )

                    Button(
                        onClick = { onManualEntryRequested(ManualEntryReason.USER_SELECTED) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color.White,
                            contentColor = Color(0xFF111827),
                        ),
                    ) {
                        Text(
                            text = "手で入力する",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }

            // Debug builds only: OCR boxes, live counters and the debug panels (drawn on top).
            ScanDebug.Overlay()
        }
    }
}
