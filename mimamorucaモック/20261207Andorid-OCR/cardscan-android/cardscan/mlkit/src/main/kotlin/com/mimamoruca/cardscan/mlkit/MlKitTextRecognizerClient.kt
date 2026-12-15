package com.mimamoruca.cardscan.mlkit

import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * What happened to one camera frame. Used only by the debug overlay / log ([ScanDebug]);
 * contains no image data. [Recognized.text] holds OCR text and must be masked before display.
 */
internal sealed interface RecognitionEvent {
    /** A frame arrived from ImageAnalysis. Width/height are the buffer size (sensor orientation). */
    data class FrameReceived(
        val width: Int,
        val height: Int,
        val rotationDegrees: Int,
        val imageMissing: Boolean,
        val skippedBusy: Boolean,
    ) : RecognitionEvent

    /** The frame was checked before OCR ([FrameQualityGate]) and not used. No image data. */
    data class QualitySkipped(val verdict: QualityVerdict, val checkMs: Long) : RecognitionEvent

    /**
     * ML Kit finished. Bounding boxes in [text] are relative to the analysed image;
     * divide by [scale] and add [offsetX]/[offsetY] to get upright full-frame coordinates
     * ([uprightWidth] × [uprightHeight]).
     */
    class Recognized(
        val text: Text,
        val latencyMs: Long,
        val uprightWidth: Int,
        val uprightHeight: Int,
        val offsetX: Int,
        val offsetY: Int,
        /** Analysed region in upright full-frame coordinates; null = whole frame. */
        val croppedRegion: FloatBox?,
        /** The analysed image was enlarged this many times (preprocessing); 1 otherwise. */
        val scale: Float = 1f,
        /** The analysed image was the preprocessed number band ([CardImagePreprocessor]). */
        val preprocessed: Boolean = false,
        /** Filter of the preprocessed image ([EmbossFilters]); null = plain image. */
        val filter: EmbossFilter? = null,
        val filterInverted: Boolean = false,
        /** Stage of the two-stage method ([TwoStageFramePlanner]); null for the current method. */
        val stage: FrameStage? = null,
        /** Quality check of this frame, if the check is on. */
        val quality: QualityVerdict? = null,
        val timings: FrameTimings = FrameTimings(),
        /** Size of the image given to ML Kit. */
        val inputWidth: Int = 0,
        val inputHeight: Int = 0,
    ) : RecognitionEvent {
        fun toImageBox(left: Int, top: Int, right: Int, bottom: Int): FloatBox = FloatBox(
            left / scale + offsetX,
            top / scale + offsetY,
            right / scale + offsetX,
            bottom / scale + offsetY,
        )
    }

    data class Failed(val error: Throwable) : RecognitionEvent
}

/** Time spent per step of one frame, in milliseconds (debug log). -1 = step not run. */
internal data class FrameTimings(
    /** Camera timestamp to analysis start (frame waiting in the queue). */
    val waitMs: Long = -1,
    val qualityMs: Long = -1,
    /** Camera buffer → bitmap. */
    val convertMs: Long = -1,
    /** Cut + rotate + resize. */
    val cropMs: Long = -1,
    val preprocessMs: Long = -1,
    val ocrMs: Long = -1,
)

/**
 * What to analyse in one frame: [region] of the upright frame (null = whole frame),
 * and whether to preprocess it ([CardImagePreprocessor]) before ML Kit.
 *
 * The region is cut from the camera buffer before it is rotated (same pixels as rotating first), and
 * resized by [scale] (< 1: two-stage search frames reduced to the 640×480 equivalent; > 1: band digits
 * enlarged). [stage] marks the frames of the two-stage method; null for the other methods.
 */
internal data class FramePlan(
    val region: FloatBox?,
    val preprocess: Boolean = false,
    val scale: Float = 1f,
    val stage: FrameStage? = null,
    /** With [preprocess]: the filter ([EmbossFilters]) and its polarity. */
    val filter: EmbossFilter = EmbossFilter.CONTRAST,
    val invert: Boolean = false,
    /** Expected digit height in the cut image (px) for the filter kernels; 0 = from the image height (number strip). */
    val charHeightPx: Float = 0f,
    /** Keep the cut image's size (no 2× enlargement): compare filters at the plain frame's resolution. */
    val keepSize: Boolean = false,
)

/**
 * Bundled on-device ML Kit Latin Text Recognition client.
 *
 * Security invariants:
 * - Uses bundled model (TextRecognizerOptions.DEFAULT_OPTIONS) with zero model download.
 * - Never writes frames or bitmaps to disk or cache.
 * - Always closes ImageProxy immediately once ML Kit finishes processing or on early exit.
 */
internal class MlKitTextRecognizerClient(
    private val recognizerFactory: () -> TextRecognizer = {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    },
) : Closeable {

    private val isProcessingFrame = AtomicBoolean(false)
    private val isClosed = AtomicBoolean(false)

    @Volatile
    private var recognizerInstance: TextRecognizer? = null

    private fun getOrCreateRecognizer(): TextRecognizer {
        return recognizerInstance ?: synchronized(this) {
            recognizerInstance ?: recognizerFactory().also { recognizerInstance = it }
        }
    }

    /**
     * @param onRecognized called on the main thread with every ML Kit result (also blank ones).
     * @param framePlan when non-null, the frame is copied to an in-memory bitmap, rotated upright,
     *        cut to the planned region and, if planned, preprocessed with [preprocessor].
     *        When null, the camera buffer goes to ML Kit directly (needs YUV_420_888 frames).
     * @param onEvent receives diagnostics for every frame (debug builds only pass a listener).
     * @param frameGate quality check before OCR (with [framePlan] only): (frame, rotation, upright width, upright height)
     *        → verdict; a frame that is not [QualityVerdict.accepted] is dropped without OCR.
     */
    @OptIn(ExperimentalGetImage::class)
    fun analyzeImageProxy(
        imageProxy: ImageProxy,
        onRecognized: (RecognitionEvent.Recognized) -> Unit,
        framePlan: ((uprightWidth: Int, uprightHeight: Int) -> FramePlan)? = null,
        preprocessor: ((Bitmap, FramePlan) -> Bitmap)? = null,
        onEvent: ((RecognitionEvent) -> Unit)? = null,
        frameGate: ((ImageProxy, Int, Int, Int) -> QualityVerdict?)? = null,
    ) {
        val rotation = imageProxy.imageInfo.rotationDegrees
        if (isClosed.get()) {
            imageProxy.close()
            return
        }

        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            onEvent?.invoke(frameEvent(imageProxy, rotation, imageMissing = true, skippedBusy = false))
            imageProxy.close()
            return
        }

        if (!isProcessingFrame.compareAndSet(false, true)) {
            onEvent?.invoke(frameEvent(imageProxy, rotation, imageMissing = false, skippedBusy = true))
            imageProxy.close()
            return
        }
        onEvent?.invoke(frameEvent(imageProxy, rotation, imageMissing = false, skippedBusy = false))

        val swapsAxes = rotation == 90 || rotation == 270
        val uprightWidth = if (swapsAxes) imageProxy.height else imageProxy.width
        val uprightHeight = if (swapsAxes) imageProxy.width else imageProxy.height
        val startedAt = SystemClock.elapsedRealtime()
        val waitMs = runCatching {
            (SystemClock.elapsedRealtimeNanos() - imageProxy.imageInfo.timestamp) / 1_000_000
        }.getOrDefault(-1L).takeIf { it in 0..10_000 } ?: -1L
        try {
            if (framePlan == null) {
                val inputImage = InputImage.fromMediaImage(mediaImage, rotation)
                getOrCreateRecognizer().process(inputImage)
                    .addOnSuccessListener { visionText ->
                        val event = RecognitionEvent.Recognized(
                            text = visionText,
                            latencyMs = SystemClock.elapsedRealtime() - startedAt,
                            uprightWidth = uprightWidth,
                            uprightHeight = uprightHeight,
                            offsetX = 0,
                            offsetY = 0,
                            croppedRegion = null,
                            timings = FrameTimings(waitMs = waitMs, ocrMs = SystemClock.elapsedRealtime() - startedAt),
                            inputWidth = uprightWidth,
                            inputHeight = uprightHeight,
                        )
                        onEvent?.invoke(event)
                        onRecognized(event)
                    }
                    .addOnFailureListener { error -> onEvent?.invoke(RecognitionEvent.Failed(error)) }
                    .addOnCompleteListener {
                        isProcessingFrame.set(false)
                        imageProxy.close()
                    }
            } else {
                var verdict: QualityVerdict? = null
                var qualityMs = -1L
                if (frameGate != null) {
                    val checkStart = SystemClock.elapsedRealtime()
                    verdict = frameGate(imageProxy, rotation, uprightWidth, uprightHeight)
                    qualityMs = SystemClock.elapsedRealtime() - checkStart
                    if (verdict != null && !verdict.accepted) {
                        onEvent?.invoke(RecognitionEvent.QualitySkipped(verdict, qualityMs))
                        isProcessingFrame.set(false)
                        imageProxy.close()
                        return
                    }
                }
                val plan = framePlan(uprightWidth, uprightHeight)
                analyzeRegion(
                    imageProxy, rotation, plan, preprocessor, startedAt, uprightWidth, uprightHeight,
                    FrameTimings(waitMs = waitMs, qualityMs = qualityMs), verdict, onRecognized, onEvent,
                )
            }
        } catch (error: Exception) {
            onEvent?.invoke(RecognitionEvent.Failed(error))
            isProcessingFrame.set(false)
            imageProxy.close()
        }
    }

    /**
     * Cut the planned region from the camera buffer first, then rotate and resize only that part in one step.
     * The pixels are the same as rotating the whole frame and cutting afterwards ([uprightRectToRaw]), without
     * a rotated copy of the whole frame. Bitmaps live in memory only and are recycled as soon as ML Kit is done;
     * the camera buffer is released right after the cut.
     */
    private fun analyzeRegion(
        imageProxy: ImageProxy,
        rotation: Int,
        plan: FramePlan,
        preprocessor: ((Bitmap, FramePlan) -> Bitmap)?,
        startedAt: Long,
        uprightWidth: Int,
        uprightHeight: Int,
        baseTimings: FrameTimings,
        verdict: QualityVerdict?,
        onRecognized: (RecognitionEvent.Recognized) -> Unit,
        onEvent: ((RecognitionEvent) -> Unit)?,
    ) {
        val bitmaps = mutableListOf<Bitmap>()
        try {
            val convertStart = SystemClock.elapsedRealtime()
            val raw = imageProxy.toBitmap().also { bitmaps += it }
            val cropStart = SystemClock.elapsedRealtime()
            val region = plan.region ?: FloatBox(0f, 0f, uprightWidth.toFloat(), uprightHeight.toFloat())
            val crop = IntRect.inside(region, uprightWidth, uprightHeight)
            val rawRect = uprightRectToRaw(crop, rotation, raw.width, raw.height)
            val matrix = Matrix().apply {
                if (rotation != 0) postRotate(rotation.toFloat())
                if (plan.scale != 1f) postScale(plan.scale, plan.scale)
            }
            // A pure 90° turn maps pixels exactly; smoothing is needed only when resizing (and is slow).
            val cut = Bitmap.createBitmap(raw, rawRect.left, rawRect.top, rawRect.width, rawRect.height, matrix, plan.scale != 1f)
                .also { if (it !== raw) bitmaps += it }

            // Frame data is now copied into memory-only bitmaps; release the camera buffer immediately.
            imageProxy.close()

            // Debug filter comparison: one plain frame, copied in memory only, on request (absent from release).
            if (ScanDebug.ENABLED && !plan.preprocess && ScanDebug.wantsFrame()) {
                ScanDebug.offerFrame(cut.copy(Bitmap.Config.ARGB_8888, false))
            }

            val preprocessStart = SystemClock.elapsedRealtime()
            val preprocessed = if (plan.preprocess && preprocessor != null) {
                preprocessor(cut, plan).also { if (it !== cut) bitmaps += it }
            } else {
                null
            }
            val analysed = preprocessed ?: cut
            val scale = analysed.width.toFloat() / crop.width
            val ocrStart = SystemClock.elapsedRealtime()
            val timings = baseTimings.copy(
                convertMs = cropStart - convertStart,
                cropMs = preprocessStart - cropStart,
                preprocessMs = if (preprocessed != null) ocrStart - preprocessStart else -1,
            )
            val inputWidth = analysed.width
            val inputHeight = analysed.height

            getOrCreateRecognizer().process(InputImage.fromBitmap(analysed, 0))
                .addOnSuccessListener { visionText ->
                    val now = SystemClock.elapsedRealtime()
                    val event = RecognitionEvent.Recognized(
                        text = visionText,
                        latencyMs = now - startedAt,
                        uprightWidth = uprightWidth,
                        uprightHeight = uprightHeight,
                        offsetX = crop.left,
                        offsetY = crop.top,
                        croppedRegion = FloatBox(
                            crop.left.toFloat(),
                            crop.top.toFloat(),
                            (crop.left + crop.width).toFloat(),
                            (crop.top + crop.height).toFloat(),
                        ),
                        scale = scale,
                        preprocessed = preprocessed != null,
                        filter = if (preprocessed != null) plan.filter else null,
                        filterInverted = preprocessed != null && plan.invert,
                        stage = plan.stage,
                        quality = verdict,
                        timings = timings.copy(ocrMs = now - ocrStart),
                        inputWidth = inputWidth,
                        inputHeight = inputHeight,
                    )
                    onEvent?.invoke(event)
                    onRecognized(event)
                }
                .addOnFailureListener { error -> onEvent?.invoke(RecognitionEvent.Failed(error)) }
                .addOnCompleteListener {
                    bitmaps.forEach { if (!it.isRecycled) it.recycle() }
                    isProcessingFrame.set(false)
                }
        } catch (error: Exception) {
            bitmaps.forEach { if (!it.isRecycled) it.recycle() }
            throw error
        }
    }

    private fun frameEvent(
        imageProxy: ImageProxy,
        rotation: Int,
        imageMissing: Boolean,
        skippedBusy: Boolean,
    ) = RecognitionEvent.FrameReceived(
        width = imageProxy.width,
        height = imageProxy.height,
        rotationDegrees = rotation,
        imageMissing = imageMissing,
        skippedBusy = skippedBusy,
    )

    /** Recognises a still bitmap and returns the full [Text] result (debug image input). */
    suspend fun recognizeBitmapDetailed(bitmap: Bitmap): Text = suspendCancellableCoroutine { continuation ->
        try {
            getOrCreateRecognizer().process(InputImage.fromBitmap(bitmap, 0))
                .addOnSuccessListener { visionText ->
                    if (continuation.isActive) continuation.resume(visionText)
                }
                .addOnFailureListener { error ->
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
        } catch (error: Exception) {
            if (continuation.isActive) continuation.resumeWithException(error)
        }
    }

    suspend fun recognizeBitmap(bitmap: Bitmap): String {
        if (isClosed.get()) return ""
        return recognizeBitmapDetailed(bitmap).text
    }

    override fun close() {
        if (isClosed.compareAndSet(false, true)) {
            synchronized(this) {
                recognizerInstance?.close()
                recognizerInstance = null
            }
        }
    }
}
