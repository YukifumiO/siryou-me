package com.mimamoruca.cardscan.core

/**
 * Requires the same card number to be detected across [requiredConsecutiveMatches]
 * consecutive frames before confirming a [ScannedCard].
 *
 * - Resets the streak if a different card number is observed.
 * - Preserves detected expiry date and cardholder name across matching frames.
 * - Ignores all frames once a card has been confirmed.
 */
class FrameConsensusTracker(
    private val requiredConsecutiveMatches: Int = CardScanConfig.DEFAULT_REQUIRED_CONSECUTIVE_MATCHES,
) {
    init {
        require(requiredConsecutiveMatches >= 1) {
            "requiredConsecutiveMatches must be >= 1, was $requiredConsecutiveMatches"
        }
    }

    private var currentNumber: String? = null
    private var consecutiveCount: Int = 0
    private var bestExpiry: ExpiryDate? = null
    private var bestCardholderName: String? = null

    var confirmedCard: ScannedCard? = null
        private set

    /** Number of consecutive frames that produced the current candidate number (for diagnostics). */
    val currentStreak: Int
        get() = consecutiveCount

    val isConfirmed: Boolean
        get() = confirmedCard != null

    /**
     * Submits a parsed frame.
     *
     * @return The newly confirmed [ScannedCard] on the exact frame where consensus is reached;
     *         null while still collecting frames or if already confirmed.
     */
    fun onFrame(frame: ParsedCardFrame): ScannedCard? {
        if (isConfirmed) return null

        val number = frame.cardNumber ?: return null

        if (number == currentNumber) {
            consecutiveCount++
            if (frame.expiryDate != null) {
                bestExpiry = pickLaterExpiry(bestExpiry, frame.expiryDate)
            }
            if (!frame.cardholderName.isNullOrBlank()) {
                bestCardholderName = frame.cardholderName
            }
        } else {
            currentNumber = number
            consecutiveCount = 1
            bestExpiry = frame.expiryDate
            bestCardholderName = frame.cardholderName
        }

        if (consecutiveCount >= requiredConsecutiveMatches) {
            val card = ScannedCard(
                number = number,
                expiryDate = bestExpiry,
                brand = CardBrandDetector.detect(number),
                cardholderName = bestCardholderName,
            )
            confirmedCard = card
            return card
        }

        return null
    }

    fun reset() {
        currentNumber = null
        consecutiveCount = 0
        bestExpiry = null
        bestCardholderName = null
        confirmedCard = null
    }

    private fun pickLaterExpiry(existing: ExpiryDate?, candidate: ExpiryDate): ExpiryDate {
        if (existing == null) return candidate
        return if (candidate.toYearMonth().isAfter(existing.toYearMonth())) candidate else existing
    }
}
