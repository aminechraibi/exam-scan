package com.example.examscan.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.examscan.data.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppMetadataRobolectricTest {

    @Test
    fun `reads app name and versionName from PackageManager`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val info = AppMetadata.read(context)
        assertTrue(info.appName.isNotBlank())
        assertEquals("1.3.0-debug", info.versionName)
        assertEquals(11L, info.versionCode)
    }

    @Test
    fun `disables android cloud backup in application flags`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val allowBackup = (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_ALLOW_BACKUP) != 0
        org.junit.Assert.assertFalse("FLAG_ALLOW_BACKUP must be disabled for exam privacy", allowBackup)
    }

    @Test
    fun `theme mode defaults to light for unknown or null values`() {
        assertEquals(ThemeMode.LIGHT, ThemeMode.fromStorage(null))
        assertEquals(ThemeMode.LIGHT, ThemeMode.fromStorage("unknown"))
        assertEquals(ThemeMode.DARK, ThemeMode.fromStorage("DARK"))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStorage("system"))
    }
}
