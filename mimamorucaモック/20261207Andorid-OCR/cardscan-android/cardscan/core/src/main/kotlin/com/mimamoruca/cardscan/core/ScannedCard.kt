package com.mimamoruca.cardscan.core

/**
 * Holds a scanned payment card in volatile memory only.
 *
 * Security invariants:
 * - Intentionally NOT Parcelable and NOT Serializable.
 * - [toString] masks every PAN digit except the last 4 and hides cardholder PII so
 *   string templates and logs never expose sensitive card details.
 */
data class ScannedCard(
    val number: String,
    val expiryDate: ExpiryDate?,
    val brand: CardBrand,
    val cardholderName: String? = null,
) {
    val last4: String
        get() = if (number.length <= 4) number else number.takeLast(4)

    val maskedNumber: String
        get() = maskCardNumber(number)

    override fun toString(): String {
        return "ScannedCard(number=$maskedNumber, expiryDate=${expiryDate?.toFormattedMmYy()}, " +
            "brand=$brand, hasCardholderName=${!cardholderName.isNullOrBlank()})"
    }

    companion object {
        fun maskCardNumber(number: String): String {
            val digits = number.filter { it in '0'..'9' }
            if (digits.isEmpty()) return ""
            if (digits.length <= 4) return digits

            val visible = digits.takeLast(4)
            val hiddenLength = digits.length - 4
            val maskedPrefix = "*".repeat(hiddenLength)

            // Group from the right in 4-character blocks so last 4 digits stay grouped cleanly.
            val combined = maskedPrefix + visible
            val groups = mutableListOf<String>()
            var end = combined.length
            while (end > 0) {
                val start = (end - 4).coerceAtLeast(0)
                groups.add(combined.substring(start, end))
                end = start
            }
            return groups.asReversed().joinToString(" ")
        }
    }
}
