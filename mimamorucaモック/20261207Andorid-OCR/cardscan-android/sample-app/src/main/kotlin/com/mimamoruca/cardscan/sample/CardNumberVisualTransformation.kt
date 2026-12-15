package com.mimamoruca.cardscan.sample

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import com.mimamoruca.cardscan.core.CardBrand
import com.mimamoruca.cardscan.core.CardBrandDetector

/**
 * Shows a digits-only card number in the groups printed on the card, so it is easy to compare:
 * American Express 4-6-5, 14-digit Diners 4-6-4, others 4-4-4-4(-3).
 */
object CardNumberVisualTransformation : VisualTransformation {

    fun groupSizes(digits: String): List<Int> = when {
        CardBrandDetector.detect(digits) == CardBrand.AMEX -> listOf(4, 6, 5)
        CardBrandDetector.detect(digits) == CardBrand.DINERS && digits.length == 14 -> listOf(4, 6, 4)
        else -> listOf(4, 4, 4, 4, 3)
    }

    /** "4111111111111111" → "4111 1111 1111 1111". */
    fun format(digits: String): String {
        val sizes = groupSizes(digits)
        val out = StringBuilder()
        var index = 0
        for (size in sizes) {
            if (index >= digits.length) break
            if (out.isNotEmpty()) out.append(' ')
            out.append(digits, index, minOf(index + size, digits.length))
            index += size
        }
        if (index < digits.length) out.append(' ').append(digits, index, digits.length)
        return out.toString()
    }

    override fun filter(text: AnnotatedString): TransformedText {
        val digits = text.text
        val formatted = format(digits)
        // Positions in the formatted text where a digit index lands.
        val originalToTransformed = IntArray(digits.length + 1)
        var t = 0
        var o = 0
        while (o < digits.length) {
            while (t < formatted.length && formatted[t] == ' ') t++
            originalToTransformed[o] = t
            t++
            o++
        }
        originalToTransformed[digits.length] = formatted.length

        val mapping = object : OffsetMapping {
            override fun originalToTransformed(offset: Int): Int =
                originalToTransformed[offset.coerceIn(0, digits.length)]

            override fun transformedToOriginal(offset: Int): Int {
                val clamped = offset.coerceIn(0, formatted.length)
                return formatted.take(clamped).count { it != ' ' }
            }
        }
        return TransformedText(AnnotatedString(formatted), mapping)
    }
}

/**
 * Disables the copy / cut / paste menu on the card number field,
 * so the number never goes to the clipboard.
 */
object NoCopyTextToolbar : TextToolbar {
    override val status: TextToolbarStatus = TextToolbarStatus.Hidden

    override fun hide() = Unit

    override fun showMenu(
        rect: Rect,
        onCopyRequested: (() -> Unit)?,
        onPasteRequested: (() -> Unit)?,
        onCutRequested: (() -> Unit)?,
        onSelectAllRequested: (() -> Unit)?,
    ) = Unit
}
