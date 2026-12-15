package com.mimamoruca.cardscan.mlkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ScanDebugReleaseBuildTest {
    @Test
    fun releaseBuild_hasNoDebugToolingAndFixedDefaults() {
        assertFalse(ScanDebug.ENABLED)
        assertEquals(MlKitScanSettings.DEFAULT, ScanDebug.settings)
    }

    @Test
    fun releaseBuild_hasNoDebugLoggerOrTestImageClasses() {
        listOf(
            "com.mimamoruca.cardscan.mlkit.CardScanDebugLog",
            "com.mimamoruca.cardscan.mlkit.DebugTestCardBitmapGenerator",
            "com.mimamoruca.cardscan.mlkit.DebugMlKitImageScanner",
        ).forEach { name ->
            val present = runCatching { Class.forName(name) }.isSuccess
            assertFalse("$name must not exist in release", present)
        }
    }
}
