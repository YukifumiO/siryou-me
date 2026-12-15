package com.mimamoruca.cardscan.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Only public test card numbers are used. */
class CardNumberGroupVoterTest {

    private fun row(vararg tokens: String) = listOf(tokens.toList())

    private fun CardNumberGroupVoter.Result.number(): String? =
        (this as? CardNumberGroupVoter.Result.Confirmed)?.number

    @Test
    fun confirmsAfterTwoVotesPerGroup_notAfterOne() {
        val voter = CardNumberGroupVoter(requiredVotes = 2)
        assertTrue(voter.onFrame(row("4111", "1111", "1111", "1111")) is CardNumberGroupVoter.Result.Pending)
        assertEquals("4111111111111111", voter.onFrame(row("4111", "1111", "1111", "1111")).number())
    }

    @Test
    fun assemblesNumberThatNoSingleFrameReadCompletely() {
        val voter = CardNumberGroupVoter(requiredVotes = 2)
        // Each frame has one group with a lost digit; no frame holds all 16 digits.
        assertNull(voter.onFrame(row("4111", "1111", "1111", "111")).number())
        assertNull(voter.onFrame(row("411", "1111", "1111", "1111")).number())
        assertEquals("4111111111111111", voter.onFrame(row("4111", "1111", "111", "1111")).number())
    }

    @Test
    fun majorityWinsOverOccasionalMisread() {
        val voter = CardNumberGroupVoter(requiredVotes = 2)
        voter.onFrame(row("5555", "5555", "5555", "4444"))
        voter.onFrame(row("5555", "5555", "5655", "4444")) // group 3 misread once: 1 vs 1, no lead
        val result = voter.onFrame(row("5555", "5555", "5555", "4444"))
        assertEquals("5555555555554444", result.number())
    }

    @Test
    fun luhnFailureIsRejectedAndReadingStartsOver() {
        val voter = CardNumberGroupVoter(requiredVotes = 2)
        voter.onFrame(row("4111", "1111", "1111", "1112"))
        val rejected = voter.onFrame(row("4111", "1111", "1111", "1112"))
        assertTrue(rejected is CardNumberGroupVoter.Result.Rejected)
        assertEquals(CardNumberGroupVoter.RejectReason.LUHN, (rejected as CardNumberGroupVoter.Result.Rejected).reason)
        assertEquals(1, voter.progress().retries)
        assertFalse(voter.isConfirmed)
        // Old votes are gone: one correct frame is not enough, two are.
        assertNull(voter.onFrame(row("4111", "1111", "1111", "1111")).number())
        assertEquals("4111111111111111", voter.onFrame(row("4111", "1111", "1111", "1111")).number())
    }

    @Test
    fun brandLengthMismatchIsRejected() {
        // 16 digits starting with 37 (American Express prefix) that pass Luhn: not a real Amex layout.
        val body = "371111111111111"
        val number = body + luhnCheckDigit(body)
        assertTrue(LuhnValidator.isValid(number))
        assertFalse(CardNumberGroupVoter.isPlausibleCardNumber(number))

        val voter = CardNumberGroupVoter(requiredVotes = 1)
        val result = voter.onFrame(row(number.substring(0, 4), number.substring(4, 8), number.substring(8, 12), number.substring(12)))
        assertEquals(CardNumberGroupVoter.RejectReason.BRAND_LENGTH, (result as CardNumberGroupVoter.Result.Rejected).reason)
    }

    @Test
    fun amexAndDinersLayouts() {
        val amex = CardNumberGroupVoter(requiredVotes = 2)
        amex.onFrame(row("3782", "822463", "10005"))
        assertEquals("378282246310005", amex.onFrame(row("3782", "822463", "10005")).number())

        val diners = CardNumberGroupVoter(requiredVotes = 2)
        diners.onFrame(row("3056", "930902", "5904"))
        assertEquals("30569309025904", diners.onFrame(row("3056", "930902", "5904")).number())
    }

    @Test
    fun unseparatedNumberIsOneGroup() {
        val voter = CardNumberGroupVoter(requiredVotes = 2)
        voter.onFrame(row("4111111111111111"))
        assertEquals("4111111111111111", voter.onFrame(row("4111111111111111")).number())
    }

    @Test
    fun ocrLettersAreCorrected() {
        val voter = CardNumberGroupVoter(requiredVotes = 2)
        voter.onFrame(row("4l1l", "1111", "I111", "1111"))
        assertEquals("4111111111111111", voter.onFrame(row("4111", "11l1", "1111", "1111")).number())
        assertEquals("0815", CardNumberGroupVoter.correctToken("O8I5"))
        assertNull(CardNumberGroupVoter.correctToken("VALID"))
        assertNull(CardNumberGroupVoter.correctToken("12/28"))
    }

    @Test
    fun onlyTheBestRowVotes_otherNumbersOnTheCardAreIgnored() {
        val voter = CardNumberGroupVoter(requiredVotes = 2)
        val frame = listOf(
            listOf("03", "1234", "5678"), // phone-like row: no layout
            listOf("4111", "1111", "1111", "1111"),
            listOf("TARO", "YAMADA"),
        )
        val first = voter.onFrame(frame)
        assertEquals(1, (first as CardNumberGroupVoter.Result.Pending).usedRowIndex)
        assertEquals("4111111111111111", voter.onFrame(frame).number())
    }

    @Test
    fun rowsWithTooManyWrongGroupsAreIgnored() {
        val voter = CardNumberGroupVoter(requiredVotes = 1)
        assertNull((voter.onFrame(row("41", "1111", "11", "1111")) as CardNumberGroupVoter.Result.Pending).usedRowIndex)
        assertNull((voter.onFrame(row("12", "28")) as CardNumberGroupVoter.Result.Pending).usedRowIndex)
    }

    @Test
    fun framesAfterConfirmationAreIgnored() {
        val voter = CardNumberGroupVoter(requiredVotes = 1)
        assertEquals("4111111111111111", voter.onFrame(row("4111", "1111", "1111", "1111")).number())
        assertNull(voter.onFrame(row("5555", "5555", "5555", "4444")).number())
    }

    @Test
    fun progressShowsCountsWithoutDigits() {
        val voter = CardNumberGroupVoter(requiredVotes = 2)
        voter.onFrame(row("4111", "1111", "1111", "111"))
        val progress = voter.progress()
        assertEquals("4-4-4-4", progress.layout)
        assertEquals(listOf(1, 1, 1, 0), progress.topVotesPerGroup)
        assertFalse(progress.toString().contains("4111"))
    }

    @Test
    fun confirmedToStringIsMasked() {
        val voter = CardNumberGroupVoter(requiredVotes = 1)
        val result = voter.onFrame(row("4111", "1111", "1111", "1111"))
        assertFalse(result.toString().contains("411111"))
    }

    @Test
    fun detailsCollector_votesExpiryAndKeepsLatestName() {
        val collector = CardDetailsCollector()
        collector.onFrame(ExpiryDate(month = 12, year = 2028), "TARO YAMADA")
        collector.onFrame(ExpiryDate(month = 12, year = 2028), null)
        collector.onFrame(ExpiryDate(month = 1, year = 2029), "TAR0 YAMADA")
        assertEquals(ExpiryDate(month = 12, year = 2028), collector.expiry)
        assertEquals("TAR0 YAMADA", collector.cardholderName)
    }

    private fun luhnCheckDigit(body: String): Char =
        ('0'..'9').first { LuhnValidator.isValid(body + it) }

    // ---- Cases from docs/指示文_Android.md (default: 3 votes per group) ----

    private fun voteRow(vararg tokens: String) = listOf(tokens.toList())

    /** Tokens with their usual positions on the card, for groups [slots] of the 4-4-4-4 layout. */
    private fun partialRow(slots: List<Int>, vararg tokens: String): List<CardNumberGroupVoter.Row> {
        val centers = CardNumberGroupVoter.slotCenters(listOf(4, 4, 4, 4))
        return listOf(CardNumberGroupVoter.Row(tokens.toList(), slots.map { centers[it] + 0.01f }))
    }

    @Test
    fun defaultNeedsThreeVotes_twoAreNotEnough() {
        val voter = CardNumberGroupVoter()
        assertEquals(3, CardScanConfig().requiredGroupVotes)
        repeat(2) { assertNull(voter.onFrame(voteRow("4111", "1111", "1111", "1111")).number()) }
        assertEquals("4111111111111111", voter.onFrame(voteRow("4111", "1111", "1111", "1111")).number())
    }

    @Test
    fun frontEightAndBackEightFromDifferentFrames_areAssembled() {
        val voter = CardNumberGroupVoter()
        // 5555 5555 5555 4444: frames alternate between the first 8 and the last 8 digits.
        repeat(2) {
            assertNull(voter.onRows(partialRow(listOf(0, 1), "5555", "5555")).number())
            assertNull(voter.onRows(partialRow(listOf(2, 3), "5555", "4444")).number())
        }
        assertNull(voter.onRows(partialRow(listOf(0, 1), "5555", "5555")).number())
        assertEquals("5555555555554444", voter.onRows(partialRow(listOf(2, 3), "5555", "4444")).number())
    }

    @Test
    fun partialRowsWithoutPositions_doNotVote() {
        val voter = CardNumberGroupVoter(requiredVotes = 1)
        assertNull(voter.onFrame(voteRow("5555", "5555")).number())
        assertNull(voter.progress().layout)
    }

    @Test
    fun partialRowFarFromEveryGroup_isNotPlaced() {
        val voter = CardNumberGroupVoter(requiredVotes = 1)
        // Both tokens nearest to the same group -> rejected
        val row = CardNumberGroupVoter.Row(listOf("5555", "5555"), listOf(0.18f, 0.20f))
        assertTrue(voter.onRows(listOf(row)) is CardNumberGroupVoter.Result.Pending)
        assertNull(voter.progress().layout)
    }

    @Test
    fun fewMisreadsAreOutvoted() {
        val voter = CardNumberGroupVoter()
        // 3 misread as 8 once in group 4 of 4012 8888 8888 1881 (Visa test number)
        assertNull(voter.onFrame(voteRow("4012", "8888", "8888", "1881")).number())
        assertNull(voter.onFrame(voteRow("4012", "8888", "8888", "1381")).number())
        assertNull(voter.onFrame(voteRow("4012", "8888", "8888", "1881")).number())
        assertEquals("4012888888881881", voter.onFrame(voteRow("4012", "8888", "8888", "1881")).number())
    }

    @Test
    fun tiedReadings_doNotConfirm() {
        val voter = CardNumberGroupVoter()
        // Group 1 loses a digit in these frames, so group 4 can reach a 3-3 tie before anything is assembled.
        repeat(3) {
            voter.onFrame(voteRow("401", "8888", "8888", "1881"))
            voter.onFrame(voteRow("401", "8888", "8888", "1381"))
        }
        // Group 1 is now read 3 times; group 4 stays tied -> not confirmed.
        repeat(3) { assertNull(voter.onFrame(voteRow("4012", "8888", "8888", "188")).number()) }
        assertFalse(voter.isConfirmed)
        assertEquals(listOf(3, 9, 9, 3), voter.progress().topVotesPerGroup)
    }

    @Test
    fun votedNumberFailingLuhn_isNotConfirmed() {
        val voter = CardNumberGroupVoter()
        repeat(2) { assertNull(voter.onFrame(voteRow("4111", "1111", "1111", "1112")).number()) }
        val result = voter.onFrame(voteRow("4111", "1111", "1111", "1112"))
        assertTrue(result is CardNumberGroupVoter.Result.Rejected)
        assertFalse(voter.isConfirmed)
        assertEquals(1, voter.progress().retries)
    }

    @Test
    fun slotCentersAreOrderedInsideTheCard() {
        for (layout in CardNumberGroupVoter.LAYOUTS.filter { it.size > 1 }) {
            val centers = CardNumberGroupVoter.slotCenters(layout)
            assertEquals(layout.size, centers.size)
            assertTrue(centers.zipWithNext().all { (a, b) -> a < b })
            assertTrue(centers.all { it in 0f..1f })
        }
    }

    @Test
    fun configDefaultsFromInstructions() {
        val config = CardScanConfig()
        assertFalse(config.googlePayEnabled)
        assertEquals(5, config.lightHintDelaySeconds)
        assertEquals(10, config.manualEntryHintDelaySeconds)
        assertEquals(0.55f, config.numberBandTopFraction)
        assertEquals(0.70f, config.numberBandBottomFraction)
        assertTrue(config.bandPreprocessingEnabled)
    }

    @Test(expected = IllegalArgumentException::class)
    fun configRejectsInvertedBand() {
        CardScanConfig(numberBandTopFraction = 0.7f, numberBandBottomFraction = 0.6f)
    }

    // ---- Keeping the layout (keepLayout) and per-group counts ----

    private val slots4444 = CardNumberGroupVoter.slotCenters(listOf(4, 4, 4, 4))

    /** 4111 1111 1111 1111 with group 2 not readable: only groups 1, 3, 4, at their positions. */
    private fun rowWithoutGroup2() = CardNumberGroupVoter.Row(
        listOf("4111", "1111", "1111"),
        listOf(slots4444[0], slots4444[2], slots4444[3]),
    )

    private fun fullRow() = CardNumberGroupVoter.Row(listOf("4111", "1111", "1111", "1111"), slots4444)

    @Test
    fun keepLayout_lostGroupDoesNotSwitchTo464() {
        val voter = CardNumberGroupVoter(requiredVotes = 3, keepLayout = true)
        repeat(2) { voter.onRows(listOf(fullRow())) }
        repeat(3) { voter.onRows(listOf(rowWithoutGroup2())) }
        val p = voter.progress()
        assertEquals("4-4-4-4", p.layout)
        assertEquals(0, p.layoutChanges)
        assertEquals(listOf(5, 2, 5, 5), p.topVotesPerGroup)
        // One more full row completes group 2.
        assertEquals("4111111111111111", voter.onRows(listOf(fullRow())).number())
    }

    @Test
    fun withoutKeepLayout_lostGroupSwitchesTo464() {
        val voter = CardNumberGroupVoter(requiredVotes = 3)
        repeat(2) { voter.onRows(listOf(fullRow())) }
        voter.onRows(listOf(rowWithoutGroup2()))
        assertEquals("4-6-4", voter.progress().layout)
        assertEquals(1, voter.progress().layoutChanges)
    }

    @Test
    fun keepLayout_switchesAfterThreeWholeRowsOfAnotherLayout() {
        val voter = CardNumberGroupVoter(requiredVotes = 4, keepLayout = true)
        voter.onFrame(row("4111", "1111", "1111", "1111"))
        voter.onFrame(row("3782", "822463", "10005"))
        voter.onFrame(row("3782", "822463", "10005"))
        assertEquals("4-4-4-4", voter.progress().layout)
        voter.onFrame(row("3782", "822463", "10005"))
        assertEquals("4-6-5", voter.progress().layout)
        assertEquals(1, voter.progress().layoutChanges)
        assertEquals("378282246310005", voter.onFrame(row("3782", "822463", "10005")).number())
    }

    @Test
    fun progress_countsReadingsAndWrongLengthPerGroup() {
        val voter = CardNumberGroupVoter(requiredVotes = 3)
        voter.onFrame(row("4111", "1111", "1111", "1111"))
        voter.onFrame(row("4111", "11111", "1111", "1111")) // group 2: one digit too many
        voter.onFrame(row("4111", "7111", "1111", "1111")) // group 2: misread
        val p = voter.progress()
        assertEquals(listOf(1, 2, 1, 1), p.readingsPerGroup)
        assertEquals(listOf(0, 1, 0, 0), p.wrongLengthPerGroup)
        assertEquals(listOf(3, 1, 3, 3), p.topVotesPerGroup)
    }

    @Test
    fun keepLayout_isOffByDefault() {
        assertFalse(CardScanConfig().keepNumberLayout)
    }

    // ---- Merged tokens, placement by spacing, vote window, collector ----

    @Test
    fun mergedTokensAreSplitOnlyAtGroupBoundaries() {
        val voter = CardNumberGroupVoter(requiredVotes = 2)
        voter.onFrame(row("41111111", "1111", "1111"))
        assertEquals("4111111111111111", voter.onFrame(row("4111", "11111111", "1111")).number())
        // "411" + "11111" do not end on group boundaries: no vote.
        val other = CardNumberGroupVoter(requiredVotes = 1)
        assertNull((other.onFrame(row("411", "11111", "1111", "1111")) as? CardNumberGroupVoter.Result.Confirmed))
    }

    /** A row read with digit width [pitch] (card fraction), starting at [x0], one-digit gaps; [skip] = groups not read. */
    private fun spacedRow(x0: Float, pitch: Float, groups: List<String>, skip: Set<Int>): CardNumberGroupVoter.Row {
        val tokens = mutableListOf<String>()
        val centers = mutableListOf<Float>()
        val widths = mutableListOf<Float>()
        var x = x0
        groups.forEachIndexed { i, g ->
            if (i !in skip) {
                tokens += g
                centers += x + g.length * pitch / 2f
                widths += g.length * pitch
            }
            x += (g.length + 1) * pitch
        }
        return CardNumberGroupVoter.Row(tokens, centers, widths)
    }

    private val visaGroups = listOf("4111", "1111", "1111", "1111")

    @Test
    fun spacing_placesRowWithMissingSecondGroup_evenWhenCardIsSmallerThanGuide() {
        val voter = CardNumberGroupVoter(requiredVotes = 1)
        // Card at 70 % of the guide, shifted right: absolute positions are off, spacings are not.
        val row = spacedRow(x0 = 0.25f, pitch = 0.7f * 0.84f / 19f, groups = visaGroups, skip = setOf(1))
        voter.onRows(listOf(row))
        val p = voter.progress()
        assertEquals("4-4-4-4", p.layout)
        assertEquals(listOf(1, 0, 1, 1), p.topVotesPerGroup)
    }

    @Test
    fun spacing_doesNotGuessWhenThreeNeighbouringGroupsFitTwoPlacements() {
        val voter = CardNumberGroupVoter(requiredVotes = 1)
        // Three groups centred in the guide, exactly between "groups 1-3" and "groups 2-4".
        val row = spacedRow(x0 = 0.236f, pitch = 0.022f, groups = visaGroups, skip = setOf(0))
        voter.onRows(listOf(row))
        assertEquals(emptyList<Int>(), voter.progress().topVotesPerGroup)
        assertEquals(3, voter.progress().lastRejects[CardNumberGroupVoter.GroupReject.AMBIGUOUS_POSITION])
    }

    @Test
    fun spacing_usesPositionWhenItIsClear() {
        val voter = CardNumberGroupVoter(requiredVotes = 1)
        // Card filling the guide (usual position): groups 2-4 are clearly groups 2-4.
        val row = spacedRow(x0 = 0.08f, pitch = 0.84f / 19f, groups = visaGroups, skip = setOf(0))
        voter.onRows(listOf(row))
        assertEquals(listOf(0, 1, 1, 1), voter.progress().topVotesPerGroup)
    }

    @Test
    fun voteWindow_dropsOldVotes() {
        val voter = CardNumberGroupVoter(requiredVotes = 2, windowFrames = 3)
        voter.onFrame(row("4111", "1111", "1111", "1111"))
        repeat(3) { voter.onFrame(row("12", "28")) }
        assertNull(voter.onFrame(row("4111", "1111", "1111", "1111")).number()) // the first vote expired
        assertEquals("4111111111111111", voter.onFrame(row("4111", "1111", "1111", "1111")).number())
    }

    @Test
    fun resetReasonAndRejectCountsAreKept() {
        val voter = CardNumberGroupVoter(requiredVotes = 1)
        voter.onFrame(row("4111", "1111", "1111", "1112"))
        assertEquals(1, voter.progress().luhnRejected)
        assertEquals("LUHN", voter.progress().lastResetReason)
        voter.reset(reason = "CARD_CHANGED")
        assertEquals("CARD_CHANGED", voter.progress().lastResetReason)
    }

    @Test
    fun detailsCollector_confirmsAfterTwoFramesAndKeepsTheValue() {
        val collector = CardDetailsCollector()
        collector.onFrame(ExpiryDate(month = 12, year = 2028), "TARO YAMADA")
        assertFalse(collector.expiryConfirmed)
        collector.onFrame(ExpiryDate(month = 12, year = 2028), "TARO YAMADA")
        assertTrue(collector.expiryConfirmed)
        assertTrue(collector.nameConfirmed)
        repeat(3) { collector.onFrame(ExpiryDate(month = 1, year = 2029), "HANAKO YAMADA") }
        assertEquals(ExpiryDate(month = 12, year = 2028), collector.expiry)
        assertEquals("TARO YAMADA", collector.cardholderName)
        collector.reset()
        assertNull(collector.expiry)
    }
}
