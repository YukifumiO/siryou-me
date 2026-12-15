package com.mimamoruca.cardscan.core

/**
 * Counts describing how a piece of OCR text was searched for a card number.
 * Holds no card digits, so it is safe to show in debug overlays and logs.
 *
 * @property digitSpanCount spans of digit-like characters that contained at least one real digit
 * @property lengthMatchedCount spans whose normalized length fell within the PAN length bounds
 * @property luhnValidCount distinct normalized candidates that passed Luhn
 * @property usedAcrossLines true when the result came from joining consecutive lines
 */
data class CardNumberInspection(
    val digitSpanCount: Int,
    val lengthMatchedCount: Int,
    val luhnValidCount: Int,
    val usedAcrossLines: Boolean,
) {
    val isAmbiguous: Boolean
        get() = luhnValidCount >= 2

    companion object {
        val EMPTY = CardNumberInspection(0, 0, 0, false)
    }
}

/**
 * Extracts a single unambiguous, Luhn-valid payment card number from OCR text.
 *
 * Rules:
 * - Accepts 13..19 digits (configurable via [minLength]..[maxLength]).
 * - Rejects numbers with <= 12 digits or >= 20 digits (never slices a 20+ digit number).
 * - Strips single space / hyphen separators ("4 4 4 4", "4-4-4-4", "4-6-5", unseparated).
 * - Applies common OCR misread corrections: O/o->0, I/l->1, S->5, B->8, then validates via Luhn.
 * - Filters out surrounding noise (phone numbers, member IDs, expiry dates, labels).
 * - When 2 or more distinct candidates pass Luhn, returns null to avoid guessing.
 * - [CardNumberSearchMode.ACROSS_LINES]: when no line alone yields a candidate,
 *   also tries 2..4 consecutive lines joined with a space.
 */
class CardNumberExtractor(
    private val minLength: Int = CardScanConfig.DEFAULT_MIN_CARD_NUMBER_LENGTH,
    private val maxLength: Int = CardScanConfig.DEFAULT_MAX_CARD_NUMBER_LENGTH,
    private val searchMode: CardNumberSearchMode = CardNumberSearchMode.PER_LINE,
) {
    /**
     * Matches maximal spans of OCR digit-like characters separated by single spaces or hyphens,
     * split by double spaces, newlines, or non-OCR characters.
     */
    private val candidateSpanRegex = Regex("[0-9OoIlSB]+(?:[ \\-][0-9OoIlSB]+)*")

    private class SearchResult(
        val inspection: CardNumberInspection,
        val validCandidates: Set<String>,
    )

    fun extract(rawText: String): String? {
        val result = search(rawText)
        return if (result.validCandidates.size == 1) result.validCandidates.first() else null
    }

    /** Same search as [extract], but returns only counts (no digits). */
    fun inspect(rawText: String): CardNumberInspection = search(rawText).inspection

    private fun search(rawText: String): SearchResult {
        if (rawText.isBlank()) return SearchResult(CardNumberInspection.EMPTY, emptySet())

        val lines = rawText.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val counter = Counter()

        for (line in lines) {
            collectFromText(line, counter)
        }

        var usedAcrossLines = false
        if (searchMode == CardNumberSearchMode.ACROSS_LINES && counter.valid.isEmpty() && lines.size >= 2) {
            for (windowSize in 2..MAX_JOINED_LINES) {
                for (start in 0..lines.size - windowSize) {
                    val joined = lines.subList(start, start + windowSize).joinToString(" ")
                    collectFromText(joined, counter)
                }
            }
            usedAcrossLines = counter.valid.isNotEmpty()
        }

        return SearchResult(
            inspection = CardNumberInspection(
                digitSpanCount = counter.digitSpans,
                lengthMatchedCount = counter.lengthMatched,
                luhnValidCount = counter.valid.size,
                usedAcrossLines = usedAcrossLines,
            ),
            validCandidates = counter.valid,
        )
    }

    private class Counter {
        var digitSpans = 0
        var lengthMatched = 0
        val valid = linkedSetOf<String>()
    }

    private fun collectFromText(text: String, counter: Counter) {
        for (match in candidateSpanRegex.findAll(text)) {
            val span = match.value
            if (span.none { it in '0'..'9' }) continue
            counter.digitSpans++
            val normalized = normalizeSpanToCandidate(span) ?: continue
            counter.lengthMatched++
            if (LuhnValidator.isValid(normalized)) {
                counter.valid.add(normalized)
            }
        }
    }

    private fun normalizeSpanToCandidate(span: String): String? {
        val tokens = span.split(' ', '-').filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null

        // Trim leading/trailing pure-letter words (e.g., "IS 4111 1111 1111 1111" -> "4111 1111 1111 1111")
        // while keeping digit-bearing tokens (including ones with OCR typos like "111O", "S555", "1I1l")
        // and inner tokens.
        var start = 0
        var end = tokens.size
        while (start < end && !tokens[start].any { it in '0'..'9' }) {
            start++
        }
        while (end > start && !tokens[end - 1].any { it in '0'..'9' }) {
            end--
        }
        if (start >= end) return null

        val trimmedTokens = tokens.subList(start, end)
        val joined = trimmedTokens.joinToString(separator = "")

        // Reject if length is outside valid PAN bounds (12 or fewer, 20 or more)
        if (joined.length !in minLength..maxLength) return null

        // Guard against arbitrary letter sequences masquerading as numbers:
        // at least half of characters must already be real digits.
        val realDigitCount = joined.count { it in '0'..'9' }
        if (realDigitCount * 2 < joined.length) return null

        val corrected = buildString(joined.length) {
            for (c in joined) {
                val mapped = when (c) {
                    in '0'..'9' -> c
                    'O', 'o' -> '0'
                    'I', 'l' -> '1'
                    'S' -> '5'
                    'B' -> '8'
                    else -> return null
                }
                append(mapped)
            }
        }

        return corrected
    }

    private companion object {
        const val MAX_JOINED_LINES = 4
    }
}
