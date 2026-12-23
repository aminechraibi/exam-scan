package com.example.examscan.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DataIntegrityFaultInjectionTest {
    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var sharedMutex: Mutex
    private lateinit var repo: ExamRepository
    private lateinit var settingsRepo: SettingsRepository
    private lateinit var backupManager: BackupManager
    private lateinit var inputDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        clearFileProviderCache()
        File(context.filesDir, "scans").deleteRecursively()
        File(context.cacheDir, "exports").deleteRecursively()
        File(context.cacheDir, "trash").deleteRecursively()
        File(context.cacheDir, "backup_staging").deleteRecursively()
        inputDir = File(context.cacheDir, "fault_inputs_${System.nanoTime()}").apply { mkdirs() }

        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        sharedMutex = Mutex()
        repo = ExamRepository(
            context = context,
            exams = db.examDao(),
            papers = db.paperDao(),
            pages = db.pageDao(),
            database = db,
            processedBatches = db.processedScanBatchDao(),
            mutationMutex = sharedMutex
        )
        settingsRepo = SettingsRepository(context)
        backupManager = BackupManager(context, db, settingsRepo, sharedMutex)
    }

    @After
    fun tearDown() {
        repo.afterDbCommitHookForTest = null
        repo.beforeCopyAndLabelHookForTest = null
        backupManager.postCommitSettingsHookForTest = null
        db.close()
        inputDir.deleteRecursively()
        File(context.filesDir, "scans").deleteRecursively()
        File(context.cacheDir, "exports").deleteRecursively()
        File(context.cacheDir, "trash").deleteRecursively()
        File(context.cacheDir, "backup_staging").deleteRecursively()
    }

    @Test
    fun `post-commit failure on applyPageEdits leaves DB pointing to intact new immutable image`() = runBlocking {
        val examId = repo.createExam("Fault Edit", "2026-12-22", 2)
        val paperId = repo.addSinglePaper(examId, listOf(createJpegUri("edit_src", Color.BLUE)))
        val before = db.pageDao().getForPaper(paperId).single()

        repo.afterDbCommitHookForTest = { op ->
            if (op == "applyPageEdits") throw RuntimeException("Simulated crash after DB commit")
        }

        assertThrows(RuntimeException::class.java) {
            runBlocking {
                repo.applyPageEdits(before.id, PageEditParams(rotation = 90, filter = "GRAYSCALE"))
            }
        }

        val after = db.pageDao().get(before.id)!!
        assertTrue("DB must reference a brand-new immutable file", after.labeledPath != before.labeledPath)
        assertTrue("New committed image must NOT be deleted on post-commit failure", ImageProcessor.isReadableImage(File(after.labeledPath)))
        assertTrue("Original image must remain untouched", ImageProcessor.isReadableImage(File(after.originalPath)))
        Unit
    }

    @Test
    fun `cleanupStaleTempFiles never deletes referenced images even with stale temp names`() = runBlocking {
        val scansDir = File(context.filesDir, "scans/exam_99/paper_1").apply { mkdirs() }
        val protectedTmpName = File(scansDir, "page_1_referenced.tmp.jpg").apply {
            writeBytes(createJpegBytes(Color.GREEN))
            setLastModified(System.currentTimeMillis() - 10L * 24L * 3600L * 1000L)
        }
        val protectedNormal = File(scansDir, "page_1_original.jpg").apply {
            writeBytes(createJpegBytes(Color.RED))
            setLastModified(System.currentTimeMillis() - 10L * 24L * 3600L * 1000L)
        }
        val unreferencedStaleTemp = File(scansDir, "orphan.tmp.jpg").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            setLastModified(System.currentTimeMillis() - 120_000L)
        }
        val unreferencedOldOrphan = File(scansDir, "orphan_scan.jpg").apply {
            writeBytes(createJpegBytes(Color.YELLOW))
            setLastModified(System.currentTimeMillis() - 10L * 60_000L)
        }

        // First call with null referencedPaths must NEVER touch scans/ files.
        ImageProcessor.cleanupStaleTempFiles(context.filesDir, context.cacheDir, referencedPaths = null)
        assertTrue(protectedTmpName.exists())
        assertTrue(protectedNormal.exists())
        assertTrue(unreferencedStaleTemp.exists())
        assertTrue(unreferencedOldOrphan.exists())

        // Second call with DB-referenced paths deletes only truly unreferenced stale files.
        ImageProcessor.cleanupStaleTempFiles(
            filesDir = context.filesDir,
            cacheDir = context.cacheDir,
            referencedPaths = setOf(protectedTmpName.absolutePath, protectedNormal.absolutePath)
        )
        assertTrue(protectedTmpName.exists())
        assertTrue(protectedNormal.exists())
        assertFalse(unreferencedStaleTemp.exists())
        assertFalse(unreferencedOldOrphan.exists())
        Unit
    }

    @Test
    fun `scan recovery operations are idempotent per batchId across retries`() = runBlocking {
        val examId = repo.createExam("Idempotent", "2026-12-22", 3)
        val u1 = createJpegUri("idem_1", Color.RED)
        val u2 = createJpegUri("idem_2", Color.GREEN)
        val u3 = createJpegUri("idem_3", Color.BLUE)
        val u4 = createJpegUri("idem_4", Color.CYAN)

        // Single retry
        val p1 = repo.addSinglePaper(examId, listOf(u1), batchId = "batch_single_1")
        val p1Retry = repo.addSinglePaper(examId, listOf(u1), batchId = "batch_single_1")
        assertEquals(p1, p1Retry)
        assertEquals(1, db.paperDao().getForExam(examId).size)
        assertNotNull(db.processedScanBatchDao().get("batch_single_1"))

        // Bulk retry
        val bulkIds = repo.addBulk(examId, 2, listOf(u2, u3), batchId = "batch_bulk_1")
        assertTrue(bulkIds.isNotEmpty())
        val countAfterFirstBulk = db.paperDao().getForExam(examId).sumOf { it.pages.size }
        val bulkRetry = repo.addBulk(examId, 2, listOf(u2, u3), batchId = "batch_bulk_1")
        assertTrue(bulkRetry.isEmpty())
        assertEquals(countAfterFirstBulk, db.paperDao().getForExam(examId).sumOf { it.pages.size })
        assertNotNull(db.processedScanBatchDao().get("batch_bulk_1"))

        // Replace retry
        val targetPage = db.pageDao().getForPaper(p1).first()
        repo.replacePage(targetPage.id, u4, batchId = "batch_replace_1")
        val afterFirstReplace = db.pageDao().get(targetPage.id)!!
        repo.replacePage(targetPage.id, u2, batchId = "batch_replace_1")
        assertEquals(afterFirstReplace.labeledPath, db.pageDao().get(targetPage.id)!!.labeledPath)
        assertNotNull(db.processedScanBatchDao().get("batch_replace_1"))

        // Insert retry
        repo.insertPage(p1, 1, u3, batchId = "batch_insert_1")
        val pageCountAfterInsert = db.pageDao().getForPaper(p1).size
        repo.insertPage(p1, 1, u4, batchId = "batch_insert_1")
        assertEquals(pageCountAfterInsert, db.pageDao().getForPaper(p1).size)
        assertNotNull(db.processedScanBatchDao().get("batch_insert_1"))
        Unit
    }

    @Test
    fun `replacePage and insertPage fail explicitly instead of false success when target missing`() = runBlocking {
        assertThrows(NoSuchElementException::class.java) {
            runBlocking { repo.replacePage(999_999L, createJpegUri("missing_rep", Color.RED), batchId = "b_miss_rep") }
        }
        assertThrows(NoSuchElementException::class.java) {
            runBlocking { repo.insertPage(999_999L, 0, createJpegUri("missing_ins", Color.BLUE), batchId = "b_miss_ins") }
        }
        // Failed missing-target attempts must NOT mark batchId as completed.
        assertEquals(null, db.processedScanBatchDao().get("b_miss_rep"))
        assertEquals(null, db.processedScanBatchDao().get("b_miss_ins"))
        Unit
    }

    @Test
    fun `partial failure mid-group in addBulk leaves zero orphaned files on disk`() = runBlocking {
        val examId = repo.createExam("Bulk Orphan", "2026-12-22", 2)
        val uris = listOf(
            createJpegUri("bulk_ok_1", Color.RED),
            createJpegUri("bulk_fail_2", Color.GREEN),
            createJpegUri("bulk_never_3", Color.BLUE)
        )
        // Fail on the 2nd image (inside the first new group after page 1 was already copied & labeled).
        repo.beforeCopyAndLabelHookForTest = { idx ->
            if (idx == 1) throw IllegalStateException("Injected disk error on second page of group")
        }

        assertThrows(IllegalStateException::class.java) {
            runBlocking { repo.addBulk(examId, 2, uris, batchId = "batch_bulk_fail") }
        }

        assertTrue("DB must remain empty after rolled-back bulk import", db.paperDao().getForExam(examId).isEmpty())
        assertEquals(null, db.processedScanBatchDao().get("batch_bulk_fail"))
        val scansRoot = File(context.filesDir, "scans")
        val remainingFiles = if (scansRoot.exists()) scansRoot.walkTopDown().filter { it.isFile }.toList() else emptyList()
        assertTrue("Expected zero orphaned files, found: $remainingFiles", remainingFiles.isEmpty())
        Unit
    }

    @Test
    fun `failed replacePage preserves original DB row and readable images`() = runBlocking {
        val examId = repo.createExam("Safe Replace", "2026-12-22", 2)
        val paperId = repo.addSinglePaper(examId, listOf(createJpegUri("orig_ok", Color.MAGENTA)))
        val before = db.pageDao().getForPaper(paperId).single()
        val corrupt = File(inputDir, "corrupt.jpg").apply { writeText("not a jpeg") }

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { repo.replacePage(before.id, Uri.fromFile(corrupt)) }
        }

        val after = db.pageDao().get(before.id)!!
        assertEquals(before, after)
        assertTrue(ImageProcessor.isReadableImage(File(after.originalPath)))
        assertTrue(ImageProcessor.isReadableImage(File(after.labeledPath)))
        Unit
    }

    @Test
    fun `ZIP restore failure after DB commit never deletes restored images`() = runBlocking {
        val examId = repo.createExam("Zip PostCommit", "2026-12-22", 2)
        repo.addSinglePaper(examId, listOf(createJpegUri("zip_pg", Color.BLUE)))
        val zipFile = File(inputDir, "post_commit_backup.zip")
        backupManager.exportFullZipToUri(Uri.fromFile(zipFile))

        repo.clearAllData()
        assertTrue(db.examDao().getAll().isEmpty())

        backupManager.postCommitSettingsHookForTest = {
            throw RuntimeException("Simulated settings DataStore failure after DB commit")
        }

        val summary = backupManager.importFullZipFromUri(Uri.fromFile(zipFile))
        assertEquals(1, summary.examsRestored)
        assertEquals(2, summary.imagesRestored)
        assertNotNull("Post-commit settings failure should surface warning", summary.settingsWarning)

        val restoredExam = db.examDao().getAll().single()
        val restoredPage = db.paperDao().getForExam(restoredExam.id).single().pages.single()
        assertTrue("Original image must remain intact", ImageProcessor.isReadableImage(File(restoredPage.originalPath)))
        assertTrue("Labeled image must remain intact", ImageProcessor.isReadableImage(File(restoredPage.labeledPath)))
        Unit
    }

    @Test
    fun `ZIP and JSON restore handle existing exam conflicts explicitly`() = runBlocking {
        val examId = repo.createExam("Conflict Exam", "2026-12-22", 2)
        repo.addSinglePaper(examId, listOf(createJpegUri("conf_pg", Color.GREEN)))
        val zipFile = File(inputDir, "conflict.zip")
        val jsonFile = File(inputDir, "conflict.json")
        backupManager.exportFullZipToUri(Uri.fromFile(zipFile))
        backupManager.exportToUri(Uri.fromFile(jsonFile))

        // FAIL policy rejects explicitly instead of silently skipping.
        val zipConflict = assertThrows(BackupConflictException::class.java) {
            runBlocking { backupManager.importFullZipFromUri(Uri.fromFile(zipFile), conflictPolicy = BackupConflictPolicy.FAIL) }
        }
        assertEquals(listOf("Conflict Exam"), zipConflict.conflictingExams)
        assertEquals(1, db.examDao().getAll().size)

        val jsonConflict = assertThrows(BackupConflictException::class.java) {
            runBlocking { backupManager.importFromUri(Uri.fromFile(jsonFile), conflictPolicy = BackupConflictPolicy.FAIL) }
        }
        assertEquals(listOf("Conflict Exam"), jsonConflict.conflictingExams)
        assertEquals(1, db.examDao().getAll().size)

        // SKIP_EXISTING reports skipped count and conflicting names explicitly.
        val skipSummary = backupManager.importFullZipFromUri(Uri.fromFile(zipFile), conflictPolicy = BackupConflictPolicy.SKIP_EXISTING)
        assertEquals(0, skipSummary.examsRestored)
        assertEquals(1, skipSummary.examsSkipped)
        assertEquals(listOf("Conflict Exam"), skipSummary.conflicts)

        // RENAME_DUPLICATES imports a separate renamed copy with valid images.
        val renameSummary = backupManager.importFullZipFromUri(Uri.fromFile(zipFile), conflictPolicy = BackupConflictPolicy.RENAME_DUPLICATES)
        assertEquals(1, renameSummary.examsRestored)
        assertEquals(1, renameSummary.examsRenamed)
        assertEquals(listOf("Conflict Exam"), renameSummary.conflicts)
        assertEquals(2, db.examDao().getAll().size)
        val restoredCopy = db.examDao().getAll().first { it.name != "Conflict Exam" }
        assertTrue(restoredCopy.name.contains("Restored"))
        val copiedPage = db.paperDao().getForExam(restoredCopy.id).single().pages.single()
        assertTrue(ImageProcessor.isReadableImage(File(copiedPage.originalPath)))
        assertTrue(ImageProcessor.isReadableImage(File(copiedPage.labeledPath)))
        Unit
    }

    @Test
    fun `export and backup serialize behind shared mutationMutex`() = runBlocking {
        val examId = repo.createExam("Locked Export", "2026-12-22", 2)
        repo.addSinglePaper(examId, listOf(createJpegUri("lock_pg", Color.CYAN)))
        val zipFile = File(inputDir, "locked_backup.zip")

        sharedMutex.lock()
        val exportJob = async(Dispatchers.IO) {
            backupManager.exportFullZipToUri(Uri.fromFile(zipFile))
        }
        val startedWhileLocked = CompletableDeferred<Boolean>()
        kotlinx.coroutines.delay(100)
        startedWhileLocked.complete(exportJob.isCompleted)
        assertFalse("Backup export must wait while mutationMutex is held", startedWhileLocked.await())
        sharedMutex.unlock()

        withTimeout(5_000L) { exportJob.await() }
        assertTrue(zipFile.isFile && zipFile.length() > 0L)
        Unit
    }

    @Test
    fun `undo rejects missing or corrupted trash and prevents duplicate restoration`() = runBlocking {
        val examId = repo.createExam("Undo Validation", "2026-12-22", 3)
        val paperId = repo.addSinglePaper(
            examId,
            listOf(createJpegUri("u1", Color.RED), createJpegUri("u2", Color.GREEN))
        )
        val firstPage = db.pageDao().getForPaper(paperId).first()
        val pageSnap = repo.deletePageWithUndo(firstPage)!!

        // Corrupt trash file before Undo -> must return false and insert NO dangling row.
        pageSnap.trashedLabeled.writeText("corrupted")
        assertFalse(repo.undo(pageSnap))
        assertEquals(1, db.pageDao().getForPaper(paperId).size)

        // Valid paper delete + Undo + duplicate Undo rejection.
        val paper = db.paperDao().get(paperId)!!
        val paperSnap = repo.deletePaperWithUndo(paper)
        assertTrue(repo.undo(paperSnap))
        assertEquals(1, db.paperDao().getForExam(examId).size)
        // Second Undo with same snapshot must return false (no duplicate/corrupt restore).
        assertFalse(repo.undo(paperSnap))
        assertEquals(1, db.paperDao().getForExam(examId).size)
        Unit
    }

    @Test
    fun `legacy v1 baked-in edits survive merge split move and missing original`() = runBlocking {
        val examId = repo.createExam("Legacy Edits", "2026-12-22", 4)
        val paper1 = repo.addSinglePaper(
            examId,
            listOf(createJpegUri("leg_p1_a", Color.rgb(220, 40, 40), 200, 300))
        )
        val paper2 = repo.addSinglePaper(
            examId,
            listOf(createJpegUri("leg_p2_a", Color.rgb(40, 200, 40), 200, 300))
        )

        // Simulate a v1 edited page: DB has identity editParams, while labeledPath is rotated 90° and grayscale.
        val legacyPage = db.pageDao().getForPaper(paper2).single()
        val legacyBitmap = Bitmap.createBitmap(300, 200, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(120, 120, 120))
        }
        File(legacyPage.labeledPath).outputStream().use {
            legacyBitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)
        }
        legacyBitmap.recycle()

        // 1. Merge paper2 into paper1 -> legacyPage MUST preserve landscape 300x200 grayscale image.
        repo.mergePapers(examId, listOf(paper1, paper2))
        val mergedLegacy = db.pageDao().get(legacyPage.id)!!
        val mergedBm = BitmapFactory.decodeFile(mergedLegacy.labeledPath)
        assertEquals(300, mergedBm.width)
        assertEquals(200, mergedBm.height)
        val px = mergedBm.getPixel(mergedBm.width / 2, mergedBm.height / 2)
        assertTrue(abs(Color.red(px) - Color.green(px)) <= 3)
        mergedBm.recycle()

        // 2. Delete originalPath to simulate missing original, then split -> must still succeed and preserve image!
        File(mergedLegacy.originalPath).delete()
        val splitPaperId = repo.splitPaper(paper1, 1)
        val splitPage = db.pageDao().getForPaper(splitPaperId).single()
        assertTrue(ImageProcessor.isReadableImage(File(splitPage.labeledPath)))
        val splitBm = BitmapFactory.decodeFile(splitPage.labeledPath)
        assertEquals(300, splitBm.width)
        assertEquals(200, splitBm.height)
        splitBm.recycle()
        Unit
    }

    @Test
    fun `migration 3 to 4 adds processed_scan_batches while preserving existing rows`() {
        val dbName = "migration_3_4_test_${System.nanoTime()}.db"
        val factory = FrameworkSQLiteOpenHelperFactory()
        val helper = factory.create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(3) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            "CREATE TABLE IF NOT EXISTS `exams` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `examDate` TEXT NOT NULL, `pagesPerPaper` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL)"
                        )
                        db.execSQL(
                            "CREATE TABLE IF NOT EXISTS `papers` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `examId` INTEGER NOT NULL, `paperNumber` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `displayName` TEXT NOT NULL, `sortOrder` INTEGER NOT NULL, FOREIGN KEY(`examId`) REFERENCES `exams`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
                        )
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_papers_examId` ON `papers` (`examId`)")
                        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_papers_examId_paperNumber` ON `papers` (`examId`, `paperNumber`)")
                        db.execSQL(
                            "CREATE TABLE IF NOT EXISTS `pages` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `paperId` INTEGER NOT NULL, `pageNumber` INTEGER NOT NULL, `originalPath` TEXT NOT NULL, `labeledPath` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `contentHash` TEXT NOT NULL, `editRotation` INTEGER NOT NULL, `editStraighten` REAL NOT NULL, `editFilter` TEXT NOT NULL, `editContrast` REAL NOT NULL, `editBrightness` REAL NOT NULL, `editCropLeft` REAL NOT NULL, `editCropTop` REAL NOT NULL, `editCropRight` REAL NOT NULL, `editCropBottom` REAL NOT NULL, FOREIGN KEY(`paperId`) REFERENCES `papers`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
                        )
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_pages_paperId` ON `pages` (`paperId`)")
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        val rawDb = helper.writableDatabase
        rawDb.execSQL("INSERT INTO `exams` VALUES (1, 'V3 Exam', '2026-12-20', 2, 1000)")
        rawDb.execSQL("INSERT INTO `papers` VALUES (1, 1, 1, 1000, 1000, 'Student A', 1)")
        rawDb.execSQL("INSERT INTO `pages` VALUES (1, 1, 1, '/tmp/o.jpg', '/tmp/l.jpg', 1000, 'abc', 0, 0.0, 'ORIGINAL', 1.0, 0.0, 0.0, 0.0, 0.0, 0.0)")
        helper.close()

        val migrated = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4)
            .allowMainThreadQueries()
            .build()
        try {
            runBlocking {
                assertEquals("V3 Exam", migrated.examDao().get(1)?.name)
                assertEquals("Student A", migrated.paperDao().get(1)?.displayName)
                migrated.processedScanBatchDao().insert(
                    ProcessedScanBatchEntity("b1", "SINGLE", 1L, 1L, 2000L, "ok")
                )
                assertEquals("SINGLE", migrated.processedScanBatchDao().get("b1")?.kind)
            }
        } finally {
            migrated.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun `missing corrupted and partial single-paper imports leave no files temp files or empty dirs`() = runBlocking {
        val examId = repo.createExam("Rollback Dirs", "2026-12-23", 2)
        val missing = Uri.fromFile(File(inputDir, "missing.jpg"))
        assertThrows(Throwable::class.java) {
            runBlocking { repo.addSinglePaper(examId, listOf(missing)) }
        }
        assertTrue(db.paperDao().getForExam(examId).isEmpty())
        assertFalse(File(context.filesDir, "scans/exam_$examId/paper_1").exists())
        assertFalse(File(context.filesDir, "scans/exam_$examId").exists())

        val invalid = File(inputDir, "invalid.jpg").apply { writeText("not an image") }
        assertThrows(Throwable::class.java) {
            runBlocking { repo.addSinglePaper(examId, listOf(Uri.fromFile(invalid))) }
        }
        assertTrue(db.paperDao().getForExam(examId).isEmpty())
        assertFalse(File(context.filesDir, "scans/exam_$examId/paper_1").exists())
        assertFalse(File(context.filesDir, "scans/exam_$examId").exists())

        val valid = createJpegUri("valid_page_1", Color.GREEN)
        assertThrows(Throwable::class.java) {
            runBlocking { repo.addSinglePaper(examId, listOf(valid, Uri.fromFile(invalid))) }
        }
        assertTrue(db.paperDao().getForExam(examId).isEmpty())
        assertFalse(File(context.filesDir, "scans/exam_$examId/paper_1").exists())
        assertFalse(File(context.filesDir, "scans/exam_$examId").exists())
        val scansRoot = File(context.filesDir, "scans")
        val leftovers = if (scansRoot.exists()) scansRoot.walkTopDown().filter { it.isFile }.toList() else emptyList()
        assertTrue("Expected zero leftover/temp files, found: $leftovers", leftovers.isEmpty())
        Unit
    }

    @Test
    fun `pending scan request keeps result URIs on staging failure and stays idempotent on retry`() = runBlocking {
        val store = PendingScanStore(context)
        store.clearAll()
        try {
            val examId = repo.createExam("Recovery Gap", "2026-12-23", 2)
            val missing = Uri.fromFile(File(inputDir, "gone_before_stage.jpg"))
            val req = PendingScanRequest(kind = PendingScanKind.SINGLE, examId = examId, pagesPerPaper = 2)
            store.saveRequest(req)

            // Persist ML Kit result URIs synchronously before staging.
            val withUris = store.attachResultUris(req, listOf(missing))
            assertEquals(req.requestId, store.readRequest()?.requestId)
            assertEquals(listOf(missing.toString()), store.readRequest()?.resultUris)

            // Failed staging must NOT clear active_request or leave staged files behind.
            assertThrows(Throwable::class.java) {
                runBlocking { store.stageIncomingBatch(withUris, listOf(missing), batchId = withUris.requestId) }
            }
            store.recordRequestError(withUris.requestId, "Missing source")
            val stillPending = store.readRequest()
            assertNotNull(stillPending)
            assertEquals(withUris.requestId, stillPending?.requestId)
            assertEquals(listOf(missing.toString()), stillPending?.resultUris)
            assertEquals("Missing source", stillPending?.lastError)
            assertTrue(store.listBatches().isEmpty())

            // Retry with readable image stages once, atomically clears active_request, and stays idempotent.
            val validUri = createJpegUri("recovered_src", Color.BLUE)
            val retryReq = store.attachResultUris(stillPending!!, listOf(validUri))
            val batch1 = store.stageIncomingBatch(retryReq, listOf(validUri), batchId = retryReq.requestId)
            assertEquals(retryReq.requestId, batch1.id)
            assertEquals(null, store.readRequest())
            assertEquals(1, store.listBatches().size)

            val batch2 = store.stageIncomingBatch(retryReq, listOf(validUri), batchId = retryReq.requestId)
            assertEquals(batch1.id, batch2.id)
            assertEquals(1, store.listBatches().size)

            // Importing twice with the staged batch ID creates only one paper.
            val stagedUri = Uri.fromFile(File(batch1.filePaths.single()))
            val paperId1 = repo.addSinglePaper(examId, listOf(stagedUri), batchId = batch1.id)
            val paperId2 = repo.addSinglePaper(examId, listOf(stagedUri), batchId = batch1.id)
            assertEquals(paperId1, paperId2)
            assertEquals(1, db.paperDao().getForExam(examId).size)
        } finally {
            store.clearAll()
        }
        Unit
    }

    @Test
    fun `legacy pending request decodes deterministically and staging does not clobber newer request`() = runBlocking {
        val store = PendingScanStore(context)
        store.clearAll()
        try {
            val prefs = context.getSharedPreferences("pending_scan_store", Context.MODE_PRIVATE)
            prefs.edit().putString(
                "active_request",
                """{"kind":"SINGLE","examId":7,"paperId":0,"pageId":0,"afterPage":0,"pagesPerPaper":2,"createdAtMs":12345}"""
            ).commit()
            val decoded1 = store.readRequest()!!
            val decoded2 = store.readRequest()!!
            assertEquals(decoded1.requestId, decoded2.requestId)
            assertTrue(decoded1.requestId.startsWith("legacy_"))
            assertTrue(decoded1.resultUris.isEmpty())

            // A newer active request must survive when an older batch finishes staging.
            val newer = PendingScanRequest(kind = PendingScanKind.BULK, examId = 8, pagesPerPaper = 2)
            store.saveRequest(newer)
            val olderUri = createJpegUri("older_batch", Color.CYAN)
            val olderReq = PendingScanRequest(kind = PendingScanKind.SINGLE, examId = 7, pagesPerPaper = 2)
            store.stageIncomingBatch(olderReq, listOf(olderUri), batchId = olderReq.requestId)
            assertEquals(newer.requestId, store.readRequest()?.requestId)
            assertEquals(1, store.listBatches().size)
        } finally {
            store.clearAll()
        }
        Unit
    }

    private fun createJpegBytes(color: Int, width: Int = 160, height: Int = 220): ByteArray {
        val bm = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        val out = java.io.ByteArrayOutputStream()
        bm.compress(Bitmap.CompressFormat.JPEG, 92, out)
        bm.recycle()
        return out.toByteArray()
    }

    private fun createJpegUri(name: String, color: Int, width: Int = 160, height: Int = 220): Uri {
        val f = File(inputDir, "${name}_${System.nanoTime()}.jpg")
        f.writeBytes(createJpegBytes(color, width, height))
        return Uri.fromFile(f)
    }

    private fun clearFileProviderCache() {
        runCatching {
            val field = androidx.core.content.FileProvider::class.java.getDeclaredField("sCache")
            field.isAccessible = true
            (field.get(null) as? MutableMap<*, *>)?.clear()
        }
    }
}
