package com.mimamoruca.cardscan.mlkit

import com.mimamoruca.cardscan.core.CardBrandDetector
import com.mimamoruca.cardscan.core.CardDetailsCollector
import com.mimamoruca.cardscan.core.CardNumberGroupVoter
import com.mimamoruca.cardscan.core.CardNumberInspection
import com.mimamoruca.cardscan.core.CardScanConfig
import com.mimamoruca.cardscan.core.CardTextParser
import com.mimamoruca.cardscan.core.CardholderNameExtractor
import com.mimamoruca.cardscan.core.ExpiryDateExtractor
import com.mimamoruca.cardscan.core.DigitToken
import com.mimamoruca.cardscan.core.FrameConsensusTracker
import com.mimamoruca.cardscan.core.FullNumberConsensus
import com.mimamoruca.cardscan.core.FullNumberReader
import com.mimamoruca.cardscan.core.ScannedCard

/** Counts for the debug overlay / log. No digits. */
internal data class FrameDiagnostics(
    val reading: NumberReading,
    val digitRows: Int,
    val numberRowFound: Boolean,
    val groupProgress: CardNumberGroupVoter.Progress?,
    val lastReject: CardNumberGroupVoter.RejectReason?,
    val wholeLineInspection: CardNumberInspection?,
    val wholeLineStreak: Int,
    val wholeLineRequired: Int,
    val hasExpiry: Boolean,
    val hasName: Boolean,
    /** [NumberReading.FULL_FIRST]: whole-number reading of this frame (counts and lengths only). */
    val fullNumber: FullNumberReader.Inspection? = null,
    /** Frames in the window that read the leading whole number. */
    val fullNumberMatches: Int = 0,
    val expiryConfirmed: Boolean = false,
    val nameConfirmed: Boolean = false,
    /** "FULL" (whole number) or "GROUPS" (4-digit votes) when the number was confirmed in this frame. */
    val confirmedBy: String? = null,
)

/**
 * Turns ML Kit results into a [ScannedCard], one frame at a time (main thread).
 *
 * [NumberReading.GROUP_VOTE] (default): digit groups are voted over frames by
 * [CardNumberGroupVoter]; an implausible number (Luhn / brand length) is discarded and
 * reading starts over. Expiry and name never delay the result: the name is simply the latest
 * one read and may be wrong (the user can fix it on the confirmation screen).
 *
 * [NumberReading.WHOLE_LINE]: the earlier behaviour (whole number on one line,
 * same number in N consecutive frames). Kept only for comparison in debug builds.
 */
internal class CardFrameProcessor(
    config: CardScanConfig,
    private val reading: NumberReading,
    fullNumberFrames: Int = 2,
    voteWindowFrames: Int? = null,
) {
    class Outcome(
        val card: ScannedCard?,
        /** Number row used in this frame (upright full-frame coordinates), for band tracking. */
        val numberRowBox: FloatBox?,
        val diagnostics: FrameDiagnostics,
        /** New groups voted or a valid whole number read in this frame (for "no progress" decisions). */
        val progressed: Boolean = false,
        /** [numberRowBox] holds the whole number (13+ digits), not only some groups. */
        val wholeNumberRow: Boolean = false,
    )

    private val voter = CardNumberGroupVoter(
        config.requiredGroupVotes,
        config.keepNumberLayout,
        voteWindowFrames ?: Int.MAX_VALUE,
    )
    private val fullReader = FullNumberReader()
    private val fullConsensus = FullNumberConsensus(requiredFrames = fullNumberFrames)
    private val details = CardDetailsCollector()
    private val expiryExtractor = ExpiryDateExtractor()
    private val nameExtractor = CardholderNameExtractor()

    private val parser = CardTextParser(config)
    private val tracker = FrameConsensusTracker(config.requiredConsecutiveMatches)
    private val wholeLineRequired = config.requiredConsecutiveMatches

    private var lastReject: CardNumberGroupVoter.RejectReason? = null

    /**
     * @param card the card (guide frame) in the same coordinates as [rows], or null if unknown.
     *        With it, rows holding only some of the digit groups can vote too
     *        ([CardNumberGroupVoter.Row.centersX]).
     * @param readDetails false for frames that show only the number band (two-stage method): the name and
     *        the expiry date are outside it, so they are read from the whole-guide frames only.
     */
    fun process(rawText: String, rows: List<NumberRow>, card: FloatBox? = null, readDetails: Boolean = true): Outcome =
        when (reading) {
            NumberReading.GROUP_VOTE -> processGroups(rawText, rows, card, readDetails, fullFirst = false)
            NumberReading.FULL_FIRST -> processGroups(rawText, rows, card, readDetails, fullFirst = true)
            NumberReading.WHOLE_LINE -> processWholeLine(rawText, rows)
        }

    /** Another card (or none) is in the guide: forget everything read so far. */
    fun reset(reason: String) {
        voter.reset(reason = reason)
        fullConsensus.reset()
        details.reset()
        tracker.reset()
        lastReject = null
    }

    private fun processGroups(
        rawText: String,
        rows: List<NumberRow>,
        cardBox: FloatBox?,
        readDetails: Boolean,
        fullFirst: Boolean,
    ): Outcome {
        if (readDetails) {
            val expiry = if (rawText.isBlank()) null else expiryExtractor.extract(rawText)
            val name = if (rawText.isBlank()) null else nameExtractor.extract(rawText)
            details.onFrame(expiry, name)
        }

        // 1. Whole number of one row (FULL_FIRST): confirmed when 2+ frames agree.
        val inspection = if (fullFirst) fullReader.read(rows.map { digitTokens(it) }) else null
        val fullNumber = inspection?.let { fullConsensus.onFrame(it.valid) }

        // 2. 4-digit groups, voted over frames (fallback). With FULL_FIRST, partial rows are placed by spacing.
        val before = voter.progress()
        val result = voter.onRows(
            rows.map { row ->
                val centers = centersOnCard(row, cardBox)
                CardNumberGroupVoter.Row(row.tokens, centers, if (fullFirst && centers != null) widthsOnCard(row, cardBox) else null)
            },
        )
        val usedRow = when (result) {
            is CardNumberGroupVoter.Result.Pending -> result.usedRowIndex
            is CardNumberGroupVoter.Result.Confirmed -> result.usedRowIndex
            is CardNumberGroupVoter.Result.Rejected -> result.usedRowIndex
        }
        if (result is CardNumberGroupVoter.Result.Rejected) lastReject = result.reason
        val progress = voter.progress()

        val number = fullNumber ?: (result as? CardNumberGroupVoter.Result.Confirmed)?.number
        val card = number?.let {
            ScannedCard(
                number = it,
                expiryDate = details.expiry,
                brand = CardBrandDetector.detect(it),
                cardholderName = details.cardholderName,
            )
        }
        val wholeRowIndex = rows.indexOfFirst { row -> row.tokens.sumOf { t -> CardNumberGroupVoter.correctToken(t)?.length ?: 0 } >= 13 }
        val rowIndex = usedRow ?: wholeRowIndex.takeIf { it >= 0 && inspection != null }
        val rowDigits = rowIndex?.let { i -> rows[i].tokens.sumOf { t -> CardNumberGroupVoter.correctToken(t)?.length ?: 0 } } ?: 0
        return Outcome(
            card = card,
            numberRowBox = rowIndex?.let { rows.getOrNull(it)?.box },
            progressed = progress.lastAccepted > 0 || (inspection?.valid?.isNotEmpty() == true) || progress.retries != before.retries,
            wholeNumberRow = rowDigits >= 13,
            diagnostics = FrameDiagnostics(
                reading = reading,
                digitRows = rows.size,
                numberRowFound = usedRow != null,
                groupProgress = voter.progress(),
                lastReject = lastReject,
                wholeLineInspection = null,
                wholeLineStreak = 0,
                wholeLineRequired = 0,
                hasExpiry = details.expiry != null,
                hasName = details.cardholderName != null,
                fullNumber = inspection,
                fullNumberMatches = fullConsensus.bestCount,
                expiryConfirmed = details.expiryConfirmed,
                nameConfirmed = details.nameConfirmed,
                confirmedBy = when {
                    fullNumber != null -> "FULL"
                    number != null -> "GROUPS"
                    else -> null
                },
            ),
        )
    }

    private fun digitTokens(row: NumberRow): List<DigitToken> =
        if (row.tokenBoxes.size == row.tokens.size) {
            row.tokens.indices.map { i ->
                val b = row.tokenBoxes[i]
                DigitToken(row.tokens[i], b.left, b.top, b.right, b.bottom)
            }
        } else {
            emptyList()
        }

    /** Width of each token as a share of the card width (same unit as [centersOnCard]). */
    private fun widthsOnCard(row: NumberRow, card: FloatBox?): List<Float>? {
        if (card == null || card.width <= 0f || row.tokenBoxes.size != row.tokens.size) return null
        return row.tokenBoxes.map { it.width / card.width }
    }

    private fun processWholeLine(rawText: String, rows: List<NumberRow>): Outcome {
        val frame = parser.parse(rawText)
        val card = if (rawText.isBlank()) null else tracker.onFrame(frame)
        return Outcome(
            card = card,
            numberRowBox = null,
            diagnostics = FrameDiagnostics(
                reading = reading,
                digitRows = rows.size,
                numberRowFound = frame.cardNumber != null,
                groupProgress = null,
                lastReject = null,
                wholeLineInspection = parser.inspectNumber(rawText),
                wholeLineStreak = if (card != null) wholeLineRequired else tracker.currentStreak,
                wholeLineRequired = wholeLineRequired,
                hasExpiry = frame.expiryDate != null,
                hasName = frame.cardholderName != null,
            ),
        )
    }

    /** Horizontal centre of each token on the card, 0 = left edge, 1 = right edge. */
    private fun centersOnCard(row: NumberRow, card: FloatBox?): List<Float>? {
        if (card == null || card.width <= 0f || row.tokenBoxes.size != row.tokens.size) return null
        return row.tokenBoxes.map { ((it.left + it.right) / 2f - card.left) / card.width }
    }
}
