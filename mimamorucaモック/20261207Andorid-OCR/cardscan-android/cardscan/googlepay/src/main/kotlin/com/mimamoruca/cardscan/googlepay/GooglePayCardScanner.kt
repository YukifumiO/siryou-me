package com.mimamoruca.cardscan.googlepay

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.IntentSender
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.wallet.PaymentCardRecognitionIntentRequest
import com.google.android.gms.wallet.PaymentCardRecognitionResult
import com.google.android.gms.wallet.PaymentsClient
import com.google.android.gms.wallet.Wallet
import com.google.android.gms.wallet.WalletConstants
import com.mimamoruca.cardscan.core.CardBrandDetector
import com.mimamoruca.cardscan.core.CardScanConfig
import com.mimamoruca.cardscan.core.CardScanError
import com.mimamoruca.cardscan.core.CardScanHost
import com.mimamoruca.cardscan.core.CardScanResult
import com.mimamoruca.cardscan.core.CardScanner
import com.mimamoruca.cardscan.core.CardScannerMethod
import com.mimamoruca.cardscan.core.ExpiryDate
import com.mimamoruca.cardscan.core.GooglePayEnvironment
import com.mimamoruca.cardscan.core.LuhnValidator
import com.mimamoruca.cardscan.core.ScannedCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.coroutines.resume

internal interface GooglePayAvailabilityChecker {
    suspend fun isAvailable(): Boolean
}

internal interface PaymentCardRecognitionIntentRequester {
    suspend fun requestPendingIntent(): PendingIntent?
}

internal class PlayServicesWalletClientProvider(
    private val context: Context,
    private val config: CardScanConfig,
) : PaymentCardRecognitionIntentRequester {

    private val paymentsClient: PaymentsClient by lazy {
        val env = when (config.googlePayEnvironment) {
            GooglePayEnvironment.PRODUCTION -> WalletConstants.ENVIRONMENT_PRODUCTION
            GooglePayEnvironment.TEST -> WalletConstants.ENVIRONMENT_TEST
        }
        val options = Wallet.WalletOptions.Builder()
            .setEnvironment(env)
            .build()
        Wallet.getPaymentsClient(context, options)
    }

    override suspend fun requestPendingIntent(): PendingIntent? {
        return try {
            val request = PaymentCardRecognitionIntentRequest.getDefaultInstance()
            val response = paymentsClient.getPaymentCardRecognitionIntent(request).await()
            GooglePayDebugLog.d { "getPaymentCardRecognitionIntent OK (env=${config.googlePayEnvironment})" }
            response.paymentCardRecognitionPendingIntent
        } catch (error: Exception) {
            GooglePayDebugLog.w(error) {
                "getPaymentCardRecognitionIntent FAILED (env=${config.googlePayEnvironment}): " +
                    "${error.javaClass.simpleName}: ${error.message}"
            }
            null
        }
    }
}

internal class PlayServicesGooglePayAvailabilityChecker(
    private val context: Context,
    private val intentRequester: PaymentCardRecognitionIntentRequester,
) : GooglePayAvailabilityChecker {

    override suspend fun isAvailable(): Boolean {
        val playServicesStatus = try {
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context)
        } catch (error: Exception) {
            GooglePayDebugLog.w(error) { "isGooglePlayServicesAvailable threw ${error.javaClass.simpleName}" }
            return false
        }
        GooglePayDebugLog.d {
            "Play services status=$playServicesStatus (${ConnectionResult(playServicesStatus)}) " +
                "apkVersion=${GoogleApiAvailability.getInstance().getApkVersion(context)}"
        }
        if (playServicesStatus != ConnectionResult.SUCCESS) {
            return false
        }
        val available = intentRequester.requestPendingIntent() != null
        GooglePayDebugLog.d { "Payment Card Recognition available=$available" }
        return available
    }
}

internal object PaymentCardResultMapper {
    fun map(
        pan: String?,
        expirationMonth: Int?,
        expirationYear: Int?,
        config: CardScanConfig = CardScanConfig(),
    ): ScannedCard? {
        val digits = pan?.filter { it in '0'..'9' } ?: return null
        if (digits.length !in config.minCardNumberLength..config.maxCardNumberLength) {
            return null
        }
        if (!LuhnValidator.isValid(digits)) {
            return null
        }

        val expiryDate = if (expirationMonth != null && expirationYear != null) {
            val normalizedYear = if (expirationYear in 0..99) 2000 + expirationYear else expirationYear
            if (expirationMonth in 1..12 && normalizedYear in 2000..2099) {
                ExpiryDate(month = expirationMonth, year = normalizedYear)
            } else {
                null
            }
        } else {
            null
        }

        return ScannedCard(
            number = digits,
            expiryDate = expiryDate,
            brand = CardBrandDetector.detect(digits),
        )
    }

    fun fromPlayServicesResult(
        result: PaymentCardRecognitionResult,
        config: CardScanConfig = CardScanConfig(),
    ): ScannedCard? {
        val exp = result.creditCardExpirationDate
        return map(
            pan = result.pan,
            expirationMonth = exp?.month,
            expirationYear = exp?.year,
            config = config,
        )
    }
}

internal class GooglePayCardScanner(
    private val config: CardScanConfig,
    private val availabilityChecker: GooglePayAvailabilityChecker,
    private val intentRequester: PaymentCardRecognitionIntentRequester,
) : CardScanner {

    override val method: CardScannerMethod = CardScannerMethod.GOOGLE_PAY

    // Payment Card Recognition API runs inside Google Play services; app does not request CAMERA.
    override val requiresCameraPermission: Boolean = false

    override suspend fun isAvailable(): Boolean {
        return try {
            availabilityChecker.isAvailable()
        } catch (_: Exception) {
            false
        }
    }

    override suspend fun scan(host: CardScanHost): CardScanResult {
        val activity = host.platformHost as? ComponentActivity
            ?: return CardScanResult.Error(CardScanError.INVALID_HOST)

        val pendingIntent = intentRequester.requestPendingIntent()
            ?: return CardScanResult.Error(CardScanError.API_UNAVAILABLE)

        return withContext(Dispatchers.Main.immediate) {
            launchRecognitionIntent(activity, pendingIntent)
        }
    }

    private suspend fun launchRecognitionIntent(
        activity: ComponentActivity,
        pendingIntent: PendingIntent,
    ): CardScanResult = suspendCancellableCoroutine { continuation ->
        val key = "google_pay_card_scan_${UUID.randomUUID()}"
        var launcher: androidx.activity.result.ActivityResultLauncher<IntentSenderRequest>? = null
        launcher = activity.activityResultRegistry.register(
            key,
            ActivityResultContracts.StartIntentSenderForResult(),
        ) { activityResult ->
            launcher?.unregister()
            GooglePayDebugLog.d { "recognition activity resultCode=${activityResult.resultCode}" }
            val scanResult = when (activityResult.resultCode) {
                Activity.RESULT_OK -> {
                    val data = activityResult.data
                    val recognitionResult = data?.let { PaymentCardRecognitionResult.getFromIntent(it) }
                    val scannedCard = recognitionResult?.let {
                        PaymentCardResultMapper.fromPlayServicesResult(it, config)
                    }
                    GooglePayDebugLog.d {
                        "recognition result: hasResult=${recognitionResult != null} accepted=${scannedCard != null} " +
                            "hasExpiry=${scannedCard?.expiryDate != null}"
                    }
                    if (scannedCard != null) {
                        CardScanResult.Success(scannedCard)
                    } else {
                        CardScanResult.Error(CardScanError.SCAN_FAILED)
                    }
                }
                Activity.RESULT_CANCELED -> CardScanResult.Cancelled
                else -> CardScanResult.Error(CardScanError.SCAN_FAILED)
            }
            if (continuation.isActive) {
                continuation.resume(scanResult)
            }
        }

        continuation.invokeOnCancellation {
            launcher?.unregister()
        }

        try {
            val request = IntentSenderRequest.Builder(pendingIntent.intentSender).build()
            launcher.launch(request)
        } catch (error: IntentSender.SendIntentException) {
            GooglePayDebugLog.w(error) { "launch FAILED: SendIntentException" }
            launcher.unregister()
            if (continuation.isActive) {
                continuation.resume(CardScanResult.Error(CardScanError.SCAN_FAILED))
            }
        } catch (error: Exception) {
            GooglePayDebugLog.w(error) { "launch FAILED: ${error.javaClass.simpleName}" }
            launcher.unregister()
            if (continuation.isActive) {
                continuation.resume(CardScanResult.Error(CardScanError.SCAN_FAILED))
            }
        }
    }
}
