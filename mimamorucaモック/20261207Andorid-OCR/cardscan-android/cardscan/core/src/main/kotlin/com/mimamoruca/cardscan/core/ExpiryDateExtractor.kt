package com.mimamoruca.cardscan.core

/**
 * Extracts card expiration dates from OCR text.
 *
 * Supported formats: MM/YY, MM/YYYY, MM-YY, MM-YYYY (including with labels such as "VALID THRU 12/28").
 * Month must be 1–12. Letters that OCR often reads instead of digits (O, o, D, Q → 0; I, l, | → 1;
 * S → 5; B → 8) are corrected only inside the date itself, never elsewhere in the text.
 *
 * Labels decide between several dates on a card (each date takes the nearest label before it on its line,
 * or else the last label of the line above):
 * - expiry labels (VALID THRU, GOOD THRU, EXPIRES, EXPIRY DATE, EXP, 有効期限 ...) → preferred;
 * - other labels (MEMBER SINCE, VALID FROM, ISSUE DATE, 発行 ...) → not used.
 * Without labels, the latest date is returned (an issue date is earlier than the expiry date).
 * Whether the card has expired is a separate question ([ExpiryDate.isExpired]).
 */
class ExpiryDateExtractor {
    private val expiryRegex = Regex(
        pattern = "(?<![0-9/\\-])([0-9OoDQIl|SB]{2})\\s*[/\\-]\\s*([0-9OoDQIl|SB]{4}|[0-9OoDQIl|SB]{2})(?![0-9/\\-])"
    )

    private val expiryLabel = Regex(
        "VALID\\s*(THRU|THROUGH|TO|UNTIL)|GOOD\\s*(THRU|THROUGH)|\\bTHRU\\b|EXPIR(Y|ES|ATION)|\\bEXP\\b|\\bEND\\b|有効期限",
        RegexOption.IGNORE_CASE,
    )
    private val otherLabel = Regex(
        "MEMBER\\s*SINCE|\\bSINCE\\b|VALID\\s*FROM|\\bFROM\\b|ISSUE[DS]?|ISSUE\\s*DATE|発行|入会",
        RegexOption.IGNORE_CASE,
    )

    private enum class Label { EXPIRY, OTHER, NONE }

    fun extract(rawText: String): ExpiryDate? {
        if (rawText.isBlank()) return null

        val labelled = mutableListOf<ExpiryDate>()
        val unlabelled = mutableListOf<ExpiryDate>()
        var previousLineLabel = Label.NONE
        for (line in rawText.lines()) {
            for (match in expiryRegex.findAll(line)) {
                val date = toDate(match.groupValues[1], match.groupValues[2]) ?: continue
                val label = lastLabel(line.substring(0, match.range.first)).takeIf { it != Label.NONE } ?: previousLineLabel
                when (label) {
                    Label.EXPIRY -> labelled += date
                    Label.NONE -> unlabelled += date
                    Label.OTHER -> Unit
                }
            }
            previousLineLabel = lastLabel(line)
        }
        val pool = labelled.ifEmpty { unlabelled }
        return pool.maxByOrNull { it.toYearMonth() }
    }

    private fun lastLabel(text: String): Label {
        val expiry = expiryLabel.findAll(text).lastOrNull()?.range?.first ?: -1
        val other = otherLabel.findAll(text).lastOrNull()?.range?.first ?: -1
        return when {
            expiry < 0 && other < 0 -> Label.NONE
            expiry > other -> Label.EXPIRY
            else -> Label.OTHER
        }
    }

    private fun toDate(monthToken: String, yearToken: String): ExpiryDate? {
        val month = digits(monthToken)?.toIntOrNull() ?: return null
        if (month !in 1..12) return null
        val yearDigits = digits(yearToken) ?: return null
        val year = when (yearDigits.length) {
            2 -> 2000 + (yearDigits.toIntOrNull() ?: return null)
            4 -> yearDigits.toIntOrNull() ?: return null
            else -> return null
        }
        if (year !in 2000..2099) return null
        return ExpiryDate(month = month, year = year)
    }

    /** OCR correction inside a date token only. Needs at least one real digit. */
    private fun digits(token: String): String? {
        if (token.none { it in '0'..'9' }) return null
        return buildString {
            for (c in token) {
                append(
                    when (c) {
                        in '0'..'9' -> c
                        'O', 'o', 'D', 'Q' -> '0'
                        'I', 'l', '|' -> '1'
                        'S' -> '5'
                        'B' -> '8'
                        else -> return null
                    },
                )
            }
        }
    }
}
