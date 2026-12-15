package com.mimamoruca.cardscan.mlkit

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Debug only: 「動画フレーム合成で比べる」 (docs/framerate.md 6). Starts a capture (camera or mock video), shows
 * how frames were selected and aligned, the score of every method, and any image on request.
 * Everything is dropped when the panel closes.
 */
internal object FusionLabPanel {

    private val text = Color(0xFFD1D5DB)
    private val note = Color(0xFFFDE68A)
    private val good = Color(0xFF86EFAC)

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    fun Content(recognizer: MlKitTextRecognizerClient?) {
        var snap by remember { mutableStateOf(FusionLab.snapshot()) }
        var capture by remember { mutableStateOf(FusionLab.captureSettings) }
        var run by remember { mutableStateOf(FusionLab.runSettings) }
        var preview by remember { mutableStateOf<Pair<String, Bitmap>?>(null) }
        val scope = rememberCoroutineScope()

        LaunchedEffect(Unit) {
            while (true) {
                snap = FusionLab.snapshot()
                delay(200)
            }
        }
        DisposableEffect(Unit) {
            onDispose {
                // Nothing of the frames outlives the panel.
                FusionLab.release()
                // Not recycled by hand (Compose may still draw it); the reference is dropped and the GC frees it.
                preview = null
            }
        }

        fun show(load: () -> LabImage?) {
            scope.launch {
                val image = withContext(Dispatchers.Default) { runCatching { load() }.getOrNull() } ?: return@launch
                val bitmap = withContext(Dispatchers.Default) { image.toBitmap() }
                preview = image.label to bitmap
            }
        }

        ScanDebug.PanelFrame("動画フレーム合成で比べる") {
            Text(
                "カードを枠に入れたまま、ゆっくり少しずつ傾けてください（光の当たり方を変えます）。" +
                    "集めたフレームを位置合わせし、時間方向の変化から画像を作って ML Kit で読みます。" +
                    "画像は保存しません（閉じると消えます）。カメラはテスト番号の模擬カードで使ってください。",
                color = text, fontSize = 12.sp,
            )

            ScanDebug.SettingRow("集める枚数") {
                listOf(6, 10, 15).forEach { n ->
                    ScanDebug.Choice("${n}枚", capture.targetFrames == n) {
                        capture = capture.copy(targetFrames = n)
                        FusionLab.captureSettings = capture
                    }
                }
            }
            ScanDebug.SettingRow("フレームの間隔（最短）") {
                listOf(60L, 120L, 250L).forEach { ms ->
                    ScanDebug.Choice("${ms}ms", capture.minIntervalMs == ms) {
                        capture = capture.copy(minIntervalMs = ms)
                        FusionLab.captureSettings = capture
                    }
                }
            }
            ScanDebug.SettingRow("明るさの正規化") {
                BrightnessNormalization.entries.forEach { mode ->
                    ScanDebug.Choice(mode.label, run.normalization == mode) {
                        run = run.copy(normalization = mode)
                        FusionLab.runSettings = run
                    }
                }
            }
            ScanDebug.SettingRow("合成画像の後処理") {
                FusionPost.entries.forEach { post ->
                    ScanDebug.Choice(post.label, run.post == post) {
                        run = run.copy(post = post)
                        FusionLab.runSettings = run
                    }
                }
            }

            val busy = snap.phase == FusionLab.Phase.CAPTURING || snap.phase == FusionLab.Phase.PROCESSING
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (snap.phase == FusionLab.Phase.CAPTURING) {
                    ScanDebug.DebugButton("集めるのをやめて合成する") { FusionLab.stop() }
                }
                if (!busy && recognizer != null) {
                    ScanDebug.DebugButton("カメラでフレームを集める") {
                        preview = null
                        FusionLab.startCamera(recognizer::recognizeBitmapDetailed)
                    }
                    listOf(DebugEmbossCards.Style.SILVER_ON_SILVER, DebugEmbossCards.Style.SILVER_GLARE).forEach { style ->
                        ScanDebug.DebugButton("模擬の動画: ${style.label}") {
                            preview = null
                            FusionLab.startMock(style, recognizer::recognizeBitmapDetailed)
                        }
                    }
                    if (snap.report != null) {
                        ScanDebug.DebugButton("同じフレームで比べ直す（正規化・後処理を変えたとき）") { FusionLab.rerun() }
                    }
                }
            }

            // ---- Progress ----
            Text("状態: ${snap.phase.label}${if (snap.source.isNotEmpty()) "（${snap.source}）" else ""}", color = Color.White, fontSize = 14.sp)
            if (snap.message.isNotEmpty()) Text(snap.message, color = note, fontSize = 13.sp)
            if (snap.phase != FusionLab.Phase.IDLE) {
                val c = snap.counts
                fun n(d: FusionFrameSelector.Decision) = c[d] ?: 0
                Text(
                    "集めた ${snap.kept}/${snap.target} 枚  ${"%.1f".format(snap.elapsedMs / 1000f)} 秒\n" +
                        "除いた: ぼやけ ${n(FusionFrameSelector.Decision.BLUR)}・同じ状態 ${n(FusionFrameSelector.Decision.DUPLICATE)}・" +
                        "位置合わせ失敗 ${n(FusionFrameSelector.Decision.ALIGN_FAILED)}・誤差大 ${n(FusionFrameSelector.Decision.ALIGN_ERROR)}・" +
                        "カード入れ替わり ${snap.cardChanges}（動きだけでは除きません）\n" +
                        "位置合わせ合計 ${snap.alignMs}ms",
                    color = text, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                )
            }

            // ---- Results ----
            val report = snap.report
            if (report != null) {
                val errs = report.alignmentErrors.drop(1).filter { it >= 0f }
                Text(
                    "合成: ${report.frames} 枚 ${report.width}x${report.height}  位置合わせ誤差 平均 ${if (errs.isEmpty()) "-" else "%.2f".format(errs.average())}px" +
                        " 最大 ${errs.maxOrNull()?.let { "%.2f".format(it) } ?: "-"}px  正規化 ${report.settings.normalization.label} ${report.normalizeMs}ms" +
                        "  後処理 ${report.settings.post.label}  集めた時間 ${snap.captureMs}ms",
                    color = Color.White, fontSize = 12.sp,
                )
                Text(
                    if (report.setReadNumber || report.setLuhnCandidate) {
                        "この組で番号が出た手法があります。ただし同じフレームの組から作った画像なので、何個出ても「1 回の読み取り」です。"
                    } else {
                        "この組では、合成画像から番号は出ませんでした。"
                    },
                    color = if (report.setReadNumber || report.setLuhnCandidate) good else text, fontSize = 12.sp,
                )
                val truthKnown = report.rows.any { it.score.digitAccuracy != null }
                Text(
                    if (truthKnown) "表: 手法 / 数字の行の桁数 / 正解との一致率 / 番号が正しく読めた / 作る ms / OCR ms"
                    else "表: 手法 / 数字の行の桁数 / Luhn と桁数を通った候補 / 作る ms / OCR ms（正解は分からないので Luhn で見ます）",
                    color = text, fontSize = 12.sp,
                )
                report.rows.forEach { row ->
                    val s = row.score
                    val line = buildString {
                        append(row.label)
                        append("\n  桁${s.digitsDetected}")
                        s.digitAccuracy?.let { append(" 一致${(it * 100).toInt()}%") }
                        if (truthKnown) append(if (s.exactNumber) " ◯番号" else " ✗番号") else append(" Luhn${s.luhnValid}")
                        append(" ${row.computeMs}/${row.ocrMs}ms")
                        if (row.note.isNotEmpty()) append(" ${row.note}")
                    }
                    Text(
                        line,
                        color = if (row.hit) good else Color.White,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF1F2937))
                            .clickable {
                                val img = report.images.firstOrNull { it.key == row.imageKey }
                                show {
                                    if (img == null || !row.inverted) img else {
                                        // The inverted image is the plain one turned over; rebuilt on request.
                                        val bmp = img.toBitmap()
                                        val px = IntArray(bmp.width * bmp.height)
                                        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                                        bmp.recycle()
                                        LabImage.of(img.key + "-inv", "${img.label}・反転", img.width, img.height, IntArray(px.size) { 255 - (px[it] and 0xFF) })
                                    }
                                }
                            }
                            .padding(6.dp),
                    )
                }
                Text("行を押すと、その画像を下に出します。", color = text, fontSize = 12.sp)
            }

            // ---- Images (docs/framerate.md 6) ----
            if (snap.alignedCount > 0) {
                Text("画像を見る", color = Color.White, fontSize = 14.sp)
                snap.keptInfo.forEach { Text(it, color = text, fontSize = 11.sp, fontFamily = FontFamily.Monospace) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ScanDebug.DebugButton("元画像 #0") { show { FusionLab.originalImage(0) } }
                    for (i in 1 until snap.alignedCount) {
                        ScanDebug.DebugButton("元 #$i") { show { FusionLab.originalImage(i) } }
                        ScanDebug.DebugButton("位置合わせ済み #$i") { show { FusionLab.alignedImage(i) } }
                    }
                    report?.images?.filter { it.key != "original" }?.forEach { img ->
                        ScanDebug.DebugButton(img.label) { show { img } }
                    }
                }
            }
            preview?.let { (label, bitmap) ->
                Text(label, color = Color.White, fontSize = 13.sp)
                Image(bitmap = bitmap.asImageBitmap(), contentDescription = null, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}
