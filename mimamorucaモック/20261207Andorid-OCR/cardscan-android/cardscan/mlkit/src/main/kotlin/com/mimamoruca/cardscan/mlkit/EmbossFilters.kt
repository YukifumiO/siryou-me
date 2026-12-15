package com.mimamoruca.cardscan.mlkit

/**
 * Image filters for silver embossed digits (docs/指示文_Android_デバッグ.md 12). Each one is separate so they
 * can be compared on the same image, the same region and the same resolution.
 *
 * Every filter takes a gray image (0..255) and returns a gray image of the same size; nothing is scaled down.
 * [charHeightPx] is the expected digit height in this image; kernel sizes follow it so neighbouring digits
 * are not merged. Feature images (top hat, gradients, ...) are returned as dark features on white, the way
 * ML Kit reads printed text; [EmbossFilters.apply] with invert = true gives the opposite polarity.
 *
 * Only the names live here (the settings refer to them). The filters themselves are in the debug source set
 * (src/debug/.../EmbossFilters.kt) and are absent from release builds, which always use [CONTRAST]
 * ([CardImagePreprocessor.enhanceLocalContrast], unchanged).
 */
internal enum class EmbossFilter(val label: String, val logName: String) {
    ORIGINAL("元画像（グレー）", "original"),
    CONTRAST("局所コントラスト（今の濃淡）", "contrast"),
    RELIEF("今の relief", "relief"),
    CLAHE("CLAHE", "clahe"),
    TOP_HAT("Top Hat（明るい所）", "tophat"),
    BLACK_HAT("Black Hat（影）", "blackhat"),
    TOP_BLACK_HAT("Top Hat＋Black Hat", "tophat+blackhat"),
    SOBEL_X("Sobel X", "sobelx"),
    SOBEL_Y("Sobel Y", "sobely"),
    SOBEL_Y_POSITIVE("Sobel Y 正だけ（上が暗い縁）", "sobely+"),
    SOBEL_Y_NEGATIVE("Sobel Y 負だけ（上が明るい縁）", "sobely-"),
    SCHARR("Scharr（X・Y 合成）", "scharr"),
    CONTOUR_CLOSE("輪郭接続（Top＋Black Hat を閉じる）", "close"),
    ADAPTIVE_THRESHOLD("Adaptive Threshold", "adaptive"),
}
