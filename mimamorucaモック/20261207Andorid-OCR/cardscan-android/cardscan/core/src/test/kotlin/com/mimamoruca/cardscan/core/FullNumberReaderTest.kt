package com.mimamoruca.cardscan.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Only public test card numbers (and Luhn-completed synthetic numbers) are used. */
class FullNumberReaderTest {

    private val reader = FullNumberReader()

    /** Tokens laid out like a printed number: 10 px per digit, [gap] digits between tokens, height 30. */
    private fun row(vararg tokens: String, gap: Float = 1f, x0: Float = 50f, y: Float = 200f): List<DigitToken> {
        var x = x0
        return tokens.map { t ->
            DigitToken(t, x, y, x + t.length * 10f, y + 30f).also { x += t.length * 10f + gap * 10f }
        }
    }

    private fun luhnCheckDigit(body: String): Char = ('0'..'9').first { LuhnValidator.isValid(body + it) }

    @Test
    fun readsSupportedLayouts() {
        assertEquals(listOf("4111111111111111"), reader.read(listOf(row("4111", "1111", "1111", "1111"))).valid)
        assertEquals(listOf("378282246310005"), reader.read(listOf(row("3782", "822463", "10005"))).valid)
        assertEquals(listOf("30569309025904"), reader.read(listOf(row("3056", "930902", "5904"))).valid)
        val body = "411111111111111111"
        val visa19 = body + luhnCheckDigit(body)
        val groups = listOf(visa19.substring(0, 4), visa19.substring(4, 8), visa19.substring(8, 12), visa19.substring(12, 16), visa19.substring(16))
        assertEquals(listOf(visa19), reader.read(listOf(row(*groups.toTypedArray()))).valid)
    }

    @Test
    fun readsMergedAndSplitElements() {
        // ML Kit returned 8 digits as one element.
        assertEquals(listOf("5555555555554444"), reader.read(listOf(row("55555555", "5555", "4444"))).valid)
        // ML Kit split a group into two elements with almost no gap.
        assertEquals(listOf("4111111111111111"), reader.read(listOf(row("41", "11", gap = 0.1f) + row("1111", "1111", "1111", x0 = 100f + 10f))).valid)
        // OCR letters inside groups are corrected.
        assertEquals(listOf("4111111111111111"), reader.read(listOf(row("4l11", "1111", "I111", "1111"))).valid)
    }

    @Test
    fun keepsOtherNumbersOnTheSameLineApart() {
        // A phone number far to the right on the same line is not joined to the card number.
        val number = row("4111", "1111", "1111", "1111")
        val phone = row("0120", "123", "456", x0 = 50f + 190f + 80f)
        val result = reader.read(listOf(number + phone))
        assertEquals(listOf("4111111111111111"), result.valid)
        // A date is never a digit token, so it is not joined either.
        assertEquals(listOf("4111111111111111"), reader.read(listOf(row("4111", "1111", "1111", "1111", "12/28"))).valid)
    }

    @Test
    fun rejectsWithoutGuessing() {
        // Luhn fails.
        val luhn = reader.read(listOf(row("4111", "1111", "1111", "1112")))
        assertTrue(luhn.valid.isEmpty())
        assertEquals(1, luhn.rejects[FullNumberReader.SegmentReject.LUHN])
        // A lost digit: 15 digits, never completed.
        val lost = reader.read(listOf(row("4111", "1111", "111", "1111")))
        assertTrue(lost.valid.isEmpty())
        assertEquals(listOf(15), lost.candidateLengths)
        // First group missing: 12 digits are not a candidate at all.
        assertTrue(reader.read(listOf(row("1111", "1111", "1111"))).candidateLengths.isEmpty())
        // Different character sizes on one row: not one printed number.
        val mixed = listOf(DigitToken("4111", 0f, 0f, 40f, 30f), DigitToken("1111", 50f, 0f, 90f, 30f),
            DigitToken("1111", 100f, -30f, 220f, 60f), DigitToken("1111", 230f, 0f, 270f, 30f))
        assertEquals(1, reader.read(listOf(mixed)).rejects[FullNumberReader.SegmentReject.GEOMETRY])
    }

    @Test
    fun consensus_needsTwoFramesAndNoCompetitor() {
        val consensus = FullNumberConsensus(requiredFrames = 2)
        assertNull(consensus.onFrame(listOf("4111111111111111")))
        assertEquals("4111111111111111", consensus.onFrame(listOf("4111111111111111")))

        val competing = FullNumberConsensus(requiredFrames = 2)
        competing.onFrame(listOf("4111111111111111"))
        competing.onFrame(listOf("5555555555554444")) // a misread that passed Luhn
        assertNull(competing.onFrame(listOf("4111111111111111"))) // 2 vs 1: not clear enough
        assertEquals("4111111111111111", competing.onFrame(listOf("4111111111111111"))) // 3 vs 1
    }

    @Test
    fun consensus_forgetsOldFramesAndResets() {
        val consensus = FullNumberConsensus(requiredFrames = 2, windowFrames = 3)
        consensus.onFrame(listOf("4111111111111111"))
        repeat(3) { consensus.onFrame(emptyList()) }
        assertNull(consensus.onFrame(listOf("4111111111111111"))) // the first frame is outside the window
        consensus.reset()
        assertNull(consensus.onFrame(listOf("4111111111111111")))
        assertEquals(1, consensus.bestCount)
    }
}
