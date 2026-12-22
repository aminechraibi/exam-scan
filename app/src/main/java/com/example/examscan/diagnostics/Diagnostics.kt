package com.example.examscan.diagnostics

import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import androidx.core.content.FileProvider
import com.example.examscan.BuildConfig
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class DiagnosticCategory(val title: String) {
    RUNTIME("App exceptions and freezes"),
    ML_KIT("Physical-phone ML Kit"),
    DOCUMENT_QUALITY("Real document quality"),
    STORAGE("Storage and low-space"),
    SHARING("External sharing"),
    LIFECYCLE("Reboot, lock, and lifecycle"),
    RELEASE("Production release signing")
}

object Diagnostics {
    const val MAX_BYTES = 500_000L
    private const val PREFS = "diagnostic_settings"
    private const val ENABLED = "enabled"
    private const val SESSION_ACTIVE = "session_active"
    private const val LEGACY_PREV_FILE = "events.previous.jsonl"

    private lateinit var app: Application
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ExamScan-Diagnostics").apply { isDaemon = true }
    }
    private val watchdog = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ExamScan-Watchdog").apply { isDaemon = true }
    }
    private var watchdogTask: ScheduledFuture<*>? = null
    private val startedActivities = AtomicInteger(0)
    private val mainHeartbeat = AtomicLong(System.currentTimeMillis())
    private val stallReported = AtomicBoolean(false)

    private val secretPatterns = listOf(
        Regex("AIza[0-9A-Za-z_-]{20,}"),
        Regex("sk-[A-Za-z0-9_-]{16,}"),
        Regex("gh[pousr]_[A-Za-z0-9]{20,}"),
        Regex("github_pat_[A-Za-z0-9_]{20,}"),
        Regex("AKIA[0-9A-Z]{16}"),
        Regex("(?i)bearer\\s+[A-Za-z0-9._-]+"),
        Regex("(?i)(password|passwd|secret|api[_-]?key|token)\\s*[:=]\\s*\\S+")
    )

    fun initialize(application: Application) {
        app = application
        val prefs = application.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val previousSessionInterrupted = prefs.getBoolean(SESSION_ACTIVE, false)
        prefs.edit().putBoolean(SESSION_ACTIVE, true).apply()
        // Remove legacy overflow rotation file so total log size strictly stays <= 500 KB.
        File(logFile().parentFile, LEGACY_PREV_FILE).delete()
        installExceptionHandler()
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) =
                log(DiagnosticCategory.LIFECYCLE, "activity_created", mapOf("restored" to (state != null)))

            override fun onActivityStarted(activity: Activity) {
                if (startedActivities.incrementAndGet() == 1) updateWatchdogState()
                log(DiagnosticCategory.LIFECYCLE, "activity_started")
            }

            override fun onActivityResumed(activity: Activity) =
                log(DiagnosticCategory.LIFECYCLE, "activity_resumed")

            override fun onActivityPaused(activity: Activity) =
                log(DiagnosticCategory.LIFECYCLE, "activity_paused")

            override fun onActivityStopped(activity: Activity) {
                if (startedActivities.decrementAndGet() <= 0) {
                    startedActivities.set(0)
                    updateWatchdogState()
                }
                log(DiagnosticCategory.LIFECYCLE, "activity_stopped")
            }

            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) =
                log(DiagnosticCategory.LIFECYCLE, "state_saved")

            override fun onActivityDestroyed(activity: Activity) =
                log(DiagnosticCategory.LIFECYCLE, "activity_destroyed", mapOf("changing_configuration" to activity.isChangingConfigurations))
        })
        log(DiagnosticCategory.RELEASE, "app_started", deviceSnapshot())
        if (previousSessionInterrupted) {
            log(DiagnosticCategory.RUNTIME, "previous_process_ended_without_shutdown", runtimeSnapshot())
        }
    }

    fun isEnabled(context: Context = app): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ENABLED, false)

    fun setEnabled(enabled: Boolean) {
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(ENABLED, enabled).apply()
        updateWatchdogState()
    }

    fun isCategoryEnabled(category: DiagnosticCategory): Boolean =
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(category.name, true)

    fun setCategoryEnabled(category: DiagnosticCategory, enabled: Boolean) {
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(category.name, enabled).apply()
    }

    fun log(
        category: DiagnosticCategory,
        event: String,
        details: Map<String, Any?> = emptyMap(),
        error: Throwable? = null
    ) {
        if (!::app.isInitialized || !isEnabled() || !isCategoryEnabled(category)) return
        val record = createRecord(category, event, details, error)
        writer.execute { writeNow(record) }
    }

    fun operationStarted(
        category: DiagnosticCategory,
        operation: String,
        details: Map<String, Any?> = emptyMap()
    ): Long {
        val id = System.nanoTime()
        log(category, "operation_started", details + mapOf("operation" to operation, "operation_id" to id))
        return id
    }

    fun operationFinished(
        category: DiagnosticCategory,
        operation: String,
        id: Long,
        startedAtMillis: Long,
        details: Map<String, Any?> = emptyMap()
    ) {
        val duration = System.currentTimeMillis() - startedAtMillis
        log(
            category,
            if (duration >= 3000) "slow_operation_finished" else "operation_finished",
            details + mapOf("operation" to operation, "operation_id" to id, "duration_ms" to duration) + runtimeSnapshot()
        )
    }

    fun operationFailed(
        category: DiagnosticCategory,
        operation: String,
        id: Long,
        startedAtMillis: Long,
        error: Throwable
    ) {
        log(
            category,
            "operation_failed",
            mapOf("operation" to operation, "operation_id" to id, "duration_ms" to (System.currentTimeMillis() - startedAtMillis)) + runtimeSnapshot(),
            error
        )
    }

    fun checkpoint(category: DiagnosticCategory) = log(category, "manual_checkpoint", deviceSnapshot())

    fun exportUri(): Uri {
        flush()
        val exportDir = File(app.cacheDir, "diagnostics").apply { mkdirs() }
        val export = File(exportDir, "ExamScan-diagnostics-${System.currentTimeMillis()}.jsonl")
        val header = JSONObject(
            mapOf(
                "type" to "diagnostic_header",
                "generated_at" to utcNow(),
                "limit_bytes" to MAX_BYTES,
                "device" to JSONObject(deviceSnapshot())
            )
        ).toString()
        export.writeText(header + "\n")
        val source = logFile()
        if (source.exists()) export.appendBytes(source.readBytes())
        return FileProvider.getUriForFile(app, "${app.packageName}.files", export)
    }

    fun readFormattedReport(): String {
        flush()
        val snapshot = deviceSnapshot()
        val sb = StringBuilder()
        sb.appendLine("=== ExamScan Diagnostic Report ===")
        sb.appendLine("Generated: ${utcNow()}")
        sb.appendLine("App Version: ${snapshot["app_version"]} (code ${snapshot["version_code"]}, debug=${snapshot["debug_build"]})")
        sb.appendLine("Device: ${snapshot["manufacturer"]} ${snapshot["model"]} (API ${snapshot["api"]})")
        sb.appendLine("Signing: ${snapshot["signing"]}")
        sb.appendLine("Storage Available: ${snapshot["available_storage_bytes"]} bytes")
        sb.appendLine("Log Size: ${logSizeInternal()} / $MAX_BYTES bytes")
        sb.appendLine()
        val file = logFile()
        if (!file.exists() || file.length() == 0L) {
            sb.appendLine("No diagnostic events recorded yet.")
            return sb.toString()
        }
        val lines = file.readLines().filter { it.isNotBlank() }
        sb.appendLine("--- Events (${lines.size} unique entries) ---")
        lines.forEach { raw ->
            try {
                val obj = JSONObject(raw)
                val count = obj.optInt("count", 1)
                val firstSeen = obj.optString("first_seen", obj.optString("timestamp", ""))
                val lastSeen = obj.optString("last_seen", firstSeen)
                val cat = obj.optString("category", "UNKNOWN")
                val ev = obj.optString("event", "unknown")
                val countLabel = if (count > 1) " [x$count | first=$firstSeen | last=$lastSeen]" else " [$lastSeen]"
                sb.appendLine("[$cat] $ev$countLabel")
                val details = obj.optJSONObject("details")
                if (details != null && details.length() > 0) {
                    sb.appendLine("  details: $details")
                }
                if (obj.has("error_type")) {
                    sb.appendLine("  error: ${obj.optString("error_type")}: ${obj.optString("error_message")}")
                }
                if (obj.has("stack_trace")) {
                    sb.appendLine("  stack: ${obj.optString("stack_trace").take(1200)}")
                }
            } catch (_: Throwable) {
                sb.appendLine(raw.take(300))
            }
        }
        return sb.toString()
    }

    fun saveToUri(context: Context, targetUri: Uri) {
        val report = readFormattedReport()
        val out = context.contentResolver.openOutputStream(targetUri)
            ?: error("Unable to open destination file.")
        out.use { stream ->
            stream.write(report.toByteArray(Charsets.UTF_8))
            stream.flush()
        }
    }

    fun clear() {
        flush()
        synchronized(this) {
            logFile().delete()
            File(logFile().parentFile, LEGACY_PREV_FILE).delete()
            File(app.cacheDir, "diagnostics").deleteRecursively()
        }
    }

    fun logSize(): Long {
        flush()
        return logSizeInternal()
    }

    private fun logSizeInternal(): Long {
        val file = logFile()
        return if (file.exists()) file.length() else 0L
    }

    fun share(context: Context): Boolean {
        val uri = exportUri()
        log(DiagnosticCategory.SHARING, "diagnostic_share_opened")
        return try {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/x-ndjson"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(sendIntent, "Share diagnostics").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    private fun createRecord(
        category: DiagnosticCategory,
        event: String,
        details: Map<String, Any?>,
        error: Throwable?
    ): JSONObject {
        val now = utcNow()
        val safeEvent = event.take(80)
        val safeErrorType = error?.javaClass?.simpleName?.take(80)
        val safeErrorMessage = error?.message?.let { sanitizeString(it) }
        val sig = buildString {
            append(category.name).append('|')
            append(safeEvent).append('|')
            append(safeErrorType.orEmpty()).append('|')
            append(safeErrorMessage.orEmpty())
        }
        return JSONObject().apply {
            put("timestamp", now)
            put("first_seen", now)
            put("last_seen", now)
            put("count", 1)
            put("signature", sig)
            put("category", category.name)
            put("event", safeEvent)
            put("details", JSONObject(details.mapValues { sanitize(it.value) }))
            if (error != null) {
                put("error_type", safeErrorType)
                put("error_message", safeErrorMessage ?: JSONObject.NULL)
                put("stack_trace", sanitizeString(error.stackTraceToString(), maxLen = 2000))
            }
        }
    }

    private fun deviceSnapshot(): Map<String, Any?> {
        val stat = runCatching { StatFs(app.filesDir.absolutePath) }.getOrNull()
        val signing = try {
            if (Build.VERSION.SDK_INT >= 28) {
                val info = app.packageManager.getPackageInfo(
                    app.packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES
                ).signingInfo
                if (info?.hasMultipleSigners() == true) "multiple" else if (info != null) "present" else "missing"
            } else {
                "legacy_present"
            }
        } catch (_: Throwable) {
            "unknown"
        }
        val pkgInfo = runCatching {
            app.packageManager.getPackageInfo(app.packageName, 0)
        }.getOrNull()
        val versionName = pkgInfo?.versionName ?: BuildConfig.VERSION_NAME
        val versionCode = if (pkgInfo != null) {
            if (Build.VERSION.SDK_INT >= 28) pkgInfo.longVersionCode else @Suppress("DEPRECATION") pkgInfo.versionCode.toLong()
        } else {
            BuildConfig.VERSION_CODE.toLong()
        }
        return mapOf(
            "app_version" to versionName,
            "version_code" to versionCode,
            "debug_build" to BuildConfig.DEBUG,
            "signing" to signing,
            "manufacturer" to Build.MANUFACTURER,
            "model" to Build.MODEL,
            "api" to Build.VERSION.SDK_INT,
            "available_storage_bytes" to (stat?.availableBytes ?: -1L),
            "total_storage_bytes" to (stat?.totalBytes ?: -1L)
        )
    }

    fun runtimeSnapshot(): Map<String, Any?> {
        val runtime = Runtime.getRuntime()
        val stat = runCatching { StatFs(app.filesDir.absolutePath) }.getOrNull()
        return mapOf(
            "heap_used_bytes" to (runtime.totalMemory() - runtime.freeMemory()),
            "heap_free_bytes" to runtime.freeMemory(),
            "heap_max_bytes" to runtime.maxMemory(),
            "available_storage_bytes" to (stat?.availableBytes ?: -1L),
            "thread_count" to Thread.getAllStackTraces().size
        )
    }

    private fun installExceptionHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            if (isEnabled() && isCategoryEnabled(DiagnosticCategory.RUNTIME)) {
                writeNow(
                    createRecord(
                        DiagnosticCategory.RUNTIME,
                        "uncaught_exception",
                        runtimeSnapshot() + mapOf("thread" to thread.name),
                        error
                    )
                )
            }
            previous?.uncaughtException(thread, error)
        }
    }

    @Synchronized
    private fun updateWatchdogState() {
        val shouldRun = ::app.isInitialized && isEnabled() && startedActivities.get() > 0
        if (shouldRun && watchdogTask == null) {
            mainHeartbeat.set(System.currentTimeMillis())
            stallReported.set(false)
            val main = Handler(Looper.getMainLooper())
            watchdogTask = watchdog.scheduleAtFixedRate({
                main.post {
                    mainHeartbeat.set(System.currentTimeMillis())
                    if (stallReported.getAndSet(false)) {
                        log(DiagnosticCategory.RUNTIME, "main_thread_recovered", runtimeSnapshot())
                    }
                }
                val delay = System.currentTimeMillis() - mainHeartbeat.get()
                if (delay >= 5000 && stallReported.compareAndSet(false, true)) {
                    val stack = Looper.getMainLooper().thread.stackTrace.joinToString("\n").take(2000)
                    log(
                        DiagnosticCategory.RUNTIME,
                        "main_thread_stall",
                        runtimeSnapshot() + mapOf("blocked_ms" to delay, "main_thread_stack" to stack)
                    )
                }
            }, 3, 3, TimeUnit.SECONDS)
        } else if (!shouldRun && watchdogTask != null) {
            watchdogTask?.cancel(false)
            watchdogTask = null
        }
    }

    @Synchronized
    private fun writeNow(newRecord: JSONObject) {
        val file = logFile()
        val entries = mutableListOf<JSONObject>()
        if (file.exists()) {
            file.readLines().forEach { line ->
                if (line.isNotBlank()) {
                    runCatching { JSONObject(line) }.getOrNull()?.let { entries += it }
                }
            }
        }

        // Deduplicate recurring identical entries by signature.
        val signature = newRecord.optString("signature", "")
        val matchIndex = if (signature.isNotEmpty()) {
            entries.indexOfFirst { it.optString("signature", "") == signature }
        } else -1

        if (matchIndex >= 0) {
            val existing = entries.removeAt(matchIndex)
            val count = existing.optInt("count", 1) + 1
            val now = newRecord.optString("timestamp", utcNow())
            existing.put("count", count)
            existing.put("last_seen", now)
            existing.put("timestamp", now)
            if (!existing.has("first_seen")) {
                existing.put("first_seen", now)
            }
            entries += existing
        } else {
            entries += newRecord
        }

        // Enforce strict <= 500 KB cap by removing oldest entries first.
        var serializedLines = entries.map { it.toString() }
        var totalBytes = serializedLines.sumOf { (it + "\n").toByteArray(Charsets.UTF_8).size.toLong() }
        while (totalBytes > MAX_BYTES && serializedLines.size > 1) {
            val dropped = serializedLines.first()
            serializedLines = serializedLines.drop(1)
            totalBytes -= (dropped + "\n").toByteArray(Charsets.UTF_8).size.toLong()
        }
        val finalText = if (serializedLines.isEmpty()) "" else serializedLines.joinToString("\n") + "\n"
        val finalBytes = finalText.toByteArray(Charsets.UTF_8)
        val bounded = if (finalBytes.size > MAX_BYTES) {
            finalBytes.copyOfRange(0, MAX_BYTES.toInt())
        } else {
            finalBytes
        }
        val temp = File(file.parentFile, "${file.name}.tmp")
        try {
            temp.outputStream().use { out ->
                out.write(bounded)
                out.flush()
            }
            if (!temp.renameTo(file)) {
                file.writeBytes(bounded)
                temp.delete()
            }
        } catch (_: Throwable) {
            temp.delete()
        }
    }

    private fun flush() {
        if (::app.isInitialized) {
            runCatching { writer.submit {}.get(5, TimeUnit.SECONDS) }
        }
    }

    private fun sanitize(value: Any?): Any = when (value) {
        null -> JSONObject.NULL
        is Number, is Boolean -> value
        else -> sanitizeString(value.toString())
    }

    private fun sanitizeString(input: String, maxLen: Int = 240): String {
        var result = input
            .replace(Regex("(?:content|file)://\\S+"), "[uri]")
            .replace(Regex("/[^\\s\"']+"), "[path]")
        secretPatterns.forEach { pattern ->
            result = result.replace(pattern, "[redacted]")
        }
        return result.take(maxLen)
    }

    private fun logFile() = File(app.filesDir, "diagnostics/events.jsonl").apply { parentFile?.mkdirs() }

    private fun utcNow() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
        .format(Date())
}
