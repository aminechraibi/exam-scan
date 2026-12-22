package com.example.examscan

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.examscan.data.AppDatabase
import com.example.examscan.data.ExamRepository
import com.example.examscan.data.ExportFormat
import com.example.examscan.data.ExportOptions
import com.example.examscan.data.ImageProcessor
import com.example.examscan.data.PageEditParams
import com.example.examscan.data.PdfQualityPreset
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import android.graphics.Canvas
import android.graphics.pdf.PdfDocument
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipInputStream

@Implements(PdfDocument::class)
class TestPdfDocumentShadow {
    companion object {
        val lastStartedPageSizes = mutableListOf<Pair<Int, Int>>()
    }

    private var pageCount = 0
    private var isClosed = false

    @Implementation
    fun __constructor__() {
        isClosed = false
        pageCount = 0
        lastStartedPageSizes.clear()
    }

    @Implementation
    fun startPage(pageInfo: PdfDocument.PageInfo): PdfDocument.Page {
        check(!isClosed) { "document is closed!" }
        lastStartedPageSizes += pageInfo.pageWidth to pageInfo.pageHeight
        val canvas = Canvas(Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888))
        return ReflectionHelpers.callConstructor(
            PdfDocument.Page::class.java,
            ReflectionHelpers.ClassParameter.from(Canvas::class.java, canvas),
            ReflectionHelpers.ClassParameter.from(PdfDocument.PageInfo::class.java, pageInfo)
        )
    }

    @Implementation
    fun finishPage(page: PdfDocument.Page) {
        check(!isClosed) { "document is closed!" }
        pageCount++
    }

    @Implementation
    fun writeTo(out: OutputStream) {
        check(!isClosed) { "document is closed!" }
        val content = buildString {
            append("%PDF-1.4\n")
            append("1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj\n")
            append("2 0 obj << /Type /Pages /Count $pageCount >> endobj\n")
            append("%%EOF\n")
        }
        out.write(content.toByteArray(Charsets.US_ASCII))
    }

    @Implementation
    fun close() {
        isClosed = true
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [TestPdfDocumentShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ExamManagementRobolectricTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var repo: ExamRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = ExamRepository(context, db.examDao(), db.paperDao(), db.pageDao(), db)
        File(context.filesDir, "scans").deleteRecursively()
        File(context.cacheDir, "exports").deleteRecursively()
        File(context.cacheDir, "trash").deleteRecursively()
        runCatching {
            val field = androidx.core.content.FileProvider::class.java.getDeclaredField("sCache")
            field.isAccessible = true
            (field.get(null) as? MutableMap<*, *>)?.clear()
        }
    }

    @After
    fun tearDown() {
        db.close()
        File(context.filesDir, "scans").deleteRecursively()
        File(context.cacheDir, "exports").deleteRecursively()
        File(context.cacheDir, "trash").deleteRecursively()
        File(context.cacheDir, "test-inputs").deleteRecursively()
    }

    @Test
    fun `room migration 1 to 2 preserves existing exams papers and pages`() = runBlocking {
        val dbName = "migration_test_v1.db"
        context.deleteDatabase(dbName)

        // Seed genuine v1 schema
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(sqlDb: SupportSQLiteDatabase) {
                    sqlDb.execSQL("CREATE TABLE IF NOT EXISTS `exams` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `examDate` TEXT NOT NULL, `pagesPerPaper` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL)")
                    sqlDb.execSQL("CREATE TABLE IF NOT EXISTS `papers` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `examId` INTEGER NOT NULL, `paperNumber` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, FOREIGN KEY(`examId`) REFERENCES `exams`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)")
                    sqlDb.execSQL("CREATE INDEX IF NOT EXISTS `index_papers_examId` ON `papers` (`examId`)")
                    sqlDb.execSQL("CREATE TABLE IF NOT EXISTS `pages` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `paperId` INTEGER NOT NULL, `pageNumber` INTEGER NOT NULL, `originalPath` TEXT NOT NULL, `labeledPath` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, FOREIGN KEY(`paperId`) REFERENCES `papers`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)")
                    sqlDb.execSQL("CREATE INDEX IF NOT EXISTS `index_pages_paperId` ON `pages` (`paperId`)")
                    sqlDb.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
                    sqlDb.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '85b14de919a0a7fc8f0146146c51ba36')")
                    sqlDb.execSQL("INSERT INTO `exams` VALUES (1, 'Legacy Math', '2026-07-01', 2, 1000)")
                    sqlDb.execSQL("INSERT INTO `papers` VALUES (10, 1, 3, 1100, 1200)")
                    sqlDb.execSQL("INSERT INTO `pages` VALUES (100, 10, 1, 'orig.jpg', 'lab.jpg', 1150)")
                }

                override fun onUpgrade(sqlDb: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()
        val helper = FrameworkSQLiteOpenHelperFactory().create(config)
        helper.writableDatabase.close()

        val migrated = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4)
            .allowMainThreadQueries()
            .build()
        try {
            val exam = migrated.examDao().get(1)!!
            assertEquals("Legacy Math", exam.name)
            val paper = migrated.paperDao().get(10)!!
            assertEquals(3, paper.paperNumber)
            assertEquals(3, paper.sortOrder)
            assertEquals("", paper.displayName)
            val page = migrated.pageDao().get(100)!!
            assertEquals("orig.jpg", page.originalPath)
            assertEquals("ORIGINAL", page.editFilter)
            assertEquals(1f, page.editContrast, 0.001f)
            assertEquals("", page.contentHash)
        } finally {
            migrated.close()
            context.deleteDatabase(dbName)
        }
        Unit
    }

    @Test
    fun `room migration 2 to 3 deduplicates paper numbers and enforces unique index`() = runBlocking {
        val dbName = "migration_test_v2.db"
        context.deleteDatabase(dbName)

        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(2) {
                override fun onCreate(sqlDb: SupportSQLiteDatabase) {
                    sqlDb.execSQL("CREATE TABLE IF NOT EXISTS `exams` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `examDate` TEXT NOT NULL, `pagesPerPaper` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL)")
                    sqlDb.execSQL("CREATE TABLE IF NOT EXISTS `papers` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `examId` INTEGER NOT NULL, `paperNumber` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `displayName` TEXT NOT NULL DEFAULT '', `sortOrder` INTEGER NOT NULL DEFAULT 0, FOREIGN KEY(`examId`) REFERENCES `exams`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)")
                    sqlDb.execSQL("CREATE INDEX IF NOT EXISTS `index_papers_examId` ON `papers` (`examId`)")
                    sqlDb.execSQL("CREATE TABLE IF NOT EXISTS `pages` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `paperId` INTEGER NOT NULL, `pageNumber` INTEGER NOT NULL, `originalPath` TEXT NOT NULL, `labeledPath` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `contentHash` TEXT NOT NULL DEFAULT '', `editRotation` INTEGER NOT NULL DEFAULT 0, `editStraighten` REAL NOT NULL DEFAULT 0, `editFilter` TEXT NOT NULL DEFAULT 'ORIGINAL', `editContrast` REAL NOT NULL DEFAULT 1, `editBrightness` REAL NOT NULL DEFAULT 0, `editCropLeft` REAL NOT NULL DEFAULT 0, `editCropTop` REAL NOT NULL DEFAULT 0, `editCropRight` REAL NOT NULL DEFAULT 0, `editCropBottom` REAL NOT NULL DEFAULT 0, FOREIGN KEY(`paperId`) REFERENCES `papers`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)")
                    sqlDb.execSQL("CREATE INDEX IF NOT EXISTS `index_pages_paperId` ON `pages` (`paperId`)")
                    sqlDb.execSQL("INSERT INTO `exams` VALUES (1, 'Dup Exam', '2026-12-20', 2, 1000)")
                    sqlDb.execSQL("INSERT INTO `papers` VALUES (10, 1, 1, 1001, 1001, 'First', 1)")
                    sqlDb.execSQL("INSERT INTO `papers` VALUES (11, 1, 1, 1002, 1002, 'Second', 2)")
                }

                override fun onUpgrade(sqlDb: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()
        val helper = FrameworkSQLiteOpenHelperFactory().create(config)
        helper.writableDatabase.close()

        val migrated = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4)
            .allowMainThreadQueries()
            .build()
        try {
            val papers = migrated.paperDao().getForExam(1).map { it.paper }.sortedBy { it.id }
            assertEquals(2, papers.size)
            assertEquals(listOf(1, 2), papers.map { it.paperNumber })
            // Verify unique index blocks duplicate (examId, paperNumber).
            assertThrows(Exception::class.java) {
                runBlocking {
                    migrated.paperDao().insert(
                        com.example.examscan.data.PaperEntity(examId = 1, paperNumber = 1)
                    )
                }
            }
        } finally {
            migrated.close()
            context.deleteDatabase(dbName)
        }
        Unit
    }

    @Test
    fun `detects duplicate page hashes across an exam`() = runBlocking {
        val examId = repo.createExam("Dupes", "2026-12-22", 2)
        val sameUri = solidJpegUri(Color.rgb(12, 34, 56), "same")
        val uniqueUri = solidJpegUri(Color.rgb(200, 100, 50), "unique")
        repo.addSinglePaper(examId, listOf(sameUri, uniqueUri))
        repo.addSinglePaper(examId, listOf(sameUri))

        val dups = repo.getDuplicateHashes(examId)
        assertEquals(1, dups.size)
    }

    @Test
    fun `rename reorder merge split and move page work safely`() = runBlocking {
        val examId = repo.createExam("Manage", "2026-12-22", 4)
        val p1 = repo.addSinglePaper(examId, listOf(solidJpegUri(Color.RED, "r1"), solidJpegUri(Color.BLUE, "b1")))
        val p2 = repo.addSinglePaper(examId, listOf(solidJpegUri(Color.GREEN, "g1")))

        repo.renamePaper(p1, "Alice Smith")
        assertEquals("Alice Smith", db.paperDao().get(p1)?.displayName)
        assertEquals("Alice Smith", db.paperDao().get(p1)?.effectiveTitle())

        repo.reorderPapers(examId, listOf(p2, p1))
        assertEquals(1, db.paperDao().get(p2)?.sortOrder)
        assertEquals(2, db.paperDao().get(p1)?.sortOrder)

        val mergedId = repo.mergePapers(examId, listOf(p1, p2))
        assertEquals(p1, mergedId)
        assertEquals(3, db.pageDao().getForPaper(mergedId).size)
        assertEquals(1, db.paperDao().getForExam(examId).size)

        val splitId = repo.splitPaper(mergedId, 1)
        assertEquals(1, db.pageDao().getForPaper(mergedId).size)
        assertEquals(2, db.pageDao().getForPaper(splitId).size)

        val movedPage = db.pageDao().getForPaper(splitId).first()
        repo.movePageToPaper(movedPage.id, mergedId)
        assertEquals(2, db.pageDao().getForPaper(mergedId).size)
        assertEquals(1, db.pageDao().getForPaper(splitId).size)
    }

    @Test
    fun `delete paper and page support undo without losing files`() = runBlocking {
        val examId = repo.createExam("UndoTest", "2026-12-22", 2)
        val pId = repo.addSinglePaper(examId, listOf(solidJpegUri(Color.CYAN, "c1"), solidJpegUri(Color.MAGENTA, "m1")))
        val page = db.pageDao().getForPaper(pId).first()

        val pageSnap = repo.deletePageWithUndo(page)!!
        assertEquals(1, db.pageDao().getForPaper(pId).size)
        assertTrue(repo.undo(pageSnap))
        assertEquals(2, db.pageDao().getForPaper(pId).size)
        val restoredPage = db.pageDao().get(page.id)!!
        assertTrue(File(restoredPage.originalPath).isFile)
        assertTrue(File(restoredPage.labeledPath).isFile)

        val paper = db.paperDao().get(pId)!!
        val paperSnap = repo.deletePaperWithUndo(paper)
        assertTrue(db.paperDao().getForExam(examId).isEmpty())
        assertTrue(repo.undo(paperSnap))
        assertEquals(1, db.paperDao().getForExam(examId).size)
        assertEquals(2, db.pageDao().getForPaper(pId).size)
    }

    @Test
    fun `reversible page edits persist metadata and keep original unchanged`() = runBlocking {
        val examId = repo.createExam("EditRev", "2026-12-22", 1)
        val pId = repo.addSinglePaper(examId, listOf(solidJpegUri(Color.YELLOW, "y1")))
        val page = db.pageDao().getForPaper(pId).single()
        val origBytes = File(page.originalPath).readBytes()

        val edits = PageEditParams(
            rotation = 90,
            straighten = 3.5f,
            filter = "GRAYSCALE",
            contrast = 1.3f,
            brightness = 10f,
            cropLeft = 0.05f,
            cropTop = 0.05f,
            cropRight = 0.05f,
            cropBottom = 0.05f
        )
        repo.applyPageEdits(page.id, edits)

        val updated = db.pageDao().get(page.id)!!
        assertEquals(90, updated.editRotation)
        assertEquals(3.5f, updated.editStraighten, 0.01f)
        assertEquals("GRAYSCALE", updated.editFilter)
        assertEquals(1.3f, updated.editContrast, 0.01f)
        assertEquals(10f, updated.editBrightness, 0.1f)
        assertArrayEquals(origBytes, File(updated.originalPath).readBytes())

        repo.resetPageEdits(page.id)
        val reset = db.pageDao().get(page.id)!!
        assertTrue(reset.editParams().isIdentity())
        assertArrayEquals(origBytes, File(reset.originalPath).readBytes())
    }

    @Test
    fun `configurable export supports selected papers custom name and originals`() = runBlocking {
        val examId = repo.createExam("ExportCfg", "2026-12-22", 2)
        val p1 = repo.addSinglePaper(examId, listOf(solidJpegUri(Color.RED, "ex1")))
        repo.addSinglePaper(examId, listOf(solidJpegUri(Color.GREEN, "ex2")))

        val zipResult = repo.exportWithOptions(
            examId,
            ExportOptions(
                format = ExportFormat.ZIP,
                includeLabeled = false,
                customFileName = "Custom Batch!",
                selectedPaperIds = setOf(p1)
            )
        )
        assertTrue(zipResult.fileName.startsWith("Custom_Batch"))
        assertTrue(zipResult.fileName.endsWith(".zip"))
        assertEquals(1, zipResult.pageCount)

        var entries = 0
        ZipInputStream(context.contentResolver.openInputStream(zipResult.uri)!!).use { zis ->
            while (zis.nextEntry != null) {
                entries++
                zis.closeEntry()
            }
        }
        assertEquals(1, entries)

        val pdfResult = repo.exportWithOptions(
            examId,
            ExportOptions(
                format = ExportFormat.PDF,
                pdfQuality = PdfQualityPreset.COMPACT,
                includeLabeled = true,
                customFileName = "Midterm"
            )
        )
        assertEquals(2, pdfResult.pageCount)
        assertTrue(pdfResult.sizeBytes > 100L)
    }

    @Test
    fun `corrupted image import rolls back cleanly`() = runBlocking {
        val examId = repo.createExam("Rollback", "2026-12-22", 2)
        val bad = File(context.cacheDir, "test-inputs/bad.jpg").apply {
            parentFile?.mkdirs()
            writeText("not a valid jpeg")
        }
        assertThrows(Throwable::class.java) {
            runBlocking { repo.addBulk(examId, 2, listOf(solidJpegUri(Color.WHITE, "ok"), Uri.fromFile(bad))) }
        }
        assertTrue(db.paperDao().getForExam(examId).isEmpty())
    }

    @Test
    fun `cleanupStaleTempFiles removes stale tmp files only`() {
        val scans = File(context.filesDir, "scans/exam_1").apply { mkdirs() }
        val realFile = File(scans, "page_1_original.jpg").apply { writeText("keep") }
        val staleTmp = File(scans, "page_1_labeled.jpg.tmp.jpg").apply {
            writeText("remove")
            setLastModified(System.currentTimeMillis() - 120_000L)
        }
        ImageProcessor.cleanupStaleTempFiles(
            context.filesDir,
            context.cacheDir,
            referencedPaths = setOf(realFile.absolutePath)
        )
        assertTrue(realFile.exists())
        assertFalse(staleTmp.exists())
    }

    @Test
    fun `pdf export keeps standard A4 dimensions across all quality presets`() = runBlocking {
        val examId = repo.createExam("A4Check", "2026-12-22", 1)
        repo.addSinglePaper(examId, listOf(solidJpegUri(Color.DKGRAY, "a4")))
        PdfQualityPreset.entries.forEach { preset ->
            val res = repo.exportWithOptions(
                examId,
                ExportOptions(format = ExportFormat.PDF, pdfQuality = preset)
            )
            assertEquals(1, res.pageCount)
            assertEquals(listOf(595 to 842), TestPdfDocumentShadow.lastStartedPageSizes)
        }
    }

    @Test
    fun `export fails cleanly instead of skipping missing or corrupted pages`() = runBlocking {
        val examId = repo.createExam("StrictExport", "2026-12-22", 2)
        val p1 = repo.addSinglePaper(examId, listOf(solidJpegUri(Color.RED, "ok1"), solidJpegUri(Color.BLUE, "ok2")))
        val missingTarget = db.pageDao().getForPaper(p1).last()
        File(missingTarget.labeledPath).delete()

        assertThrows(Throwable::class.java) {
            runBlocking {
                repo.exportWithOptions(examId, ExportOptions(format = ExportFormat.PDF, includeLabeled = true))
            }
        }
        assertThrows(Throwable::class.java) {
            runBlocking {
                repo.exportWithOptions(examId, ExportOptions(format = ExportFormat.ZIP, includeLabeled = true))
            }
        }

        // Replace with corrupted bytes
        File(missingTarget.labeledPath).writeText("corrupt non-image")
        assertThrows(Throwable::class.java) {
            runBlocking {
                repo.exportWithOptions(examId, ExportOptions(format = ExportFormat.ZIP, includeLabeled = true))
            }
        }
        Unit
    }

    @Test
    fun `undo paper reassigns unique number when original number was reused`() = runBlocking {
        val examId = repo.createExam("UndoCollision", "2026-12-22", 1)
        val p1 = repo.addSinglePaper(examId, listOf(solidJpegUri(Color.CYAN, "orig1")))
        val paper1 = db.paperDao().get(p1)!!
        val snap = repo.deletePaperWithUndo(paper1)

        // Create a new paper that takes paperNumber = 1
        val pNew = repo.addSinglePaper(examId, listOf(solidJpegUri(Color.GREEN, "new1")))
        assertEquals(1, db.paperDao().get(pNew)!!.paperNumber)

        assertTrue(repo.undo(snap))
        val numbers = db.paperDao().getForExam(examId).map { it.paper.paperNumber }.sorted()
        assertEquals(listOf(1, 2), numbers)
    }

    @Test
    fun `pending scan store persists requests and recovers staged batches`() = runBlocking {
        val storeA = com.example.examscan.data.PendingScanStore(context)
        val req = com.example.examscan.data.PendingScanRequest(
            kind = com.example.examscan.data.PendingScanKind.BULK,
            examId = 42L,
            pagesPerPaper = 3
        )
        storeA.saveRequest(req)

        // Simulate recreation with a new PendingScanStore instance.
        val storeB = com.example.examscan.data.PendingScanStore(context)
        val restored = storeB.consumeRequest()
        assertEquals(com.example.examscan.data.PendingScanKind.BULK, restored?.kind)
        assertEquals(42L, restored?.examId)
        assertEquals(3, restored?.pagesPerPaper)
        assertEquals(null, storeB.readRequest())

        val uri = solidJpegUri(Color.MAGENTA, "staged")
        val batch = storeB.stageIncomingBatch(req, listOf(uri))
        assertEquals(1, storeB.listBatches().size)
        assertTrue(File(batch.filePaths.single()).isFile)

        storeB.removeBatch(batch.id)
        assertTrue(storeB.listBatches().isEmpty())
    }

    @Test
    fun `backfillLegacyContentHashes computes sha256 without altering labeled image bytes`() = runBlocking {
        val examId = repo.createExam("LegacyHash", "2026-12-22", 1)
        val p1 = repo.addSinglePaper(examId, listOf(solidJpegUri(Color.YELLOW, "lh")))
        val page = db.pageDao().getForPaper(p1).single()
        val beforeBytes = File(page.labeledPath).readBytes()
        db.pageDao().update(page.copy(contentHash = ""))
        assertEquals("", db.pageDao().get(page.id)!!.contentHash)

        repo.backfillLegacyContentHashes(examId)
        val after = db.pageDao().get(page.id)!!
        assertEquals(64, after.contentHash.length)
        assertArrayEquals(beforeBytes, File(after.labeledPath).readBytes())
    }

    @Test
    fun `failed applyPageEdits leaves previous valid labeled image untouched`() = runBlocking {
        val examId = repo.createExam("SafeEdit", "2026-12-22", 1)
        val p1 = repo.addSinglePaper(examId, listOf(solidJpegUri(Color.GRAY, "se")))
        val page = db.pageDao().getForPaper(p1).single()
        val beforeLabeled = File(page.labeledPath).readBytes()

        // Remove original so edit rendering fails before commit.
        File(page.originalPath).delete()
        assertThrows(Throwable::class.java) {
            runBlocking {
                repo.applyPageEdits(page.id, PageEditParams(rotation = 90, filter = "GRAYSCALE"))
            }
        }
        assertArrayEquals(beforeLabeled, File(page.labeledPath).readBytes())
        assertEquals(0, db.pageDao().get(page.id)!!.editRotation)
    }

    @Test
    fun `reorderPapers preserves hidden papers when given filtered subset`() = runBlocking {
        val examId = repo.createExam("FilteredReorder", "2026-12-22", 1)
        val p1 = repo.addSinglePaper(examId, listOf(solidJpegUri(Color.RED, "fr1")))
        val p2 = repo.addSinglePaper(examId, listOf(solidJpegUri(Color.GREEN, "fr2")))
        val p3 = repo.addSinglePaper(examId, listOf(solidJpegUri(Color.BLUE, "fr3")))
        repo.reorderPapers(examId, listOf(p1, p2, p3))

        // Pass only [p3, p1] (simulating a filtered list omitting p2)
        repo.reorderPapers(examId, listOf(p3, p1))
        val ordered = db.paperDao().getForExam(examId).map { it.paper }.sortedBy { it.sortOrder }.map { it.id }
        assertEquals(listOf(p3, p1, p2), ordered)
    }

    @Test
    fun `image editor geometry computes rotated bounds and fitRect accurately`() {
        val (rotW, rotH) = ImageProcessor.computeRotatedDimensions(1000f, 2000f, 90, 0f)
        assertEquals(2000f, rotW, 0.5f)
        assertEquals(1000f, rotH, 0.5f)

        val fit = ImageProcessor.computeFitRect(1000f, 1000f, rotW, rotH)
        assertEquals(0f, fit.left, 0.5f)
        assertEquals(250f, fit.top, 0.5f)
        assertEquals(1000f, fit.width, 0.5f)
        assertEquals(500f, fit.height, 0.5f)
    }

    private fun solidJpegUri(color: Int, name: String): Uri {
        val dir = File(context.cacheDir, "test-inputs").apply { mkdirs() }
        val file = File(dir, "${name}_${System.nanoTime()}.jpg")
        val bm = Bitmap.createBitmap(160, 220, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        file.outputStream().use { bm.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        bm.recycle()
        return Uri.fromFile(file)
    }
}
