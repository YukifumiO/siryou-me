package com.mimamoruca.cardscan.mlkit

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MlKitManifestAndFlagSecureTest {

    @Test
    fun mergedManifestDoesNotRequestInternetPermission() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val packageInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS,
        )
        val permissions = packageInfo.requestedPermissions?.toList().orEmpty()
        assertFalse(
            ":cardscan:mlkit merged manifest must not contain INTERNET, found: $permissions",
            permissions.contains(Manifest.permission.INTERNET),
        )
        assertTrue(
            ":cardscan:mlkit merged manifest should declare CAMERA permission",
            permissions.contains(Manifest.permission.CAMERA),
        )
    }

    @Test
    fun mlKitScanActivitySetsFlagSecure() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val intent = Intent(context, MlKitScanActivity::class.java)
        ActivityScenario.launch<MlKitScanActivity>(intent).use { scenario ->
            scenario.onActivity { activity ->
                val flags = activity.window.attributes.flags
                assertTrue(
                    "MlKitScanActivity must have FLAG_SECURE enabled",
                    (flags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
                )
            }
        }
    }
}
