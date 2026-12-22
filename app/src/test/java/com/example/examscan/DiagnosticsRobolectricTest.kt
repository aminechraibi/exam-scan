package com.example.examscan.diagnostics

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DiagnosticsRobolectricTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        Diagnostics.initialize(app)
        Diagnostics.clear()
        Diagnostics.setEnabled(false)
        DiagnosticCategory.entries.forEach { Diagnostics.setCategoryEnabled(it, true) }
    }

    @After
    fun tearDown() {
        Diagnostics.clear()
        Diagnostics.setEnabled(false)
    }

    @Test
    fun `disabled diagnostics do not store logs`() {
        Diagnostics.log(DiagnosticCategory.RUNTIME, "ignored_event")
        assertTrue(Diagnostics.logSize() == 0L)
    }

    @Test
    fun `sanitizes uris paths and secret patterns`() {
        Diagnostics.setEnabled(true)
        Diagnostics.log(
            DiagnosticCategory.STORAGE,
            "write_failed",
            mapOf(
                "uri" to "content://private/exam/1",
                "path" to "/data/user/0/secret.jpg",
                "raw" to "token=supersecret123 AIzaSyABCDEF12345678901234567890"
            ),
            IllegalStateException("failed at /data/user/0/secret.jpg")
        )
        val report = Diagnostics.readFormattedReport()
        assertTrue(report.contains("write_failed"))
        assertFalse(report.contains("content://private"))
        assertFalse(report.contains("/data/user/0"))
        assertFalse(report.contains("supersecret123"))
        assertFalse(report.contains("AIzaSyABCDEF"))
    }

    @Test
    fun `deduplicates recurring errors with counter and timestamps`() {
        Diagnostics.setEnabled(true)
        repeat(4) {
            Diagnostics.log(
                DiagnosticCategory.STORAGE,
                "repeat_error",
                error = IllegalStateException("same failure")
            )
        }
        val report = Diagnostics.readFormattedReport()
        assertTrue(report.contains("x4"))
        assertTrue(report.contains("first="))
        assertTrue(report.contains("last="))
    }

    @Test
    fun `enforces strict 500 KB maximum log size`() {
        Diagnostics.setEnabled(true)
        repeat(1500) { i ->
            Diagnostics.log(
                DiagnosticCategory.RUNTIME,
                "bulk_event_$i",
                mapOf("payload" to "x".repeat(200))
            )
        }
        assertTrue("Expected log size <= ${Diagnostics.MAX_BYTES} but was ${Diagnostics.logSize()}",
            Diagnostics.logSize() <= Diagnostics.MAX_BYTES)
    }
}
