package com.mimamoruca.cardscan.mlkit

import android.graphics.Bitmap
import com.google.mlkit.vision.text.Text as OcrText
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mimamoruca.cardscan.core.CardScanConfig
import com.mimamoruca.cardscan.core.CardTextParser
import com.mimamoruca.cardscan.core.FrameConsensusTracker
import com.mimamoruca.cardscan.core.ScannedCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Debug-only synthetic test card image generator (in-memory only; never written to disk).
 * Uses ONLY publicly documented test card numbers.
 */
object DebugTestCardBitmapGenerator {
    /** The three test images used to separate camera problems from ML Kit / parser problems. */
    enum class Kind(val label: String) {
        PRINTED("印字"),
        EMBOSSED("エンボス風"),
        TWO_LINES("2行"),
    }

    fun create(kind: Kind): Bitmap = when (kind) {
        Kind.PRINTED -> createTestCardBitmap()
        Kind.EMBOSSED -> createEmbossedTestCardBitmap()
        Kind.TWO_LINES -> createTwoLineTestCardBitmap()
    }

    const val DEFAULT_TEST_CARD_NUMBER = "4111 1111 1111 1111"
    const val DEFAULT_TEST_EXPIRY = "VALID THRU 12/28"
    const val DEFAULT_TEST_CARDHOLDER_NAME = "TARO YAMADA"

    fun createTestCardBitmap(
        cardNumberText: String = DEFAULT_TEST_CARD_NUMBER,
        expiryText: String = DEFAULT_TEST_EXPIRY,
        cardholderNameText: String = DEFAULT_TEST_CARDHOLDER_NAME,
        width: Int = 1000,
        height: Int = 630,
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        // Clean high-contrast synthetic card surface for reliable OCR verification
        canvas.drawColor(Color.WHITE)

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 6f
        }
        canvas.drawRect(24f, 24f, width - 24f, height - 24f, borderPaint)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.DKGRAY
            textSize = 42f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        canvas.drawText("TEST CARD", 72f, 110f, titlePaint)

        val numberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 68f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        // Number on the ISO/IEC 7811 embossing line: baseline about 60 % down the card.
        canvas.drawText(cardNumberText, 72f, height * 0.60f, numberPaint)

        val expiryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 46f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        canvas.drawText(expiryText, 72f, height * 0.75f, expiryPaint)

        val namePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 48f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        canvas.drawText(cardholderNameText, 72f, height * 0.88f, namePaint)

        return bitmap
    }
}

/**
 * Debug-only helper to run the bundled ML Kit recognizer directly on an in-memory Bitmap.
 * Compiled only in debug builds; absent from release builds.
 */
object DebugMlKitImageScanner {
    /**
     * Runs the same processing as the camera on one still image, fed repeatedly as consecutive frames.
     * [reading] defaults to the production 4-digit group voting.
     */
    internal suspend fun scanBitmap(
        bitmap: Bitmap,
        config: CardScanConfig = CardScanConfig(),
        recycleAfterScan: Boolean = false,
        reading: NumberReading = NumberReading.GROUP_VOTE,
        settings: MlKitScanSettings = MlKitScanSettings.DEFAULT,
    ): ScannedCard? {
        val client = MlKitTextRecognizerClient()
        return try {
            run(bitmap, config, reading, settings, client).card
        } finally {
            client.close()
            if (recycleAfterScan && !bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    internal class StillImageResult(
        val card: ScannedCard?,
        val lastOutcome: CardFrameProcessor.Outcome?,
        val plainText: OcrText,
        val preprocessedText: OcrText?,
    )

    /**
     * Like the camera: frames alternate between the plain image and the preprocessed number band
     * (the configured band of the whole image, which is taken to be the card), per [settings].
     */
    internal suspend fun run(
        bitmap: Bitmap,
        config: CardScanConfig,
        reading: NumberReading,
        settings: MlKitScanSettings,
        client: MlKitTextRecognizerClient,
    ): StillImageResult {
        val card = FloatBox(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
        val plainText = client.recognizeBitmapDetailed(bitmap)
        val plainRows = NumberRowBuilder.fromText(plainText, 0, 0)

        var preprocessedText: OcrText? = null
        var preprocessedRows: List<NumberRow> = emptyList()
        val wantsPreprocessed = (0L until 2L).any { settings.preprocessesFrame(it, config) }
        if (wantsPreprocessed) {
            val band = CardImagePreprocessor.numberBandWithMargin(card, config).clampedTo(card.right, card.bottom)
            val left = band.left.toInt()
            val top = band.top.toInt()
            val crop = Bitmap.createBitmap(bitmap, left, top, band.width.toInt().coerceAtLeast(1), band.height.toInt().coerceAtLeast(1))
            val enhanced = CardImagePreprocessor.preprocess(crop, config)
            try {
                val scale = enhanced.width.toFloat() / crop.width
                val text = client.recognizeBitmapDetailed(enhanced)
                preprocessedText = text
                preprocessedRows = NumberRowBuilder.fromText(text) { r ->
                    FloatBox(r.left / scale + left, r.top / scale + top, r.right / scale + left, r.bottom / scale + top)
                }
            } finally {
                if (enhanced !== crop) enhanced.recycle()
                if (crop !== bitmap) crop.recycle()
            }
        }

        val processor = CardFrameProcessor(config, reading)
        val frames = 2 * maxOf(config.requiredConsecutiveMatches, config.requiredGroupVotes)
        var confirmed: ScannedCard? = null
        var outcome: CardFrameProcessor.Outcome? = null
        for (i in 0 until frames) {
            if (confirmed != null) break
            val pre = preprocessedText != null && settings.preprocessesFrame(i.toLong(), config)
            outcome = if (pre) {
                processor.process(preprocessedText!!.text, preprocessedRows, card)
            } else {
                processor.process(plainText.text, plainRows, card)
            }
            confirmed = outcome.card
        }
        return StillImageResult(confirmed, outcome, plainText, preprocessedText)
    }
}

/**
 * Debug-only extra test card images (in-memory only; never written to disk).
 * Uses ONLY the public Visa test number.
 */
private fun DebugTestCardBitmapGenerator.createEmbossedTestCardBitmap(
    width: Int = 1000,
    height: Int = 630,
): Bitmap {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    // Mid-tone card surface: embossed digits have little contrast against it.
    canvas.drawColor(Color.rgb(120, 128, 140))
    val typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    fun paint(color: Int, size: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        textSize = size
        this.typeface = typeface
    }
    fun embossed(text: String, x: Float, y: Float, size: Float) {
        canvas.drawText(text, x + 3f, y + 3f, paint(Color.rgb(60, 64, 72), size)) // shadow
        canvas.drawText(text, x - 2f, y - 2f, paint(Color.rgb(225, 228, 232), size)) // highlight
        canvas.drawText(text, x, y, paint(Color.rgb(165, 170, 178), size)) // face
    }
    // Number on the ISO/IEC 7811 embossing line: baseline about 60 % down the card.
    embossed(DEFAULT_TEST_CARD_NUMBER, 72f, height * 0.60f, 68f)
    embossed("12/28", 420f, height * 0.74f, 46f)
    embossed(DEFAULT_TEST_CARDHOLDER_NAME, 72f, height * 0.88f, 46f)
    return bitmap
}

private fun DebugTestCardBitmapGenerator.createTwoLineTestCardBitmap(
    width: Int = 1000,
    height: Int = 630,
): Bitmap {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawColor(Color.WHITE)
    val numberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = 72f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    // Same number as the printed image, but split over two lines (hypothesis H4).
    canvas.drawText("4111 1111", 72f, 230f, numberPaint)
    canvas.drawText("1111 1111", 72f, 330f, numberPaint)
    val smallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = 46f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }
    canvas.drawText(DEFAULT_TEST_EXPIRY, 72f, 450f, smallPaint)
    canvas.drawText(DEFAULT_TEST_CARDHOLDER_NAME, 72f, 540f, smallPaint)
    return bitmap
}
