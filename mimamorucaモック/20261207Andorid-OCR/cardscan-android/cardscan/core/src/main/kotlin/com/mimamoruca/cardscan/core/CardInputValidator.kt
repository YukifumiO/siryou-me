package com.mimamoruca.cardscan.core

/**
 * Validation helpers for manual and confirmation card registration fields.
 */
object CardInputValidator {
    private val cardholderNameRegex = Regex("^[A-Za-z][A-Za-z .'-]{0,49}$")

    fun normalizeCardholderName(input: String): String {
        return input.trim().replace(Regex("\\s+"), " ").uppercase()
    }

    fun isValidCardholderName(input: String): Boolean {
        val normalized = normalizeCardholderName(input)
        if (normalized.length !in 2..50) return false
        if (!cardholderNameRegex.matches(normalized)) return false
        val letterCount = normalized.count { it in 'A'..'Z' }
        return letterCount >= 2
    }

    fun expectedSecurityCodeLengthRange(brand: CardBrand): IntRange {
        return when (brand) {
            CardBrand.AMEX -> 4..4
            CardBrand.UNKNOWN -> 3..4
            CardBrand.VISA,
            CardBrand.MASTERCARD,
            CardBrand.JCB,
            CardBrand.DINERS,
            -> 3..3
        }
    }

    fun isValidSecurityCode(input: String, brand: CardBrand): Boolean {
        if (input.isEmpty() || !input.all { it in '0'..'9' }) return false
        return input.length in expectedSecurityCodeLengthRange(brand)
    }

    /**
     * Validates a Japanese telephone number (10 to 11 digits starting with '0', hyphens/spaces optional).
     */
    fun isValidPhoneNumber(input: String): Boolean {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return false
        if (!trimmed.all { it in '0'..'9' || it == '-' || it == ' ' }) return false
        val digits = trimmed.filter { it in '0'..'9' }
        return digits.length in 10..11 && digits.startsWith("0")
    }

    fun maskPhoneNumber(input: String): String {
        val digits = input.filter { it in '0'..'9' }
        if (digits.length <= 4) return "*".repeat(digits.length)
        return "*".repeat(digits.length - 4) + digits.takeLast(4)
    }
}
