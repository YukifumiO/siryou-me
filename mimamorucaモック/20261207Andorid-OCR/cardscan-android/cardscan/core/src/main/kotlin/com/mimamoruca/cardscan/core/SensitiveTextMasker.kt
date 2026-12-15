package com.mimamoruca.cardscan.core

/**
 * Masks digits in free OCR text before it is shown on a debug screen or written to a log.
 *
 * Each run of digits (digits joined by single spaces or hyphens, e.g. "4111 1111 1111 1111")
 * keeps only its last 4 digits; earlier digits become '#'. Short runs such as "12/28"
 * (each part has 4 digits or fewer) stay readable. Letters are left unchanged.
 */
object SensitiveTextMasker {
    private const val VISIBLE_TRAILING_DIGITS = 4
    private val digitRunRegex = Regex("[0-9](?:[ \\-]?[0-9])*")

    fun maskDigits(text: String): String {
        return digitRunRegex.replace(text) { match ->
            val run = match.value
            val digitCount = run.count { it in '0'..'9' }
            var toMask = digitCount - VISIBLE_TRAILING_DIGITS
            if (toMask <= 0) return@replace run
            buildString(run.length) {
                for (c in run) {
                    if (c in '0'..'9' && toMask > 0) {
                        append('#')
                        toMask--
                    } else {
                        append(c)
                    }
                }
            }
        }
    }
}
