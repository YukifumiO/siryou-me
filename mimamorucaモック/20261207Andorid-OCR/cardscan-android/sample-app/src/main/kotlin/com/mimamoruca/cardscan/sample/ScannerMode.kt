package com.mimamoruca.cardscan.sample

/**
 * Which scanner to use. Only debug builds can change it (start screen switch);
 * release builds are always [AUTO]: ML Kit (Google Pay first only when enabled in the config)
 * → manual entry. [GOOGLE_ONLY] tries Google Pay even when it is not enabled, for testing.
 */
enum class ScannerMode(val label: String) {
    AUTO("自動"),
    GOOGLE_ONLY("Google だけ"),
    ML_KIT_ONLY("ML Kit だけ"),
}
