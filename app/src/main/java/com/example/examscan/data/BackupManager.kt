package com.example.examscan.data

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class BackupPage(
    val pageNumber: Int,
    val createdAt: Long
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
    val exams: List<BackupExam>
)

data class RestoreSummary(
    val examsRestored: Int,
    val papersRestored: Int,
    val pagesMetadataRestored: Int
)

class BackupManager(
    private val context: Context,
    private val database: AppDatabase,
    private val settingsRepository: SettingsRepository
) {
    companion object {
        const val SCHEMA_VERSION = 1
        const val MAX_BACKUP_BYTES = 5 * 1024 * 1024 // 5 MB safety limit
        private const val MAX_EXAMS = 2_000
        private const val MAX_PAPERS_PER_EXAM = 5_000
        private const val MAX_NAME_LENGTH = 200
        private val DATE_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")

        private val FORBIDDEN_KEY_FRAGMENTS = listOf(
            "password", "secret", "apikey", "api_key", "token", "keystore", "credential"
        )

        fun serialize(settings: AppSettings, exams: List<BackupExam>): String {
            val root = JSONObject()
            root.put("schemaVersion", SCHEMA_VERSION)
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
                        pagesArray.put(
                            JSONObject().apply {
                                put("pageNumber", page.pageNumber)
                                put("createdAt", page.createdAt)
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

        fun parseAndValidate(rawJson: String): BackupPayload {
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
            require(schemaVersion == SCHEMA_VERSION) {
                "Unsupported backup schema version ($schemaVersion)."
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

                val parsedPapers = mutableListOf<BackupPaper>()
                for (j in 0 until papersArray.length()) {
                    val pObj = papersArray.optJSONObject(j)
                        ?: throw IllegalArgumentException("Invalid paper entry in '$name'.")
                    val paperNumber = pObj.optInt("paperNumber", -1)
                    require(paperNumber > 0) { "Invalid paper number in '$name'." }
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
                        parsedPages += BackupPage(pageNumber = pageNumber, createdAt = pgCreated)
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
                exams = parsedExams
            )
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
        val json = serialize(currentSettings, allExams)
        val output = context.contentResolver.openOutputStream(targetUri)
            ?: error("Unable to open destination file for writing.")
        output.use { stream ->
            stream.write(json.toByteArray(Charsets.UTF_8))
            stream.flush()
        }
    }

    suspend fun importFromUri(sourceUri: Uri): RestoreSummary = withContext(Dispatchers.IO) {
        val raw = readBoundedUtf8(sourceUri)
        val payload = parseAndValidate(raw)

        // Apply settings only after the full JSON payload passed validation.
        settingsRepository.applyBackupSettings(payload.settings)

        var paperCount = 0
        var pageCount = 0
        val existingSignatures = database.examDao().getAll()
            .map { "${it.name}|${it.examDate}|${it.pagesPerPaper}" }
            .toMutableSet()

        var examsRestored = 0
        payload.exams.forEach { exam ->
            val sig = "${exam.name}|${exam.examDate}|${exam.pagesPerPaper}"
            if (sig in existingSignatures) return@forEach
            val newExamId = database.examDao().insert(
                ExamEntity(
                    name = exam.name,
                    examDate = exam.examDate,
                    pagesPerPaper = exam.pagesPerPaper,
                    createdAt = exam.createdAt
                )
            )
            existingSignatures += sig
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
        RestoreSummary(
            examsRestored = examsRestored,
            papersRestored = paperCount,
            pagesMetadataRestored = pageCount
        )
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
