package com.mimamoruca.cardscan.mlkit

import com.google.mlkit.vision.text.Text
import com.mimamoruca.cardscan.core.CardNumberGroupVoter
import kotlin.math.abs

/** One OCR word (ML Kit element) in upright full-frame image coordinates. */
internal data class OcrWord(val text: String, val box: FloatBox)

/** Digit-like words on one horizontal row, left to right ([tokenBoxes] in the same order). */
internal data class NumberRow(
    val tokens: List<String>,
    val box: FloatBox,
    val tokenBoxes: List<FloatBox> = emptyList(),
)

/**
 * Groups ML Kit words into horizontal rows of digit groups, regardless of how ML Kit split them
 * into blocks and lines (the 4 groups of a card number often come back as separate lines/blocks).
 * The rows are the input of [CardNumberGroupVoter].
 */
internal object NumberRowBuilder {

    /** Words of [text] in full-frame coordinates (see [RecognitionEvent.Recognized.toImageBox]). */
    fun fromRecognized(event: RecognitionEvent.Recognized): List<NumberRow> =
        fromText(event.text) { r -> event.toImageBox(r.left, r.top, r.right, r.bottom) }

    fun fromText(text: Text, offsetX: Int, offsetY: Int): List<NumberRow> =
        fromText(text) { r ->
            FloatBox(
                (r.left + offsetX).toFloat(),
                (r.top + offsetY).toFloat(),
                (r.right + offsetX).toFloat(),
                (r.bottom + offsetY).toFloat(),
            )
        }

    fun fromText(text: Text, toImage: (android.graphics.Rect) -> FloatBox): List<NumberRow> =
        build(words(text, toImage))

    /** All words (any text) of [event] in full-frame coordinates; input of [NumberBandLocator] and [build]. */
    fun wordsOf(event: RecognitionEvent.Recognized): List<OcrWord> =
        words(event.text) { r -> event.toImageBox(r.left, r.top, r.right, r.bottom) }

    private fun words(text: Text, toImage: (android.graphics.Rect) -> FloatBox): List<OcrWord> {
        val words = mutableListOf<OcrWord>()
        for (block in text.textBlocks) {
            for (line in block.lines) {
                for (element in line.elements) {
                    val rect = element.boundingBox ?: continue
                    words += OcrWord(text = element.text, box = toImage(rect))
                }
            }
        }
        return words
    }

    fun build(words: List<OcrWord>): List<NumberRow> {
        val digitWords = words
            .filter { CardNumberGroupVoter.correctToken(it.text) != null }
            .filter { it.box.height > 0f }
            .sortedBy { (it.box.top + it.box.bottom) / 2f }

        val rows = mutableListOf<MutableList<OcrWord>>()
        for (word in digitWords) {
            val centerY = (word.box.top + word.box.bottom) / 2f
            val row = rows.firstOrNull { row ->
                val rowCenter = row.map { (it.box.top + it.box.bottom) / 2f }.average().toFloat()
                val rowHeight = row.map { it.box.height }.average().toFloat()
                abs(centerY - rowCenter) <= maxOf(rowHeight, word.box.height) * SAME_ROW_TOLERANCE
            }
            if (row != null) row += word else rows += mutableListOf(word)
        }

        return rows.map { row ->
            val sorted = row.sortedBy { it.box.left }
            NumberRow(
                tokens = sorted.map { it.text },
                tokenBoxes = sorted.map { it.box },
                box = FloatBox(
                    sorted.minOf { it.box.left },
                    sorted.minOf { it.box.top },
                    sorted.maxOf { it.box.right },
                    sorted.maxOf { it.box.bottom },
                ),
            )
        }
    }

    /** Words whose vertical centres differ by less than this share of their height are on one row. */
    private const val SAME_ROW_TOLERANCE = 0.5f
}
