package com.mimamoruca.cardscan.core

enum class CardBrand(val displayName: String) {
    VISA("Visa"),
    MASTERCARD("Mastercard"),
    JCB("JCB"),
    AMEX("American Express"),
    DINERS("Diners Club"),
    UNKNOWN("不明"),
}

object CardBrandDetector {
    fun detect(rawNumber: String): CardBrand {
        val digits = rawNumber.filter { it in '0'..'9' }
        if (digits.isEmpty()) return CardBrand.UNKNOWN

        if (digits.startsWith("4")) {
            return CardBrand.VISA
        }

        val prefix2 = digits.take(2).toIntOrNull()
        val prefix3 = digits.take(3).toIntOrNull()
        val prefix4 = digits.take(4).toIntOrNull()

        if (prefix2 != null && (prefix2 == 34 || prefix2 == 37)) {
            return CardBrand.AMEX
        }

        if (prefix4 != null && prefix4 in 3528..3589) {
            return CardBrand.JCB
        }

        if (
            (prefix2 != null && prefix2 in 51..55) ||
            (prefix4 != null && prefix4 in 2221..2720)
        ) {
            return CardBrand.MASTERCARD
        }

        if (
            (prefix3 != null && prefix3 in 300..305) ||
            prefix4 == 3095 ||
            prefix2 == 36 ||
            prefix2 == 38 ||
            prefix2 == 39
        ) {
            return CardBrand.DINERS
        }

        return CardBrand.UNKNOWN
    }
}
