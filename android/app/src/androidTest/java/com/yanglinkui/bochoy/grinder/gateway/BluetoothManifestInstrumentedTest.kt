package com.yanglinkui.bochoy.grinder.gateway

import android.Manifest
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BluetoothManifestInstrumentedTest {
    @Test
    fun bluetoothScanDeclaresNeverForLocationBecauseTheGatewayDoesNotDeriveLocation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val packageInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()),
        )
        val permissions = packageInfo.requestedPermissions.orEmpty()
        val scanIndex = permissions.indexOf(Manifest.permission.BLUETOOTH_SCAN)
        assertTrue("BLUETOOTH_SCAN must be declared", scanIndex >= 0)

        val permissionFlags: IntArray = packageInfo.requestedPermissionsFlags ?: IntArray(0)
        val flags: Int = permissionFlags[scanIndex]
        assertTrue(
            "BLUETOOTH_SCAN must declare neverForLocation; actual flags=0x${Integer.toHexString(flags)}",
            (flags and PackageInfo.REQUESTED_PERMISSION_NEVER_FOR_LOCATION) == PackageInfo.REQUESTED_PERMISSION_NEVER_FOR_LOCATION,
        )
    }
}
