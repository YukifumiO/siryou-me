package com.mimamoruca.cardscan.mlkit

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.mlkit.vision.text.Text
import com.mimamoruca.cardscan.core.CardNumberInspection
import com.mimamoruca.cardscan.core.CardScanConfig
import com.mimamoruca.cardscan.core.ScannedCard
import com.mimamoruca.cardscan.core.SensitiveTextMasker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Debug build only (docs/指示文_Android_デバッグ.md, 3-2〜3-5).
 *
 * Collects counters from the camera / ML Kit / parser, shows them on top of the scan screen,
 * draws the ML Kit boxes, and writes one summary line per second to logcat (tag CardScanDebug).
 *
 * Security: nothing here is persisted. OCR text is kept only in memory for the
 * "OCR の文字を見る" panel and is masked unless the debug-only "数字をそのまま出す" switch is on.
 * Logs carry counts and error messages only — never OCR text or digits.
 */
internal object ScanDebug {
    const val ENABLED: Boolean = true

    // ---- Settings (in memory for the process lifetime; not persisted) ----

    // The debug build starts from the production settings, like release (the sample is handed over with them);
    // 「おすすめの設定にする」 switches to MlKitScanSettings.RECOMMENDED for comparison.
    // release always uses MlKitScanSettings.DEFAULT.
    private var settingsState by mutableStateOf(MlKitScanSettings.DEFAULT)

    val settings: MlKitScanSettings
        get() = settingsState

    private fun updateSettings(transform: (MlKitScanSettings) -> MlKitScanSettings) {
        val next = transform(settingsState)
        if (next != settingsState) {
            CardScanDebugLog.d("settings changed: ${describe(next)}")
            settingsState = next
        }
    }

    // ---- Counters (written from camera / ML Kit threads) ----

    private val framesTotal = AtomicInteger()
    private val framesInWindow = AtomicInteger()
    private val imageMissing = AtomicInteger()
    private val skippedBusy = AtomicInteger()
    private val mlSuccess = AtomicInteger()
    private val mlPreprocessed = AtomicInteger()
    private val mlFailure = AtomicInteger()
    private val latencySumInWindow = AtomicLong()
    private val latencyCountInWindow = AtomicInteger()

    @Volatile private var cameraStatus: String = "未起動"
    @Volatile private var previewResolution: () -> Size? = { null }
    @Volatile private var analysisResolution: () -> Size? = { null }
    @Volatile private var bufferSize: String = "-"
    @Volatile private var rotationDegrees: Int = -1
    @Volatile private var lastFailure: String = "-"
    @Volatile private var lastLatencyMs: Long = -1
    @Volatile private var lastBlocks = 0
    @Volatile private var lastLines = 0
    @Volatile private var lastChars = 0
    @Volatile private var lastDiagnostics: FrameDiagnostics? = null
    @Volatile private var lastNumberRow: FloatBox? = null
    @Volatile private var lastBand: FloatBox? = null
    @Volatile private var lastRawText: String = ""
    @Volatile private var lastResult: BoxesSnapshot? = null
    @Volatile private var guideGeometry: GuideGeometry? = null
    @Volatile private var lastLocator: LocatorDebugInfo? = null
    @Volatile private var screenStartedAt = 0L

    private class DebugBox(val box: FloatBox, val isLine: Boolean, val isCandidate: Boolean)

    /** Boxes in upright full-frame coordinates of an image of [width] × [height]. */
    private class BoxesSnapshot(
        val width: Int,
        val height: Int,
        val boxes: List<DebugBox>,
        val croppedRegion: FloatBox?,
    )

    // ---- Hooks called from main code ----

    fun onScreenStart(settings: MlKitScanSettings) {
        listOf(framesTotal, framesInWindow, imageMissing, skippedBusy, mlSuccess, mlPreprocessed, mlFailure, latencyCountInWindow)
            .forEach { it.set(0) }
        latencySumInWindow.set(0)
        cameraStatus = "起動中"
        previewResolution = { null }
        analysisResolution = { null }
        bufferSize = "-"
        rotationDegrees = -1
        lastFailure = "-"
        lastLatencyMs = -1
        lastBlocks = 0
        lastLines = 0
        lastChars = 0
        lastDiagnostics = null
        lastNumberRow = null
        lastBand = null
        framesByKind.clear()
        votedByKind.clear()
        frameId.set(0)
        qualitySkipped.set(0)
        skipReasons.clear()
        lastQuality = null
        lastContext = null
        stopLogged = false
        lastLoggedLayout = null
        lastRawText = ""
        lastResult = null
        lastLocator = null
        screenStartedAt = System.currentTimeMillis()
        CardScanDebugLog.d("scan screen start: ${describe(settings)}")
    }

    fun onCameraBound(previewResolution: () -> Size?, analysisResolution: () -> Size?) {
        this.previewResolution = previewResolution
        this.analysisResolution = analysisResolution
        cameraStatus = "OK（背面）"
        CardScanDebugLog.d("camera bound: back camera, preview+analysis")
    }

    fun onCameraError(error: Throwable) {
        cameraStatus = "失敗: ${error.javaClass.simpleName}: ${error.message}"
        CardScanDebugLog.w("camera bind FAILED", error)
    }

    fun onRecognitionEvent(event: RecognitionEvent) {
        when (event) {
            is RecognitionEvent.FrameReceived -> {
                framesTotal.incrementAndGet()
                framesInWindow.incrementAndGet()
                bufferSize = "${event.width}x${event.height}"
                rotationDegrees = event.rotationDegrees
                if (event.imageMissing) imageMissing.incrementAndGet()
                if (event.skippedBusy) skippedBusy.incrementAndGet()
            }
            is RecognitionEvent.Recognized -> {
                mlSuccess.incrementAndGet()
                if (event.preprocessed) mlPreprocessed.incrementAndGet()
                lastLatencyMs = event.latencyMs
                latencySumInWindow.addAndGet(event.latencyMs)
                latencyCountInWindow.incrementAndGet()
                val text = event.text
                lastBlocks = text.textBlocks.size
                lastLines = text.textBlocks.sumOf { it.lines.size }
                lastChars = text.text.length
                lastResult = snapshotOf(event)
            }
            is RecognitionEvent.QualitySkipped -> {
                qualitySkipped.incrementAndGet()
                lastQuality = event.verdict
                event.verdict.reject?.let { reason -> skipReasons.getOrPut(reason) { AtomicInteger() }.incrementAndGet() }
                CardScanDebugLog.d(
                    "frame id=${frameId.incrementAndGet()} t=${event.verdict.elapsedMs} skipped " +
                        "q=[${qualityLog(event.verdict)}] qualityMs=${event.checkMs}",
                )
            }
            is RecognitionEvent.Failed -> {
                val count = mlFailure.incrementAndGet()
                lastFailure = "${event.error.javaClass.simpleName}: ${event.error.message}"
                // Full stack trace for the first failure; afterwards it is in the per-second summary.
                if (count == 1) CardScanDebugLog.w("ML Kit process FAILED", event.error)
            }
        }
    }

    fun onScanStop(reason: String) {
        if (stopLogged) return
        stopLogged = true
        CardScanDebugLog.d("scan stop: reason=$reason after ${System.currentTimeMillis() - screenStartedAt}ms")
    }

    @Volatile private var stopLogged = false

    fun onFrameProcessed(
        event: RecognitionEvent.Recognized,
        diagnostics: FrameDiagnostics,
        numberRow: FloatBox?,
        band: FloatBox?,
        context: FrameContext? = null,
    ) {
        event.quality?.let { lastQuality = it }
        lastContext = context
        CardScanDebugLog.d(frameLog(event, diagnostics, numberRow, context))
        val rawText = event.text.text
        // Which image gave the number row this frame (counts only, no text).
        val kind = preprocessingMode(event)
        framesByKind.getOrPut(kind) { AtomicInteger() }.incrementAndGet()
        votedByKind.getOrPut(kind) { AtomicInteger() }.let { if (numberRow != null) it.incrementAndGet() }
        val layout = diagnostics.groupProgress?.layout
        if (layout != null && lastLoggedLayout != null && layout != lastLoggedLayout) {
            CardScanDebugLog.d("number layout changed: $lastLoggedLayout -> $layout")
        }
        if (layout != null) lastLoggedLayout = layout
        lastRawText = rawText
        lastDiagnostics = diagnostics
        lastNumberRow = numberRow
        lastBand = band
        val reject = diagnostics.lastReject
        if (reject != null && reject != loggedReject) {
            CardScanDebugLog.d("number rejected ($reject), reading starts over: retries=${diagnostics.groupProgress?.retries}")
        }
        loggedReject = reject
    }

    /** Frames analysed / frames whose number row was found, per preprocessing mode ("plain", "tophat", ...). */
    private val framesByKind = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
    private val votedByKind = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()

    private fun preprocessingMode(e: RecognitionEvent.Recognized): String =
        e.filter?.let { it.logName + if (e.filterInverted) "-inv" else "" } ?: "plain"

    @Volatile private var lastLoggedLayout: String? = null

    // ---- Quality / focus / per-frame log ----

    private val frameId = AtomicLong()
    private val qualitySkipped = AtomicInteger()
    private val skipReasons = java.util.concurrent.ConcurrentHashMap<QualityReject, AtomicInteger>()
    @Volatile private var lastQuality: QualityVerdict? = null
    @Volatile private var lastContext: FrameContext? = null

    private fun qualityLog(v: QualityVerdict?): String {
        if (v == null) return "-"
        val m = v.metrics
        return "sharp=${"%.0f".format(m.sharpness)} ratio=${"%.2f".format(v.sharpnessRatio)} bright=${"%.0f".format(m.brightness)} " +
            "glare=${"%.3f".format(m.glareRatio)} dark=${"%.3f".format(m.darkRatio)} motion=${m.motion?.let { "%.1f".format(it) } ?: "-"} " +
            "rejected=${v.reject != null && !v.forced} reason=${v.reject ?: "-"} forced=${v.forced} cardChanged=${v.cardChanged}"
    }

    /** One line per OCR frame: where a number could have been lost. Counts, sizes and states only. */
    private fun frameLog(e: RecognitionEvent.Recognized, d: FrameDiagnostics, numberRow: FloatBox?, c: FrameContext?): String {
        val text = e.text
        val lines = text.textBlocks.sumOf { it.lines.size }
        val digits = text.text.count { it in '0'..'9' }
        val confidences = text.textBlocks.flatMap { b -> b.lines.flatMap { l -> l.elements.map { it.confidence } } }
        val confidence = if (confidences.isEmpty()) "-" else "%.2f".format(confidences.average())
        val roi = e.croppedRegion?.let { "${it.left.toInt()},${it.top.toInt()},${it.width.toInt()},${it.height.toInt()}" } ?: "full"
        val pre = preprocessingMode(e)
        val f = d.fullNumber
        val p = d.groupProgress
        val t = e.timings
        val post = c?.postprocessMs ?: -1
        val total = e.latencyMs + maxOf(0, post)
        return "frame id=${frameId.incrementAndGet()} t=${System.currentTimeMillis() - screenStartedAt} " +
            "af=${CameraStateMonitor.afLabel(c?.afState)} ae=${CameraStateMonitor.aeLabel(c?.aeState)} " +
            "focus=[req=${c?.focusRequests ?: 0} last=${c?.focusReason ?: "-"} tooClose=${c?.tooClose ?: false}] " +
            "torchState=${c?.torchOn?.let { if (it) "on" else "off" } ?: "-"} exposureCompensation=${c?.exposureIndex ?: 0} " +
            "q=[${qualityLog(e.quality)}] " +
            "src=${e.uprightWidth}x${e.uprightHeight} ocrInputWidth=${e.inputWidth} ocrInputHeight=${e.inputHeight} rot=$rotationDegrees " +
            "roi=$roi roiMode=${c?.roiMode ?: "-"} roiReset=${c?.roiResetReason ?: "-"} " +
            "ocr=[blocks=${text.textBlocks.size} detectedLineCount=$lines chars=${text.text.length} detectedDigitCount=$digits numericLines=${d.digitRows} " +
            "charH=${numberRow?.height?.toInt() ?: "-"} conf=$confidence preprocessingMode=$pre stalled=${c?.stalled ?: false}] " +
            "full=[numberCandidateCount=${f?.candidateCount ?: "-"} numberValidCount=${f?.valid?.size ?: "-"} match=${d.fullNumberMatches} " +
            "lens=${f?.candidateLengths ?: "-"} rejects=${f?.rejects ?: "-"}] " +
            "group=[detected=${p?.lastDetected ?: "-"} accepted=${p?.lastAccepted ?: "-"} rejected=${p?.lastRejects ?: "-"} " +
            "votes=${p?.topVotesPerGroup?.joinToString(",") ?: "-"} layout=${p?.layout ?: "-"} layoutChanges=${p?.layoutChanges ?: "-"} " +
            "luhnRejected=${p?.luhnRejected ?: "-"} brandRejected=${p?.brandRejected ?: "-"} voteReset=${p?.lastResetReason ?: "-"}] " +
            "rows=${rowShapes(e)} " +
            "confirmed=${d.confirmedBy ?: "no"} " +
            "expiry=[detected=${d.hasExpiry} confirmed=${d.expiryConfirmed}] name=[detected=${d.hasName} confirmed=${d.nameConfirmed}] " +
            "ms=[wait=${t.waitMs} quality=${t.qualityMs} convert=${t.convertMs} crop=${t.cropMs} preprocessMs=${t.preprocessMs} " +
            "ocrMs=${t.ocrMs} post=$post total=$total]"
    }

    /**
     * Shape of the digit rows, without any characters: token lengths, gaps between tokens in digit widths,
     * horizontal extent and height on the guide, and the non-digit words on the same row (their length and
     * position: e.g. a first group read as letters shows up there).
     */
    private fun rowShapes(e: RecognitionEvent.Recognized): String {
        val words = NumberRowBuilder.wordsOf(e)
        val rows = NumberRowBuilder.build(words).sortedByDescending { r -> r.tokens.sumOf { it.length } }.take(2)
        if (rows.isEmpty()) return "[]"
        val guide = guideGeometry?.guideRegionInImage(e.uprightWidth, e.uprightHeight, margin = 0f)
        fun gx(x: Float) = guide?.let { "%.2f".format((x - it.left) / it.width) } ?: "-"
        return rows.joinToString(prefix = "[", postfix = "]") { row ->
            val boxes = row.tokenBoxes
            val lens = row.tokens.map { com.mimamoruca.cardscan.core.CardNumberGroupVoter.correctToken(it)?.length ?: 0 }
            val pitch = boxes.indices.map { boxes[it].width / maxOf(1, lens[it]) }.sorted().let { it[it.size / 2] }
            val gaps = boxes.zipWithNext { a, b -> "%.1f".format((b.left - a.right) / pitch) }
            val near = words.filter { w ->
                com.mimamoruca.cardscan.core.CardNumberGroupVoter.correctToken(w.text) == null &&
                    w.box.bottom > row.box.top && w.box.top < row.box.bottom
            }.joinToString(",") { w -> "L${w.text.length}d${w.text.count { it in '0'..'9' }}@${gx((w.box.left + w.box.right) / 2f)}" }
            "{len=${lens.joinToString("-")} gap=${gaps.joinToString("/")} x=${gx(row.box.left)}..${gx(row.box.right)} " +
                "h=${row.box.height.toInt()} other=${near.ifEmpty { "-" }}}"
        }
    }

    private fun qualityLine(): String? {
        val v = lastQuality ?: return null
        val m = v.metrics
        val reasons = skipReasons.entries.sortedByDescending { it.value.get() }
            .joinToString(" ") { "${it.key.label}${it.value.get()}" }.ifEmpty { "なし" }
        val c = lastContext
        return "画質: 鮮明さ ${"%.0f".format(m.sharpness)}（最近の最大の ${"%.0f".format(v.sharpnessRatio * 100)}%）/ 明るさ ${"%.0f".format(m.brightness)}" +
            " / 反射 ${"%.1f".format(m.glareRatio * 100)}% / 動き ${m.motion?.let { "%.1f".format(it) } ?: "-"}" +
            "\n画質で使わなかった ${qualitySkipped.get()}（$reasons）" +
            "\nピント: AF ${CameraStateMonitor.afLabel(c?.afState)} / AE ${CameraStateMonitor.aeLabel(c?.aeState)}" +
            " / 合わせ直し ${c?.focusRequests ?: 0}回（${c?.focusReason ?: "-"}）${if (c?.tooClose == true) " / 近すぎ" else ""}" +
            " / 読む範囲 ${c?.roiMode ?: "-"}${c?.roiResetReason?.let { "（直近の戻り: $it）" } ?: ""}"
    }

    private fun votesByKindLine(): String =
        framesByKind.keys.sorted().joinToString(" / ") { "$it ${votedByKind[it]?.get() ?: 0}/${framesByKind[it]?.get() ?: 0}" }

    private fun votesByKindLog(): String =
        framesByKind.keys.sorted().joinToString(" ") { "$it=${votedByKind[it]?.get() ?: 0}/${framesByKind[it]?.get() ?: 0}" }

    @Volatile private var loggedReject: com.mimamoruca.cardscan.core.CardNumberGroupVoter.RejectReason? = null

    // ---- Embossed-digit filter comparison on one live frame (memory only) ----

    private val frameRequested = java.util.concurrent.atomic.AtomicBoolean(false)
    private var embossLab by mutableStateOf<EmbossLabState?>(null)
    private var waitingFrame by mutableStateOf(false)

    fun wantsFrame(): Boolean = frameRequested.get()

    fun applyEmbossFilter(filter: EmbossFilter, gray: IntArray, width: Int, height: Int, charHeightPx: Float, invert: Boolean): IntArray =
        EmbossFilters.apply(filter, gray, width, height, charHeightPx, invert)

    fun offerFrame(bitmap: android.graphics.Bitmap) {
        if (!frameRequested.compareAndSet(true, false)) {
            bitmap.recycle()
            return
        }
        labScope.launch { waitingFrame = false }
        // Region of the plain frame: the guide (card) or a wide number strip.
        val ch = if (bitmap.width > bitmap.height * 2.5f) bitmap.height * 0.6f else bitmap.height * 0.08f
        startComparison("camera", bitmap, null, ch)
    }

    // ---- Multi-frame fusion lab (docs/framerate.md; memory only) ----

    fun wantsFusionFrame(): Boolean = FusionLab.wantsCameraFrame()

    /** Analyzer thread, frame still open: copies the guide area for the fusion lab. Does not close the frame. */
    fun offerFusionFrame(imageProxy: androidx.camera.core.ImageProxy, geometry: GuideGeometry?) {
        try {
            FusionLab.offerCameraFrame(imageProxy, geometry)
        } catch (error: Exception) {
            CardScanDebugLog.w("fusion frame copy FAILED", error)
        }
    }

    fun onGuideGeometry(geometry: GuideGeometry) {
        guideGeometry = geometry
    }

    /** Two-stage method: band state. Logs state changes (no text, no digits). */
    fun onLocator(info: LocatorDebugInfo) {
        val before = lastLocator?.snapshot
        lastLocator = info
        val now = info.snapshot
        if (before == null || before.state != now.state || before.unlocks != now.unlocks) {
            CardScanDebugLog.d(
                "band locator: ${before?.state ?: "-"} -> ${now.state} lockSec=${now.secondsToLock} " +
                    "unlocks=${now.unlocks} band=${now.band?.let { "%.2f-%.2f".format(it.top, it.bottom) } ?: "-"}",
            )
        }
    }

    private fun snapshotOf(event: RecognitionEvent.Recognized): BoxesSnapshot {
        fun android.graphics.Rect.toBox() = event.toImageBox(left, top, right, bottom)
        val boxes = mutableListOf<DebugBox>()
        for (block in event.text.textBlocks) {
            block.boundingBox?.let { boxes += DebugBox(it.toBox(), isLine = false, isCandidate = false) }
            for (line in block.lines) {
                val rect = line.boundingBox ?: continue
                boxes += DebugBox(rect.toBox(), isLine = true, isCandidate = false)
                // Digit groups (what the 4-digit voting reads) are drawn green.
                for (element in line.elements) {
                    val elementRect = element.boundingBox ?: continue
                    if (com.mimamoruca.cardscan.core.CardNumberGroupVoter.correctToken(element.text) != null) {
                        boxes += DebugBox(elementRect.toBox(), isLine = true, isCandidate = true)
                    }
                }
            }
        }
        return BoxesSnapshot(event.uprightWidth, event.uprightHeight, boxes, event.croppedRegion)
    }

    // ---- Per-second summary ----

    private data class Stats(val lines: List<String>, val warning: String?)

    private fun collectStats(): Stats {
        val fps = framesInWindow.getAndSet(0)
        val latencyCount = latencyCountInWindow.getAndSet(0)
        val latencySum = latencySumInWindow.getAndSet(0)
        val avgLatency = if (latencyCount > 0) latencySum / latencyCount else -1
        val preview = previewResolution()
        val analysis = analysisResolution()
        val s = settingsState
        val d = lastDiagnostics
        val elapsed = if (screenStartedAt > 0) (System.currentTimeMillis() - screenStartedAt) / 1000 else 0

        val warning = when {
            cameraStatus.startsWith("失敗") -> "カメラを起動できていません"
            elapsed >= 3 && framesTotal.get() == 0 -> "カメラのフレームが 1 枚も届いていません"
            imageMissing.get() > 0 && imageMissing.get() == framesTotal.get() -> "フレームの画像が空（image == null）です"
            mlFailure.get() > 0 && mlSuccess.get() == 0 -> "ML Kit が失敗しています"
            preview != null && analysis != null && aspectDiffers(preview, analysis) ->
                "プレビューと解析の縦横比が違うため、枠の位置はずれて見えます"
            else -> null
        }

        val lines = listOf(
            "カメラ: $cameraStatus",
            "解像度: プレビュー ${preview.label()} / 解析 ${analysis.label()} / 回転 ${rotationDegrees}°",
            "フレーム: 計 ${framesTotal.get()} / ${fps} fps / image null ${imageMissing.get()} / 解析中で捨てた ${skippedBusy.get()}",
            "ML Kit: 成功 ${mlSuccess.get()}（うち前処理 ${mlPreprocessed.get()}）/ 失敗 ${mlFailure.get()} / ${lastLatencyMs}ms（平均 ${avgLatency}ms）",
            "直近の失敗: $lastFailure",
            "認識: まとまり $lastBlocks / 行 $lastLines / 文字 $lastChars",
            "番号: ${numberLine(d)}",
            "期限 ${if (d?.hasExpiry == true) "あり" else "なし"} / 名義人 ${if (d?.hasName == true) "あり" else "なし"}" +
                " / 帯 ${if (lastBand != null) "あり" else "なし（枠全体）"}",
            "設定: ${describe(s)}",
        ) + listOfNotNull(qualityLine(), fullLine(d), locatorLine(s))

        CardScanDebugLog.d(
            "summary camera=$cameraStatus preview=${preview.label()} analysis=${analysis.label()} " +
                "buffer=$bufferSize rot=$rotationDegrees frames=${framesTotal.get()} fps=$fps " +
                "imageNull=${imageMissing.get()} busySkip=${skippedBusy.get()} " +
                "mlOk=${mlSuccess.get()} mlPre=${mlPreprocessed.get()} mlFail=${mlFailure.get()} latency=${lastLatencyMs}ms avg=${avgLatency}ms " +
                "lastFail=\"$lastFailure\" blocks=$lastBlocks lines=$lastLines chars=$lastChars " +
                "number=[${numberLog(d)}] expiry=${d?.hasExpiry} name=${d?.hasName} band=${lastBand != null} " +
                (if (s.usesLocator) "locator=[${locatorLog()}] " else "") +
                "settings=[${describe(s)}]" +
                (warning?.let { " WARN=\"$it\"" } ?: ""),
        )
        return Stats(lines, warning)
    }

    private fun fullLine(d: FrameDiagnostics?): String? {
        val f = d?.fullNumber ?: return null
        return "番号全体: 候補 ${f.candidateCount}（桁数 ${f.candidateLengths.joinToString(",").ifEmpty { "-" }}）/ 正しい形 ${f.valid.size}" +
            " / 同じ番号のフレーム ${d.fullNumberMatches} / 落ちた理由 ${f.rejects.ifEmpty { "-" }}" +
            " / 期限 ${if (d.expiryConfirmed) "確定" else if (d.hasExpiry) "候補" else "なし"}" +
            " / 名義人 ${if (d.nameConfirmed) "確定" else if (d.hasName) "候補" else "なし"}"
    }

    private fun numberLine(d: FrameDiagnostics?): String {
        if (d == null) return "-"
        val p = d.groupProgress
        return if (p != null) {
            "数字の行 ${d.digitRows} / 型 ${p.layout ?: "-"}（型が変わった ${p.layoutChanges}回）" +
                " / 票 ${p.topVotesPerGroup.joinToString(",")}（要 ${p.requiredVotes}）" +
                " / 読みの種類 ${p.readingsPerGroup.joinToString(",")} / 桁数ちがい ${p.wrongLengthPerGroup.joinToString(",")}" +
                " / やり直し ${p.retries}${d.lastReject?.let { "（直近: $it）" } ?: ""}" +
                "\n番号の行が取れた画像（取れた/読んだ）: ${votesByKindLine()}"
        } else {
            val i = d.wholeLineInspection ?: CardNumberInspection.EMPTY
            "候補 ${i.digitSpanCount} / 桁数OK ${i.lengthMatchedCount} / Luhn ${i.luhnValidCount} / 連続 ${d.wholeLineStreak}/${d.wholeLineRequired}"
        }
    }

    private fun numberLog(d: FrameDiagnostics?): String {
        if (d == null) return "-"
        val p = d.groupProgress
        return if (p != null) {
            "group rows=${d.digitRows} found=${d.numberRowFound} layout=${p.layout} votes=${p.topVotesPerGroup.joinToString(",")}" +
                " need=${p.requiredVotes} kinds=${p.readingsPerGroup.joinToString(",")}" +
                " wrongLen=${p.wrongLengthPerGroup.joinToString(",")} layoutChanges=${p.layoutChanges}" +
                " retries=${p.retries} lastReject=${d.lastReject} rowFrom=[${votesByKindLog()}]"
        } else {
            val i = d.wholeLineInspection ?: CardNumberInspection.EMPTY
            "wholeLine spans=${i.digitSpanCount} lenOk=${i.lengthMatchedCount} luhn=${i.luhnValidCount} " +
                "streak=${d.wholeLineStreak}/${d.wholeLineRequired}"
        }
    }

    private fun locatorLine(s: MlKitScanSettings): String? {
        if (!s.usesLocator) return null
        val info = lastLocator ?: return "2段: 状態 ${NumberBandLocator.State.SEARCHING.label}（まだフレームなし）"
        val n = info.snapshot
        val ratio = if (n.searchFrames > 0) n.numberLineFrames * 100 / n.searchFrames else 0
        return "2段: 状態 ${n.state.label} / 固定まで ${n.secondsToLock?.let { "%.1f秒".format(it) } ?: "-"}" +
            " / 外れた ${n.unlocks}回 / 帯の字 ${info.bandCharHeightPx?.let { "${it.toInt()}px" } ?: "-"}" +
            " / 1段目で番号の行に四角 ${ratio}%（${n.numberLineFrames}/${n.searchFrames}）"
    }

    private fun locatorLog(): String {
        val info = lastLocator ?: return "-"
        val n = info.snapshot
        return "state=${n.state} lockSec=${n.secondsToLock} unlocks=${n.unlocks} charPx=${info.bandCharHeightPx?.toInt()} " +
            "numberLineFrames=${n.numberLineFrames}/${n.searchFrames}"
    }

    private fun aspectDiffers(a: Size, b: Size): Boolean {
        val ra = maxOf(a.width, a.height).toFloat() / minOf(a.width, a.height)
        val rb = maxOf(b.width, b.height).toFloat() / minOf(b.width, b.height)
        return abs(ra - rb) > 0.02f
    }

    private fun Size?.label(): String = this?.let { "${it.width}x${it.height}" } ?: "-"

    private fun describe(s: MlKitScanSettings): String =
        "解像度=${s.analysisResolution.label} 範囲=${s.region.label} 読み方=${s.numberReading.label} " +
            "票・フレーム数=${s.requiredFrames.label} 前処理=${s.preprocessing.label} 中身=${s.embossFilter.label}${if (s.embossInvert) "（反転）" else ""} 露出=${s.exposureIndex} 型=${if (s.keepNumberLayout) "3回で切替" else "すぐ切替"} ピント=${if (s.focusControl) "制御" else "任せる"} 画質=${if (s.quality.enabled) "確認" else "なし"} 全体の一致=${s.fullNumberFrames} 票の期限=${s.voteWindowFrames ?: "なし"} 入れ替わり=${if (s.cardChangeReset) "リセット" else "なし"} 帯=${s.bandMethod.label} " +
            "FLAG_SECURE=${if (s.flagSecure) "オン" else "オフ"}"

    // ---- UI ----

    private enum class Panel { NONE, OCR_TEXT, SETTINGS, EMBOSS, FUSION }

    private var openPanel by mutableStateOf(Panel.NONE)
    private var showRawDigits by mutableStateOf(false)
    private var statsCollapsed by mutableStateOf(false)
    private var imageTestResult by mutableStateOf<String?>(null)
    private var imageTestCard by mutableStateOf<ScannedCard?>(null)

    /** Buttons placed above 「手で入力する」 on the scan screen. */
    @Composable
    fun Controls(
        config: CardScanConfig,
        recognizerClient: MlKitTextRecognizerClient,
        onCardScanned: (ScannedCard) -> Unit,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DebugButton("OCRの文字(Debug)", Modifier.weight(1f)) { openPanel = Panel.OCR_TEXT }
            DebugButton("デバッグ設定(Debug)", Modifier.weight(1f)) { openPanel = Panel.SETTINGS }
        }
        DebugButton("浮き出し文字の前処理を比べる(Debug)", Modifier.fillMaxWidth()) { openPanel = Panel.EMBOSS }
        DebugButton("動画フレーム合成で比べる(Debug)", Modifier.fillMaxWidth()) { openPanel = Panel.FUSION }
        // Image-input test lives in the settings panel; it needs these to run.
        SideEffect {
            currentConfig = config
            currentRecognizer = recognizerClient
            currentOnCardScanned = onCardScanned
        }
    }

    private var currentConfig: CardScanConfig = CardScanConfig()
    private var currentRecognizer: MlKitTextRecognizerClient? = null
    private var currentOnCardScanned: (ScannedCard) -> Unit = {}

    /** Drawn on top of the whole scan screen. */
    @Composable
    fun Overlay() {
        var snapshot by remember { mutableStateOf<BoxesSnapshot?>(null) }
        var geometry by remember { mutableStateOf<GuideGeometry?>(null) }
        var stats by remember { mutableStateOf(Stats(listOf("集計中..."), null)) }
        var locatorInfo by remember { mutableStateOf<LocatorDebugInfo?>(null) }

        LaunchedEffect(Unit) {
            var tick = 0
            while (true) {
                snapshot = lastResult
                geometry = guideGeometry
                locatorInfo = if (settingsState.usesLocator) lastLocator else null
                if (tick % 5 == 0) stats = collectStats()
                tick++
                delay(200)
            }
        }

        Box(modifier = Modifier.fillMaxSize()) {
            val snap = snapshot
            val geo = geometry
            if (snap != null && geo != null && geo.viewWidth > 0f) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val mapping = FillCenterMapping(snap.width.toFloat(), snap.height.toFloat(), geo.viewWidth, geo.viewHeight)
                    fun draw(box: FloatBox, color: Color, width: Float, dashed: Boolean = false) {
                        val v = mapping.imageToView(box)
                        drawRect(
                            color = color,
                            topLeft = Offset(v.left, v.top),
                            size = androidx.compose.ui.geometry.Size(v.width, v.height),
                            style = Stroke(
                                width = width,
                                pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(18f, 12f)) else null,
                            ),
                        )
                    }
                    snap.croppedRegion?.let { draw(it, Color(0xFFE879F9), 4f, dashed = true) }
                    // Two-stage method: the band, coloured by its state (provisional = dashed amber, locked = blue).
                    locatorInfo?.let { info ->
                        val band = info.bandInImage
                        when (info.snapshot.state) {
                            NumberBandLocator.State.SEARCHING -> Unit
                            NumberBandLocator.State.PROVISIONAL -> band?.let { draw(it, Color(0xFFF59E0B), 10f, dashed = true) }
                            NumberBandLocator.State.LOCKED -> band?.let { draw(it, Color(0xFF3B82F6), 10f) }
                        }
                    }
                    lastNumberRow?.let { draw(it, Color(0xFFF97316), 8f) }
                    for (b in snap.boxes) {
                        when {
                            !b.isLine -> draw(b.box, Color(0xFF22D3EE), 2f)
                            b.isCandidate -> draw(b.box, Color(0xFF4ADE80), 6f)
                            else -> draw(b.box, Color(0xFFFACC15), 3f)
                        }
                    }
                }
            }

            StatsPanel(stats)

            when (openPanel) {
                Panel.NONE -> Unit
                Panel.OCR_TEXT -> OcrTextPanel()
                Panel.SETTINGS -> SettingsPanel()
                Panel.EMBOSS -> EmbossPanel()
                Panel.FUSION -> FusionLabPanel.Content(recognizer = currentRecognizer)
            }
        }
    }

    @Composable
    private fun StatsPanel(stats: Stats) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .padding(top = 64.dp, start = 8.dp, end = 8.dp),
            contentAlignment = Alignment.TopEnd,
        ) {
            Column(
                modifier = Modifier
                    .background(Color(0xCC000000))
                    .clickable { statsCollapsed = !statsCollapsed }
                    .padding(8.dp),
            ) {
                Text(
                    text = if (statsCollapsed) "DEBUG ▼（タップで開く）" else "DEBUG ▲（タップで閉じる）",
                    color = Color(0xFF93C5FD),
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
                stats.warning?.let {
                    Text(text = "⚠ $it", color = Color(0xFFFCA5A5), fontSize = 12.sp)
                }
                if (!statsCollapsed) {
                    stats.lines.forEach { line ->
                        Text(text = line, color = Color.White, fontSize = 11.sp, fontFamily = FontFamily.Monospace, lineHeight = 14.sp)
                    }
                    Text(
                        text = "枠: 水色=まとまり 黄=行 緑=数字の塊 橙=番号の行 桃=解析範囲" +
                            if (settingsState.usesLocator) "\n2段の帯: 点線の山吹=仮 青=固定（探している間は帯なし）" else "",
                        color = Color(0xFFD1D5DB),
                        fontSize = 10.sp,
                    )
                }
            }
        }
    }

    /** One comparison: the source image (memory only) and its scored rows. */
    private class EmbossLabState(
        val source: String,
        val image: android.graphics.Bitmap,
        val truthKnown: Boolean,
        val charHeightPx: Float,
    ) {
        var rows by mutableStateOf<List<EmbossComparison.Row>>(emptyList())
        var running by mutableStateOf(true)
        var progress by mutableStateOf("")
        var preview by mutableStateOf<android.graphics.Bitmap?>(null)
        var previewLabel by mutableStateOf("")

        fun release() {
            preview?.recycle()
            preview = null
            image.recycle()
        }
    }

    private val labScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main)

    private fun startComparison(source: String, image: android.graphics.Bitmap, truth: DebugEmbossCards.Truth?, charHeightPx: Float) {
        val recognizer = currentRecognizer
        if (recognizer == null) {
            image.recycle()
            return
        }
        labScope.launch {
            embossLab?.release()
            val lab = EmbossLabState(source, image, truth != null, charHeightPx)
            embossLab = lab
            lab.progress = "比較中...（${image.width}x${image.height}、${EmbossFilter.entries.size * 2 + 1} 通り）"
            try {
                val rows = withContext(Dispatchers.Default) {
                    EmbossComparison.run(image, truth, charHeightPx, recognizer::recognizeBitmapDetailed)
                }
                rows.forEach { CardScanDebugLog.d(EmbossComparison.logLine("$source ${image.width}x${image.height}", it)) }
                lab.rows = rows
                lab.progress = ""
            } catch (error: Exception) {
                CardScanDebugLog.w("emboss compare FAILED", error)
                lab.progress = "失敗しました: ${error.javaClass.simpleName}"
            } finally {
                lab.running = false
            }
        }
    }

    private fun showPreview(lab: EmbossLabState, row: EmbossComparison.Row) {
        labScope.launch {
            val bitmap = withContext(Dispatchers.Default) {
                EmbossComparison.render(lab.image, row.filter, row.inverted, lab.charHeightPx)
            }
            lab.preview?.recycle()
            lab.preview = bitmap
            lab.previewLabel = row.label
        }
    }

    @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
    @Composable
    private fun EmbossPanel() {
        androidx.compose.runtime.DisposableEffect(Unit) {
            onDispose {
                // Nothing of the frame outlives the panel.
                frameRequested.set(false)
                waitingFrame = false
                embossLab?.release()
                embossLab = null
            }
        }
        PanelFrame("浮き出し文字の前処理を比べる") {
            Text(
                "同じ画像・同じ範囲・同じ大きさで、前処理ごとに ML Kit で読みます。画像は保存しません（閉じると消えます）。" +
                    "カメラのフレームは、テスト番号の模擬カードで使ってください。",
                color = Color(0xFFD1D5DB), fontSize = 12.sp,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DebugButton("今のカメラのフレームで比べる") {
                    waitingFrame = true
                    frameRequested.set(true)
                }
                DebugEmbossCards.Style.entries.forEach { style ->
                    DebugButton("模擬: ${style.label}") {
                        labScope.launch {
                            val card = withContext(Dispatchers.Default) { DebugEmbossCards.create(style) }
                            startComparison("mock:${style.name}", card, DebugEmbossCards.TRUTH, DebugEmbossCards.NUMBER_CHAR_HEIGHT_PX)
                        }
                    }
                }
            }
            if (waitingFrame) {
                Text("次のフレームを待っています（元の画像のフレームだけ使います）", color = Color(0xFFFDE68A), fontSize = 13.sp)
            }
            val lab = embossLab ?: return@PanelFrame
            Text("画像: ${lab.source} ${lab.image.width}x${lab.image.height} 字の高さの目安 ${lab.charHeightPx.toInt()}px", color = Color.White, fontSize = 13.sp)
            if (lab.progress.isNotEmpty()) Text(lab.progress, color = Color(0xFFFDE68A), fontSize = 13.sp)
            Text(
                if (lab.truthKnown) "表: 前処理 / 数字の行の桁数 / 正解との一致率 / 番号が正しく読めた / Luhn を通った候補 / 期限 / 名義 / 前処理ms / OCR ms"
                else "表: 前処理 / 数字の行の桁数 / Luhn と桁数を通った候補 / 前処理ms / OCR ms（正解は分からないので、Luhn を通ったかで見ます）",
                color = Color(0xFFD1D5DB), fontSize = 12.sp,
            )
            val sorted = lab.rows.sortedWith(
                compareByDescending<EmbossComparison.Row> { it.exactNumber }
                    .thenByDescending { it.digitAccuracy ?: 0f }
                    .thenByDescending { it.luhnValid }
                    .thenByDescending { it.digitsDetected },
            )
            sorted.forEach { row ->
                val line = buildString {
                    append(row.label.padEnd(18, '　').take(18))
                    append(" 桁${row.digitsDetected}")
                    row.digitAccuracy?.let { append(" 一致${(it * 100).toInt()}%") }
                    if (lab.truthKnown) append(if (row.exactNumber) " ◯番号" else " ✗番号") else append(" Luhn${row.luhnValid}")
                    row.expiryOk?.let { append(if (it) " ◯期限" else " ✗期限") }
                    row.nameOk?.let { append(if (it) " ◯名義" else " ✗名義") }
                    append(" ${row.preprocessMs}/${row.ocrMs}ms")
                }
                Text(
                    line,
                    color = if (row.exactNumber || row.luhnValid > 0) Color(0xFF86EFAC) else Color.White,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF1F2937))
                        .clickable { showPreview(lab, row) }
                        .padding(6.dp),
                )
            }
            if (lab.rows.isNotEmpty()) Text("行を押すと、前と後の画像を下に出します。", color = Color(0xFFD1D5DB), fontSize = 12.sp)
            lab.preview?.let { after ->
                Text("前（元の画像）", color = Color.White, fontSize = 13.sp)
                androidx.compose.foundation.Image(
                    bitmap = lab.image.asImageBitmap(), contentDescription = null,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("後（${lab.previewLabel}）", color = Color.White, fontSize = 13.sp)
                androidx.compose.foundation.Image(
                    bitmap = after.asImageBitmap(), contentDescription = null,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    @Composable
    internal fun PanelFrame(title: String, content: @Composable () -> Unit) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xEE111827))
                .safeDrawingPadding()
                .padding(16.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(title, color = Color.White, fontSize = 18.sp)
                    Button(onClick = { openPanel = Panel.NONE }) { Text("閉じる") }
                }
                content()
            }
        }
    }

    @Composable
    private fun OcrTextPanel() {
        var text by remember { mutableStateOf(lastRawText) }
        PanelFrame("OCR の文字（直近のフレーム）") {
            Text(
                text = "数字は下 4 桁以外を # にしています。テスト番号のカードで試すときだけ、そのまま出せます。",
                color = Color(0xFFD1D5DB),
                fontSize = 13.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Choice("隠す", selected = !showRawDigits) { showRawDigits = false }
                Choice("数字をそのまま出す", selected = showRawDigits) { showRawDigits = true }
                OutlinedButton(onClick = { text = lastRawText }) { Text("更新", color = Color.White) }
            }
            val shown = if (text.isBlank()) "（まだ文字を認識していません）" else if (showRawDigits) text else SensitiveTextMasker.maskDigits(text)
            Text(
                text = shown,
                color = Color.White,
                fontSize = 15.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF1F2937))
                    .padding(12.dp),
            )
        }
    }

    @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
    @Composable
    private fun SettingsPanel() {
        val s = settingsState
        val context = LocalContext.current
        val scope = rememberCoroutineScope()

        fun runImageTest(load: suspend () -> Bitmap?) {
            val recognizer = currentRecognizer ?: return
            scope.launch {
                imageTestResult = "解析中..."
                imageTestCard = null
                val bitmap = try {
                    load()
                } catch (error: Exception) {
                    imageTestResult = "画像を開けませんでした: ${error.javaClass.simpleName}"
                    return@launch
                } ?: return@launch
                try {
                    val (message, card) = analyzeImage(bitmap, currentConfig, recognizer)
                    imageTestResult = message
                    imageTestCard = card
                } finally {
                    if (!bitmap.isRecycled) bitmap.recycle()
                }
            }
        }

        val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) {
                runImageTest {
                    withContext(Dispatchers.IO) {
                        ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, _, _ ->
                            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        }
                    }
                }
            }
        }

        PanelFrame("デバッグ設定") {
            Text("変えると、カメラをつなぎ直します。", color = Color(0xFFD1D5DB), fontSize = 13.sp)

            SettingRow("解析の解像度") {
                AnalysisResolution.entries.forEach { option ->
                    Choice(option.label, s.analysisResolution == option) { updateSettings { it.copy(analysisResolution = option) } }
                }
            }
            SettingRow("解析する範囲") {
                AnalysisRegion.entries.forEach { option ->
                    Choice(option.label, s.region == option) { updateSettings { it.copy(region = option) } }
                }
            }
            SettingRow("番号の読み方") {
                NumberReading.entries.forEach { option ->
                    Choice(option.label, s.numberReading == option) { updateSettings { it.copy(numberReading = option) } }
                }
            }
            SettingRow("確定に要る票（4桁ずつ）・フレーム数（1行まるごと）") {
                RequiredFrames.entries.forEach { option ->
                    Choice(option.label, s.requiredFrames == option) { updateSettings { it.copy(requiredFrames = option) } }
                }
            }
            SettingRow("番号の帯の前処理（グレー・局所のコントラスト・拡大）") {
                Preprocessing.entries.forEach { option ->
                    Choice(option.label, s.preprocessing == option) { updateSettings { it.copy(preprocessing = option) } }
                }
            }
            SettingRow("番号の型（4-4-4-4 など）の切り替え") {
                Choice("すぐ切り替える（今）", !s.keepNumberLayout) { updateSettings { it.copy(keepNumberLayout = false) } }
                Choice("3回続いたら切り替える", s.keepNumberLayout) { updateSettings { it.copy(keepNumberLayout = true) } }
            }
            SettingRow("露出補正（銀の文字が白飛びするときは −）") {
                (-2..2).forEach { n ->
                    Choice(if (n > 0) "+$n" else "$n", s.exposureIndex == n) { updateSettings { it.copy(exposureIndex = n) } }
                }
            }
            SettingRow("前処理の中身（浮き出しは銀の浮き出し数字向け）") {
                EmbossFilter.entries.forEach { option ->
                    Choice(option.label, s.embossFilter == option) { updateSettings { it.copy(embossFilter = option) } }
                }
                Choice("明暗反転", s.embossInvert) { updateSettings { it.copy(embossInvert = !it.embossInvert) } }
            }
            SettingRow("番号の帯の決め方（2段は 1280×960 で受け取る）") {
                BandMethod.entries.forEach { option ->
                    Choice(option.label, s.bandMethod == option) { updateSettings { it.copy(bandMethod = option) } }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DebugButton("おすすめの設定にする") { updateSettings { MlKitScanSettings.RECOMMENDED.copy(flagSecure = it.flagSecure) } }
                DebugButton("本番の設定にする") { updateSettings { MlKitScanSettings.DEFAULT.copy(flagSecure = it.flagSecure) } }
            }
            SettingRow("ピント（枠の中央に合わせる・ぼやけたら合わせ直す・タップで合わせる）") {
                Choice("制御する", s.focusControl) { updateSettings { it.copy(focusControl = true) } }
                Choice("カメラに任せる（今）", !s.focusControl) { updateSettings { it.copy(focusControl = false) } }
            }
            SettingRow("画質の確認（悪いフレームは読まずに待つ）") {
                Choice("確認する", s.quality.enabled) { updateSettings { it.copy(quality = it.quality.copy(enabled = true)) } }
                Choice("しない（今）", !s.quality.enabled) { updateSettings { it.copy(quality = it.quality.copy(enabled = false)) } }
            }
            if (s.quality.enabled) {
                SettingRow("ぼやけの基準（最近いちばん鮮明なフレームの何%未満を捨てるか）") {
                    listOf(0.3f, 0.45f, 0.6f).forEach { v ->
                        Choice("${(v * 100).toInt()}%", s.quality.minSharpnessRatio == v) {
                            updateSettings { it.copy(quality = it.quality.copy(minSharpnessRatio = v)) }
                        }
                    }
                }
                SettingRow("動きの基準（前のフレームとの差の平均）") {
                    listOf(10f, 18f, 30f).forEach { v ->
                        Choice("${v.toInt()}", s.quality.maxMotion == v) { updateSettings { it.copy(quality = it.quality.copy(maxMotion = v)) } }
                    }
                }
                SettingRow("反射の基準（真っ白な点の割合）") {
                    listOf(0.05f, 0.12f, 0.25f).forEach { v ->
                        Choice("${(v * 100).toInt()}%", s.quality.maxGlareRatio == v) {
                            updateSettings { it.copy(quality = it.quality.copy(maxGlareRatio = v)) }
                        }
                    }
                }
                SettingRow("明るさの範囲") {
                    listOf(25 to 235, 40 to 225, 60 to 200).forEach { (lo, hi) ->
                        Choice("$lo〜$hi", s.quality.minBrightness == lo && s.quality.maxBrightness == hi) {
                            updateSettings { it.copy(quality = it.quality.copy(minBrightness = lo, maxBrightness = hi)) }
                        }
                    }
                }
            }
            SettingRow("番号全体の確定に要るフレーム（番号全体を優先のとき）") {
                listOf(2, 3).forEach { n ->
                    Choice("$n", s.fullNumberFrames == n) { updateSettings { it.copy(fullNumberFrames = n) } }
                }
            }
            SettingRow("4桁ずつの票の期限") {
                Choice("なし（今）", s.voteWindowFrames == null) { updateSettings { it.copy(voteWindowFrames = null) } }
                listOf(20, 40).forEach { n ->
                    Choice("直近${n}フレーム", s.voteWindowFrames == n) { updateSettings { it.copy(voteWindowFrames = n) } }
                }
            }
            SettingRow("カードの入れ替わり（画面が大きく変わったら読み直す）") {
                Choice("リセットする", s.cardChangeReset) { updateSettings { it.copy(cardChangeReset = true) } }
                Choice("しない（今）", !s.cardChangeReset) { updateSettings { it.copy(cardChangeReset = false) } }
            }
            SettingRow("FLAG_SECURE（画面の記録を防ぐ）") {
                Choice("オン", s.flagSecure) { updateSettings { it.copy(flagSecure = true) } }
                Choice("オフ（記録用）", !s.flagSecure) { updateSettings { it.copy(flagSecure = false) } }
            }
            if (!s.flagSecure) {
                Text(
                    "FLAG_SECURE がオフです。テスト番号のカードだけで試してください。",
                    color = Color(0xFFFCA5A5),
                    fontSize = 13.sp,
                )
            }

            Text("画像で確かめる（カメラを通さない）", color = Color.White, fontSize = 15.sp)
            Text(
                "画像なら読める → カメラ側（解像度・ピント・回転）。画像でも読めない → ML Kit か解析の処理。",
                color = Color(0xFFD1D5DB),
                fontSize = 12.sp,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DebugTestCardBitmapGenerator.Kind.entries.forEach { kind ->
                    DebugButton("テスト画像: ${kind.label}") {
                        runImageTest { withContext(Dispatchers.Default) { DebugTestCardBitmapGenerator.create(kind) } }
                    }
                }
                DebugButton("画像を選択") { picker.launch("image/*") }
            }
            imageTestResult?.let { result ->
                Text(
                    result,
                    color = Color(0xFFFDE68A),
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF1F2937))
                        .padding(8.dp),
                )
            }
            imageTestCard?.let { card ->
                Button(onClick = {
                    openPanel = Panel.NONE
                    imageTestCard = null
                    currentOnCardScanned(card)
                }) { Text("この結果で確認画面へ進む") }
            }
        }
    }

    /** Runs ML Kit + parser on a still image with the current settings. Returns a masked report. */
    private suspend fun analyzeImage(
        bitmap: Bitmap,
        config: CardScanConfig,
        recognizer: MlKitTextRecognizerClient,
    ): Pair<String, ScannedCard?> {
        val started = System.currentTimeMillis()
        // Same processing as the camera, with the current settings; the still image is fed
        // repeatedly as if it were consecutive frames (plain image and preprocessed band alternately).
        val result = try {
            DebugMlKitImageScanner.run(bitmap, config, settingsState.numberReading, settingsState, recognizer)
        } catch (error: Exception) {
            CardScanDebugLog.w("image test: ML Kit FAILED", error)
            return "ML Kit が失敗しました: ${error.javaClass.simpleName}: ${error.message}" to null
        }
        val latency = System.currentTimeMillis() - started
        val text: Text = result.plainText
        val card = result.card
        val outcome = result.lastOutcome
        val lines = text.textBlocks.sumOf { it.lines.size }
        val summary = "画像 ${bitmap.width}x${bitmap.height} / ${latency}ms" +
            (if (result.preprocessedText != null) "（前処理した帯も読んだ）" else "") + "\n" +
            "まとまり ${text.textBlocks.size} / 行 $lines / 文字 ${text.text.length}\n" +
            "番号: ${numberLine(outcome?.diagnostics)}\n" +
            (card?.let { "結果: 読めた（${it.brand} 下4桁 ${it.number.takeLast(4)}）" } ?: "結果: 読めない") + "\n" +
            "--- OCR の文字（数字は下 4 桁以外 #）---\n" + SensitiveTextMasker.maskDigits(text.text)
        CardScanDebugLog.d(
            "image test: size=${bitmap.width}x${bitmap.height} latency=${latency}ms blocks=${text.textBlocks.size} " +
                "lines=$lines chars=${text.text.length} number=[${numberLog(outcome?.diagnostics)}] read=${card != null}",
        )
        return summary to card
    }

    @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
    @Composable
    internal fun SettingRow(title: String, content: @Composable () -> Unit) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, color = Color.White, fontSize = 14.sp)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                content()
            }
        }
    }

    @Composable
    internal fun Choice(label: String, selected: Boolean, onClick: () -> Unit) {
        if (selected) {
            Button(onClick = onClick) { Text(label, fontSize = 13.sp) }
        } else {
            OutlinedButton(onClick = onClick) { Text(label, fontSize = 13.sp, color = Color.White) }
        }
    }

    @Composable
    internal fun DebugButton(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
        OutlinedButton(
            onClick = onClick,
            modifier = modifier,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFF93C5FD)),
        ) {
            Text(label, fontSize = 13.sp)
        }
    }
}
