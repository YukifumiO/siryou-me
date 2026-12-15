package com.mimamoruca.cardscan.mlkit

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * docs/framerate.md 7: multi-frame fusion on mock videos of silver embossed cards (public test number only, in
 * memory only), with the real OpenCV alignment and the real bundled ML Kit. Results go to logcat:
 *   adb logcat -d -s MultiFrameFusion
 * Asserted: only what must always hold (blurred and repeated frames dropped, alignment accurate on the mock).
 * The OCR comparison itself is a measurement, not a pass/fail condition.
 */
@RunWith(AndroidJUnit4::class)
class MultiFrameFusionInstrumentedTest {

    @Test
    fun selectAlignAndCompare_onMockVideos(): Unit = runBlocking {
        val client = MlKitTextRecognizerClient()
        val summary = LinkedHashMap<String, IntArray>() // "norm/post/method" -> [exact, accuracy*100 sum, runs]
        try {
            for (style in listOf(DebugEmbossCards.Style.SILVER_ON_SILVER, DebugEmbossCards.Style.SILVER_GLARE)) {
                val frames = DebugEmbossSequence.create(style, count = 12)
                val aligner = OpenCvFrameAligner()
                val selector = FusionFrameSelector(FusionCaptureSettings(targetFrames = 10, minIntervalMs = 0), aligner)
                val decisions = frames.mapIndexed { i, f -> f.kind to selector.offer(f.image, i * 150L) }
                aligner.close()
                Log.i(TAG, "fusion selection: style=${style.name} offered=${frames.size} kept=${selector.frames.size} selector=[${selector.countsLine()}] alignMs=${selector.alignMsTotal}")
                selector.frames.forEachIndexed { i, k ->
                    Log.i(TAG, "fusion align: style=${style.name} frame=$i method=${k.alignMethod} errPx=${"%.2f".format(k.alignmentErrorPx)} inliers=${k.inliers} lightChange=${"%.1f".format(k.photometricDiff)}")
                }

                assertTrue("blurred frame dropped", decisions.filter { it.first == DebugEmbossSequence.Kind.BLURRED }.all { it.second == FusionFrameSelector.Decision.BLUR })
                assertTrue(
                    "repeated frame dropped",
                    decisions.filter { it.first == DebugEmbossSequence.Kind.DUPLICATE }.all { it.second == FusionFrameSelector.Decision.DUPLICATE },
                )
                assertTrue("enough frames kept: ${selector.frames.size}", selector.frames.size >= 6)
                assertEquals("no card change on one card", 0, selector.cardChanges)
                val errors = selector.frames.drop(1).map { it.alignmentErrorPx }.filter { it >= 0f }
                assertTrue("alignment error ${errors.average()}", errors.isEmpty() || errors.average() < 1.5)

                val stack = selector.stack()
                val runs = listOf(
                    FusionRunSettings(BrightnessNormalization.NONE, FusionPost.NONE),
                    FusionRunSettings(BrightnessNormalization.GLOBAL, FusionPost.NONE, singleFrameBaselines = false),
                    FusionRunSettings(BrightnessNormalization.LOCAL, FusionPost.NONE, singleFrameBaselines = false),
                    FusionRunSettings(BrightnessNormalization.GLOBAL, FusionPost.CLOSING, singleFrameBaselines = false),
                    FusionRunSettings(BrightnessNormalization.GLOBAL, FusionPost.CLAHE, singleFrameBaselines = false),
                )
                for (settings in runs) {
                    val report = FusionComparison.run(
                        stack, selector.frames.map { it.alignmentErrorPx }, selector.frames.drop(1).map { it.alignMethod },
                        settings, DebugEmbossCards.TRUTH, DebugEmbossCards.NUMBER_CHAR_HEIGHT_PX, client::recognizeBitmapDetailed,
                    )
                    report.rows.forEach { row ->
                        Log.i(TAG, FusionComparison.logLine("mock:${style.name}", report, row))
                        val key = if (row.method == null) row.logName else "${settings.normalization.logName}/${settings.post.logName}/${row.logName}"
                        val s = summary.getOrPut(key) { IntArray(3) }
                        if (row.score.exactNumber) s[0]++
                        s[1] += ((row.score.digitAccuracy ?: 0f) * 100).toInt()
                        s[2]++
                    }
                    Log.i(TAG, FusionComparison.summaryLine("mock:${style.name}", report, 0, selector.alignMsTotal, selector.countsLine()))
                }
            }
            summary.entries.sortedWith(compareByDescending<Map.Entry<String, IntArray>> { it.value[0] }.thenByDescending { it.value[1] })
                .forEach { (name, s) ->
                    Log.i(TAG, "fusion summary: mode=$name exact=${s[0]}/${s[2]} meanDigitAccuracy=${"%.2f".format(s[1] / 100f / s[2])}")
                }
        } finally {
            client.close()
        }
    }

    private companion object {
        const val TAG = "MultiFrameFusion"
    }
}
