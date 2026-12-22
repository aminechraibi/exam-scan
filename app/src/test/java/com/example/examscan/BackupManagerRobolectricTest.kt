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

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun `full portable ZIP backup and restore round trip preserves images edits and settings`() = kotlinx.coroutines.runBlocking {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = androidx.room.Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val settingsRepo = SettingsRepository(ctx)
            settingsRepo.setThemeMode(ThemeMode.DARK)
            settingsRepo.setDefaultPagesPerPaper(3)
            settingsRepo.setDefaultImageFilter("HIGH_CONTRAST")

            val repo = ExamRepository(ctx, db.examDao(), db.paperDao(), db.pageDao(), db)
            val inputFile = java.io.File(ctx.cacheDir, "zip_test_src.jpg")
            val bm = android.graphics.Bitmap.createBitmap(120, 160, android.graphics.Bitmap.Config.ARGB_8888).apply {
                eraseColor(android.graphics.Color.rgb(40, 80, 160))
            }
            inputFile.outputStream().use { bm.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, it) }
            bm.recycle()

            val examId = repo.createExam("Physics Final", "2026-12-22", 3)
            val paperId = repo.addSinglePaper(examId, listOf(android.net.Uri.fromFile(inputFile)))
            val page = db.pageDao().getForPaper(paperId).single()
            repo.renamePaper(paperId, "Jane Doe")
            repo.applyPageEdits(
                page.id,
                PageEditParams(rotation = 90, filter = "GRAYSCALE", contrast = 1.25f, brightness = 8f, cropLeft = 0.05f)
            )
            val editedPage = db.pageDao().get(page.id)!!
            val origBytes = java.io.File(editedPage.originalPath).readBytes()
            val labeledBytes = java.io.File(editedPage.labeledPath).readBytes()

            val manager = BackupManager(ctx, db, settingsRepo)
            val zipFile = java.io.File(ctx.cacheDir, "portable_backup.zip")
            manager.exportFullZipToUri(android.net.Uri.fromFile(zipFile))
            assertTrue(zipFile.isFile && zipFile.length() > 100L)

            // Wipe DB & scan files, reset settings
            repo.clearAllData()
            settingsRepo.setThemeMode(ThemeMode.LIGHT)
            settingsRepo.setDefaultPagesPerPaper(2)
            assertTrue(db.examDao().getAll().isEmpty())

            // Restore from ZIP via auto-detect
            val summary = manager.importAutoFromUri(android.net.Uri.fromFile(zipFile))
            assertEquals(1, summary.examsRestored)
            assertEquals(1, summary.papersRestored)
            assertEquals(1, summary.pagesMetadataRestored)
            assertEquals(2, summary.imagesRestored)

            val restoredExam = db.examDao().getAll().single()
            assertEquals("Physics Final", restoredExam.name)
            val restoredPaper = db.paperDao().getForExam(restoredExam.id).single()
            assertEquals("Jane Doe", restoredPaper.paper.displayName)
            val restoredPage = restoredPaper.pages.single()
            assertEquals(90, restoredPage.editRotation)
            assertEquals("GRAYSCALE", restoredPage.editFilter)
            assertEquals(1.25f, restoredPage.editContrast, 0.01f)
            assertEquals(8f, restoredPage.editBrightness, 0.1f)
            assertEquals(0.05f, restoredPage.editCropLeft, 0.001f)
            org.junit.Assert.assertArrayEquals(origBytes, java.io.File(restoredPage.originalPath).readBytes())
            org.junit.Assert.assertArrayEquals(labeledBytes, java.io.File(restoredPage.labeledPath).readBytes())

            inputFile.delete()
            zipFile.delete()
        } finally {
            db.close()
        }
        Unit
    }

    @Test
    fun `full ZIP restore rejects traversal entry without altering database`() = kotlinx.coroutines.runBlocking {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = androidx.room.Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val settingsRepo = SettingsRepository(ctx)
            val manager = BackupManager(ctx, db, settingsRepo)
            val badZip = java.io.File(ctx.cacheDir, "evil_traversal.zip")
            java.util.zip.ZipOutputStream(badZip.outputStream()).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry("../outside.jpg"))
                zos.write(byteArrayOf(1, 2, 3))
                zos.closeEntry()
            }
            assertThrows(IllegalArgumentException::class.java) {
                kotlinx.coroutines.runBlocking {
                    manager.importFullZipFromUri(android.net.Uri.fromFile(badZip))
                }
            }
            assertTrue(db.examDao().getAll().isEmpty())
            badZip.delete()
        } finally {
            db.close()
        }
        Unit
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun `full ZIP restore rejects checksum mismatch and corrupt images cleanly`() = kotlinx.coroutines.runBlocking {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = androidx.room.Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val settingsRepo = SettingsRepository(ctx)
            val manager = BackupManager(ctx, db, settingsRepo)

            val validJpg = java.io.File(ctx.cacheDir, "valid_for_zip.jpg")
            val bm = android.graphics.Bitmap.createBitmap(40, 40, android.graphics.Bitmap.Config.ARGB_8888).apply {
                eraseColor(android.graphics.Color.GREEN)
            }
            validJpg.outputStream().use { bm.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }
            bm.recycle()
            val jpgBytes = validJpg.readBytes()

            // Wrong SHA-256 checksum
            val badHashZip = java.io.File(ctx.cacheDir, "bad_hash.zip")
            val manifest = BackupManager.serialize(
                AppSettings(),
                listOf(
                    BackupExam(
                        name = "Tampered",
                        examDate = "2026-12-22",
                        pagesPerPaper = 1,
                        createdAt = 1000L,
                        papers = listOf(
                            BackupPaper(
                                paperNumber = 1,
                                createdAt = 1000L,
                                updatedAt = 1000L,
                                pages = listOf(
                                    BackupPage(
                                        pageNumber = 1,
                                        createdAt = 1000L,
                                        originalZipEntry = "images/e1/p1/orig.jpg",
                                        labeledZipEntry = "images/e1/p1/lab.jpg",
                                        originalSha256 = "0".repeat(64),
                                        labeledSha256 = "0".repeat(64)
                                    )
                                )
                            )
                        )
                    )
                ),
                includeImages = true
            )
            java.util.zip.ZipOutputStream(badHashZip.outputStream()).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry(BackupManager.MANIFEST_ENTRY))
                zos.write(manifest.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(java.util.zip.ZipEntry("images/e1/p1/orig.jpg"))
                zos.write(jpgBytes)
                zos.closeEntry()
                zos.putNextEntry(java.util.zip.ZipEntry("images/e1/p1/lab.jpg"))
                zos.write(jpgBytes)
                zos.closeEntry()
            }
            assertThrows(IllegalArgumentException::class.java) {
                kotlinx.coroutines.runBlocking {
                    manager.importFullZipFromUri(android.net.Uri.fromFile(badHashZip))
                }
            }
            assertTrue(db.examDao().getAll().isEmpty())

            // Valid hash but corrupted non-image bytes
            val fakeBytes = "not a jpeg file at all".toByteArray(Charsets.UTF_8)
            val tmpFake = java.io.File(ctx.cacheDir, "fake_img.jpg").apply { writeBytes(fakeBytes) }
            val fakeHash = ImageProcessor.computeSha256(tmpFake)
            val corruptManifest = BackupManager.serialize(
                AppSettings(),
                listOf(
                    BackupExam(
                        name = "Corrupt",
                        examDate = "2026-12-22",
                        pagesPerPaper = 1,
                        createdAt = 1000L,
                        papers = listOf(
                            BackupPaper(
                                paperNumber = 1,
                                createdAt = 1000L,
                                updatedAt = 1000L,
                                pages = listOf(
                                    BackupPage(
                                        pageNumber = 1,
                                        createdAt = 1000L,
                                        originalZipEntry = "images/e1/p1/orig.jpg",
                                        labeledZipEntry = "images/e1/p1/lab.jpg",
                                        originalSha256 = fakeHash,
                                        labeledSha256 = fakeHash
                                    )
                                )
                            )
                        )
                    )
                ),
                includeImages = true
            )
            val corruptZip = java.io.File(ctx.cacheDir, "corrupt_img.zip")
            java.util.zip.ZipOutputStream(corruptZip.outputStream()).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry(BackupManager.MANIFEST_ENTRY))
                zos.write(corruptManifest.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(java.util.zip.ZipEntry("images/e1/p1/orig.jpg"))
                zos.write(fakeBytes)
                zos.closeEntry()
                zos.putNextEntry(java.util.zip.ZipEntry("images/e1/p1/lab.jpg"))
                zos.write(fakeBytes)
                zos.closeEntry()
            }
            assertThrows(IllegalArgumentException::class.java) {
                kotlinx.coroutines.runBlocking {
                    manager.importFullZipFromUri(android.net.Uri.fromFile(corruptZip))
                }
            }
            assertTrue(db.examDao().getAll().isEmpty())

            validJpg.delete()
            tmpFake.delete()
            badHashZip.delete()
            corruptZip.delete()
        } finally {
            db.close()
        }
        Unit
    }

    private fun assertTrue(cond: Boolean) = org.junit.Assert.assertTrue(cond)
}
