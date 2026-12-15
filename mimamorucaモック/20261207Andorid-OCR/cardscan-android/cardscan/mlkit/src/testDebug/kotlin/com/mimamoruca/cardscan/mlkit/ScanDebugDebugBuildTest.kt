package com.mimamoruca.cardscan.mlkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanDebugDebugBuildTest {
    @Test
    fun debugBuild_hasDebugToolingEnabledWithSecureDefaults() {
        assertTrue(ScanDebug.ENABLED)
        assertEquals("CardScanDebug", CardScanDebugLog.TAG)
        assertTrue("FLAG_SECURE must stay on unless changed on the debug panel", ScanDebug.settings.flagSecure)
    }
}
