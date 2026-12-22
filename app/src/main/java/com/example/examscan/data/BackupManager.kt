package com.example.examscan.data

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class BackupPage(
    val pageNumber: Int,
    val createdAt: Long,
    val contentHash: String = "",
    val edits: PageEditParams = PageEditParams(),
    val originalZipEntry: String = "",
    val labeledZipEntry: String = "",
    val originalSha256: String = "",
    val labeledSha256: String = ""
)

data class BackupPaper(
    val paperNumber: Int,
    val createdAt: Long,
    val updatedAt: Long,
    val pages: List<BackupPage>,
    val displayName: String = "",
    val sortOrder: Int = 0
)

data class BackupExam(
    val name: String,
    val examDate: String,
    val pagesPerPaper: Int,
    val createdAt: Long,
    val papers: List<BackupPaper>
)

data class BackupPayload(
    val schemaVersion: Int,
    val exportedAt: String,
    val settings: AppSettings,
    val exams: List<BackupExam>,
    val includesImages: Boolean = false
)

enum class BackupConflictPolicy {
    FAIL,
    RENAME_DUPLICATES,
    SKIP_EXISTING
}

class BackupConflictException(
    val conflictingExams: List<String>
) : IllegalStateException(
    "Exam(s) already exist: ${conflictingExams.joinToString(", ")}"
)

data class RestoreSummary(
    val examsRestored: Int,
    val papersRestored: Int,
    val pagesMetadataRestored: Int,
    val imagesRestored: Int = 0,
    val examsRenamed: Int = 0,
    val examsSkipped: Int = 0,
    val conflicts: List<String> = emptyList(),
    val settingsWarning: String? = null
)

class BackupManager(
    private val context: Context,
    private val database: AppDatabase,
    private val settingsRepository: SettingsRepository,
    private val mutationMutex: Mutex = Mutex()
) {
    internal var postCommitSettingsHookForTest: (() -> Unit)? = null
    companion object {
        const val SCHEMA_VERSION = 1
        const val FULL_ZIP_SCHEMA_VERSION = 2
        const val MANIFEST_ENTRY = "manifest.json"
        const val MAX_BACKUP_BYTES = 5 * 1024 * 1024 // 5 MB JSON limit
        const val MAX_ZIP_ENTRIES = 10_000
        const val MAX_ZIP_SINGLE_ENTRY_BYTES = 25L * 1024L * 1024L // 25 MB per file
        const val MAX_ZIP_TOTAL_BYTES = 500L * 1024L * 1024L // 500 MB uncompressed total
        private const val MAX_EXAMS = 2_000
        private const val MAX_PAPERS_PER_EXAM = 5_000
        private const val MAX_NAME_LENGTH = 200
        private val DATE_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")

        private val FORBIDDEN_KEY_FRAGMENTS = listOf(
            "password", "secret", "apikey", "api_key", "token", "keystore", "credential"
        )

        fun serialize(settings: AppSettings, exams: List<BackupExam>, includeImages: Boolean = false): String {
            val root = JSONObject()
            root.put("schemaVersion", if (includeImages) FULL_ZIP_SCHEMA_VERSION else SCHEMA_VERSION)
            root.put("format", if (includeImages) "zip-full" else "json-metadata")
            root.put("app", "ExamScan")
            root.put("exportedAt", utcNow())

            val settingsJson = JSONObject().apply {
                put("themeMode", settings.themeMode.storageValue)
                put("defaultPagesPerPaper", settings.defaultPagesPerPaper.coerceIn(1, 50))
                put("defaultImageFilter", settings.defaultImageFilter)
            }
            root.put("settings", settingsJson)

            val examsArray = JSONArray()
            exams.forEach { exam ->
                val papersArray = JSONArray()
                exam.papers.forEach { paper ->
                    val pagesArray = JSONArray()
                    paper.pages.forEach { page ->
                        val e = page.edits.normalized()
                        pagesArray.put(
                            JSONObject().apply {
                                put("pageNumber", page.pageNumber)
                                put("createdAt", page.createdAt)
                                if (includeImages) {
                                    put("contentHash", page.contentHash)
                                    put("originalEntry", page.originalZipEntry)
                                    put("labeledEntry", page.labeledZipEntry)
                                    put("originalSha256", page.originalSha256)
                                    put("labeledSha256", page.labeledSha256)
                                    put(
                                        "edits",
                                        JSONObject().apply {
                                            put("rotation", e.rotation)
                                            put("straighten", e.straighten.toDouble())
                                            put("filter", e.filter)
                                            put("contrast", e.contrast.toDouble())
                                            put("brightness", e.brightness.toDouble())
                                            put("cropLeft", e.cropLeft.toDouble())
                                            put("cropTop", e.cropTop.toDouble())
                                            put("cropRight", e.cropRight.toDouble())
                                            put("cropBottom", e.cropBottom.toDouble())
                                        }
                                    )
                                }
                            }
                        )
                    }
                    papersArray.put(
                        JSONObject().apply {
                            put("paperNumber", paper.paperNumber)
                            put("createdAt", paper.createdAt)
                            put("updatedAt", paper.updatedAt)
                            if (paper.displayName.isNotBlank()) put("displayName", paper.displayName)
                            put("sortOrder", paper.sortOrder)
                            put("pages", pagesArray)
                        }
                    )
                }
                examsArray.put(
                    JSONObject().apply {
                        put("name", exam.name)
                        put("examDate", exam.examDate)
                        put("pagesPerPaper", exam.pagesPerPaper)
                        put("createdAt", exam.createdAt)
                        put("papers", papersArray)
                    }
                )
            }
            root.put("exams", examsArray)
            return root.toString(2)
        }

        fun parseAndValidate(rawJson: String, expectFullZip: Boolean = false): BackupPayload {
            val bytes = rawJson.toByteArray(Charsets.UTF_8)
            require(bytes.size <= MAX_BACKUP_BYTES) { "Backup file exceeds 5 MB limit." }
            require(rawJson.isNotBlank()) { "Backup file is empty." }

            val root = try {
                JSONObject(rawJson)
            } catch (e: JSONException) {
                throw IllegalArgumentException("Invalid JSON format.", e)
            }

            rejectForbiddenKeys(root)

            val schemaVersion = root.optInt("schemaVersion", -1)
            val includesImages = if (expectFullZip) {
                require(schemaVersion == FULL_ZIP_SCHEMA_VERSION) {
                    "Unsupported ZIP backup schema version ($schemaVersion)."
                }
                true
            } else {
                require(schemaVersion == SCHEMA_VERSION) {
                    "Unsupported backup schema version ($schemaVersion)."
                }
                false
            }

            val exportedAt = root.optString("exportedAt", "").take(64)

            val settingsObj = root.optJSONObject("settings")
                ?: throw IllegalArgumentException("Missing settings object in backup.")
            val themeRaw = settingsObj.optString("themeMode", ThemeMode.LIGHT.storageValue)
            require(ThemeMode.entries.any { it.storageValue.equals(themeRaw, ignoreCase = true) }) {
                "Invalid theme mode in backup."
            }
            val defaultPages = settingsObj.optInt("defaultPagesPerPaper", 2)
            require(defaultPages in 1..50) {
                "Default pages per paper must be between 1 and 50."
            }
            val filterRaw = settingsObj.optString("defaultImageFilter", AppSettings.DEFAULT_FILTER)
            require(filterRaw in AppSettings.ALLOWED_FILTERS) {
                "Invalid default image filter in backup."
            }
            val settings = AppSettings(
                themeMode = ThemeMode.fromStorage(themeRaw),
                defaultPagesPerPaper = defaultPages,
                defaultImageFilter = filterRaw
            )

            val examsArray = root.optJSONArray("exams")
                ?: throw IllegalArgumentException("Missing exams list in backup.")
            require(examsArray.length() <= MAX_EXAMS) {
                "Backup contains too many exams (max $MAX_EXAMS)."
            }

            val parsedExams = mutableListOf<BackupExam>()
            for (i in 0 until examsArray.length()) {
                val obj = examsArray.optJSONObject(i)
                    ?: throw IllegalArgumentException("Invalid exam entry at index $i.")
                val name = obj.optString("name", "").trim()
                require(name.isNotEmpty() && name.length <= MAX_NAME_LENGTH) {
                    "Invalid exam name at index $i."
                }
                val date = obj.optString("examDate", "").trim()
                require(DATE_REGEX.matches(date)) {
                    "Invalid exam date format at index $i (expected YYYY-MM-DD)."
                }
                val pagesPerPaper = obj.optInt("pagesPerPaper", -1)
                require(pagesPerPaper in 1..50) {
                    "Invalid pages per paper for '$name'."
                }
                val createdAt = obj.optLong("createdAt", System.currentTimeMillis()).coerceAtLeast(0L)
                val papersArray = obj.optJSONArray("papers") ?: JSONArray()
                require(papersArray.length() <= MAX_PAPERS_PER_EXAM) {
                    "Too many papers in exam '$name'."
                }

                val seenPaperNumbers = mutableSetOf<Int>()
                val parsedPapers = mutableListOf<BackupPaper>()
                for (j in 0 until papersArray.length()) {
                    val pObj = papersArray.optJSONObject(j)
                        ?: throw IllegalArgumentException("Invalid paper entry in '$name'.")
                    val paperNumber = pObj.optInt("paperNumber", -1)
                    require(paperNumber > 0) { "Invalid paper number in '$name'." }
                    require(seenPaperNumbers.add(paperNumber)) {
                        "Duplicate paper number $paperNumber in backup exam '$name'."
                    }
                    val pCreated = pObj.optLong("createdAt", createdAt).coerceAtLeast(0L)
                    val pUpdated = pObj.optLong("updatedAt", pCreated).coerceAtLeast(0L)
                    val pDisplayName = pObj.optString("displayName", "").trim().take(80)
                    val pSortOrder = pObj.optInt("sortOrder", paperNumber)
                    val pagesArr = pObj.optJSONArray("pages") ?: JSONArray()
                    val parsedPages = mutableListOf<BackupPage>()
                    for (k in 0 until pagesArr.length()) {
                        val pgObj = pagesArr.optJSONObject(k)
                            ?: throw IllegalArgumentException("Invalid page entry in '$name'.")
                        val pageNumber = pgObj.optInt("pageNumber", -1)
                        require(pageNumber > 0) { "Invalid page number in '$name'." }
                        val pgCreated = pgObj.optLong("createdAt", pCreated).coerceAtLeast(0L)
                        if (includesImages) {
                            val origEntry = pgObj.optString("originalEntry", "")
                            val labEntry = pgObj.optString("labeledEntry", "")
                            val origSha = pgObj.optString("originalSha256", "")
                            val labSha = pgObj.optString("labeledSha256", "")
                            require(isSafeRelativeZipPath(origEntry) && isSafeRelativeZipPath(labEntry)) {
                                "Unsafe or missing image entry path in '$name'."
                            }
                            require(origSha.length == 64 && labSha.length == 64) {
                                "Missing or invalid image checksum in '$name'."
                            }
                            val editsObj = pgObj.optJSONObject("edits")
                            val edits = if (editsObj != null) {
                                PageEditParams(
                                    rotation = editsObj.optInt("rotation", 0),
                                    straighten = editsObj.optDouble("straighten", 0.0).toFloat(),
                                    filter = editsObj.optString("filter", "ORIGINAL"),
                                    contrast = editsObj.optDouble("contrast", 1.0).toFloat(),
                                    brightness = editsObj.optDouble("brightness", 0.0).toFloat(),
                                    cropLeft = editsObj.optDouble("cropLeft", 0.0).toFloat(),
                                    cropTop = editsObj.optDouble("cropTop", 0.0).toFloat(),
                                    cropRight = editsObj.optDouble("cropRight", 0.0).toFloat(),
                                    cropBottom = editsObj.optDouble("cropBottom", 0.0).toFloat()
                                ).normalized()
                            } else {
                                PageEditParams()
                            }
                            parsedPages += BackupPage(
                                pageNumber = pageNumber,
                                createdAt = pgCreated,
                                contentHash = pgObj.optString("contentHash", ""),
                                edits = edits,
                                originalZipEntry = origEntry,
                                labeledZipEntry = labEntry,
                                originalSha256 = origSha,
                                labeledSha256 = labSha
                            )
                        } else {
                            parsedPages += BackupPage(pageNumber = pageNumber, createdAt = pgCreated)
                        }
                    }
                    parsedPapers += BackupPaper(
                        paperNumber = paperNumber,
                        createdAt = pCreated,
                        updatedAt = pUpdated,
                        pages = parsedPages,
                        displayName = pDisplayName,
                        sortOrder = pSortOrder
                    )
                }
                parsedExams += BackupExam(
                    name = name,
                    examDate = date,
                    pagesPerPaper = pagesPerPaper,
                    createdAt = createdAt,
                    papers = parsedPapers
                )
            }

            return BackupPayload(
                schemaVersion = schemaVersion,
                exportedAt = exportedAt,
                settings = settings,
                exams = parsedExams,
                includesImages = includesImages
            )
        }

        fun isSafeRelativeZipPath(entryName: String): Boolean {
            if (entryName.isBlank()) return false
            if (entryName.startsWith("/") || entryName.startsWith("\\")) return false
            if (entryName.contains('\\') || entryName.contains(':')) return false
            val segments = entryName.split('/')
            return segments.none { it.isEmpty() || it == "." || it == ".." }
        }

        private fun rejectForbiddenKeys(json: Any?) {
            when (json) {
                is JSONObject -> {
                    val keys = json.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val lower = key.lowercase(Locale.US)
                        require(FORBIDDEN_KEY_FRAGMENTS.none { lower.contains(it) }) {
                            "Backup contains disallowed credential field '$key'."
                        }
                        rejectForbiddenKeys(json.opt(key))
                    }
                }
                is JSONArray -> {
                    for (i in 0 until json.length()) {
                        rejectForbiddenKeys(json.opt(i))
                    }
                }
            }
        }

        private fun utcNow(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date())
    }

    suspend fun exportToUri(targetUri: Uri): Unit = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val currentSettings = settingsRepository.settings.first()
            val allExams = database.examDao().getAll().map { exam ->
                val papersWithPages = database.paperDao().getForExam(exam.id).map { pw ->
                    BackupPaper(
                        paperNumber = pw.paper.paperNumber,
                        createdAt = pw.paper.createdAt,
                        updatedAt = pw.paper.updatedAt,
                        displayName = pw.paper.displayName,
                        sortOrder = pw.paper.sortOrder,
                        pages = pw.pages.sortedBy { it.pageNumber }.map { page ->
                            BackupPage(pageNumber = page.pageNumber, createdAt = page.createdAt)
                        }
                    )
                }
                BackupExam(
                    name = exam.name,
                    examDate = exam.examDate,
                    pagesPerPaper = exam.pagesPerPaper,
                    createdAt = exam.createdAt,
                    papers = papersWithPages
                )
            }
            val json = serialize(currentSettings, allExams, includeImages = false)
            val output = context.contentResolver.openOutputStream(targetUri)
                ?: error("Unable to open destination file for writing.")
            output.use { stream ->
                stream.write(json.toByteArray(Charsets.UTF_8))
                stream.flush()
            }
        }
    }

    suspend fun exportFullZipToUri(
        targetUri: Uri,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }
    ): Unit = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val currentSettings = settingsRepository.settings.first()
            val exams = database.examDao().getAll()
            val entriesToWrite = mutableListOf<Pair<String, File>>()
            val backupExams = mutableListOf<BackupExam>()

            exams.forEachIndexed { eIdx, exam ->
                val backupPapers = mutableListOf<BackupPaper>()
                database.paperDao().getForExam(exam.id)
                    .sortedWith(compareBy<PaperWithPages> { it.paper.sortOrder }.thenBy { it.paper.paperNumber })
                    .forEach { pw ->
                        val backupPages = mutableListOf<BackupPage>()
                        pw.pages.sortedBy { it.pageNumber }.forEach { pg ->
                            val orig = File(pg.originalPath)
                            val lab = File(pg.labeledPath)
                            check(ImageProcessor.isReadableImage(orig)) {
                                "Cannot back up: ${exam.name} / ${pw.paper.effectiveTitle()} Page ${pg.pageNumber} original is missing or corrupted."
                            }
                            check(ImageProcessor.isReadableImage(lab)) {
                                "Cannot back up: ${exam.name} / ${pw.paper.effectiveTitle()} Page ${pg.pageNumber} labeled image is missing or corrupted."
                            }
                            val origSha = ImageProcessor.computeSha256(orig)
                            val labSha = ImageProcessor.computeSha256(lab)
                            val base = "images/exam_${eIdx + 1}/paper_${pw.paper.paperNumber}/page_${pg.pageNumber}"
                            val origEntry = "${base}_original.jpg"
                            val labEntry = "${base}_labeled.jpg"
                            entriesToWrite += origEntry to orig
                            entriesToWrite += labEntry to lab
                            backupPages += BackupPage(
                                pageNumber = pg.pageNumber,
                                createdAt = pg.createdAt,
                                contentHash = pg.contentHash.ifEmpty { origSha },
                                edits = pg.editParams(),
                                originalZipEntry = origEntry,
                                labeledZipEntry = labEntry,
                                originalSha256 = origSha,
                                labeledSha256 = labSha
                            )
                        }
                        backupPapers += BackupPaper(
                            paperNumber = pw.paper.paperNumber,
                            createdAt = pw.paper.createdAt,
                            updatedAt = pw.paper.updatedAt,
                            pages = backupPages,
                            displayName = pw.paper.displayName,
                            sortOrder = pw.paper.sortOrder
                        )
                    }
                backupExams += BackupExam(
                    name = exam.name,
                    examDate = exam.examDate,
                    pagesPerPaper = exam.pagesPerPaper,
                    createdAt = exam.createdAt,
                    papers = backupPapers
                )
            }

            val manifest = serialize(currentSettings, backupExams, includeImages = true)
            val totalFiles = entriesToWrite.size
            var written = 0
            val out = context.contentResolver.openOutputStream(targetUri)
                ?: error("Unable to open destination file for writing.")
            out.use { rawOut ->
                ZipOutputStream(BufferedOutputStream(rawOut)).use { zip ->
                    zip.putNextEntry(ZipEntry(MANIFEST_ENTRY))
                    zip.write(manifest.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()

                    entriesToWrite.forEach { (entryName, file) ->
                        zip.putNextEntry(ZipEntry(entryName))
                        file.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                        written++
                        onProgress(written, totalFiles)
                    }
                }
            }
        }
    }

    suspend fun importFromUri(
        sourceUri: Uri,
        conflictPolicy: BackupConflictPolicy = BackupConflictPolicy.FAIL
    ): RestoreSummary = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val raw = readBoundedUtf8(sourceUri)
            val payload = parseAndValidate(raw, expectFullZip = false)

            var paperCount = 0
            var pageCount = 0
            var examsRestored = 0
            var examsRenamed = 0
            var examsSkipped = 0
            val conflicts = mutableListOf<String>()

            withContext(NonCancellable) {
                database.withTransaction {
                    val existingExams = database.examDao().getAll()
                    val existingSignatures = existingExams.map { examSignature(it.name, it.examDate, it.pagesPerPaper) }.toMutableSet()
                    val conflictingNames = payload.exams
                        .filter { examSignature(it.name, it.examDate, it.pagesPerPaper) in existingSignatures }
                        .map { it.name }
                    if (conflictingNames.isNotEmpty() && conflictPolicy == BackupConflictPolicy.FAIL) {
                        throw BackupConflictException(conflictingNames)
                    }

                    payload.exams.forEach { exam ->
                        val sig = examSignature(exam.name, exam.examDate, exam.pagesPerPaper)
                        val hasConflict = sig in existingSignatures
                        if (hasConflict) {
                            conflicts += exam.name
                            if (conflictPolicy == BackupConflictPolicy.SKIP_EXISTING) {
                                examsSkipped++
                                return@forEach
                            }
                        }
                        val targetName = if (hasConflict && conflictPolicy == BackupConflictPolicy.RENAME_DUPLICATES) {
                            examsRenamed++
                            uniqueRestoredExamName(exam.name, exam.examDate, exam.pagesPerPaper, existingSignatures)
                        } else {
                            exam.name
                        }
                        val newExamId = database.examDao().insert(
                            ExamEntity(
                                name = targetName,
                                examDate = exam.examDate,
                                pagesPerPaper = exam.pagesPerPaper,
                                createdAt = exam.createdAt
                            )
                        )
                        existingSignatures += examSignature(targetName, exam.examDate, exam.pagesPerPaper)
                        examsRestored++
                        exam.papers.forEach { paper ->
                            database.paperDao().insert(
                                PaperEntity(
                                    examId = newExamId,
                                    paperNumber = paper.paperNumber,
                                    createdAt = paper.createdAt,
                                    updatedAt = paper.updatedAt,
                                    displayName = paper.displayName,
                                    sortOrder = paper.sortOrder
                                )
                            )
                            paperCount++
                            pageCount += paper.pages.size
                        }
                    }
                }
            }
            val settingsWarning = applySettingsSafely(payload.settings)
            RestoreSummary(
                examsRestored = examsRestored,
                papersRestored = paperCount,
                pagesMetadataRestored = pageCount,
                imagesRestored = 0,
                examsRenamed = examsRenamed,
                examsSkipped = examsSkipped,
                conflicts = conflicts,
                settingsWarning = settingsWarning
            )
        }
    }

    suspend fun importFullZipFromUri(
        sourceUri: Uri,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> },
        conflictPolicy: BackupConflictPolicy = BackupConflictPolicy.FAIL
    ): RestoreSummary = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            ImageProcessor.ensureStorageAvailable(context.filesDir, ImageProcessor.MIN_FREE_BYTES_SCAN)
            val stagingDir = File(context.cacheDir, "backup_staging/restore_${System.nanoTime()}").apply { mkdirs() }
            val stagingCanonical = stagingDir.canonicalPath + File.separator
            val copiedFiles = mutableListOf<File>()
            var dbCommitted = false
            try {
                // 1. Extract safely into staging dir with Zip Slip and ZIP bomb limits.
                val input = context.contentResolver.openInputStream(sourceUri)
                    ?: error("Unable to open ZIP backup file.")
                var entryCount = 0
                var totalBytes = 0L
                val extractedEntries = mutableSetOf<String>()
                val buffer = ByteArray(8192)
                input.use { rawIn ->
                    ZipInputStream(rawIn).use { zis ->
                        while (true) {
                            val entry = zis.nextEntry ?: break
                            entryCount++
                            require(entryCount <= MAX_ZIP_ENTRIES) { "ZIP backup contains too many entries." }
                            if (entry.isDirectory) {
                                zis.closeEntry()
                                continue
                            }
                            val name = entry.name
                            require(isSafeRelativeZipPath(name)) {
                                "Rejected unsafe ZIP entry path: '$name'."
                            }
                            val target = File(stagingDir, name)
                            require(target.canonicalPath.startsWith(stagingCanonical)) {
                                "Rejected path traversal ZIP entry: '$name'."
                            }
                            target.parentFile?.mkdirs()
                            var entryBytes = 0L
                            val maxForThis = if (name == MANIFEST_ENTRY) MAX_BACKUP_BYTES.toLong() else MAX_ZIP_SINGLE_ENTRY_BYTES
                            target.outputStream().use { out ->
                                while (true) {
                                    val r = zis.read(buffer)
                                    if (r == -1) break
                                    entryBytes += r
                                    totalBytes += r
                                    require(entryBytes <= maxForThis) { "ZIP entry '$name' exceeds size limit." }
                                    require(totalBytes <= MAX_ZIP_TOTAL_BYTES) { "ZIP backup exceeds uncompressed size limit." }
                                    out.write(buffer, 0, r)
                                }
                                out.flush()
                            }
                            extractedEntries += name
                            zis.closeEntry()
                        }
                    }
                }

                // Ensure destination storage can accommodate the actual uncompressed backup size + buffer.
                ImageProcessor.ensureStorageAvailable(
                    context.filesDir,
                    totalBytes + ImageProcessor.MIN_FREE_BYTES_SCAN
                )

                // 2. Parse and strictly validate manifest.json.
                val manifestFile = File(stagingDir, MANIFEST_ENTRY)
                require(manifestFile.isFile) { "ZIP backup is missing manifest.json." }
                val payload = parseAndValidate(manifestFile.readText(Charsets.UTF_8), expectFullZip = true)

                // 3. Validate EVERY referenced image file and SHA-256 checksum BEFORE modifying DB or filesDir.
                val totalChecks = payload.exams.sumOf { e -> e.papers.sumOf { p -> p.pages.size * 2 } }
                var checked = 0
                payload.exams.forEach { exam ->
                    exam.papers.forEach { paper ->
                        paper.pages.forEach { page ->
                            require(page.originalZipEntry in extractedEntries && page.labeledZipEntry in extractedEntries) {
                                "Missing image files in ZIP backup for '${exam.name}' Paper ${paper.paperNumber} Page ${page.pageNumber}."
                            }
                            val orig = File(stagingDir, page.originalZipEntry)
                            val lab = File(stagingDir, page.labeledZipEntry)
                            require(ImageProcessor.isReadableImage(orig) && ImageProcessor.isReadableImage(lab)) {
                                "Corrupted image in ZIP backup for '${exam.name}' Paper ${paper.paperNumber} Page ${page.pageNumber}."
                            }
                            require(ImageProcessor.computeSha256(orig) == page.originalSha256) {
                                "Checksum mismatch for original image in '${exam.name}' Paper ${paper.paperNumber} Page ${page.pageNumber}."
                            }
                            checked++
                            onProgress(checked, totalChecks)
                            require(ImageProcessor.computeSha256(lab) == page.labeledSha256) {
                                "Checksum mismatch for labeled image in '${exam.name}' Paper ${paper.paperNumber} Page ${page.pageNumber}."
                            }
                            checked++
                            onProgress(checked, totalChecks)
                        }
                    }
                }

                // 4. Commit all validated exams, papers, pages, and image files atomically.
                var examsRestored = 0
                var paperCount = 0
                var pageCount = 0
                var imagesRestored = 0
                var examsRenamed = 0
                var examsSkipped = 0
                val conflicts = mutableListOf<String>()

                withContext(NonCancellable) {
                    database.withTransaction {
                        val existingSignatures = database.examDao().getAll()
                            .map { examSignature(it.name, it.examDate, it.pagesPerPaper) }
                            .toMutableSet()

                        val conflictingNames = payload.exams
                            .filter { examSignature(it.name, it.examDate, it.pagesPerPaper) in existingSignatures }
                            .map { it.name }
                        if (conflictingNames.isNotEmpty() && conflictPolicy == BackupConflictPolicy.FAIL) {
                            throw BackupConflictException(conflictingNames)
                        }

                        payload.exams.forEach { exam ->
                            val sig = examSignature(exam.name, exam.examDate, exam.pagesPerPaper)
                            val hasConflict = sig in existingSignatures
                            if (hasConflict) {
                                conflicts += exam.name
                                if (conflictPolicy == BackupConflictPolicy.SKIP_EXISTING) {
                                    examsSkipped++
                                    return@forEach
                                }
                            }
                            val targetName = if (hasConflict && conflictPolicy == BackupConflictPolicy.RENAME_DUPLICATES) {
                                examsRenamed++
                                uniqueRestoredExamName(exam.name, exam.examDate, exam.pagesPerPaper, existingSignatures)
                            } else {
                                exam.name
                            }
                            val newExamId = database.examDao().insert(
                                ExamEntity(
                                    name = targetName,
                                    examDate = exam.examDate,
                                    pagesPerPaper = exam.pagesPerPaper,
                                    createdAt = exam.createdAt
                                )
                            )
                            existingSignatures += examSignature(targetName, exam.examDate, exam.pagesPerPaper)
                            examsRestored++
                            exam.papers.forEach { paper ->
                                val newPaperId = database.paperDao().insert(
                                    PaperEntity(
                                        examId = newExamId,
                                        paperNumber = paper.paperNumber,
                                        createdAt = paper.createdAt,
                                        updatedAt = paper.updatedAt,
                                        displayName = paper.displayName,
                                        sortOrder = paper.sortOrder
                                    )
                                )
                                paperCount++
                                val destDir = File(context.filesDir, "scans/exam_$newExamId/paper_${paper.paperNumber}").apply { mkdirs() }
                                paper.pages.forEach { pg ->
                                    val destOrig = ImageProcessor.newImmutablePageFile(destDir, pg.pageNumber, "original")
                                    val destLab = ImageProcessor.newImmutablePageFile(destDir, pg.pageNumber, "labeled")
                                    File(stagingDir, pg.originalZipEntry).copyTo(destOrig, overwrite = true)
                                    copiedFiles += destOrig
                                    File(stagingDir, pg.labeledZipEntry).copyTo(destLab, overwrite = true)
                                    copiedFiles += destLab
                                    database.pageDao().insert(
                                        PageEntity(
                                            paperId = newPaperId,
                                            pageNumber = pg.pageNumber,
                                            originalPath = destOrig.absolutePath,
                                            labeledPath = destLab.absolutePath,
                                            createdAt = pg.createdAt,
                                            contentHash = pg.contentHash.ifEmpty { pg.originalSha256 },
                                            editRotation = pg.edits.rotation,
                                            editStraighten = pg.edits.straighten,
                                            editFilter = pg.edits.filter,
                                            editContrast = pg.edits.contrast,
                                            editBrightness = pg.edits.brightness,
                                            editCropLeft = pg.edits.cropLeft,
                                            editCropTop = pg.edits.cropTop,
                                            editCropRight = pg.edits.cropRight,
                                            editCropBottom = pg.edits.cropBottom
                                        )
                                    )
                                    pageCount++
                                    imagesRestored += 2
                                }
                            }
                        }
                    }
                    // CRITICAL: Mark committed immediately after Room transaction succeeds so no
                    // post-commit error (e.g., DataStore settings update) can ever delete committed images!
                    dbCommitted = true
                }

                val settingsWarning = applySettingsSafely(payload.settings)

                RestoreSummary(
                    examsRestored = examsRestored,
                    papersRestored = paperCount,
                    pagesMetadataRestored = pageCount,
                    imagesRestored = imagesRestored,
                    examsRenamed = examsRenamed,
                    examsSkipped = examsSkipped,
                    conflicts = conflicts,
                    settingsWarning = settingsWarning
                )
            } catch (t: Throwable) {
                if (!dbCommitted) {
                    withContext(NonCancellable) {
                        copiedFiles.forEach { it.delete() }
                    }
                }
                throw t
            } finally {
                stagingDir.deleteRecursively()
            }
        }
    }

    suspend fun importAutoFromUri(
        sourceUri: Uri,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> },
        conflictPolicy: BackupConflictPolicy = BackupConflictPolicy.FAIL
    ): RestoreSummary = withContext(Dispatchers.IO) {
        val header = ByteArray(4)
        val isZip = context.contentResolver.openInputStream(sourceUri)?.use { stream ->
            val r = stream.read(header)
            r >= 2 && header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte()
        } ?: false
        if (isZip) {
            importFullZipFromUri(sourceUri, onProgress, conflictPolicy)
        } else {
            importFromUri(sourceUri, conflictPolicy)
        }
    }

    private suspend fun applySettingsSafely(settings: AppSettings): String? {
        return try {
            postCommitSettingsHookForTest?.invoke()
            settingsRepository.applyBackupSettings(settings)
            null
        } catch (t: Throwable) {
            t.message ?: "Settings could not be updated after restoring exams."
        }
    }

    private fun examSignature(name: String, date: String, pagesPerPaper: Int): String =
        "$name|$date|$pagesPerPaper"

    private fun uniqueRestoredExamName(
        baseName: String,
        date: String,
        pagesPerPaper: Int,
        existingSignatures: Set<String>
    ): String {
        var index = 1
        while (true) {
            val suffix = if (index == 1) " (Restored)" else " (Restored $index)"
            val candidate = (baseName.take(MAX_NAME_LENGTH - suffix.length) + suffix).trim()
            if (examSignature(candidate, date, pagesPerPaper) !in existingSignatures) {
                return candidate
            }
            index++
        }
    }

    private fun readBoundedUtf8(uri: Uri): String {
        val input = context.contentResolver.openInputStream(uri)
            ?: error("Unable to open backup file.")
        input.use { stream ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val read = stream.read(buffer)
                if (read == -1) break
                total += read
                require(total <= MAX_BACKUP_BYTES) { "Backup file exceeds 5 MB limit." }
                out.write(buffer, 0, read)
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }
}
