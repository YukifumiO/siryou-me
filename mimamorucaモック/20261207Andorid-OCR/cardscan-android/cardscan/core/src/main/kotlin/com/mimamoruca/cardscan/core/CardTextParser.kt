package com.mimamoruca.cardscan.core

data class ParsedCardFrame(
    val cardNumber: String?,
    val expiryDate: ExpiryDate?,
    val brand: CardBrand?,
    val cardholderName: String? = null,
) {
    override fun toString(): String {
        val masked = cardNumber?.let { ScannedCard.maskCardNumber(it) }
        return "ParsedCardFrame(cardNumber=$masked, expiryDate=${expiryDate?.toFormattedMmYy()}, " +
            "brand=$brand, hasCardholderName=${!cardholderName.isNullOrBlank()})"
    }
}

class CardTextParser(
    private val config: CardScanConfig = CardScanConfig(),
) {
    private val numberExtractor = CardNumberExtractor(
        minLength = config.minCardNumberLength,
        maxLength = config.maxCardNumberLength,
        searchMode = config.numberSearchMode,
    )
    private val expiryExtractor = ExpiryDateExtractor()
    private val cardholderNameExtractor = CardholderNameExtractor()

    /** Counts used by debug diagnostics. Contains no card digits. */
    fun inspectNumber(rawText: String): CardNumberInspection = numberExtractor.inspect(rawText)

    fun parse(rawText: String): ParsedCardFrame {
        val number = numberExtractor.extract(rawText)
        val expiry = expiryExtractor.extract(rawText)
        val brand = number?.let { CardBrandDetector.detect(it) }
        val cardholderName = cardholderNameExtractor.extract(rawText)
        return ParsedCardFrame(
            cardNumber = number,
            expiryDate = expiry,
            brand = brand,
            cardholderName = cardholderName,
        )
    }
}
