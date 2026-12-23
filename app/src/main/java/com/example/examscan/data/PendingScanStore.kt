package com.example.examscan.data

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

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
    val createdAtMs: Long = System.currentTimeMillis(),
    val requestId: String = PendingScanStore.newBatchId(),
    val resultUris: List<String> = emptyList(),
    val lastError: String = ""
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

        fun newBatchId(): String = "batch_${UUID.randomUUID()}"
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

    @Synchronized
    fun clearRequestIfMatches(requestId: String?) {
        if (requestId.isNullOrBlank()) return
        val current = readRequest()
        if (current != null && current.requestId == requestId) {
            prefs.edit().remove(KEY_REQUEST).commit()
        }
    }

    /**
     * Synchronously persists ML Kit result URIs alongside the pending request before any async
     * staging begins so process death right after onActivityResult never drops scan results.
     */
    @Synchronized
    fun attachResultUris(
        request: PendingScanRequest,
        uris: List<Uri>
    ): PendingScanRequest {
        val existing = readRequest()
        val base = if (existing != null && existing.requestId == request.requestId) existing else request
        val updated = base.copy(
            resultUris = uris.map { it.toString() },
            lastError = ""
        )
        prefs.edit().putString(KEY_REQUEST, encodeRequest(updated).toString()).commit()
        return updated
    }

    @Synchronized
    fun recordRequestError(requestId: String, message: String) {
        val current = readRequest() ?: return
        if (current.requestId != requestId) return
        val updated = current.copy(lastError = message.take(240))
        prefs.edit().putString(KEY_REQUEST, encodeRequest(updated).toString()).commit()
    }

    /**
     * Durably stages all incoming scan images under filesDir/pending_scans/<batchId> and only
     * clears active_request atomically in the same SharedPreferences commit once every file is
     * copied and verified non-empty. Idempotent for a given [batchId].
     */
    suspend fun stageIncomingBatch(
        request: PendingScanRequest,
        uris: List<Uri>,
        batchId: String = request.requestId
    ): RecoverableScanBatch = withContext(Dispatchers.IO) {
        val effectiveBatchId = batchId.ifBlank { request.requestId }.ifBlank { newBatchId() }
        // Idempotent shortcut if this batch was already durably staged with all files intact.
        findIntactBatch(effectiveBatchId)?.let { existing ->
            clearRequestIfMatches(request.requestId)
            return@withContext existing
        }

        val dir = File(context.filesDir, "pending_scans/$effectiveBatchId").apply { mkdirs() }
        val copied = mutableListOf<String>()
        try {
            uris.forEachIndexed { idx, uri ->
                val dest = File(dir, "scan_%03d.jpg".format(idx + 1))
                val temp = File(dir, "scan_%03d.jpg.tmp".format(idx + 1))
                try {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: error("Cannot read scanned image #${idx + 1}")
                    input.use { src ->
                        temp.outputStream().use { out ->
                            src.copyTo(out)
                            out.flush()
                        }
                    }
                    if (!temp.isFile || temp.length() == 0L) {
                        error("Scanned image #${idx + 1} is empty")
                    }
                    if (dest.exists()) dest.delete()
                    if (!temp.renameTo(dest)) {
                        temp.copyTo(dest, overwrite = true)
                        temp.delete()
                    }
                    if (!dest.isFile || dest.length() == 0L) {
                        error("Scanned image #${idx + 1} could not be finalized")
                    }
                } finally {
                    if (temp.exists()) temp.delete()
                }
                copied += dest.absolutePath
            }
            val cleanRequest = request.copy(requestId = effectiveBatchId, resultUris = emptyList(), lastError = "")
            val batch = RecoverableScanBatch(effectiveBatchId, cleanRequest, copied)
            commitStagedBatchAndClearRequest(batch, request.requestId)
            batch
        } catch (t: Throwable) {
            dir.deleteRecursively()
            throw t
        }
    }

    @Synchronized
    private fun findIntactBatch(batchId: String): RecoverableScanBatch? =
        listBatches().firstOrNull { it.id == batchId }

    @Synchronized
    private fun commitStagedBatchAndClearRequest(batch: RecoverableScanBatch, matchingRequestId: String) {
        val updated = listBatches().filterNot { it.id == batch.id } + batch
        val arr = encodeBatches(updated)
        val editor = prefs.edit().putString(KEY_BATCHES, arr.toString())
        val currentReq = readRequest()
        if (currentReq != null && (currentReq.requestId == matchingRequestId || currentReq.requestId == batch.id)) {
            editor.remove(KEY_REQUEST)
        }
        editor.commit()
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
    fun clearAll() {
        prefs.edit().remove(KEY_REQUEST).remove(KEY_BATCHES).commit()
        File(context.filesDir, "pending_scans").deleteRecursively()
    }

    @Synchronized
    private fun persistBatches(batches: List<RecoverableScanBatch>) {
        prefs.edit().putString(KEY_BATCHES, encodeBatches(batches).toString()).commit()
    }

    private fun encodeBatches(batches: List<RecoverableScanBatch>): JSONArray {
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
        return arr
    }

    private fun encodeRequest(req: PendingScanRequest): JSONObject = JSONObject().apply {
        put("kind", req.kind.name)
        put("examId", req.examId)
        put("paperId", req.paperId)
        put("pageId", req.pageId)
        put("afterPage", req.afterPage)
        put("pagesPerPaper", req.pagesPerPaper)
        put("createdAtMs", req.createdAtMs)
        put("requestId", req.requestId)
        if (req.resultUris.isNotEmpty()) {
            val urisArr = JSONArray()
            req.resultUris.forEach { urisArr.put(it) }
            put("resultUris", urisArr)
        }
        if (req.lastError.isNotEmpty()) {
            put("lastError", req.lastError)
        }
    }

    private fun decodeRequest(obj: JSONObject): PendingScanRequest {
        val kind = PendingScanKind.valueOf(obj.getString("kind"))
        val examId = obj.getLong("examId")
        val paperId = obj.optLong("paperId", 0L)
        val pageId = obj.optLong("pageId", 0L)
        val afterPage = obj.optInt("afterPage", 0)
        val pagesPerPaper = obj.optInt("pagesPerPaper", 1).coerceAtLeast(1)
        val createdAtMs = obj.optLong("createdAtMs", System.currentTimeMillis())
        val requestId = obj.optString("requestId", "").ifBlank {
            "legacy_${kind.name}_${examId}_${paperId}_${pageId}_$createdAtMs"
        }
        val urisArr = obj.optJSONArray("resultUris")
        val resultUris = if (urisArr != null) {
            buildList {
                for (i in 0 until urisArr.length()) {
                    val value = urisArr.optString(i, "")
                    if (value.isNotEmpty()) add(value)
                }
            }
        } else {
            emptyList()
        }
        return PendingScanRequest(
            kind = kind,
            examId = examId,
            paperId = paperId,
            pageId = pageId,
            afterPage = afterPage,
            pagesPerPaper = pagesPerPaper,
            createdAtMs = createdAtMs,
            requestId = requestId,
            resultUris = resultUris,
            lastError = obj.optString("lastError", "")
        )
    }
}
