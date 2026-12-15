package com.mimamoruca.cardscan.mlkit

import com.mimamoruca.cardscan.core.CardNumberGroupVoter
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Stage 1 of the two-stage method ("find", docs/指示文_Android_2段読み_単体.md):
 * decides where the card number line is, without reading it.
 *
 * Input: the boxes ML Kit returned for the whole guide frame at low resolution, in guide coordinates
 * (0..1, see [normalizeToGuide]). The text inside a box is not trusted: embossed digits are read only
 * now and then. Position and size are what count; the text only adds or removes a few points.
 *
 * - Boxes of the last [LocatorSettings.windowFrames] stage-1 frames are kept and grouped into rows by
 *   their vertical position. Each row is scored ([scoreLine]): wide spread over the guide, even heights,
 *   3–5 clusters, digits, near the embossing position; minus points for an expiry date (12/28) or
 *   clearly read words (the name).
 * - A row is locked when it scores at least [LocatorSettings.lockScore] and has boxes in at least
 *   [LocatorSettings.lockFrames] of the kept frames (works when boxes appear only in 4–5 frames of 10).
 * - The band is always the full guide width (2–3 clusters found = the rest is on the same line).
 * - Locked: frames without boxes do not release it. Its height follows its row slowly. It is released
 *   only when another row clearly scores higher [LocatorSettings.switchFrames] times in a row (the lock
 *   moves there), or when no number vote came in [LocatorSettings.unlockWithoutVotesMs] after locking.
 * - No lock after [LocatorSettings.provisionalAfterMs]: the ISO/IEC 7811 embossing line is used as a
 *   provisional band, and searching goes on.
 *
 * Pure Kotlin (time is passed in) so it can be unit-tested. Called from the analysis thread and the
 * main thread, hence synchronized.
 */
internal class NumberBandLocator(private val s: LocatorSettings = LocatorSettings()) {

    enum class State(val label: String) {
        SEARCHING("探している"),
        PROVISIONAL("仮"),
        LOCKED("固定"),
    }

    /** Band in guide coordinates (0 = top of the guide, 1 = bottom), always the full guide width. */
    data class Band(val top: Float, val bottom: Float, val charHeight: Float) {
        val center: Float get() = (top + bottom) / 2f
        operator fun contains(y: Float): Boolean = y in top..bottom
    }

    /** State for the planner and the debug display. Counts only, no text. */
    data class Snapshot(
        val state: State,
        val band: Band?,
        /** Seconds from the start of searching to the latest lock; null before the first lock. */
        val secondsToLock: Float?,
        val unlocks: Int,
        val searchFrames: Int,
        /** Stage-1 frames in which the number row (locked, or best candidate) got a box. */
        val numberLineFrames: Int,
    )

    /** One row of the kept boxes, scored. Public for tests and the debug display. */
    data class Line(
        val centerY: Float,
        val charHeight: Float,
        val spread: Float,
        val clusters: Int,
        val frames: Set<Long>,
        val score: Float,
    )

    private class Box(val frame: Long, val text: String, val left: Float, val right: Float, val top: Float, val bottom: Float) {
        val centerY: Float get() = (top + bottom) / 2f
        val height: Float get() = bottom - top
    }

    private val window = ArrayDeque<List<Box>>()
    private var frameNo = 0L
    private var state = State.SEARCHING
    private var band: Band? = null
    private var searchStartedAt: Long? = null
    private var lockedAt = 0L
    private var votesSinceLock = 0
    private var switchStreak = 0
    private var unlocks = 0
    private var secondsToLock: Float? = null
    private var searchFrames = 0
    private var numberLineFrames = 0

    @Synchronized
    fun snapshot(): Snapshot = Snapshot(state, band, secondsToLock, unlocks, searchFrames, numberLineFrames)

    /** One stage-1 frame: [words] in guide coordinates ([normalizeToGuide]). */
    @Synchronized
    fun onSearchFrame(words: List<OcrWord>, nowMs: Long) {
        if (searchStartedAt == null) searchStartedAt = nowMs
        frameNo++
        searchFrames++
        window.addLast(
            words.filter { usable(it.box) }
                .map { Box(frameNo, it.text, it.box.left, it.box.right, it.box.top, it.box.bottom) },
        )
        while (window.size > s.windowFrames) window.removeFirst()

        val lines = lines()
        when (state) {
            State.SEARCHING, State.PROVISIONAL -> {
                val best = lines.maxByOrNull { it.score }
                if (best != null && best.score >= s.lockScore && frameNo in best.frames) numberLineFrames++
                val lockable = lines.filter { it.score >= s.lockScore && it.frames.size >= s.lockFrames }
                    .maxByOrNull { it.score }
                if (lockable != null) lock(lockable, nowMs)
            }
            State.LOCKED -> followOrSwitch(lines, nowMs)
        }
        tick(nowMs)
    }

    /** A number vote came from a row inside the band (the voter accepted digit groups). */
    @Synchronized
    fun onVote() {
        if (state == State.LOCKED) votesSinceLock++
    }

    /** Time-based changes: provisional band after a while, release of a lock that gets no votes. */
    @Synchronized
    fun tick(nowMs: Long) {
        val started = searchStartedAt ?: nowMs.also { searchStartedAt = it }
        when (state) {
            State.SEARCHING -> if (nowMs - started >= s.provisionalAfterMs) {
                state = State.PROVISIONAL
                band = provisionalBand()
            }
            State.PROVISIONAL -> Unit
            State.LOCKED -> if (votesSinceLock == 0 && nowMs - lockedAt >= s.unlockWithoutVotesMs) {
                unlocks++
                state = State.SEARCHING
                band = null
                window.clear()
                switchStreak = 0
                searchStartedAt = nowMs
            }
        }
    }

    @Synchronized
    fun reset() {
        window.clear()
        state = State.SEARCHING
        band = null
        searchStartedAt = null
        votesSinceLock = 0
        switchStreak = 0
        unlocks = 0
        secondsToLock = null
        searchFrames = 0
        numberLineFrames = 0
    }

    /** Rows of the kept boxes, scored (for tests / debugging). */
    @Synchronized
    fun currentLines(): List<Line> = lines()

    private fun provisionalBand() = Band(s.provisionalTop, s.provisionalBottom, s.provisionalCharHeight)

    private fun bandAround(center: Float, charHeight: Float): Band {
        val half = charHeight / 2f + charHeight * s.bandMarginOfCharHeight
        return Band(center - half, center + half, charHeight)
    }

    private fun lock(line: Line, nowMs: Long) {
        state = State.LOCKED
        band = bandAround(line.centerY, line.charHeight)
        lockedAt = nowMs
        votesSinceLock = 0
        switchStreak = 0
        secondsToLock = (nowMs - (searchStartedAt ?: nowMs)) / 1000f
    }

    private fun followOrSwitch(lines: List<Line>, nowMs: Long) {
        val current = band ?: return
        val tolerance = max(current.charHeight, MIN_CHAR_HEIGHT)
        val own = lines.filter { abs(it.centerY - current.center) <= tolerance }
            .minByOrNull { abs(it.centerY - current.center) }
        if (own != null && frameNo in own.frames) {
            numberLineFrames++
            // Follow slowly; never jump to another row.
            val center = current.center + (own.centerY - current.center) * s.smoothing
            val height = current.charHeight + (own.charHeight - current.charHeight) * s.smoothing
            band = bandAround(center, height)
        }
        val ownScore = own?.score ?: 0f
        val rival = lines
            .filter { abs(it.centerY - current.center) > tolerance && frameNo in it.frames }
            .filter { it.score >= s.lockScore && it.score >= ownScore + SWITCH_MARGIN }
            .maxByOrNull { it.score }
        switchStreak = if (rival != null) switchStreak + 1 else 0
        if (rival != null && switchStreak >= s.switchFrames) {
            unlocks++
            searchStartedAt = nowMs
            lock(rival, nowMs)
        }
    }

    private fun usable(b: FloatBox): Boolean {
        val h = b.height
        val cy = (b.top + b.bottom) / 2f
        return b.width > 0f && h >= MIN_CHAR_HEIGHT && h <= MAX_CHAR_HEIGHT && cy in -0.05f..1.05f &&
            b.right > 0f && b.left < 1f
    }

    private fun lines(): List<Line> {
        val boxes = window.flatten().sortedBy { it.centerY }
        val groups = mutableListOf<MutableList<Box>>()
        for (box in boxes) {
            val group = groups.firstOrNull { g ->
                val center = g.map { it.centerY }.average().toFloat()
                val height = median(g.map { it.height })
                abs(box.centerY - center) <= max(height, box.height) * SAME_ROW_TOLERANCE
            }
            if (group != null) group += box else groups += mutableListOf(box)
        }
        return groups.map { scoreLine(it) }
    }

    private fun scoreLine(boxes: List<Box>): Line {
        val charHeight = median(boxes.map { it.height })
        val centerY = median(boxes.map { it.centerY })
        val spread = (min(1f, boxes.maxOf { it.right }) - max(0f, boxes.minOf { it.left })).coerceAtLeast(0f)
        val clusters = clusterCount(boxes)

        var score = 0f
        score += when {
            spread >= s.minWidthFraction -> 3f
            spread >= s.minWidthFraction * PARTIAL_SPREAD -> 1.5f
            else -> 0f
        }
        val even = boxes.count { abs(it.height - charHeight) <= charHeight * HEIGHT_TOLERANCE }
        if (even >= boxes.size * EVEN_SHARE) score += 1f
        score += when (clusters) {
            in 3..5 -> 1.5f
            2 -> 0.5f
            else -> 0f
        }
        // Text is only a bonus / malus: embossed digits are often read as something else.
        val digitBoxes = boxes.count { CardNumberGroupVoter.correctToken(it.text) != null }
        if (digitBoxes >= boxes.size * DIGIT_SHARE) score += 1.5f
        if (centerY in s.provisionalTop..s.provisionalBottom) score += 1f
        if (boxes.any { EXPIRY.containsMatchIn(it.text) }) score -= 4f
        if (boxes.count { isClearWord(it.text) } * 2 >= boxes.size) score -= 3f

        return Line(centerY, charHeight, spread, clusters, boxes.map { it.frame }.toSet(), score)
    }

    /**
     * Horizontal clusters of the boxes of all kept frames: overlapping or nearly touching boxes are one.
     * The gap is a share of the guide width (the digit height is in guide-height units, which differ).
     */
    private fun clusterCount(boxes: List<Box>): Int {
        val gap = CLUSTER_GAP
        var count = 0
        var right = Float.NEGATIVE_INFINITY
        for (b in boxes.sortedBy { it.left }) {
            if (b.left > right + gap) count++
            right = max(right, b.right)
        }
        return count
    }

    companion object {
        private const val MIN_CHAR_HEIGHT = 0.02f
        private const val MAX_CHAR_HEIGHT = 0.25f
        private const val SAME_ROW_TOLERANCE = 0.5f
        private const val PARTIAL_SPREAD = 0.6f
        private const val HEIGHT_TOLERANCE = 0.3f
        private const val EVEN_SHARE = 0.7f
        private const val DIGIT_SHARE = 0.6f
        /** About a third of a digit's width on a card. Groups of the number are about one digit apart. */
        private const val CLUSTER_GAP = 0.015f
        private const val SWITCH_MARGIN = 1f
        private val EXPIRY = Regex("""\d{2}\s*/\s*\d{2}""")
        private const val DIGIT_LOOKALIKES = "OoQDIil|SsBZzGb"

        /** 3 or more letters, no digits, mostly not letters that OCR confuses with digits (e.g. TARO, VALID). */
        fun isClearWord(text: String): Boolean {
            val letters = text.filter { it.isLetter() }
            if (letters.length < 3 || text.any { it.isDigit() }) return false
            return letters.count { it in DIGIT_LOOKALIKES } * 2 < letters.length
        }

        private fun median(values: List<Float>): Float {
            if (values.isEmpty()) return 0f
            val sorted = values.sorted()
            val mid = sorted.size / 2
            return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2f
        }
    }
}

/** [words] (full-frame image coordinates) → guide coordinates, 0..1 across [guide]. */
internal fun normalizeToGuide(words: List<OcrWord>, guide: FloatBox): List<OcrWord> {
    if (guide.width <= 0f || guide.height <= 0f) return emptyList()
    return words.map { w ->
        OcrWord(
            w.text,
            FloatBox(
                (w.box.left - guide.left) / guide.width,
                (w.box.top - guide.top) / guide.height,
                (w.box.right - guide.left) / guide.width,
                (w.box.bottom - guide.top) / guide.height,
            ),
        )
    }
}

/** Which stage a frame belongs to (two-stage method only). */
internal enum class FrameStage { SEARCH, BAND }

/**
 * Plans the frames of the two-stage method (analysis thread):
 * - stage 1 ([FrameStage.SEARCH]): the whole guide, reduced to the 640×480 equivalent, for
 *   [NumberBandLocator], the name and the expiry date. Every frame while searching; every
 *   [LocatorSettings.searchEveryWhenProvisional]-th / [LocatorSettings.searchEveryWhenLocked]-th frame
 *   while the band is provisional / locked.
 * - stage 2 ([FrameStage.BAND]): the band only, cut from the full-resolution frame, full guide width,
 *   digits enlarged to at least [LocatorSettings.minCharHeightPx]. Plain and preprocessed bands
 *   alternate as in the current method ([MlKitScanSettings.preprocessesFrame]).
 */
internal class TwoStageFramePlanner(
    private val settings: MlKitScanSettings,
    private val config: com.mimamoruca.cardscan.core.CardScanConfig,
    private val locator: NumberBandLocator,
    private val clock: () -> Long,
) {
    private val s = settings.locator
    private var frameCounter = 0L
    private var bandCounter = 0L

    /** Digit height in the last planned band image (px), for the debug display. */
    @Volatile
    var lastBandCharHeightPx: Float? = null
        private set

    /** Last planned band in upright image coordinates, for the debug display. */
    @Volatile
    var lastBandRegion: FloatBox? = null
        private set

    fun plan(width: Int, height: Int, geometry: GuideGeometry?): FramePlan {
        locator.tick(clock())
        val snap = locator.snapshot()
        val guide = geometry?.guideRegionInImage(width, height, margin = 0f)
        val guideWithMargin = geometry?.guideRegionInImage(width, height)
        val searchScale = min(1f, s.searchLongSidePx.toFloat() / max(width, height))
        val search = FramePlan(guideWithMargin, scale = searchScale, stage = FrameStage.SEARCH)

        val band = snap.band
        if (band == null || guide == null || guideWithMargin == null) {
            lastBandRegion = null
            return search
        }
        val every = if (snap.state == NumberBandLocator.State.LOCKED) s.searchEveryWhenLocked else s.searchEveryWhenProvisional
        if (frameCounter++ % every == 0L) return search

        val region = bandRegion(band, guide, guideWithMargin).clampedTo(width.toFloat(), height.toFloat())
        lastBandRegion = region
        if (region.width < 1f || region.height < 1f) return search
        val charPx = band.charHeight * guide.height
        val scale = if (charPx > 0f) (s.minCharHeightPx / charPx).coerceIn(1f, s.maxUpscale) else 1f
        lastBandCharHeightPx = charPx * scale
        val preprocess = settings.preprocessesFrame(bandCounter++, config)
        return FramePlan(
            region, preprocess = preprocess, scale = scale, stage = FrameStage.BAND,
            filter = settings.embossFilter, invert = settings.embossInvert,
        )
    }

    companion object {
        /** [band] (guide coordinates) → image coordinates: band height on [guide], full width of [guideWithMargin]. */
        fun bandRegion(band: NumberBandLocator.Band, guide: FloatBox, guideWithMargin: FloatBox) = FloatBox(
            left = guideWithMargin.left,
            top = guide.top + band.top * guide.height,
            right = guideWithMargin.right,
            bottom = guide.top + band.bottom * guide.height,
        )
    }
}

/** Integer rectangle (left, top, width, height). */
internal data class IntRect(val left: Int, val top: Int, val width: Int, val height: Int) {
    companion object {
        /** [region] of an upright image cut to whole pixels inside it (same rounding as the earlier crop). */
        fun inside(region: FloatBox, imageWidth: Int, imageHeight: Int): IntRect {
            val left = region.left.toInt().coerceIn(0, imageWidth - 1)
            val top = region.top.toInt().coerceIn(0, imageHeight - 1)
            val width = region.width.toInt().coerceIn(1, imageWidth - left)
            val height = region.height.toInt().coerceIn(1, imageHeight - top)
            return IntRect(left, top, width, height)
        }
    }
}

/**
 * The rectangle of the camera buffer ([rawWidth] × [rawHeight], sensor orientation) that becomes
 * [upright] after rotating clockwise by [rotationDegrees] (as `Matrix.postRotate`). Lets the frame be cut
 * before it is rotated, so only the small band is rotated and enlarged.
 */
internal fun uprightRectToRaw(upright: IntRect, rotationDegrees: Int, rawWidth: Int, rawHeight: Int): IntRect {
    val l = upright.left
    val t = upright.top
    val r = l + upright.width
    val b = t + upright.height
    return when (((rotationDegrees % 360) + 360) % 360) {
        0 -> upright
        90 -> IntRect(t, rawHeight - r, upright.height, upright.width)
        180 -> IntRect(rawWidth - r, rawHeight - b, upright.width, upright.height)
        270 -> IntRect(rawWidth - b, l, upright.height, upright.width)
        else -> throw IllegalArgumentException("rotation $rotationDegrees")
    }
}
