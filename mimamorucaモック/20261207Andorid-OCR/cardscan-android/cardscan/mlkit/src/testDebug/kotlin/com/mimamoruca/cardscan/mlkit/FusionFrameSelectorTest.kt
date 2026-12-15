package com.mimamoruca.cardscan.mlkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.random.Random

/**
 * [FusionFrameSelector] with a fake aligner (frames are made already in reference coordinates, or shifted by a
 * known amount). Checks docs/framerate.md 1 and 5: blur and repeats are dropped, a moved card is not.
 */
class FusionFrameSelectorTest {

    private val w = 120
    private val h = 76

    /** Sharp random texture lit by [light] (each pixel brightened or darkened differently per light). */
    private fun texture(seed: Int = 1) = Random(seed).let { r -> IntArray(w * h) { 40 + r.nextInt(170) } }

    private fun relit(base: IntArray, light: Int): GrayImage {
        val r = Random(1000 + light)
        return GrayImage(w, h, IntArray(base.size) { (base[it] + r.nextInt(31) - 15).coerceIn(0, 255) })
    }

    private fun blurred(img: GrayImage): GrayImage {
        val out = IntArray(img.pixels.size)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0
            var n = 0
            for (xx in maxOf(0, x - 6)..minOf(w - 1, x + 6)) for (yy in maxOf(0, y - 2)..minOf(h - 1, y + 2)) {
                s += img.pixels[yy * w + xx]; n++
            }
            out[y * w + x] = s / n
        }
        return GrayImage(w, h, out)
    }

    /** Aligns by undoing a known horizontal shift per frame; fails for frames listed in [failing]. */
    private class FakeAligner(val shifts: MutableMap<GrayImage, Int> = mutableMapOf(), val failing: MutableSet<GrayImage> = mutableSetOf()) : FrameAligner {
        var references = 0
        override fun setReference(reference: GrayImage) { references++ }
        override fun align(frame: GrayImage): Alignment {
            if (frame in failing) return Alignment(null, null, -1f, 0, 3, "none", "few matches", 1)
            val dx = shifts[frame] ?: 0
            val w = frame.width
            val out = IntArray(frame.pixels.size)
            val mask = BooleanArray(out.size)
            for (i in out.indices) {
                val x = i % w + dx
                if (x in 0 until w) { out[i] = frame.pixels[i - (i % w) + x]; mask[i] = true }
            }
            return Alignment(out, mask, 0.6f, 80, 100, "orb", null, 1)
        }
        override fun close() = Unit
    }

    private fun shifted(img: GrayImage, dx: Int): GrayImage =
        GrayImage(w, h, IntArray(img.pixels.size) { i -> val x = i % w - dx; if (x in 0 until w) img.pixels[i - (i % w) + x] else 0 })

    @Test
    fun keepsMovedFrames_dropsBlurRepeatsAndTooSoon() {
        val base = texture()
        val aligner = FakeAligner()
        val sel = FusionFrameSelector(FusionCaptureSettings(targetFrames = 5, minIntervalMs = 100), aligner)
        var t = 0L
        fun next() = 150L.also { t += it }.let { t }

        assertEquals(FusionFrameSelector.Decision.REFERENCE, sel.offer(relit(base, 0), next()))
        // The card moved 9 px to the right: still kept (no motion rejection), aligned back.
        val moved = shifted(relit(base, 1), 9)
        aligner.shifts[moved] = 9
        val movedAt = next()
        assertEquals(FusionFrameSelector.Decision.KEPT, sel.offer(moved, movedAt))
        // Too soon after the last kept frame.
        assertEquals(FusionFrameSelector.Decision.TOO_SOON, sel.offer(relit(base, 3), movedAt + 10))
        // Motion blur: dropped.
        assertEquals(FusionFrameSelector.Decision.BLUR, sel.offer(blurred(relit(base, 2)), next()))
        // Exactly the same light as frame 0: dropped as the same state.
        assertEquals(FusionFrameSelector.Decision.DUPLICATE, sel.offer(relit(base, 0), next()))
        assertEquals(FusionFrameSelector.Decision.KEPT, sel.offer(relit(base, 3), next()))
        assertEquals(3, sel.frames.size)
        assertTrue(sel.frames[1].mask!!.count { !it } > 0)
    }

    @Test
    fun alignmentFailuresInARow_meanAnotherCard_andDiscardEverything() {
        val base = texture()
        val aligner = FakeAligner()
        val settings = FusionCaptureSettings(targetFrames = 6, minIntervalMs = 0, cardChangeFailures = 3)
        val sel = FusionFrameSelector(settings, aligner)
        sel.offer(relit(base, 0), 0)
        sel.offer(relit(base, 1), 10)
        assertEquals(2, sel.frames.size)
        val other = texture(seed = 99)
        val decisions = (0 until 3).map { i ->
            val f = relit(other, 10 + i).also { aligner.failing += it }
            sel.offer(f, 20L + i * 10)
        }
        assertEquals(
            listOf(FusionFrameSelector.Decision.ALIGN_FAILED, FusionFrameSelector.Decision.ALIGN_FAILED, FusionFrameSelector.Decision.CARD_CHANGED),
            decisions,
        )
        // The old card's frames are gone; the new card's frame is the new reference.
        assertEquals(1, sel.frames.size)
        assertEquals(1, sel.cardChanges)
        assertEquals(2, aligner.references)
    }

    @Test
    fun stopsWhenFull() {
        val base = texture()
        val sel = FusionFrameSelector(FusionCaptureSettings(targetFrames = 3, minIntervalMs = 0), FakeAligner())
        for (i in 0 until 3) sel.offer(relit(base, i), i * 10L)
        assertTrue(sel.isFull)
        assertEquals(false, sel.wantsFrameAt(1_000))
        assertEquals(FusionFrameSelector.Decision.FULL, sel.offer(relit(base, 7), 1_000))
        assertEquals(3, sel.stack().size)
    }

    @Test
    fun largeAlignmentError_isNotUsed() {
        val base = texture()
        val bad = object : FrameAligner {
            override fun setReference(reference: GrayImage) = Unit
            override fun align(frame: GrayImage) = Alignment(frame.pixels, null, 6f, 30, 40, "orb", null, 1)
            override fun close() = Unit
        }
        val sel = FusionFrameSelector(FusionCaptureSettings(minIntervalMs = 0, maxAlignmentErrorPx = 2.5f), bad)
        sel.offer(relit(base, 0), 0)
        assertEquals(FusionFrameSelector.Decision.ALIGN_ERROR, sel.offer(relit(base, 1), 10))
        assertEquals(1, sel.frames.size)
    }

    @Test
    fun rotate_matchesCameraRotation() {
        // 3×2 image: 1 2 3 / 4 5 6.
        val img = GrayImage(3, 2, intArrayOf(1, 2, 3, 4, 5, 6))
        // 90° clockwise: 4 1 / 5 2 / 6 3.
        assertEquals(listOf(4, 1, 5, 2, 6, 3), GrayFrames.rotate(img, 90).pixels.toList())
        assertEquals(listOf(6, 5, 4, 3, 2, 1), GrayFrames.rotate(img, 180).pixels.toList())
        // 270° clockwise: 3 6 / 2 5 / 1 4.
        assertEquals(listOf(3, 6, 2, 5, 1, 4), GrayFrames.rotate(img, 270).pixels.toList())
    }

    @Test
    fun rotatedSample_equalsUprightPixels_throughUprightRectToRaw() {
        // Raw 4×3 buffer, Y plane (1 byte per pixel), rotation 90: upright is 3×4.
        val raw = GrayImage(4, 3, IntArray(12) { it * 10 })
        val buffer = ByteBuffer.wrap(ByteArray(12) { raw.pixels[it].toByte() })
        val upright = GrayFrames.rotate(raw, 90)
        val rect = IntRect(1, 1, 2, 2) // upright region
        val sample = GrayFrames.rotate(GrayFrames.sampleRaw(buffer, 4, 1, uprightRectToRaw(rect, 90, 4, 3), 1), 90)
        val expected = (1..2).flatMap { y -> (1..2).map { x -> upright.pixels[y * upright.width + x] } }
        assertEquals(expected, sample.pixels.toList())
    }
}
