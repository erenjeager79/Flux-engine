package com.flux.engine

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * F8.2 security posture enforcement (P19 SS13, gate
 * N-09): the merged manifest must request exactly the
 * nine functionality-bound permissions — no broad storage
 * access, no package visibility, nothing unnecessary.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FluxSecurityPostureTest {

    private fun requestedPermissions(): Set<String> {

        val context = RuntimeEnvironment.getApplication()
        val info = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS
        )
        return info.requestedPermissions
            ?.toSet()
            ?: emptySet()
    }

    @Test
    fun exactlyTheNineBoundedPermissionsPlusAndroidxReceiver() {

        // androidx.core's library manifest merges in its
        // own signature-level DYNAMIC_RECEIVER_NOT_EXPORTED
        // permission (auto-granted, not user-facing). Any
        // other extra permission still fails this test.
        assertEquals(
            setOf(
                "android.permission.INTERNET",
                "android.permission.ACCESS_NETWORK_STATE",
                // Mobile data beside Wi-Fi, only if the user wants it.
                "android.permission.CHANGE_NETWORK_STATE",
                // The kind of the mobile network, for the speed log.
                "android.permission.READ_BASIC_PHONE_STATE",
                "android.permission.FOREGROUND_SERVICE",
                "android.permission" +
                    ".FOREGROUND_SERVICE_DATA_SYNC",
                "android.permission.POST_NOTIFICATIONS",
                "android.permission.RECEIVE_BOOT_COMPLETED",
                "android.permission.WAKE_LOCK",
                "com.flux.engine.passive" +
                    ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
            ),
            requestedPermissions()
        )
    }

    @Test
    fun noBroadStorageOrIntrusivePermissions() {

        val permissions = requestedPermissions()

        for (forbidden in listOf(
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.WRITE_EXTERNAL_STORAGE",
            "android.permission" +
                ".MANAGE_EXTERNAL_STORAGE",
            "android.permission.QUERY_ALL_PACKAGES",
            "android.permission.CAMERA",
            "android.permission.RECORD_AUDIO",
            "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.ACCESS_COARSE_LOCATION",
            "android.permission.READ_PHONE_STATE",
            "android.permission.READ_PHONE_NUMBERS"
        )) {
            assertFalse(
                "$forbidden must not be requested",
                forbidden in permissions
            )
        }
    }

    @Test
    fun modernSdkLevels() {

        val context = RuntimeEnvironment.getApplication()
        val info: ApplicationInfo =
            context.packageManager.getApplicationInfo(
                context.packageName, 0
            )

        assertEquals(29, info.minSdkVersion)
        assertEquals(34, info.targetSdkVersion)
        assertTrue(info.targetSdkVersion >= 29)
    }
}
