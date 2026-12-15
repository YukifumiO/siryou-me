package com.mimamoruca.cardscan.mlkit

import android.os.SystemClock
import org.opencv.android.OpenCVLoader
import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.features2d.DescriptorMatcher
import org.opencv.features2d.ORB
import org.opencv.imgproc.CLAHE
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.hypot

/** Loads the OpenCV native library once (debug builds only; release builds do not contain OpenCV). */
internal object OpenCvSupport {
    @Volatile private var loaded: Boolean? = null

    @Synchronized
    fun ensureLoaded(): Boolean {
        loaded?.let { return it }
        val ok = runCatching { OpenCVLoader.initLocal() }.getOrDefault(false)
        loaded = ok
        return ok
    }
}

/**
 * Debug only (docs/framerate.md 2): puts every frame into the coordinates of the reference frame with a
 * homography (projective transform), so the card's shift, rotation and tilt are removed and only the change of
 * light remains between the frames.
 *
 * ORB features on a blurred, CLAHE-equalised copy (blur against sensor noise and hairline texture), ratio-test
 * matching, [Calib3d.findHomography] with RANSAC. Error = mean reprojection error of the inlier matches (px), so a
 * frame with a large error can be left out (docs/framerate.md 2).
 *
 * The features come from what does not change with the light: printed marks, the chip, the card outline.
 * Embossed digits flip from bright to dark edges as the light moves, so a plain silver card with nothing printed
 * may not align; such frames are reported as 位置合わせ失敗, never fused at a guessed position.
 * (ECC was tried as a fallback and removed: on hairline-textured cards it converged to wrong positions with a
 * high correlation, and it gives no reprojection error to check.)
 *
 * The result is checked for plausibility (the card cannot shrink to half or flip), then [Imgproc.warpPerspective].
 *
 * All Mats are released after each call; the reference's are released in [close].
 */
internal class OpenCvFrameAligner(
    private val maxFeatures: Int = 1500,
    private val ratioTest: Float = 0.75f,
    private val ransacThresholdPx: Double = 3.0,
    private val minInliers: Int = 20,
) : FrameAligner {

    init {
        check(OpenCvSupport.ensureLoaded()) { "OpenCV could not be loaded" }
    }

    private val orb: ORB = ORB.create(maxFeatures)
    private val clahe: CLAHE = Imgproc.createCLAHE(2.0, Size(8.0, 8.0))
    private val matcher: DescriptorMatcher = DescriptorMatcher.create(DescriptorMatcher.BRUTEFORCE_HAMMING)

    private var refGray: Mat? = null
    private var refKeypoints: MatOfKeyPoint? = null
    private var refDescriptors: Mat? = null
    private var refWidth = 0
    private var refHeight = 0

    override fun setReference(reference: GrayImage) {
        releaseReference()
        val gray = toMat(reference)
        val (kp, desc) = features(gray)
        refGray = gray
        refKeypoints = kp
        refDescriptors = desc
        refWidth = reference.width
        refHeight = reference.height
    }

    override fun align(frame: GrayImage): Alignment {
        val started = SystemClock.elapsedRealtime()
        if (refGray == null) return fail("no reference", 0, started)
        if (frame.width != refWidth || frame.height != refHeight) return fail("size differs", 0, started)
        val mats = mutableListOf<Mat>()
        try {
            val gray = toMat(frame).also { mats += it }
            val (homography, errorPx, inliers, matches, method) = alignByFeatures(gray, mats)
                ?: return fail(lastFailure ?: "no transform", lastMatches, started)
            if (!plausible(homography)) return fail("implausible transform ($method)", matches, started)

            val warped = Mat().also { mats += it }
            Imgproc.warpPerspective(gray, warped, homography, Size(refWidth.toDouble(), refHeight.toDouble()), Imgproc.INTER_LINEAR, Core.BORDER_CONSTANT, Scalar(0.0))
            // Valid area: a white image warped the same way, shrunk by 2 px (interpolated border pixels are not used).
            val ones = Mat(gray.size(), CvType.CV_8UC1, Scalar(255.0)).also { mats += it }
            val maskMat = Mat().also { mats += it }
            Imgproc.warpPerspective(ones, maskMat, homography, Size(refWidth.toDouble(), refHeight.toDouble()), Imgproc.INTER_NEAREST, Core.BORDER_CONSTANT, Scalar(0.0))
            Imgproc.erode(maskMat, maskMat, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0)))

            val aligned = toInts(warped)
            val maskBytes = ByteArray(refWidth * refHeight).also { maskMat.get(0, 0, it) }
            val mask = BooleanArray(maskBytes.size) { maskBytes[it].toInt() != 0 }
            return Alignment(aligned, mask, errorPx, inliers, matches, method, null, SystemClock.elapsedRealtime() - started)
        } catch (error: Exception) {
            return fail("${error.javaClass.simpleName}", lastMatches, started)
        } finally {
            mats.forEach { it.release() }
        }
    }

    private data class Found(val homography: Mat, val errorPx: Float, val inliers: Int, val matches: Int, val method: String)

    private var lastFailure: String? = null
    private var lastMatches = 0

    private fun alignByFeatures(gray: Mat, mats: MutableList<Mat>): Found? {
        lastFailure = null
        lastMatches = 0
        val refKp = refKeypoints ?: return null
        val refDesc = refDescriptors ?: return null
        val (kp, desc) = features(gray)
        mats += kp
        mats += desc
        if (desc.empty() || refDesc.empty()) {
            lastFailure = "no features"
            return null
        }
        val knn = ArrayList<MatOfDMatch>()
        matcher.knnMatch(desc, refDesc, knn, 2)
        val frameKp = kp.toArray()
        val referenceKp = refKp.toArray()
        val src = ArrayList<Point>()
        val dst = ArrayList<Point>()
        for (m in knn) {
            val pair = m.toArray()
            m.release()
            if (pair.size < 2) continue
            if (pair[0].distance < ratioTest * pair[1].distance) {
                src += frameKp[pair[0].queryIdx].pt
                dst += referenceKp[pair[0].trainIdx].pt
            }
        }
        lastMatches = src.size
        if (src.size < minInliers) {
            lastFailure = "few matches ${src.size}"
            return null
        }
        val srcMat = MatOfPoint2f(*src.toTypedArray()).also { mats += it }
        val dstMat = MatOfPoint2f(*dst.toTypedArray()).also { mats += it }
        val inlierMask = Mat().also { mats += it }
        val h = Calib3d.findHomography(srcMat, dstMat, Calib3d.RANSAC, ransacThresholdPx, inlierMask)
        mats += h
        if (h.empty()) {
            lastFailure = "no homography"
            return null
        }
        val flags = MatOfByte(inlierMask).toArray()
        var inliers = 0
        var errorSum = 0.0
        for (i in src.indices) {
            if (i >= flags.size || flags[i].toInt() == 0) continue
            val p = project(h, src[i])
            errorSum += hypot(p.x - dst[i].x, p.y - dst[i].y)
            inliers++
        }
        if (inliers < minInliers) {
            lastFailure = "few inliers $inliers"
            return null
        }
        return Found(h, (errorSum / inliers).toFloat(), inliers, src.size, "orb")
    }

    /**
     * Rejects transforms no hand-held card produces: the four corners must stay in order (no flip),
     * the area must stay within 0.6..1.6 of the reference and no corner may move more than half the width.
     */
    private fun plausible(h: Mat): Boolean {
        val w = refWidth.toDouble()
        val hh = refHeight.toDouble()
        val corners = listOf(Point(0.0, 0.0), Point(w, 0.0), Point(w, hh), Point(0.0, hh)).map { it to project(h, it) }
        if (corners.any { (a, b) -> !b.x.isFinite() || !b.y.isFinite() || hypot(a.x - b.x, a.y - b.y) > w / 2 }) return false
        val p = corners.map { it.second }
        var area = 0.0
        for (i in p.indices) {
            val a = p[i]
            val b = p[(i + 1) % p.size]
            area += a.x * b.y - b.x * a.y
        }
        area /= 2.0
        val ratio = area / (w * hh)
        if (ratio !in 0.6..1.6) return false
        // Convex and same orientation: every turn has the sign of the area.
        for (i in p.indices) {
            val a = p[i]
            val b = p[(i + 1) % 4]
            val c = p[(i + 2) % 4]
            val cross = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
            if (cross * area <= 0) return false
        }
        return true
    }

    private fun project(h: Mat, p: Point): Point {
        val m = DoubleArray(9)
        if (h.type() == CvType.CV_64F) h.get(0, 0, m) else {
            val f = FloatArray(9)
            h.get(0, 0, f)
            for (i in 0 until 9) m[i] = f[i].toDouble()
        }
        val z = m[6] * p.x + m[7] * p.y + m[8]
        if (abs(z) < 1e-9) return Point(Double.NaN, Double.NaN)
        return Point((m[0] * p.x + m[1] * p.y + m[2]) / z, (m[3] * p.x + m[4] * p.y + m[5]) / z)
    }

    private fun features(gray: Mat): Pair<MatOfKeyPoint, Mat> {
        val view = Mat()
        try {
            // Blur first: sensor noise and hairline texture would otherwise give keypoints that differ in every frame.
            Imgproc.GaussianBlur(gray, view, Size(0.0, 0.0), 1.5)
            clahe.apply(view, view)
            val kp = MatOfKeyPoint()
            val desc = Mat()
            val noMask = Mat()
            orb.detectAndCompute(view, noMask, kp, desc)
            noMask.release()
            return kp to desc
        } finally {
            view.release()
        }
    }

    private fun fail(reason: String, matches: Int, started: Long) =
        Alignment(null, null, -1f, 0, matches, "none", reason, SystemClock.elapsedRealtime() - started)

    private fun toMat(img: GrayImage): Mat {
        val mat = Mat(img.height, img.width, CvType.CV_8UC1)
        mat.put(0, 0, ByteArray(img.pixels.size) { img.pixels[it].coerceIn(0, 255).toByte() })
        return mat
    }

    private fun toInts(mat: Mat): IntArray {
        val bytes = ByteArray((mat.total() * mat.channels()).toInt())
        mat.get(0, 0, bytes)
        return IntArray(bytes.size) { bytes[it].toInt() and 0xFF }
    }

    private fun releaseReference() {
        refGray?.release()
        refKeypoints?.release()
        refDescriptors?.release()
        refGray = null
        refKeypoints = null
        refDescriptors = null
    }

    override fun close() {
        releaseReference()
        orb.clear()
    }
}
