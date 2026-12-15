package com.mimamoruca.cardscan.core

/**
 * Extracts a Latin cardholder name (e.g., "TARO YAMADA") from on-device OCR text.
 *
 * Designed conservatively to avoid mistaking bank names, brand logos, or labels
 * such as "VALID THRU" for a person's name. Always intended to be editable by the user.
 */
class CardholderNameExtractor {
    private val allowedLineRegex = Regex("^[A-Za-z][A-Za-z .'-]{2,39}$")

    private val excludedKeywords = setOf(
        "VISA",
        "MASTERCARD",
        "MASTER",
        "CARD",
        "JCB",
        "AMERICAN",
        "EXPRESS",
        "AMEX",
        "DINERS",
        "CLUB",
        "DISCOVER",
        "UNIONPAY",
        "DEBIT",
        "CREDIT",
        "PREPAID",
        "PLATINUM",
        "GOLD",
        "CLASSIC",
        "BUSINESS",
        "CORPORATE",
        "VALID",
        "THRU",
        "THROUGH",
        "FROM",
        "GOOD",
        "EXP",
        "EXPIRES",
        "EXPIRY",
        "END",
        "MONTH",
        "YEAR",
        "MEMBER",
        "SINCE",
        "BANK",
        "SAMPLE",
        "TEST",
        "INTERNATIONAL",
        "WORLD",
        "ELECTRONIC",
        "USE",
        "ONLY",
        "AUTHORIZED",
        "SIGNATURE",
        "NOT",
        "TRANSFERABLE",
        "SECURITY",
        "CODE",
        "CVV",
        "CVC",
        "TEL",
        "PHONE",
        "CUSTOMER",
        "SERVICE",
        "CALL",
        "TOLL",
        "FREE",
        "PAY",
        "QUICPAY",
        "TOUCH",
    )

    fun extract(rawText: String): String? {
        if (rawText.isBlank()) return null

        val candidates = mutableListOf<String>()

        for (rawLine in rawText.lines()) {
            val cleaned = rawLine.trim().replace(Regex("\\s+"), " ")
            if (cleaned.length !in 4..40) continue
            if (!allowedLineRegex.matches(cleaned)) continue

            val tokens = cleaned.split(' ')
            if (tokens.size !in 2..4) continue
            if (tokens.none { token -> token.count { it.isLetter() } >= 2 }) continue

            val upperTokens = tokens.map { it.uppercase() }
            if (upperTokens.any { token ->
                    val stripped = token.trim('.', '-', '\'')
                    stripped.isEmpty() || stripped in excludedKeywords
                }
            ) {
                continue
            }

            candidates.add(cleaned.uppercase())
        }

        // On payment cards, the cardholder name is typically placed near the bottom.
        return candidates.lastOrNull()
    }
}
