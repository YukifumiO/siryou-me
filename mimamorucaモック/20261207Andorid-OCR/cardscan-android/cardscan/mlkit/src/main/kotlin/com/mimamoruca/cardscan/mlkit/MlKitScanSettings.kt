package com.mimamoruca.cardscan.mlkit

import com.mimamoruca.cardscan.core.CardScanConfig
import kotlin.math.max
import kotlin.math.min

/**
 * How the ML Kit scan screen analyses frames.
 *
 * [DEFAULT] is the production behaviour (release builds always use it):
 * analyse only the guide frame, then only the number band once found, and read the
 * number group by group with votes over frames ([CardNumberGroupVoter]).
 *
 * Debug builds can switch each item from the on-screen panel ([ScanDebug] in src/debug)
 * to compare with the earlier behaviour (docs/指示文_Android_デバッグ.md).
 */
internal data class MlKitScanSettings(
    val analysisResolution: AnalysisResolution = AnalysisResolution.DEFAULT,
    val region: AnalysisRegion = AnalysisRegion.GUIDE_BAND,
    val numberReading: NumberReading = NumberReading.GROUP_VOTE,
    val requiredFrames: RequiredFrames = RequiredFrames.CONFIG,
    val preprocessing: Preprocessing = Preprocessing.CONFIG,
    /** Filter of the preprocessed frames ([EmbossFilters]). Production stays [EmbossFilter.CONTRAST] until decided otherwise. */
    val embossFilter: EmbossFilter = EmbossFilter.CONTRAST,
    /** Opposite polarity of [embossFilter] (light features on black). */
    val embossInvert: Boolean = false,
    /** Exposure compensation in camera steps (0 = automatic exposure only). */
    val exposureIndex: Int = 0,
    /** Keep the digit layout once read ([CardScanConfig.keepNumberLayout]). Production stays off until decided otherwise. */
    val keepNumberLayout: Boolean = false,
    val flagSecure: Boolean = true,
    /** How the number band is chosen. Production stays [BandMethod.TRACKER] until decided otherwise. */
    val bandMethod: BandMethod = BandMethod.TRACKER,
    /** Thresholds of the two-stage method ([NumberBandLocator]). */
    val locator: LocatorSettings = LocatorSettings(),
    /** Focus on the guide frame, refocus when the image gets blurred, tap to focus ([FocusController]). */
    val focusControl: Boolean = false,
    /** Skip blurred / too dark / glaring / moving frames before OCR ([FrameQualityGate]). */
    val quality: QualitySettings = QualitySettings(),
    /** [NumberReading.FULL_FIRST]: frames that must read the same whole number before it is confirmed. */
    val fullNumberFrames: Int = 2,
    /** Votes of the 4-digit groups older than this many frames are dropped; null = kept until reset. */
    val voteWindowFrames: Int? = null,
    /** Clear number, name, expiry and band when the picture in the guide changes completely (another card). */
    val cardChangeReset: Boolean = false,
) {
    init {
        require(fullNumberFrames in 2..5) { "fullNumberFrames must be 2..5, was $fullNumberFrames" }
    }

    /** Applies the overrides on top of the caller-supplied [base] config. */
    fun applyTo(base: CardScanConfig): CardScanConfig {
        val count = requiredFrames.count
        return base.copy(
            requiredConsecutiveMatches = count ?: base.requiredConsecutiveMatches,
            requiredGroupVotes = count ?: base.requiredGroupVotes,
            keepNumberLayout = keepNumberLayout || base.keepNumberLayout,
            bandPreprocessingEnabled = when (preprocessing) {
                Preprocessing.CONFIG -> base.bandPreprocessingEnabled
                Preprocessing.OFF -> false
                Preprocessing.ONLY -> true
                Preprocessing.ON_FAILURE -> base.bandPreprocessingEnabled
            },
        )
    }

    val usesCrop: Boolean
        get() = region != AnalysisRegion.FULL_FRAME

    /** The two-stage method ("find" with [NumberBandLocator], then "read" the band at high resolution). */
    val usesLocator: Boolean
        get() = usesCrop && bandMethod == BandMethod.LOCATOR

    /**
     * Whether frame number [frameIndex] analyses the preprocessed number band.
     * Normally every other frame (plain image, preprocessed band, plain image, ...);
     * never when the whole frame is analysed (the earlier method).
     */
    fun preprocessesFrame(frameIndex: Long, config: CardScanConfig, stalled: Boolean = false): Boolean = when {
        !usesCrop || !config.bandPreprocessingEnabled -> false
        preprocessing == Preprocessing.ONLY -> true
        // Plain image first; preprocessed band every other frame only while reading makes no progress.
        preprocessing == Preprocessing.ON_FAILURE -> stalled && frameIndex % 2 == 1L
        else -> frameIndex % 2 == 1L
    }

    companion object {
        /** Release builds always use this. Changing it changes production; decided by the product owner. */
        val DEFAULT = MlKitScanSettings()

        /**
         * Starting point of the debug build (docs/指示文_Android_デバッグ.md 11): 1280×960, the whole guide as a
         * fixed region, whole number first (4-digit votes only as a fallback), plain image first, layout kept,
         * focus control and frame quality check on. Luhn is always checked; FLAG_SECURE stays on.
         */
        val RECOMMENDED = MlKitScanSettings(
            analysisResolution = AnalysisResolution.HD_4_3,
            region = AnalysisRegion.GUIDE_ONLY,
            numberReading = NumberReading.FULL_FIRST,
            preprocessing = Preprocessing.ON_FAILURE,
            embossFilter = EmbossFilter.CONTRAST,
            keepNumberLayout = true,
            focusControl = true,
            quality = QualitySettings(enabled = true),
            voteWindowFrames = 40,
            cardChangeReset = true,
        )
    }
}

/** ImageAnalysis target resolution in sensor (landscape) orientation. null = CameraX default (640×480). */
internal enum class AnalysisResolution(
    val label: String,
    val width: Int?,
    val height: Int?,
) {
    DEFAULT("既定", null, null),
    HD("1280×720", 1280, 720),
    HD_4_3("1280×960", 1280, 960),
    UXGA_4_3("1600×1200", 1600, 1200),
    FHD("1920×1080", 1920, 1080),
}

internal enum class AnalysisRegion(val label: String) {
    GUIDE_BAND("枠の中→番号の帯"),
    GUIDE_ONLY("枠の中だけ"),
    GUIDE_THEN_STABLE_BAND("枠の中→安定したら番号の帯"),
    FULL_FRAME("画面全体（前の方式）"),
}

internal enum class NumberReading(val label: String) {
    GROUP_VOTE("4桁ずつ・多数決"),
    WHOLE_LINE("1行まるごと（前の方式）"),
    FULL_FIRST("番号全体を優先（4桁ずつは補助）"),
}

internal enum class Preprocessing(val label: String) {
    CONFIG("設定どおり（元の画像と交互）"),
    OFF("前処理なし"),
    ONLY("前処理だけ"),
    ON_FAILURE("元の画像を優先（読めないときだけ前処理）"),
}

/**
 * How the number band is chosen (docs/指示文_Android_2段読み_単体.md).
 * - [TRACKER]: the current method ([NumberBandTracker]): the band follows the row that was read as a number.
 * - [LOCATOR]: two stages. 1 "find": [NumberBandLocator] decides the band from the position and size of
 *   ML Kit's boxes over several low-resolution frames, without trusting their text.
 *   2 "read": the band is cut from the high-resolution frame and read ([TwoStageFramePlanner]).
 */
internal enum class BandMethod(val label: String) {
    TRACKER("今の決め方（読めた行を追う）"),
    LOCATOR("探す→読む（2段）"),
}

/**
 * Thresholds of [NumberBandLocator] and [TwoStageFramePlanner]. Positions are fractions of the guide frame
 * (0 = top / left edge, 1 = bottom / right edge).
 */
internal data class LocatorSettings(
    /** Stage-1 frames whose boxes are kept and scored together. */
    val windowFrames: Int = 15,
    /** A row is locked when it scores at least [lockScore] and has boxes in this many of the kept frames. */
    val lockFrames: Int = 4,
    val lockScore: Float = 5f,
    /** The boxes of the number row, put together, span at least this share of the guide width. */
    val minWidthFraction: Float = 0.55f,
    /** Without a lock after this long, the fixed ISO/IEC 7811 position is used as a provisional band. */
    val provisionalAfterMs: Long = 2_000,
    /** The lock is released when no number vote came in this long after locking. */
    val unlockWithoutVotesMs: Long = 3_000,
    /** The lock moves to another row only after it clearly scored higher this many stage-1 frames in a row. */
    val switchFrames: Int = 10,
    /** While locked, every n-th frame is a stage-1 frame (whole guide, low resolution); the others read the band. */
    val searchEveryWhenLocked: Int = 4,
    /** While provisional, every n-th frame is a stage-1 frame. */
    val searchEveryWhenProvisional: Int = 2,
    /** Provisional band (embossed number line: centre ~60 % of the card height, digits ~8 % high). */
    val provisionalTop: Float = 0.50f,
    val provisionalBottom: Float = 0.70f,
    val provisionalCharHeight: Float = 0.08f,
    /** Margin above and below the digits, as a share of the digit height. */
    val bandMarginOfCharHeight: Float = 0.3f,
    /** Digits in the cut band are enlarged to at least this height (only enlarged, never reduced). */
    val minCharHeightPx: Int = 32,
    val maxUpscale: Float = 4f,
    /** Stage-1 frames are reduced so the long side of the camera frame is at most this (640×480 equivalent). */
    val searchLongSidePx: Int = 640,
    /** Analysis resolution requested for the two-stage method (sensor orientation, 4:3 like the preview). */
    val analysisWidth: Int = 1280,
    val analysisHeight: Int = 960,
    /** Share of the distance the locked band moves toward its row per stage-1 frame (slow, smooth). */
    val smoothing: Float = 0.2f,
) {
    init {
        require(windowFrames >= 1 && lockFrames in 1..windowFrames) { "lockFrames must be 1..windowFrames" }
        require(switchFrames >= 1 && searchEveryWhenLocked >= 1 && searchEveryWhenProvisional >= 1)
        require(provisionalTop < provisionalBottom)
        require(smoothing in 0f..1f)
    }
}

internal enum class RequiredFrames(val label: String, val count: Int?) {
    CONFIG("設定どおり", null),
    ONE("1", 1),
}

/** A rectangle in float pixels. Pure Kotlin so it can be unit-tested without Android. */
internal data class FloatBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    fun expandedBy(fraction: Float): FloatBox {
        val dx = width * fraction
        val dy = height * fraction
        return FloatBox(left - dx, top - dy, right + dx, bottom + dy)
    }

    fun clampedTo(maxWidth: Float, maxHeight: Float): FloatBox {
        return FloatBox(
            left = left.coerceIn(0f, maxWidth),
            top = top.coerceIn(0f, maxHeight),
            right = right.coerceIn(0f, maxWidth),
            bottom = bottom.coerceIn(0f, maxHeight),
        )
    }
}

/**
 * Maps between upright image coordinates and on-screen PreviewView coordinates
 * for PreviewView's default FILL_CENTER scale type (scale to fill, centre, crop the overflow).
 *
 * It assumes the preview stream and the analysis stream have the same aspect ratio,
 * which [MlKitScanActivity] keeps true by giving both use cases the same aspect ratio.
 */
internal class FillCenterMapping(
    private val imageWidth: Float,
    private val imageHeight: Float,
    private val viewWidth: Float,
    private val viewHeight: Float,
) {
    val scale: Float = max(viewWidth / imageWidth, viewHeight / imageHeight)
    private val offsetX: Float = (viewWidth - imageWidth * scale) / 2f
    private val offsetY: Float = (viewHeight - imageHeight * scale) / 2f

    fun imageToView(box: FloatBox): FloatBox = FloatBox(
        left = box.left * scale + offsetX,
        top = box.top * scale + offsetY,
        right = box.right * scale + offsetX,
        bottom = box.bottom * scale + offsetY,
    )

    fun viewToImage(box: FloatBox): FloatBox = FloatBox(
        left = (box.left - offsetX) / scale,
        top = (box.top - offsetY) / scale,
        right = (box.right - offsetX) / scale,
        bottom = (box.bottom - offsetY) / scale,
    )
}

/** Guide frame position on screen, captured from Compose layout (pixels, root coordinates). */
internal data class GuideGeometry(
    val viewWidth: Float,
    val viewHeight: Float,
    val guide: FloatBox,
) {
    /**
     * Region of the upright image (width × height) under the guide frame, with a margin,
     * or null when it cannot be computed.
     */
    fun guideRegionInImage(imageWidth: Int, imageHeight: Int, margin: Float = GUIDE_MARGIN): FloatBox? {
        if (viewWidth <= 0f || viewHeight <= 0f || imageWidth <= 0 || imageHeight <= 0) return null
        val mapping = FillCenterMapping(imageWidth.toFloat(), imageHeight.toFloat(), viewWidth, viewHeight)
        val region = mapping.viewToImage(guide)
            .expandedBy(margin)
            .clampedTo(imageWidth.toFloat(), imageHeight.toFloat())
        return if (min(region.width, region.height) >= MIN_REGION_PX) region else null
    }

    companion object {
        const val GUIDE_MARGIN = 0.08f
        private const val MIN_REGION_PX = 32f
    }
}

/**
 * Narrows analysis to the band holding the card number once it has been found:
 * from a little above the number row down to the bottom of the guide (expiry and name are
 * usually below the number). Falls back to the whole guide after [maxMisses] frames
 * without a number row, e.g. when the card moved.
 */
internal class NumberBandTracker(private val maxMisses: Int = DEFAULT_MAX_MISSES) {
    @Volatile
    var band: FloatBox? = null
        private set

    /** Last number row found (upright full-frame coordinates), until the band is dropped. */
    @Volatile
    var numberRow: FloatBox? = null
        private set

    /**
     * Narrow strip for the preprocessed frames: around the last number row if one was found,
     * otherwise the configured number band of [card] ([CardImagePreprocessor.numberBand]).
     * [card] is the guide frame in image coordinates (no margin).
     */
    fun numberStrip(card: FloatBox?, config: CardScanConfig): FloatBox? {
        val row = numberRow
        if (row != null) {
            return FloatBox(
                left = card?.left ?: (row.left - row.width * 0.1f),
                top = row.top - row.height * STRIP_MARGIN,
                right = card?.right ?: (row.right + row.width * 0.1f),
                bottom = row.bottom + row.height * STRIP_MARGIN,
            )
        }
        return card?.let { CardImagePreprocessor.numberBandWithMargin(it, config) }
    }

    private var misses = 0

    /** [row] and [guide] are in upright full-frame image coordinates. */
    @Synchronized
    fun onNumberRow(row: FloatBox, guide: FloatBox?) {
        misses = 0
        numberRow = row
        val top = row.top - row.height * ABOVE_ROW
        val bottom = guide?.bottom ?: (row.bottom + row.height * BELOW_ROW_WITHOUT_GUIDE)
        val left = guide?.left ?: (row.left - row.width * 0.1f)
        val right = guide?.right ?: (row.right + row.width * 0.1f)
        band = FloatBox(left, maxOf(top, guide?.top ?: top), right, bottom)
    }

    @Synchronized
    fun onMiss() {
        if (band == null) return
        misses++
        if (misses >= maxMisses) {
            band = null
            numberRow = null
            misses = 0
        }
    }

    @Synchronized
    fun reset() {
        band = null
        numberRow = null
        misses = 0
    }

    companion object {
        const val DEFAULT_MAX_MISSES = 6
        private const val ABOVE_ROW = 1.0f
        private const val BELOW_ROW_WITHOUT_GUIDE = 6f
        private const val STRIP_MARGIN = 0.6f
    }
}

/** What the debug display shows about the two-stage method. Positions only, no text. */
internal data class LocatorDebugInfo(
    val snapshot: NumberBandLocator.Snapshot,
    /** Band in upright image coordinates (null while searching). */
    val bandInImage: FloatBox?,
    /** Digit height in the last band image sent to ML Kit (px). */
    val bandCharHeightPx: Float?,
    val stage: FrameStage?,
)

/** Per-frame state outside the OCR result, for the debug log only (no text, no digits). */
internal data class FrameContext(
    val roiMode: String,
    val roiResetReason: String?,
    val postprocessMs: Long,
    val afState: Int?,
    val aeState: Int?,
    val focusRequests: Int,
    val focusReason: String?,
    val tooClose: Boolean,
    val stalled: Boolean,
    val torchOn: Boolean? = null,
    /** Exposure compensation index in effect (camera steps). */
    val exposureIndex: Int = 0,
)
