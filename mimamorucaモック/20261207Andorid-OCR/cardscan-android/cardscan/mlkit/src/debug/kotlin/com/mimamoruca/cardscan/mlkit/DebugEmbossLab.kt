package com.mimamoruca.cardscan.mlkit

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import com.google.mlkit.vision.text.Text
import com.mimamoruca.cardscan.core.CardNumberGroupVoter
import com.mimamoruca.cardscan.core.CardholderNameExtractor
import com.mimamoruca.cardscan.core.ExpiryDate
import com.mimamoruca.cardscan.core.ExpiryDateExtractor
import com.mimamoruca.cardscan.core.FullNumberReader
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Debug-only mock cards with silver embossed digits (in memory only; never written to disk).
 * Only the public test number 4111 1111 1111 1111 is used.
 *
 * The digits are rendered as relief: a height map from the text, lit from one side (highlight on the edges
 * facing the light, shadow on the others), on several card surfaces, then a little camera blur and noise.
 */
internal object DebugEmbossCards {

    enum class Style(val label: String) {
        SILVER_ON_SILVER("銀地に銀（色なし・陰影だけ）"),
        SILVER_ON_DARK("紺地に銀の文字"),
        SILVER_ON_PATTERN("柄の上に銀の文字"),
        SILVER_GLARE("銀地に銀・反射の帯あり"),
    }

    /** The correct strings of a mock card (public test data). */
    data class Truth(val number: String, val expiry: ExpiryDate, val name: String)

    val TRUTH = Truth("4111111111111111", ExpiryDate(12, 2028), "TARO YAMADA")

    /** Digit height of the number in the generated 1000 × 630 card (px), for the filter kernels. */
    const val NUMBER_CHAR_HEIGHT_PX = 48f

    /**
     * @param lightAngleDeg direction towards the light in image coordinates (0° = right, 90° = down, 225° = top-left);
     *        null = the original diagonal light of [lightFromTopLeft] (same pixels as before).
     * @param shadeStrength height of the relief shading; lower = fainter digits (harder for one frame).
     * @param glareOffsetPx moves the glare band of [Style.SILVER_GLARE] (it moves when the card is tilted).
     * @param noise amplitude of the sensor noise (± half of it).
     * @param printedMarks adds what every real card has besides the embossing and what does not change with the
     *        light: a chip, a brand mark and the bank name printed in ink (no digits).
     */
    fun create(
        style: Style,
        lightFromTopLeft: Boolean = true,
        width: Int = 1000,
        height: Int = 630,
        seed: Int = 7,
        lightAngleDeg: Float? = null,
        shadeStrength: Float = 150f,
        glareOffsetPx: Float = 0f,
        noise: Float = 10f,
        printedMarks: Boolean = false,
    ): Bitmap {
        // 1. Text mask (white on black).
        val maskBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(maskBitmap)
        canvas.drawColor(Color.BLACK)
        val typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        fun paint(size: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = size
            this.typeface = typeface
        }
        canvas.drawText("4111 1111 1111 1111", 72f, height * 0.60f, paint(66f))
        canvas.drawText("VALID THRU 12/28", 300f, height * 0.74f, paint(36f))
        canvas.drawText("TARO YAMADA", 72f, height * 0.88f, paint(42f))
        val pixels = IntArray(width * height)
        maskBitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        maskBitmap.recycle()
        val mask = FloatArray(pixels.size) { (pixels[it] and 0xFF) / 255f }

        // 2. Height map: the raised digits have rounded edges.
        val relief = boxBlur(boxBlur(mask, width, height, 2), width, height, 1)

        // 3. Surface, shading and tipping.
        val random = Random(seed)
        val dir = if (lightFromTopLeft) 1 else -1
        val lx = lightAngleDeg?.let { kotlin.math.cos(Math.toRadians(it.toDouble())).toFloat() } ?: 0f
        val ly = lightAngleDeg?.let { kotlin.math.sin(Math.toRadians(it.toDouble())).toFloat() } ?: 0f
        val out = IntArray(pixels.size)
        for (y in 0 until height) for (x in 0 until width) {
            val i = y * width + x
            val (br, bg, bb) = surface(style, x, y, width, height, glareOffsetPx)
            // Slope towards the light: positive = facing the light (highlight), negative = shadow.
            val shade = if (lightAngleDeg == null) {
                val xm = (x - dir).coerceIn(0, width - 1)
                val ym = (y - dir).coerceIn(0, height - 1)
                val xp = (x + dir).coerceIn(0, width - 1)
                val yp = (y + dir).coerceIn(0, height - 1)
                (relief[ym * width + xm] - relief[yp * width + xp]) * shadeStrength
            } else {
                val gx = relief[y * width + (x + 1).coerceAtMost(width - 1)] - relief[y * width + (x - 1).coerceAtLeast(0)]
                val gy = relief[(y + 1).coerceAtMost(height - 1) * width + x] - relief[(y - 1).coerceAtLeast(0) * width + x]
                // Same scale as the diagonal form above (a central difference along a unit diagonal is ~√2 smaller).
                (gx * lx + gy * ly) * shadeStrength * 1.41f
            }
            val m = mask[i]
            val (tr, tg, tb) = when (style) {
                // Silver tipping on coloured cards; no tipping on a silver card (same colour as the card).
                Style.SILVER_ON_DARK, Style.SILVER_ON_PATTERN -> Triple(196f, 199f, 206f)
                else -> Triple(br, bg, bb)
            }
            val face = m * 0.85f
            val n = random.nextFloat() * noise - noise / 2f
            fun channel(base: Float, tip: Float) = (base * (1 - face) + tip * face + shade + n).roundToInt().coerceIn(0, 255)
            out[i] = Color.rgb(channel(br, tr), channel(bg, tg), channel(bb, tb))
        }
        // 4. Slight camera blur.
        val bitmap = Bitmap.createBitmap(blurRgb(out, width, height), width, height, Bitmap.Config.ARGB_8888)
        if (!printedMarks) return bitmap
        val mutable = bitmap.copy(Bitmap.Config.ARGB_8888, true)
        bitmap.recycle()
        drawPrintedMarks(mutable)
        return mutable
    }

    private fun drawPrintedMarks(bitmap: Bitmap) {
        val c = Canvas(bitmap)
        val w = bitmap.width / 1000f
        val h = bitmap.height / 630f
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        // Chip: gold with contact lines.
        p.color = Color.rgb(196, 160, 82)
        c.drawRoundRect(80f * w, 175f * h, 205f * w, 270f * h, 14f * w, 14f * w, p)
        p.color = Color.rgb(120, 92, 40)
        p.strokeWidth = 3f * w
        for (y in listOf(207f, 238f)) c.drawLine(80f * w, y * h, 205f * w, y * h, p)
        c.drawLine(142f * w, 175f * h, 142f * w, 270f * h, p)
        // Brand mark: two overlapping circles.
        p.color = Color.rgb(200, 40, 40)
        c.drawCircle(830f * w, 545f * h, 42f * w, p)
        p.color = Color.argb(220, 240, 160, 20)
        c.drawCircle(890f * w, 545f * h, 42f * w, p)
        // Bank name in dark ink (letters only).
        p.color = Color.rgb(20, 40, 90)
        p.textSize = 44f * w
        p.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        c.drawText("SAMPLE BANK", 72f * w, 110f * h, p)
    }

    private fun surface(style: Style, x: Int, y: Int, w: Int, h: Int, glareOffsetPx: Float): Triple<Float, Float, Float> = when (style) {
        Style.SILVER_ON_SILVER -> {
            val v = 160f + 22f * x / w + 6f * sin(y * 0.9f)
            Triple(v, v + 2f, v + 6f)
        }
        Style.SILVER_ON_DARK -> Triple(28f + 10f * y / h, 42f + 8f * y / h, 92f)
        Style.SILVER_ON_PATTERN -> {
            val a = sin(x * 0.02f + y * 0.015f)
            val b = sin(x * 0.007f - y * 0.03f)
            Triple(120f + 70f * a, 110f + 60f * b, 150f + 50f * a * b)
        }
        Style.SILVER_GLARE -> {
            val v = 160f + 22f * x / w + 6f * sin(y * 0.9f)
            val band = (x + y * 1.4f - w * 0.55f - glareOffsetPx)
            val glare = 95f * max(0f, 1f - (band * band) / (90f * 90f))
            Triple(v + glare, v + 2f + glare, v + 6f + glare)
        }
    }

    private fun boxBlur(v: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(v.size)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            var n = 0
            for (xx in max(0, x - r)..min(w - 1, x + r)) { s += v[y * w + xx]; n++ }
            tmp[y * w + x] = s / n
        }
        val out = FloatArray(v.size)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            var n = 0
            for (yy in max(0, y - r)..min(h - 1, y + r)) { s += tmp[yy * w + x]; n++ }
            out[y * w + x] = s / n
        }
        return out
    }

    private fun blurRgb(c: IntArray, w: Int, h: Int): IntArray {
        val out = IntArray(c.size)
        for (y in 0 until h) for (x in 0 until w) {
            var r = 0
            var g = 0
            var b = 0
            var n = 0
            for (yy in max(0, y - 1)..min(h - 1, y + 1)) for (xx in max(0, x - 1)..min(w - 1, x + 1)) {
                val p = c[yy * w + xx]
                r += (p shr 16) and 0xFF; g += (p shr 8) and 0xFF; b += p and 0xFF; n++
            }
            out[y * w + x] = Color.rgb(r / n, g / n, b / n)
        }
        return out
    }
}

/**
 * Applies each filter of [EmbossFilters] (both polarities) to the same image, same region, same size, runs
 * ML Kit on each and scores the result against the correct strings. Only counts and rates leave this object;
 * no digits are logged.
 */
internal object EmbossComparison {

    class Row(
        /** null = the colour image as the camera path gives it (no preprocessing). */
        val filter: EmbossFilter?,
        val inverted: Boolean,
        /** Digits in the best digit row. */
        val digitsDetected: Int,
        /** 1 − edit distance / 16 between the best digit row and the correct number (null without a truth). */
        val digitAccuracy: Float?,
        /** The whole number was read exactly (FullNumberReader: Luhn + length) and equals the truth. */
        val exactNumber: Boolean,
        /** Whole-number candidates passing Luhn and brand length. */
        val luhnValid: Int,
        val expiryOk: Boolean?,
        val nameOk: Boolean?,
        val preprocessMs: Long,
        val ocrMs: Long,
    ) {
        val label: String get() = (filter?.label ?: "カラーそのまま（今の元画像）") + if (inverted) "・反転" else ""
        val logName: String get() = (filter?.logName ?: "color") + if (inverted) "-inv" else ""
    }

    suspend fun run(
        source: Bitmap,
        truth: DebugEmbossCards.Truth?,
        charHeightPx: Float,
        recognize: suspend (Bitmap) -> Text,
        filters: List<EmbossFilter> = EmbossFilter.entries,
    ): List<Row> {
        val rows = mutableListOf<Row>()
        rows += measure(null, false, source, truth, 0L, recognize)
        val w = source.width
        val h = source.height
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)
        val gray = CardImagePreprocessor.toGray(pixels)
        for (filter in filters) for (invert in listOf(false, true)) {
            val started = SystemClock.elapsedRealtime()
            val out = EmbossFilters.apply(filter, gray, w, h, charHeightPx, invert)
            val bitmap = Bitmap.createBitmap(CardImagePreprocessor.grayToArgb(out), w, h, Bitmap.Config.ARGB_8888)
            val preprocessMs = SystemClock.elapsedRealtime() - started
            try {
                rows += measure(filter, invert, bitmap, truth, preprocessMs, recognize)
            } finally {
                bitmap.recycle()
            }
        }
        return rows
    }

    /** The filtered image of one row, for the before/after view (caller recycles it). */
    fun render(source: Bitmap, filter: EmbossFilter?, invert: Boolean, charHeightPx: Float): Bitmap {
        if (filter == null) return source.copy(Bitmap.Config.ARGB_8888, false)
        val pixels = IntArray(source.width * source.height)
        source.getPixels(pixels, 0, source.width, 0, 0, source.width, source.height)
        val out = EmbossFilters.apply(filter, CardImagePreprocessor.toGray(pixels), source.width, source.height, charHeightPx, invert)
        return Bitmap.createBitmap(CardImagePreprocessor.grayToArgb(out), source.width, source.height, Bitmap.Config.ARGB_8888)
    }

    private suspend fun measure(
        filter: EmbossFilter?,
        invert: Boolean,
        bitmap: Bitmap,
        truth: DebugEmbossCards.Truth?,
        preprocessMs: Long,
        recognize: suspend (Bitmap) -> Text,
    ): Row {
        val started = SystemClock.elapsedRealtime()
        val text = recognize(bitmap)
        val ocrMs = SystemClock.elapsedRealtime() - started
        val score = score(text, truth)
        return Row(
            filter = filter,
            inverted = invert,
            digitsDetected = score.digitsDetected,
            digitAccuracy = score.digitAccuracy,
            exactNumber = score.exactNumber,
            luhnValid = score.luhnValid,
            expiryOk = score.expiryOk,
            nameOk = score.nameOk,
            preprocessMs = preprocessMs,
            ocrMs = ocrMs,
        )
    }

    /** Counts and rates of one ML Kit result against the correct strings (no text leaves this). */
    class Score(
        val digitsDetected: Int,
        val digitAccuracy: Float?,
        val exactNumber: Boolean,
        val luhnValid: Int,
        val expiryOk: Boolean?,
        val nameOk: Boolean?,
    )

    fun score(text: Text, truth: DebugEmbossCards.Truth?): Score {
        val numberRows = NumberRowBuilder.fromText(text, 0, 0)
        val best = numberRows.map { row -> row.tokens.joinToString("") { CardNumberGroupVoter.correctToken(it) ?: "" } }
            .maxByOrNull { it.length } ?: ""
        val inspection = FullNumberReader().read(
            numberRows.map { row ->
                row.tokens.indices.map { i ->
                    val b = row.tokenBoxes[i]
                    com.mimamoruca.cardscan.core.DigitToken(row.tokens[i], b.left, b.top, b.right, b.bottom)
                }
            },
        )
        return Score(
            digitsDetected = best.length,
            digitAccuracy = truth?.let { (1f - editDistance(best, it.number).toFloat() / it.number.length).coerceAtLeast(0f) },
            exactNumber = if (truth != null) truth.number in inspection.valid else inspection.valid.isNotEmpty(),
            luhnValid = inspection.valid.size,
            expiryOk = truth?.let { ExpiryDateExtractor().extract(text.text) == it.expiry },
            nameOk = truth?.let { CardholderNameExtractor().extract(text.text) == it.name },
        )
    }

    fun editDistance(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = d[0]
            d[0] = i
            for (j in 1..b.length) {
                val tmp = d[j]
                d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = tmp
            }
        }
        return d[b.length]
    }

    /** One log line per row: rates and counts only, never the text. */
    fun logLine(source: String, row: Row): String =
        "emboss compare: source=$source preprocessingMode=${row.logName} digits=${row.digitsDetected} " +
            "digitAccuracy=${row.digitAccuracy?.let { "%.2f".format(it) } ?: "-"} exact=${row.exactNumber} luhnValid=${row.luhnValid} " +
            "expiryOk=${row.expiryOk ?: "-"} nameOk=${row.nameOk ?: "-"} preprocessMs=${row.preprocessMs} ocrMs=${row.ocrMs}"
}
