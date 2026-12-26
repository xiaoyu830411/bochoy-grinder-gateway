package com.yanglinkui.bochoy.grinder.gateway

import android.content.pm.PackageManager
import androidx.core.content.pm.PackageInfoCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppVersionInstrumentedTest {
    private fun installedPackageInfo() = InstrumentationRegistry.getInstrumentation().targetContext.let { context ->
        context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.PackageInfoFlags.of(0),
        )
    }

    @Test
    fun installedPackageVersionNameIdentifiesStableBuild() {
        assertEquals("1.0.0", installedPackageInfo().versionName)
    }

    @Test
    fun installedPackageVersionCodeRetainsBuildSequence() {
        assertEquals(2L, PackageInfoCompat.getLongVersionCode(installedPackageInfo()))
    }
}
