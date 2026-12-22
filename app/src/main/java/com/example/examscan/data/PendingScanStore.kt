package com.example.examscan.data

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

enum class PendingScanKind {
    SINGLE,
    BULK,
    REPLACE,
    INSERT
}

data class PendingScanRequest(
    val kind: PendingScanKind,
    val examId: Long,
    val paperId: Long = 0L,
    val pageId: Long = 0L,
    val afterPage: Int = 0,
    val pagesPerPaper: Int = 1,
    val createdAtMs: Long = System.currentTimeMillis()
)

data class RecoverableScanBatch(
    val id: String,
    val request: PendingScanRequest,
    val filePaths: List<String>,
    val lastError: String = ""
)

class PendingScanStore(private val context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        private const val PREFS_NAME = "pending_scan_store"
        private const val KEY_REQUEST = "active_request"
        private const val KEY_BATCHES = "recoverable_batches"
    }

    @Synchronized
    fun saveRequest(request: PendingScanRequest) {
        val json = encodeRequest(request).toString()
        prefs.edit().putString(KEY_REQUEST, json).commit()
    }

    @Synchronized
    fun readRequest(): PendingScanRequest? {
        val raw = prefs.getString(KEY_REQUEST, null) ?: return null
        return runCatching { decodeRequest(JSONObject(raw)) }.getOrNull()
    }

    @Synchronized
    fun consumeRequest(): PendingScanRequest? {
        val current = readRequest()
        prefs.edit().remove(KEY_REQUEST).commit()
        return current
    }

    @Synchronized
    fun clearRequest() {
        prefs.edit().remove(KEY_REQUEST).commit()
    }

    suspend fun stageIncomingBatch(
        request: PendingScanRequest,
        uris: List<Uri>
    ): RecoverableScanBatch = withContext(Dispatchers.IO) {
        val batchId = "batch_${System.currentTimeMillis()}_${System.nanoTime() % 100_000}"
        val dir = File(context.filesDir, "pending_scans/$batchId").apply { mkdirs() }
        val copied = mutableListOf<String>()
        try {
            uris.forEachIndexed { idx, uri ->
                val dest = File(dir, "scan_%03d.jpg".format(idx + 1))
                val input = context.contentResolver.openInputStream(uri)
                    ?: error("Cannot read scanned image #${idx + 1}")
                input.use { src ->
                    dest.outputStream().use { out ->
                        src.copyTo(out)
                        out.flush()
                    }
                }
                if (!dest.isFile || dest.length() == 0L) {
                    error("Scanned image #${idx + 1} is empty")
                }
                copied += dest.absolutePath
            }
            val batch = RecoverableScanBatch(batchId, request, copied)
            upsertBatch(batch)
            batch
        } catch (t: Throwable) {
            dir.deleteRecursively()
            throw t
        }
    }

    @Synchronized
    fun listBatches(): List<RecoverableScanBatch> {
        val raw = prefs.getString(KEY_BATCHES, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val id = obj.getString("id")
                    val req = decodeRequest(obj.getJSONObject("request"))
                    val filesArr = obj.getJSONArray("files")
                    val paths = buildList {
                        for (j in 0 until filesArr.length()) {
                            add(filesArr.getString(j))
                        }
                    }
                    // Skip entries whose staged files no longer exist.
                    if (paths.isNotEmpty() && paths.all { File(it).isFile }) {
                        add(RecoverableScanBatch(id, req, paths, obj.optString("lastError", "")))
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun recordBatchError(batchId: String, message: String) {
        val updated = listBatches().map {
            if (it.id == batchId) it.copy(lastError = message.take(240)) else it
        }
        persistBatches(updated)
    }

    @Synchronized
    fun removeBatch(batchId: String) {
        val remaining = listBatches().filterNot { it.id == batchId }
        persistBatches(remaining)
        File(context.filesDir, "pending_scans/$batchId").deleteRecursively()
    }

    @Synchronized
    private fun upsertBatch(batch: RecoverableScanBatch) {
        val updated = listBatches().filterNot { it.id == batch.id } + batch
        persistBatches(updated)
    }

    @Synchronized
    private fun persistBatches(batches: List<RecoverableScanBatch>) {
        val arr = JSONArray()
        batches.forEach { b ->
            val filesArr = JSONArray()
            b.filePaths.forEach { filesArr.put(it) }
            arr.put(
                JSONObject().apply {
                    put("id", b.id)
                    put("request", encodeRequest(b.request))
                    put("files", filesArr)
                    if (b.lastError.isNotEmpty()) put("lastError", b.lastError)
                }
            )
        }
        prefs.edit().putString(KEY_BATCHES, arr.toString()).commit()
    }

    private fun encodeRequest(req: PendingScanRequest): JSONObject = JSONObject().apply {
        put("kind", req.kind.name)
        put("examId", req.examId)
        put("paperId", req.paperId)
        put("pageId", req.pageId)
        put("afterPage", req.afterPage)
        put("pagesPerPaper", req.pagesPerPaper)
        put("createdAtMs", req.createdAtMs)
    }

    private fun decodeRequest(obj: JSONObject): PendingScanRequest = PendingScanRequest(
        kind = PendingScanKind.valueOf(obj.getString("kind")),
        examId = obj.getLong("examId"),
        paperId = obj.optLong("paperId", 0L),
        pageId = obj.optLong("pageId", 0L),
        afterPage = obj.optInt("afterPage", 0),
        pagesPerPaper = obj.optInt("pagesPerPaper", 1).coerceAtLeast(1),
        createdAtMs = obj.optLong("createdAtMs", System.currentTimeMillis())
    )
}
