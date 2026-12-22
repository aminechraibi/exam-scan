package com.example.examscan.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import android.os.StatFs
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

class InsufficientStorageException(message: String) : IllegalStateException(message)

internal object ImageProcessor {
    const val MIN_FREE_BYTES_SCAN = 10L * 1024L * 1024L // 10 MB buffer
    const val MIN_FREE_BYTES_EXPORT = 8L * 1024L * 1024L // 8 MB buffer
    const val MAX_WORKING_DIMENSION = 2400

    fun ensureStorageAvailable(directory: File, requiredBytes: Long) {
        val target = if (directory.exists()) directory else (directory.parentFile ?: directory)
        target.mkdirs()
        val available = runCatching {
            val stats = StatFs(target.absolutePath)
            if (stats.blockCountLong <= 0L) return
            stats.availableBytes
        }.getOrNull() ?: return
        if (available < requiredBytes) {
            val needMb = (requiredBytes / (1024L * 1024L)).coerceAtLeast(1L)
            val availMb = (available / (1024L * 1024L)).coerceAtLeast(0L)
            throw InsufficientStorageException(
                "Not enough storage space (need ~${needMb} MB, ${availMb} MB available)."
            )
        }
    }

    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun isReadableImage(file: File): Boolean {
        if (!file.isFile || file.length() < 12L) return false
        val header = ByteArray(12)
        val read = FileInputStream(file).use { it.read(header) }
        if (read < 12) return false
        val isJpeg = (header[0] == 0xFF.toByte() && header[1] == 0xD8.toByte() && header[2] == 0xFF.toByte())
        val isPng = (header[0] == 0x89.toByte() && header[1] == 0x50.toByte() && header[2] == 0x4E.toByte() && header[3] == 0x47.toByte())
        val isWebp = (header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() && header[2] == 'F'.code.toByte() && header[3] == 'F'.code.toByte() &&
            header[8] == 'W'.code.toByte() && header[9] == 'E'.code.toByte() && header[10] == 'B'.code.toByte() && header[11] == 'P'.code.toByte())
        if (!isJpeg && !isPng && !isWebp) return false
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        return opts.outWidth > 0 && opts.outHeight > 0
    }

    fun decodeSampledBitmap(file: File, maxDimension: Int = MAX_WORKING_DIMENSION): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            error("Cannot decode image file")
        }
        var sample = 1
        val largest = max(bounds.outWidth, bounds.outHeight)
        while (largest / sample > maxDimension) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
            ?: error("Cannot decode image file")
    }

    fun atomicWriteJpeg(target: File, bitmap: Bitmap, quality: Int = 92) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.tmp.jpg")
        try {
            temp.outputStream().use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(40, 100), out)) {
                    error("Failed to compress JPEG image")
                }
                out.flush()
            }
            if (!temp.exists() || temp.length() == 0L) {
                error("Written image file is empty")
            }
            if (target.exists() && !target.delete()) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            } else if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
        } catch (t: Throwable) {
            temp.delete()
            throw t
        }
    }

    fun buildColorMatrix(edits: PageEditParams): ColorMatrix? {
        val p = edits.normalized()
        val hasFilter = p.filter != "ORIGINAL"
        val hasTone = abs(p.contrast - 1f) >= 0.01f || abs(p.brightness) >= 0.5f
        if (!hasFilter && !hasTone) return null

        val combined = ColorMatrix()
        when (p.filter) {
            "GRAYSCALE" -> combined.postConcat(ColorMatrix().apply { setSaturation(0f) })
            "HIGH_CONTRAST" -> combined.postConcat(
                ColorMatrix(
                    floatArrayOf(
                        1.45f, 0f, 0f, 0f, -56f,
                        0f, 1.45f, 0f, 0f, -56f,
                        0f, 0f, 1.45f, 0f, -56f,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            )
        }
        if (hasTone) {
            val c = p.contrast
            val b = p.brightness
            val offset = b + (1f - c) * 128f
            combined.postConcat(
                ColorMatrix(
                    floatArrayOf(
                        c, 0f, 0f, 0f, offset,
                        0f, c, 0f, 0f, offset,
                        0f, 0f, c, 0f, offset,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            )
        }
        return combined
    }

    fun renderEditedAndLabeled(
        context: Context,
        original: File,
        output: File,
        label: String,
        edits: PageEditParams = PageEditParams(),
        jpegQuality: Int = 92,
        maxDimension: Int = MAX_WORKING_DIMENSION
    ) {
        val params = edits.normalized()
        val source = decodeSampledBitmap(original, maxDimension)
        var working = source
        try {
            val totalAngle = params.rotation.toFloat() + params.straighten
            if (abs(totalAngle % 360f) > 0.05f) {
                val matrix = Matrix().apply { postRotate(totalAngle) }
                val rotated = Bitmap.createBitmap(
                    working, 0, 0, working.width, working.height, matrix, true
                )
                if (rotated !== working && working !== source) working.recycle()
                working = rotated
            }

            val left = (working.width * params.cropLeft).roundToInt().coerceIn(0, working.width - 16)
            val top = (working.height * params.cropTop).roundToInt().coerceIn(0, working.height - 16)
            val rightCut = (working.width * params.cropRight).roundToInt()
            val bottomCut = (working.height * params.cropBottom).roundToInt()
            val cropW = (working.width - left - rightCut).coerceAtLeast(16)
            val cropH = (working.height - top - bottomCut).coerceAtLeast(16)
            if (left > 0 || top > 0 || cropW < working.width || cropH < working.height) {
                val safeW = cropW.coerceAtMost(working.width - left)
                val safeH = cropH.coerceAtMost(working.height - top)
                val cropped = Bitmap.createBitmap(working, left, top, safeW, safeH)
                if (cropped !== working && working !== source) working.recycle()
                working = cropped
            }

            val result = Bitmap.createBitmap(working.width, working.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(result)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            buildColorMatrix(params)?.let { paint.colorFilter = ColorMatrixColorFilter(it) }
            canvas.drawBitmap(working, 0f, 0f, paint)
            drawPaperLabel(context, canvas, label)

            try {
                atomicWriteJpeg(output, result, jpegQuality)
            } finally {
                if (!result.isRecycled) result.recycle()
            }
        } finally {
            if (working !== source && !working.isRecycled) working.recycle()
            if (!source.isRecycled) source.recycle()
        }
    }

    private fun drawPaperLabel(context: Context, canvas: Canvas, label: String) {
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 16f * density
            typeface = Typeface.DEFAULT_BOLD
        }
        val pad = 9f * density
        val height = 30f * density
        val width = textPaint.measureText(label) + 2f * pad
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(190, 0, 0, 0)
        }
        val margin = 12f * density
        canvas.drawRoundRect(
            margin, margin, margin + width, margin + height,
            8f * density, 8f * density, bgPaint
        )
        canvas.drawText(label, margin + pad, margin + 21f * density, textPaint)
    }

    fun cleanupStaleTempFiles(filesDir: File, cacheDir: File) {
        val now = System.currentTimeMillis()
        val staleMs = 60_000L
        listOf(File(filesDir, "scans"), File(cacheDir, "exports")).forEach { root ->
            if (!root.exists()) return@forEach
            root.walkTopDown().forEach { f ->
                val isTemp = f.isFile && (
                    f.name.endsWith(".tmp.jpg") ||
                        f.name.endsWith(".tmp.pdf") ||
                        f.name.endsWith(".tmp.zip")
                    )
                if (isTemp && (now - f.lastModified() > staleMs)) {
                    f.delete()
                }
            }
        }
        // Clear stale trash from previous sessions
        File(cacheDir, "trash").deleteRecursively()
    }
}
