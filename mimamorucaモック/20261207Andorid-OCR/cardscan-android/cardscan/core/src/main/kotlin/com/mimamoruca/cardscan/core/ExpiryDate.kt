package com.mimamoruca.cardscan.core

import java.time.Clock
import java.time.YearMonth

/**
 * Represents a payment card expiration date (month 1..12, 4-digit year).
 * Intentionally NOT Parcelable and NOT Serializable.
 */
data class ExpiryDate(
    val month: Int,
    val year: Int,
) {
    init {
        require(month in 1..12) { "Month must be in 1..12, was $month" }
        require(year in 2000..2099) { "Year must be in 2000..2099, was $year" }
    }

    fun toYearMonth(): YearMonth = YearMonth.of(year, month)

    /**
     * Returns true if this expiration date is strictly before the current month.
     * The current month itself is still valid (returns false).
     */
    fun isExpired(clock: Clock = Clock.systemDefaultZone()): Boolean {
        val current = YearMonth.now(clock)
        return toYearMonth().isBefore(current)
    }

    fun toFormattedMmYy(): String {
        val mm = month.toString().padStart(2, '0')
        val yy = (year % 100).toString().padStart(2, '0')
        return "$mm/$yy"
    }

    companion object {
        private val USER_INPUT_REGEX = Regex("^\\s*(\\d{2})\\s*[/\\-]?\\s*(\\d{2}|\\d{4})\\s*$")

        fun parseUserInput(input: String): ExpiryDate? {
            val match = USER_INPUT_REGEX.matchEntire(input) ?: return null
            val month = match.groupValues[1].toIntOrNull() ?: return null
            val yearToken = match.groupValues[2]
            val year = when (yearToken.length) {
                2 -> 2000 + (yearToken.toIntOrNull() ?: return null)
                4 -> yearToken.toIntOrNull() ?: return null
                else -> return null
            }
            if (month !in 1..12 || year !in 2000..2099) return null
            return ExpiryDate(month = month, year = year)
        }
    }
}
