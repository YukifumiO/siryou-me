package com.mimamoruca.cardscan.mlkit

import kotlin.math.abs

/**
 * Region for [AnalysisRegion.GUIDE_THEN_STABLE_BAND]: the whole guide frame (fixed) until the number row is
 * stable, then a band around that row; back to the whole guide as soon as the band looks wrong.
 *
 * To the band ([Mode.BAND]) only when, in [confirmFrames] of the last [historyFrames] frames, a row with
 * the whole number (at least 13 digits, at least [minRowWidthShare] of the guide width) was found at the same
 * height (centres within half a row height, heights within 30 %). The band spans the full guide width and
 * [marginOfRowHeight] row heights above and below the row, so it is never narrowed to a few digits.
 *
 * Back to the guide ([Mode.FIXED]) when: [missesToReset] frames in a row without the number row; the row
 * moved more than [maxShiftOfRowHeight] row heights; no reading progress for [stallMs]; the card changed;
 * or the band is outside the guide. The reason is kept for the debug log.
 *
 * All boxes are upright full-frame image coordinates. Pure Kotlin (unit-tested).
 */
internal class StableNumberRoi(
    private val confirmFrames: Int = 3,
    private val historyFrames: Int = 5,
    private val missesToReset: Int = 3,
    private val stallMs: Long = 3_000,
    private val marginOfRowHeight: Float = 1.0f,
    private val maxShiftOfRowHeight: Float = 0.75f,
    private val minRowWidthShare: Float = 0.55f,
) {
    enum class Mode { FIXED, BAND }

    @Volatile var mode: Mode = Mode.FIXED
        private set
    @Volatile var band: FloatBox? = null
        private set
    @Volatile var lastResetReason: String? = null
        private set
    @Volatile var bandSwitches: Int = 0
        private set

    private val history = ArrayDeque<FloatBox?>()
    private var misses = 0

    /**
     * @param row number row of this frame, null if none.
     * @param wholeNumber the row holds the whole number (13+ digits), not only some groups.
     * @param guide the guide frame (no margin).
     * @param lastProgressAt time of the last new vote / number candidate.
     */
    @Synchronized
    fun onFrame(row: FloatBox?, wholeNumber: Boolean, guide: FloatBox?, now: Long, lastProgressAt: Long, cardChanged: Boolean) {
        if (cardChanged) {
            reset("CARD_CHANGED")
            return
        }
        when (mode) {
            Mode.FIXED -> {
                val usable = row != null && wholeNumber && guide != null &&
                    row.width >= guide.width * minRowWidthShare && inside(row, guide)
                history.addLast(if (usable) row else null)
                while (history.size > historyFrames) history.removeFirst()
                val rows = history.filterNotNull()
                if (rows.size >= confirmFrames && guide != null) {
                    val height = rows.map { it.height }.sorted()[rows.size / 2]
                    val center = rows.map { (it.top + it.bottom) / 2f }.sorted()[rows.size / 2]
                    val consistent = rows.all {
                        abs((it.top + it.bottom) / 2f - center) <= height * 0.5f &&
                            it.height in height * 0.7f..height * 1.3f
                    }
                    if (consistent) {
                        band = FloatBox(
                            left = guide.left,
                            top = maxOf(guide.top, center - height / 2f - height * marginOfRowHeight),
                            right = guide.right,
                            bottom = minOf(guide.bottom, center + height / 2f + height * marginOfRowHeight),
                        )
                        mode = Mode.BAND
                        misses = 0
                        bandSwitches++
                    }
                }
            }
            Mode.BAND -> {
                val current = band
                when {
                    current == null -> reset("NO_BAND")
                    guide == null || !overlaps(current, guide) -> reset("OUTSIDE_GUIDE")
                    now - lastProgressAt > stallMs -> reset("STALLED")
                    row == null -> {
                        misses++
                        if (misses >= missesToReset) reset("MISSES")
                    }
                    else -> {
                        misses = 0
                        val rowCenter = (row.top + row.bottom) / 2f
                        val bandCenter = (current.top + current.bottom) / 2f
                        if (abs(rowCenter - bandCenter) > row.height * maxShiftOfRowHeight) reset("MOVED")
                    }
                }
            }
        }
    }

    @Synchronized
    fun reset(reason: String) {
        if (mode == Mode.BAND || reason == "CARD_CHANGED") lastResetReason = reason
        mode = Mode.FIXED
        band = null
        misses = 0
        history.clear()
    }

    private fun inside(row: FloatBox, guide: FloatBox): Boolean {
        val slackX = guide.width * 0.03f
        val slackY = guide.height * 0.03f
        return row.left >= guide.left - slackX && row.right <= guide.right + slackX &&
            row.top >= guide.top - slackY && row.bottom <= guide.bottom + slackY
    }

    private fun overlaps(a: FloatBox, b: FloatBox): Boolean =
        a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom
}
