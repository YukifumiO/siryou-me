package com.mimamoruca.cardscan.mlkit

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Compares the embossed-digit filters with the real bundled ML Kit on generated silver embossed mock cards
 * (public test number only, in memory only). Results go to logcat, tag EmbossComparison:
 *   adb logcat -d -s EmbossComparison
 * The test asserts only what must always hold (black printed text still read without any filter);
 * the comparison itself is a measurement.
 */
@RunWith(AndroidJUnit4::class)
class EmbossComparisonInstrumentedTest {

    @Test
    fun compareFiltersOnSilverEmbossedMockCards(): Unit = runBlocking {
        val client = MlKitTextRecognizerClient()
        try {
            val summary = HashMap<String, IntArray>() // logName -> [exact, digits correct sum*100, runs]
            for (style in DebugEmbossCards.Style.entries) for (light in listOf(true, false)) {
                val card = DebugEmbossCards.create(style, lightFromTopLeft = light)
                try {
                    val rows = EmbossComparison.run(card, DebugEmbossCards.TRUTH, DebugEmbossCards.NUMBER_CHAR_HEIGHT_PX, client::recognizeBitmapDetailed)
                    val source = "${style.name}/${if (light) "lightTopLeft" else "lightBottomRight"}"
                    rows.forEach { row ->
                        Log.i(TAG, EmbossComparison.logLine(source, row))
                        val s = summary.getOrPut(row.logName) { IntArray(3) }
                        if (row.exactNumber) s[0]++
                        s[1] += ((row.digitAccuracy ?: 0f) * 100).toInt()
                        s[2]++
                    }
                } finally {
                    card.recycle()
                }
            }
            summary.entries.sortedWith(compareByDescending<Map.Entry<String, IntArray>> { it.value[0] }.thenByDescending { it.value[1] })
                .forEach { (name, s) ->
                    Log.i(TAG, "emboss summary: preprocessingMode=$name exact=${s[0]}/${s[2]} meanDigitAccuracy=${"%.2f".format(s[1] / 100f / s[2])}")
                }
        } finally {
            client.close()
        }
    }

    @Test
    fun printedBlackText_isStillReadWithoutAnyFilter(): Unit = runBlocking {
        val client = MlKitTextRecognizerClient()
        val card = DebugTestCardBitmapGenerator.create(DebugTestCardBitmapGenerator.Kind.PRINTED)
        try {
            val rows = EmbossComparison.run(card, DebugEmbossCards.TRUTH, 48f, client::recognizeBitmapDetailed, filters = emptyList())
            assertEquals(1, rows.size)
            assertTrue("printed card must be read exactly without preprocessing", rows.single().exactNumber)
            Log.i(TAG, EmbossComparison.logLine("PRINTED", rows.single()))
        } finally {
            card.recycle()
            client.close()
        }
    }

    private companion object {
        const val TAG = "EmbossComparison"
    }
}
