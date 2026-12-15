package com.mimamoruca.cardscan.sample

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mimamoruca.cardscan.core.CardScanConfig

class MainActivity : ComponentActivity() {

    private lateinit var viewModel: CardScanViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Security: Prevent screenshots and hide card data from Recents thumbnails.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        SampleDebug.onAppStart(applicationContext)

        val config = CardScanConfig()
        val scannerFactory = testScannerFactoryOverride ?: CardScannerFactory.createDefault(
            context = applicationContext,
            config = config,
        )

        viewModel = ViewModelProvider(
            this,
            CardScanViewModel.provideFactory(
                scannerFactory = scannerFactory,
                config = config,
            ),
        )[CardScanViewModel::class.java]

        val scanHost = ActivityCardScanHost(this)

        setContent {
            MaterialTheme {
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()

                val cameraPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission(),
                ) { granted ->
                    viewModel.onCameraPermissionResult(granted = granted, host = scanHost)
                }

                val hasCameraPermission = remember(this) {
                    {
                        ContextCompat.checkSelfPermission(
                            this,
                            Manifest.permission.CAMERA,
                        ) == PackageManager.PERMISSION_GRANTED
                    }
                }

                CardScanAppContent(
                    uiState = uiState,
                    onStartScan = {
                        viewModel.onStartScanClicked(
                            host = scanHost,
                            hasCameraPermission = hasCameraPermission,
                            requestCameraPermission = {
                                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                            },
                        )
                    },
                    onOpenManualEntry = { viewModel.openManualEntry() },
                    debugControls = {
                        SampleDebug.StartScreenControls(onModeChanged = viewModel::refreshAvailableScanner)
                    },
                    onConfirmationCardNumberChanged = viewModel::onConfirmationCardNumberChanged,
                    onConfirmationExpiryChanged = viewModel::onConfirmationExpiryChanged,
                    onConfirmationCardholderNameChanged = viewModel::onConfirmationCardholderNameChanged,
                    onConfirmationSecurityCodeChanged = viewModel::onConfirmationSecurityCodeChanged,
                    onConfirmationPhoneNumberChanged = viewModel::onConfirmationPhoneNumberChanged,
                    onConfirmCard = viewModel::onConfirmCardClicked,
                    onManualCardNumberChanged = viewModel::onManualCardNumberChanged,
                    onManualExpiryChanged = viewModel::onManualExpiryChanged,
                    onManualCardholderNameChanged = viewModel::onManualCardholderNameChanged,
                    onManualSecurityCodeChanged = viewModel::onManualSecurityCodeChanged,
                    onManualPhoneNumberChanged = viewModel::onManualPhoneNumberChanged,
                    onSubmitManualEntry = viewModel::onSubmitManualEntry,
                    onResetToStart = viewModel::onResetToStart,
                )
            }
        }
    }

    companion object {
        /**
         * Test-only hook for injecting fake [CardScannerFactory] in UI/instrumented tests.
         */
        @Volatile
        internal var testScannerFactoryOverride: CardScannerFactory? = null
    }
}
