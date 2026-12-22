package com.example.examscan.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackupManagerRobolectricTest {

    @Test
    fun `serialize and parse round trip preserves settings and exams`() {
        val settings = AppSettings(
            themeMode = ThemeMode.DARK,
            defaultPagesPerPaper = 4,
            defaultImageFilter = "GRAYSCALE"
        )
        val exams = listOf(
            BackupExam(
                name = "Algorithms Midterm",
                examDate = "2026-12-20",
                pagesPerPaper = 4,
                createdAt = 1_700_000_000_000L,
                papers = listOf(
                    BackupPaper(
                        paperNumber = 1,
                        createdAt = 1_700_000_001_000L,
                        updatedAt = 1_700_000_002_000L,
                        pages = listOf(
                            BackupPage(pageNumber = 1, createdAt = 1_700_000_001_500L),
                            BackupPage(pageNumber = 2, createdAt = 1_700_000_001_800L)
                        )
                    )
                )
            )
        )

        val json = BackupManager.serialize(settings, exams)
        assertFalse(json.contains("password", ignoreCase = true))
        assertFalse(json.contains("api_key", ignoreCase = true))

        val parsed = BackupManager.parseAndValidate(json)
        assertEquals(BackupManager.SCHEMA_VERSION, parsed.schemaVersion)
        assertEquals(ThemeMode.DARK, parsed.settings.themeMode)
        assertEquals(4, parsed.settings.defaultPagesPerPaper)
        assertEquals("GRAYSCALE", parsed.settings.defaultImageFilter)
        assertEquals(1, parsed.exams.size)
        assertEquals("Algorithms Midterm", parsed.exams[0].name)
        assertEquals("2026-12-20", parsed.exams[0].examDate)
        assertEquals(2, parsed.exams[0].papers[0].pages.size)
    }

    @Test
    fun `rejects invalid json and unsupported schema`() {
        assertThrows(IllegalArgumentException::class.java) {
            BackupManager.parseAndValidate("{not valid json")
        }
        assertThrows(IllegalArgumentException::class.java) {
            BackupManager.parseAndValidate(
                """{"schemaVersion":99,"settings":{"themeMode":"LIGHT","defaultPagesPerPaper":2,"defaultImageFilter":"ORIGINAL"},"exams":[]}"""
            )
        }
    }

    @Test
    fun `rejects credential fields inside backup`() {
        val withSecret = """
            {
              "schemaVersion": 1,
              "settings": {
                "themeMode": "LIGHT",
                "defaultPagesPerPaper": 2,
                "defaultImageFilter": "ORIGINAL",
                "api_key": "should-be-rejected"
              },
              "exams": []
            }
        """.trimIndent()
        assertThrows(IllegalArgumentException::class.java) {
            BackupManager.parseAndValidate(withSecret)
        }
    }

    @Test
    fun `rejects invalid exam date and out of range page count`() {
        val badDate = """
            {
              "schemaVersion": 1,
              "settings": {"themeMode":"LIGHT","defaultPagesPerPaper":2,"defaultImageFilter":"ORIGINAL"},
              "exams": [{"name":"Math","examDate":"12/20/2026","pagesPerPaper":2,"createdAt":100,"papers":[]}]
            }
        """.trimIndent()
        assertThrows(IllegalArgumentException::class.java) {
            BackupManager.parseAndValidate(badDate)
        }

        val badPages = """
            {
              "schemaVersion": 1,
              "settings": {"themeMode":"LIGHT","defaultPagesPerPaper":2,"defaultImageFilter":"ORIGINAL"},
              "exams": [{"name":"Math","examDate":"2026-12-20","pagesPerPaper":99,"createdAt":100,"papers":[]}]
            }
        """.trimIndent()
        assertThrows(IllegalArgumentException::class.java) {
            BackupManager.parseAndValidate(badPages)
        }
    }
}
