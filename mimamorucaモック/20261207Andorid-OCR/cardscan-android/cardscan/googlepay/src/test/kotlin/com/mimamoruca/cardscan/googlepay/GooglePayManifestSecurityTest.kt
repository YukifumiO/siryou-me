package com.mimamoruca.cardscan.googlepay

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GooglePayManifestSecurityTest {

    @Test
    fun mergedManifestDoesNotRequestInternetOrCameraPermission() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val packageInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS,
        )
        val permissions = packageInfo.requestedPermissions?.toList().orEmpty()
        assertFalse(
            ":cardscan:googlepay merged manifest must not contain INTERNET, found: $permissions",
            permissions.contains(Manifest.permission.INTERNET),
        )
        assertFalse(
            ":cardscan:googlepay merged manifest must not contain CAMERA, found: $permissions",
            permissions.contains(Manifest.permission.CAMERA),
        )
    }
}
