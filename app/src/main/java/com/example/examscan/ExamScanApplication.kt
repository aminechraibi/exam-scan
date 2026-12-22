package com.example.examscan

import android.app.Application
import com.example.examscan.data.AppDatabase
import com.example.examscan.data.BackupManager
import com.example.examscan.data.ExamRepository
import com.example.examscan.data.ImageProcessor
import com.example.examscan.data.PendingScanStore
import com.example.examscan.data.SettingsRepository
import com.example.examscan.diagnostics.DiagnosticCategory
import com.example.examscan.diagnostics.Diagnostics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ExamScanApplication : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val mutationMutex = Mutex()

    val database by lazy { AppDatabase.create(this) }
    val repository by lazy {
        ExamRepository(
            context = this,
            exams = database.examDao(),
            papers = database.paperDao(),
            pages = database.pageDao(),
            database = database,
            processedBatches = database.processedScanBatchDao(),
            mutationMutex = mutationMutex
        )
    }
    val settingsRepository by lazy { SettingsRepository(this) }
    val backupManager by lazy { BackupManager(this, database, settingsRepository, mutationMutex) }
    val pendingScanStore by lazy { PendingScanStore(this) }

    override fun onCreate() {
        super.onCreate()
        Diagnostics.initialize(this)
        appScope.launch {
            runCatching {
                mutationMutex.withLock {
                    val referenced = database.pageDao().getAllFilePaths().toSet()
                    ImageProcessor.cleanupStaleTempFiles(filesDir, cacheDir, referenced)
                }
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Diagnostics.log(
            DiagnosticCategory.RUNTIME,
            "memory_trim",
            Diagnostics.runtimeSnapshot() + mapOf("level" to level)
        )
    }

    override fun onLowMemory() {
        super.onLowMemory()
        Diagnostics.log(DiagnosticCategory.RUNTIME, "low_memory", Diagnostics.runtimeSnapshot())
    }
}
