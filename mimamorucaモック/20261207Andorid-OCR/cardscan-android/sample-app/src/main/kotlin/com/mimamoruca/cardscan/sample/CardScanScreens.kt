package com.mimamoruca.cardscan.sample

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.material3.LocalTextStyle
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mimamoruca.cardscan.core.CardBrand
import com.mimamoruca.cardscan.core.CardBrandDetector
import com.mimamoruca.cardscan.core.CardInputValidator
import com.mimamoruca.cardscan.core.CardScannerMethod

object SampleTestTags {
    const val START_SCAN_BUTTON = "start_scan_button"
    const val START_MANUAL_BUTTON = "start_manual_button"
    const val CONFIRM_NUMBER_INPUT = "confirm_number_input"
    const val CONFIRM_BRAND = "confirm_brand"
    const val CONFIRM_EXPIRY_INPUT = "confirm_expiry_input"
    const val CONFIRM_EXPIRY_PROMPT = "confirm_expiry_prompt"
    const val CONFIRM_NAME_INPUT = "confirm_name_input"
    const val CONFIRM_NAME_PROMPT = "confirm_name_prompt"
    const val CONFIRM_SECURITY_CODE_INPUT = "confirm_security_code_input"
    const val CONFIRM_PHONE_INPUT = "confirm_phone_input"
    const val CONFIRM_SUBMIT_BUTTON = "confirm_submit_button"
    const val CONFIRM_RESCAN_BUTTON = "confirm_rescan_button"
    const val MANUAL_BANNER = "manual_banner"
    const val MANUAL_NUMBER_INPUT = "manual_number_input"
    const val MANUAL_EXPIRY_INPUT = "manual_expiry_input"
    const val MANUAL_NAME_INPUT = "manual_name_input"
    const val MANUAL_SECURITY_CODE_INPUT = "manual_security_code_input"
    const val MANUAL_PHONE_INPUT = "manual_phone_input"
    const val MANUAL_SUBMIT_BUTTON = "manual_submit_button"
    const val MANUAL_BACK_BUTTON = "manual_back_button"
    const val COMPLETED_MASKED_NUMBER = "completed_masked_number"
    const val COMPLETED_CARDHOLDER_NAME = "completed_cardholder_name"
    const val COMPLETED_PHONE_NUMBER = "completed_phone_number"
    const val COMPLETED_RESET_BUTTON = "completed_reset_button"
}

@Composable
fun CardScanAppContent(
    uiState: CardScanUiState,
    onStartScan: () -> Unit,
    onOpenManualEntry: () -> Unit,
    onConfirmationCardNumberChanged: (String) -> Unit,
    onConfirmationExpiryChanged: (String) -> Unit,
    onConfirmationCardholderNameChanged: (String) -> Unit,
    onConfirmationSecurityCodeChanged: (String) -> Unit,
    onConfirmationPhoneNumberChanged: (String) -> Unit,
    onConfirmCard: () -> Unit,
    onManualCardNumberChanged: (String) -> Unit,
    onManualExpiryChanged: (String) -> Unit,
    onManualCardholderNameChanged: (String) -> Unit,
    onManualSecurityCodeChanged: (String) -> Unit,
    onManualPhoneNumberChanged: (String) -> Unit,
    onSubmitManualEntry: () -> Unit,
    onResetToStart: () -> Unit,
    debugControls: @Composable () -> Unit = {},
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        when (uiState.screen) {
            AppScreen.START -> StartScreen(
                uiState = uiState,
                onStartScan = onStartScan,
                onOpenManualEntry = onOpenManualEntry,
                debugControls = debugControls,
            )
            AppScreen.CONFIRMATION -> ConfirmationScreen(
                uiState = uiState,
                onCardNumberChanged = onConfirmationCardNumberChanged,
                onExpiryChanged = onConfirmationExpiryChanged,
                onCardholderNameChanged = onConfirmationCardholderNameChanged,
                onSecurityCodeChanged = onConfirmationSecurityCodeChanged,
                onPhoneNumberChanged = onConfirmationPhoneNumberChanged,
                onConfirm = onConfirmCard,
                onRescan = onResetToStart,
                onOpenManualEntry = onOpenManualEntry,
            )
            AppScreen.MANUAL_ENTRY -> ManualEntryScreen(
                uiState = uiState,
                onCardNumberChanged = onManualCardNumberChanged,
                onExpiryChanged = onManualExpiryChanged,
                onCardholderNameChanged = onManualCardholderNameChanged,
                onSecurityCodeChanged = onManualSecurityCodeChanged,
                onPhoneNumberChanged = onManualPhoneNumberChanged,
                onSubmit = onSubmitManualEntry,
                onBack = onResetToStart,
            )
            AppScreen.COMPLETED -> CompletedScreen(
                uiState = uiState,
                onReset = onResetToStart,
            )
        }
    }
}

@Composable
private fun StartScreen(
    uiState: CardScanUiState,
    onStartScan: () -> Unit,
    onOpenManualEntry: () -> Unit,
    debugControls: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Text(
            text = "カードの読み取り",
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold,
        )

        Text(
            text = "クレジットカードをカメラで読み取り、確認画面で名義人・セキュリティコード・電話番号を入力します。\n決済やサーバー送信は行いません。",
            fontSize = 16.sp,
            lineHeight = 24.sp,
        )

        val methodLabel = when (uiState.selectedMethod) {
            CardScannerMethod.GOOGLE_PAY -> "Google Pay Payment Card Recognition API"
            CardScannerMethod.ML_KIT -> "ML Kit（端末内モデル）＋ CameraX"
            CardScannerMethod.MANUAL_ENTRY -> "手入力（カメラ利用不可）"
            null -> "確認中..."
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color(0xFFF3F4F6)),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "現在の読み取り方式",
                    fontSize = 14.sp,
                    color = Color(0xFF4B5563),
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = methodLabel,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        // Debug builds only: 自動 / Google だけ / ML Kit だけ
        debugControls()

        uiState.statusMessage?.let { msg ->
            Text(
                text = msg,
                color = MaterialTheme.colorScheme.primary,
                fontSize = 15.sp,
            )
        }

        if (uiState.isScanning) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CircularProgressIndicator()
                Spacer(modifier = Modifier.height(8.dp))
                Text("読み取り画面を開いています...")
            }
        }

        Button(
            onClick = onStartScan,
            enabled = !uiState.isScanning,
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .testTag(SampleTestTags.START_SCAN_BUTTON)
                .semantics { contentDescription = "カメラでカードを読み取る" },
        ) {
            Text(
                text = "カメラでカードを読み取る",
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }

        OutlinedButton(
            onClick = onOpenManualEntry,
            enabled = !uiState.isScanning,
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .testTag(SampleTestTags.START_MANUAL_BUTTON)
                .semantics { contentDescription = "手で入力する" },
        ) {
            Text(
                text = "手で入力する",
                fontSize = 18.sp,
            )
        }

        Text(
            text = "番号の記載がないカードや裏面に番号があるカードは、「手で入力する」もご利用いただけます。",
            fontSize = 14.sp,
            color = Color(0xFF4B5563),
            lineHeight = 20.sp,
        )
    }
}

@Composable
private fun ConfirmationScreen(
    uiState: CardScanUiState,
    onCardNumberChanged: (String) -> Unit,
    onExpiryChanged: (String) -> Unit,
    onCardholderNameChanged: (String) -> Unit,
    onSecurityCodeChanged: (String) -> Unit,
    onPhoneNumberChanged: (String) -> Unit,
    onConfirm: () -> Unit,
    onRescan: () -> Unit,
    onOpenManualEntry: () -> Unit,
) {
    val card = uiState.scannedCard
    val brand = card?.brand ?: CardBrand.UNKNOWN
    val cvcRange = CardInputValidator.expectedSecurityCodeLengthRange(brand)
    val cvcLengthHint = if (cvcRange.first == cvcRange.last) "${cvcRange.first}桁" else "${cvcRange.first}〜${cvcRange.last}桁"

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = "読み取り結果の確認・入力",
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold,
        )

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color(0xFFF3F4F6)),
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "ブランド",
                    fontSize = 14.sp,
                    color = Color(0xFF4B5563),
                )
                Text(
                    text = brand.displayName,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.testTag(SampleTestTags.CONFIRM_BRAND),
                )
            }
        }

        // The number is shown in full so a misread digit can be corrected.
        // FLAG_SECURE (MainActivity) keeps it out of screenshots; copy/paste is disabled.
        Text(
            text = "カード番号を、カードと見比べてください。違っていたら、ここで直せます。",
            fontSize = 15.sp,
            color = Color(0xFF374151),
        )
        CompositionLocalProvider(LocalTextToolbar provides NoCopyTextToolbar) {
            OutlinedTextField(
                value = uiState.cardNumberInput,
                onValueChange = onCardNumberChanged,
                label = { Text("カード番号 ※必須") },
                singleLine = true,
                isError = uiState.cardNumberError != null,
                supportingText = {
                    Text(uiState.cardNumberError ?: "読み取った番号です。数字だけを入力・修正してください")
                },
                textStyle = LocalTextStyle.current.copy(fontSize = 22.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp),
                visualTransformation = CardNumberVisualTransformation,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(SampleTestTags.CONFIRM_NUMBER_INPUT),
            )
        }

        if (uiState.expiryRequiresInput) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(SampleTestTags.CONFIRM_EXPIRY_PROMPT),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFFEF3C7)),
            ) {
                Text(
                    text = "有効期限が読み取れませんでした。有効期限（MM/YY）を入力してください。",
                    color = Color(0xFF78350F),
                    fontSize = 15.sp,
                    modifier = Modifier.padding(14.dp),
                )
            }
        }

        OutlinedTextField(
            value = uiState.expiryInput,
            onValueChange = onExpiryChanged,
            label = { Text("有効期限（MM/YY）※必須") },
            placeholder = { Text("例: 12/28") },
            singleLine = true,
            isError = uiState.expiryError != null,
            supportingText = {
                if (uiState.expiryError != null) {
                    Text(uiState.expiryError)
                } else {
                    Text("必要に応じて有効期限を修正できます")
                }
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(SampleTestTags.CONFIRM_EXPIRY_INPUT),
        )

        if (uiState.cardholderNameRequiresInput) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(SampleTestTags.CONFIRM_NAME_PROMPT),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFFEF3C7)),
            ) {
                Text(
                    text = "カード名義人が未入力です。カード表面のローマ字名義を入力してください。",
                    color = Color(0xFF78350F),
                    fontSize = 15.sp,
                    modifier = Modifier.padding(14.dp),
                )
            }
        }

        OutlinedTextField(
            value = uiState.cardholderNameInput,
            onValueChange = onCardholderNameChanged,
            label = { Text("カード名義人（ローマ字）※必須") },
            placeholder = { Text("例: TARO YAMADA") },
            singleLine = true,
            isError = uiState.cardholderNameError != null,
            supportingText = {
                if (uiState.cardholderNameError != null) {
                    Text(uiState.cardholderNameError)
                } else {
                    Text("半角英字（大文字）で入力・修正してください")
                }
            },
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Characters,
                keyboardType = KeyboardType.Ascii,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(SampleTestTags.CONFIRM_NAME_INPUT),
        )

        OutlinedTextField(
            value = uiState.securityCodeInput,
            onValueChange = onSecurityCodeChanged,
            label = { Text("セキュリティコード（$cvcLengthHint）※必須") },
            placeholder = { Text(if (brand == CardBrand.AMEX) "例: 1234" else "例: 123") },
            singleLine = true,
            isError = uiState.securityCodeError != null,
            visualTransformation = PasswordVisualTransformation(),
            supportingText = {
                if (uiState.securityCodeError != null) {
                    Text(uiState.securityCodeError)
                } else {
                    Text("セキュリティコードはカメラでは読み取りません。カード裏面（Amexは表面）の${cvcLengthHint}を手入力してください")
                }
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(SampleTestTags.CONFIRM_SECURITY_CODE_INPUT),
        )

        OutlinedTextField(
            value = uiState.phoneNumberInput,
            onValueChange = onPhoneNumberChanged,
            label = { Text("電話番号 ※必須") },
            placeholder = { Text("例: 090-1234-5678") },
            singleLine = true,
            isError = uiState.phoneNumberError != null,
            supportingText = {
                if (uiState.phoneNumberError != null) {
                    Text(uiState.phoneNumberError)
                } else {
                    Text("本人認証（3Dセキュア）等に使う携帯・固定電話番号を入力してください")
                }
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(SampleTestTags.CONFIRM_PHONE_INPUT),
        )

        Button(
            onClick = onConfirm,
            enabled = uiState.canConfirm,
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .testTag(SampleTestTags.CONFIRM_SUBMIT_BUTTON),
        ) {
            Text(
                text = "この内容で確定する",
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }

        OutlinedButton(
            onClick = onRescan,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .testTag(SampleTestTags.CONFIRM_RESCAN_BUTTON),
        ) {
            Text("もう一度読み取る", fontSize = 16.sp)
        }

        OutlinedButton(
            onClick = onOpenManualEntry,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
        ) {
            Text("手で入力し直す", fontSize = 16.sp)
        }
    }
}

@Composable
private fun ManualEntryScreen(
    uiState: CardScanUiState,
    onCardNumberChanged: (String) -> Unit,
    onExpiryChanged: (String) -> Unit,
    onCardholderNameChanged: (String) -> Unit,
    onSecurityCodeChanged: (String) -> Unit,
    onPhoneNumberChanged: (String) -> Unit,
    onSubmit: () -> Unit,
    onBack: () -> Unit,
) {
    val detectedBrand = CardBrandDetector.detect(uiState.manualCardNumberInput)
    val cvcRange = CardInputValidator.expectedSecurityCodeLengthRange(detectedBrand)
    val cvcLengthHint = if (cvcRange.first == cvcRange.last) "${cvcRange.first}桁" else "${cvcRange.first}〜${cvcRange.last}桁"

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = "カード情報の手入力",
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold,
        )

        uiState.manualEntryBanner?.let { banner ->
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(SampleTestTags.MANUAL_BANNER),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFFEF3C7)),
            ) {
                Text(
                    text = banner,
                    color = Color(0xFF78350F),
                    fontSize = 15.sp,
                    modifier = Modifier.padding(14.dp),
                )
            }
        }

        OutlinedTextField(
            value = uiState.manualCardNumberInput,
            onValueChange = onCardNumberChanged,
            label = { Text("カード番号（数字のみ）※必須") },
            placeholder = { Text("13〜19桁の数字") },
            singleLine = true,
            isError = uiState.manualNumberError != null,
            supportingText = {
                if (uiState.manualNumberError != null) {
                    Text(uiState.manualNumberError)
                } else if (uiState.manualCardNumberInput.isNotEmpty()) {
                    Text("判定ブランド: ${detectedBrand.displayName}")
                }
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(SampleTestTags.MANUAL_NUMBER_INPUT),
        )

        OutlinedTextField(
            value = uiState.manualExpiryInput,
            onValueChange = onExpiryChanged,
            label = { Text("有効期限（MM/YY）※必須") },
            placeholder = { Text("例: 12/28") },
            singleLine = true,
            isError = uiState.manualExpiryError != null,
            supportingText = {
                uiState.manualExpiryError?.let { Text(it) }
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(SampleTestTags.MANUAL_EXPIRY_INPUT),
        )

        OutlinedTextField(
            value = uiState.manualCardholderNameInput,
            onValueChange = onCardholderNameChanged,
            label = { Text("カード名義人（ローマ字）※必須") },
            placeholder = { Text("例: TARO YAMADA") },
            singleLine = true,
            isError = uiState.manualCardholderNameError != null,
            supportingText = {
                if (uiState.manualCardholderNameError != null) {
                    Text(uiState.manualCardholderNameError)
                } else {
                    Text("半角英字（大文字）で入力してください")
                }
            },
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Characters,
                keyboardType = KeyboardType.Ascii,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(SampleTestTags.MANUAL_NAME_INPUT),
        )

        OutlinedTextField(
            value = uiState.manualSecurityCodeInput,
            onValueChange = onSecurityCodeChanged,
            label = { Text("セキュリティコード（$cvcLengthHint）※必須") },
            placeholder = { Text(if (detectedBrand == CardBrand.AMEX) "例: 1234" else "例: 123") },
            singleLine = true,
            isError = uiState.manualSecurityCodeError != null,
            visualTransformation = PasswordVisualTransformation(),
            supportingText = {
                uiState.manualSecurityCodeError?.let { Text(it) }
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(SampleTestTags.MANUAL_SECURITY_CODE_INPUT),
        )

        OutlinedTextField(
            value = uiState.manualPhoneNumberInput,
            onValueChange = onPhoneNumberChanged,
            label = { Text("電話番号 ※必須") },
            placeholder = { Text("例: 090-1234-5678") },
            singleLine = true,
            isError = uiState.manualPhoneNumberError != null,
            supportingText = {
                uiState.manualPhoneNumberError?.let { Text(it) }
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(SampleTestTags.MANUAL_PHONE_INPUT),
        )

        Button(
            onClick = onSubmit,
            enabled = uiState.canSubmitManualEntry,
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .testTag(SampleTestTags.MANUAL_SUBMIT_BUTTON),
        ) {
            Text(
                text = "確認画面へ進む",
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }

        OutlinedButton(
            onClick = onBack,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .testTag(SampleTestTags.MANUAL_BACK_BUTTON),
        ) {
            Text("戻る", fontSize = 16.sp)
        }
    }
}

@Composable
private fun CompletedScreen(
    uiState: CardScanUiState,
    onReset: () -> Unit,
) {
    val card = uiState.scannedCard
    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Text(
            text = "確認が完了しました",
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold,
        )

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color(0xFFECFDF5)),
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("ブランド: ${card?.brand?.displayName ?: CardBrand.UNKNOWN.displayName}", fontSize = 18.sp)
                Text(
                    text = "カード番号: ${card?.maskedNumber.orEmpty()}",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.testTag(SampleTestTags.COMPLETED_MASKED_NUMBER),
                )
                Text(
                    text = "有効期限: ${card?.expiryDate?.toFormattedMmYy().orEmpty()}",
                    fontSize = 18.sp,
                )
                Text(
                    text = "カード名義人: ${card?.cardholderName.orEmpty()}",
                    fontSize = 18.sp,
                    modifier = Modifier.testTag(SampleTestTags.COMPLETED_CARDHOLDER_NAME),
                )
                Text(
                    text = "セキュリティコード: 入力済み（非表示）",
                    fontSize = 18.sp,
                )
                Text(
                    text = "電話番号: ${uiState.completedMaskedPhoneNumber}",
                    fontSize = 18.sp,
                    modifier = Modifier.testTag(SampleTestTags.COMPLETED_PHONE_NUMBER),
                )
            }
        }

        Text(
            text = "※ このアプリは技術検証用のサンプルのため、決済・トークン化・サーバー送信・端末保存は行いません。",
            fontSize = 14.sp,
            color = Color(0xFF4B5563),
            lineHeight = 20.sp,
        )

        Button(
            onClick = onReset,
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .testTag(SampleTestTags.COMPLETED_RESET_BUTTON),
        ) {
            Text("最初の画面に戻る（情報を消去）", fontSize = 18.sp)
        }
    }
}
