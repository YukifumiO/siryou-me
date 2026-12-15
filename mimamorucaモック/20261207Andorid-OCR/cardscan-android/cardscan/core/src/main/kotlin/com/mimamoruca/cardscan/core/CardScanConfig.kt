package com.mimamoruca.cardscan.core

/**
 * How [CardNumberExtractor] searches OCR text for a card number.
 * - [PER_LINE]: only within a single OCR line (original behaviour).
 * - [ACROSS_LINES]: if nothing is found per line, also joins 2..4 consecutive lines
 *   (for when ML Kit splits the number into several lines / blocks).
 */
enum class CardNumberSearchMode {
    PER_LINE,
    ACROSS_LINES,
}

enum class GooglePayEnvironment {
    PRODUCTION,
    TEST,
}

/**
 * Centralized configuration for card scanning behavior.
 */
data class CardScanConfig(
    val requiredConsecutiveMatches: Int = DEFAULT_REQUIRED_CONSECUTIVE_MATCHES,
    /** Seconds without a result before the "enter it by hand" hint is shown. */
    val manualEntryHintDelaySeconds: Int = DEFAULT_MANUAL_ENTRY_HINT_DELAY_SECONDS,
    /** Seconds without a result before "turn on the light and tilt the card" is shown. */
    val lightHintDelaySeconds: Int = DEFAULT_LIGHT_HINT_DELAY_SECONDS,
    val minCardNumberLength: Int = DEFAULT_MIN_CARD_NUMBER_LENGTH,
    val maxCardNumberLength: Int = DEFAULT_MAX_CARD_NUMBER_LENGTH,
    /**
     * Use the Google Pay Payment Card Recognition API when it is available. Off by default:
     * it needs Google's production approval for the Google Pay API and a registered signing key.
     * When off, ML Kit is the standard scanner.
     */
    val googlePayEnabled: Boolean = false,
    val googlePayEnvironment: GooglePayEnvironment = GooglePayEnvironment.PRODUCTION,
    val numberSearchMode: CardNumberSearchMode = CardNumberSearchMode.PER_LINE,
    /** Votes each digit group needs before the number is assembled ([CardNumberGroupVoter]). */
    val requiredGroupVotes: Int = DEFAULT_REQUIRED_GROUP_VOTES,
    /** Number band, as fractions of the card height from its top (ML Kit preprocessing). */
    val numberBandTopFraction: Float = DEFAULT_NUMBER_BAND_TOP_FRACTION,
    val numberBandBottomFraction: Float = DEFAULT_NUMBER_BAND_BOTTOM_FRACTION,
    /** Alternate the plain image and the preprocessed number band, frame by frame (ML Kit). */
    val bandPreprocessingEnabled: Boolean = true,
    /** Strength of the local contrast enhancement of the number band. 0 = gray only. */
    val localContrastStrength: Float = DEFAULT_LOCAL_CONTRAST_STRENGTH,
    /** The band is enlarged 2× when it is lower than this many pixels (small characters). */
    val upscaleBandBelowHeightPx: Int = DEFAULT_UPSCALE_BAND_BELOW_HEIGHT_PX,
    /**
     * Keep the digit layout (4-4-4-4, 4-6-4, ...) once read: another layout is taken only after it fits
     * whole rows in several frames in a row ([CardNumberGroupVoter] keepLayout). Off = the earlier behaviour.
     */
    val keepNumberLayout: Boolean = false,
) {
    init {
        require(requiredConsecutiveMatches >= 1) {
            "requiredConsecutiveMatches must be >= 1, was $requiredConsecutiveMatches"
        }
        require(requiredGroupVotes >= 1) {
            "requiredGroupVotes must be >= 1, was $requiredGroupVotes"
        }
        require(lightHintDelaySeconds >= 0) {
            "lightHintDelaySeconds must be >= 0, was $lightHintDelaySeconds"
        }
        require(numberBandTopFraction in 0f..1f && numberBandBottomFraction in 0f..1f &&
            numberBandTopFraction < numberBandBottomFraction) {
            "Number band must be 0 <= top < bottom <= 1, was $numberBandTopFraction..$numberBandBottomFraction"
        }
        require(localContrastStrength >= 0f) {
            "localContrastStrength must be >= 0, was $localContrastStrength"
        }
        require(upscaleBandBelowHeightPx >= 0) {
            "upscaleBandBelowHeightPx must be >= 0, was $upscaleBandBelowHeightPx"
        }
        require(manualEntryHintDelaySeconds >= 0) {
            "manualEntryHintDelaySeconds must be >= 0, was $manualEntryHintDelaySeconds"
        }
        require(minCardNumberLength >= 13 && minCardNumberLength <= maxCardNumberLength && maxCardNumberLength <= 19) {
            "Card length bounds must be within 13..19, was $minCardNumberLength..$maxCardNumberLength"
        }
    }

    companion object {
        const val DEFAULT_REQUIRED_CONSECUTIVE_MATCHES = 3
        const val DEFAULT_REQUIRED_GROUP_VOTES = 3
        const val DEFAULT_MANUAL_ENTRY_HINT_DELAY_SECONDS = 10
        const val DEFAULT_LIGHT_HINT_DELAY_SECONDS = 5
        const val DEFAULT_NUMBER_BAND_TOP_FRACTION = 0.55f
        const val DEFAULT_NUMBER_BAND_BOTTOM_FRACTION = 0.70f
        const val DEFAULT_LOCAL_CONTRAST_STRENGTH = 1.0f
        const val DEFAULT_UPSCALE_BAND_BELOW_HEIGHT_PX = 96
        const val DEFAULT_MIN_CARD_NUMBER_LENGTH = 13
        const val DEFAULT_MAX_CARD_NUMBER_LENGTH = 19
    }
}
