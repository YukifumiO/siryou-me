package com.mimamoruca.cardscan.core

import kotlin.math.abs

/**
 * One digit-like OCR word and its box. All tokens of one frame use the same coordinates
 * (any unit: image pixels or card fractions).
 */
data class DigitToken(
    val text: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

/**
 * Reads the whole card number from one row of digit groups (the main method of the "番号全体を優先" reading).
 *
 * For each row (tokens on one horizontal line, left to right):
 * 1. Every token is OCR-corrected ([CardNumberGroupVoter.correctToken]); the row holds digit words only.
 * 2. The tokens must look like one printed number: similar character height and pitch, and no large gap.
 *    A large gap splits the row into separate segments (e.g. a number and a phone number on one line).
 * 3. Each segment's digits are joined left to right. Only segments of 13–19 digits are candidates.
 * 4. A candidate is valid only when it passes Luhn and the brand length ([CardNumberGroupVoter.isPlausibleCardNumber]).
 *
 * Digits are never taken from the whole OCR text, so dates, phone numbers and contact numbers on other rows
 * cannot be mixed in. Nothing is guessed: a missing digit makes the segment invalid.
 */
class FullNumberReader {

    enum class SegmentReject { GEOMETRY, LENGTH, LUHN, BRAND_LENGTH }

    /** Result of one frame. [valid] holds the plausible numbers; everything else is counts only (for logs). */
    class Inspection(
        val valid: List<String>,
        /** Digit count of every 13–19 digit segment (also invalid ones). */
        val candidateLengths: List<Int>,
        val rejects: Map<SegmentReject, Int>,
    ) {
        val candidateCount: Int get() = candidateLengths.size

        override fun toString(): String =
            "Inspection(valid=${valid.size}, lengths=$candidateLengths, rejects=$rejects)"
    }

    fun read(rows: List<List<DigitToken>>): Inspection {
        val valid = LinkedHashSet<String>()
        val lengths = mutableListOf<Int>()
        val rejects = HashMap<SegmentReject, Int>()
        fun reject(reason: SegmentReject) {
            rejects[reason] = (rejects[reason] ?: 0) + 1
        }

        for (row in rows) {
            val tokens = row.mapNotNull { t -> CardNumberGroupVoter.correctToken(t.text)?.let { t to it } }
                .filter { it.first.width > 0f && it.first.height > 0f }
                .sortedBy { it.first.left }
            if (tokens.isEmpty()) continue
            for (segment in segments(tokens)) {
                val digits = segment.joinToString("") { it.second }
                if (digits.length < MIN_DIGITS) continue
                if (digits.length > MAX_DIGITS) {
                    reject(SegmentReject.LENGTH)
                    continue
                }
                lengths += digits.length
                if (!consistentGeometry(segment.map { it.first to it.second.length })) {
                    reject(SegmentReject.GEOMETRY)
                    continue
                }
                when {
                    !LuhnValidator.isValid(digits) -> reject(SegmentReject.LUHN)
                    !CardNumberGroupVoter.isPlausibleCardNumber(digits) -> reject(SegmentReject.BRAND_LENGTH)
                    else -> valid += digits
                }
            }
        }
        return Inspection(valid.toList(), lengths, rejects)
    }

    /** Splits a row where the gap between two tokens is much larger than the gap between digit groups. */
    private fun segments(tokens: List<Pair<DigitToken, String>>): List<List<Pair<DigitToken, String>>> {
        val pitch = medianPitch(tokens.map { it.first to it.second.length }) ?: return listOf(tokens)
        val result = mutableListOf<MutableList<Pair<DigitToken, String>>>()
        var current = mutableListOf(tokens.first())
        for (next in tokens.drop(1)) {
            val gap = (next.first.left - current.last().first.right) / pitch
            if (gap > MAX_GAP_DIGITS) {
                result += current
                current = mutableListOf()
            }
            current += next
        }
        result += current
        return result
    }

    companion object {
        private const val MIN_DIGITS = 13
        private const val MAX_DIGITS = 19

        /** A gap wider than this many digit widths separates two different numbers. */
        const val MAX_GAP_DIGITS = 4f

        /** Character heights and pitches may differ by this factor from the row's median. */
        private const val MAX_SIZE_RATIO = 1.6f

        /** Overlapping tokens (negative gap) beyond this many digit widths are inconsistent. */
        private const val MAX_OVERLAP_DIGITS = 0.6f

        /** Median width of one digit (token width / digit count). */
        fun medianPitch(tokens: List<Pair<DigitToken, Int>>): Float? {
            val pitches = tokens.filter { it.second > 0 }.map { it.first.width / it.second }.sorted()
            return pitches.getOrNull(pitches.size / 2)?.takeIf { it > 0f }
        }

        /** Same character height and pitch (within [MAX_SIZE_RATIO]) and no overlapping tokens. */
        fun consistentGeometry(tokens: List<Pair<DigitToken, Int>>): Boolean {
            if (tokens.size <= 1) return true
            val pitch = medianPitch(tokens) ?: return false
            val heights = tokens.map { it.first.height }.sorted()
            val height = heights[heights.size / 2]
            for ((token, length) in tokens) {
                val p = token.width / length
                if (p > pitch * MAX_SIZE_RATIO || p * MAX_SIZE_RATIO < pitch) return false
                if (token.height > height * MAX_SIZE_RATIO || token.height * MAX_SIZE_RATIO < height) return false
            }
            val centers = tokens.map { (it.first.top + it.first.bottom) / 2f }
            if (centers.any { abs(it - centers.first()) > height * 0.6f }) return false
            return tokens.zipWithNext().all { (a, b) -> (b.first.left - a.first.right) / pitch > -MAX_OVERLAP_DIGITS }
        }
    }
}

/**
 * Confirms a whole card number only when the same valid number was read in [requiredFrames] different frames
 * (within the last [windowFrames] frames) and no other valid number competes with it.
 *
 * "Competes": another number read in the window. The leader must have more than twice the other's count,
 * so one misread that happens to pass Luhn cannot be confirmed together with the real number.
 * One frame alone never confirms.
 */
class FullNumberConsensus(
    private val requiredFrames: Int = 2,
    private val windowFrames: Int = 30,
) {
    init {
        require(requiredFrames >= 2) { "requiredFrames must be >= 2, was $requiredFrames" }
        require(windowFrames >= requiredFrames) { "windowFrames must be >= requiredFrames" }
    }

    private var frame = 0L
    private val seen = LinkedHashMap<String, ArrayDeque<Long>>()

    /** Count of the most frequent number in the window (for the debug display). */
    var bestCount: Int = 0
        private set

    /** Numbers in the window (for the debug display; counts only are shown). */
    val distinctNumbers: Int get() = seen.size

    /** [valid] numbers of this frame; returns the confirmed number or null. */
    fun onFrame(valid: List<String>): String? {
        frame++
        valid.distinct().forEach { number -> seen.getOrPut(number) { ArrayDeque() }.addLast(frame) }
        val oldest = frame - windowFrames
        seen.values.forEach { frames -> while (frames.isNotEmpty() && frames.first() <= oldest) frames.removeFirst() }
        seen.entries.removeAll { it.value.isEmpty() }

        val ranked = seen.entries.sortedByDescending { it.value.size }
        val best = ranked.firstOrNull() ?: run {
            bestCount = 0
            return null
        }
        bestCount = best.value.size
        val runnerUp = ranked.getOrNull(1)?.value?.size ?: 0
        return if (bestCount >= requiredFrames && bestCount > runnerUp * 2) best.key else null
    }

    fun reset() {
        seen.clear()
        bestCount = 0
    }
}
