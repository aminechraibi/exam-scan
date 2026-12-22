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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

class InsufficientStorageException(message: String) : IllegalStateException(message)

data class FloatRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
}

internal object ImageProcessor {
    const val MIN_FREE_BYTES_SCAN = 10L * 1024L * 1024L // 10 MB buffer
    const val MIN_FREE_BYTES_EXPORT = 8L * 1024L * 1024L // 8 MB buffer
    const val MAX_WORKING_DIMENSION = 2400
    const val MAX_DECODE_PIXELS = 6_000_000L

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

    fun readImageDimensions(file: File): Pair<Int, Int>? {
        if (!file.isFile || file.length() < 12L) return null
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        return if (opts.outWidth > 0 && opts.outHeight > 0) opts.outWidth to opts.outHeight else null
    }

    fun computeRotatedDimensions(
        width: Float,
        height: Float,
        rotationDegrees: Int,
        straightenDegrees: Float
    ): Pair<Float, Float> {
        val totalDeg = ((rotationDegrees.toFloat() + straightenDegrees) % 360f + 360f) % 360f
        val rad = Math.toRadians(totalDeg.toDouble())
        val c = abs(cos(rad)).toFloat()
        val s = abs(sin(rad)).toFloat()
        return (width * c + height * s) to (width * s + height * c)
    }

    fun computeFitRect(
        containerWidth: Float,
        containerHeight: Float,
        contentWidth: Float,
        contentHeight: Float
    ): FloatRect {
        if (containerWidth <= 0f || containerHeight <= 0f || contentWidth <= 0f || contentHeight <= 0f) {
            return FloatRect(0f, 0f, containerWidth.coerceAtLeast(0f), containerHeight.coerceAtLeast(0f))
        }
        val scale = minOf(containerWidth / contentWidth, containerHeight / contentHeight)
        val drawnW = contentWidth * scale
        val drawnH = contentHeight * scale
        val left = (containerWidth - drawnW) / 2f
        val top = (containerHeight - drawnH) / 2f
        return FloatRect(left, top, left + drawnW, top + drawnH)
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
        // Also bound decoded pixel count to avoid OOM on ultra-tall/wide scans.
        val maxPixels = computeSafePixelBudget()
        while ((bounds.outWidth.toLong() / sample) * (bounds.outHeight.toLong() / sample) > maxPixels) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
            ?: error("Cannot decode image file")
    }

    private fun computeSafePixelBudget(): Long {
        val maxHeap = Runtime.getRuntime().maxMemory()
        // Reserve at most ~1/8 of max heap for a single ARGB_8888 working bitmap, capped at 6 MP.
        val heapPixels = (maxHeap / 8L) / 4L
        return heapPixels.coerceIn(1_000_000L, MAX_DECODE_PIXELS)
    }

    fun reencodeForPdf(bitmap: Bitmap, jpegQuality: Int): Bitmap {
        val baos = ByteArrayOutputStream()
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(40, 100), baos)) {
            return bitmap
        }
        val bytes = baos.toByteArray()
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return bitmap
        if (decoded !== bitmap && !bitmap.isRecycled) {
            bitmap.recycle()
        }
        return decoded
    }

    fun writeJpegFile(target: File, bitmap: Bitmap, quality: Int = 92) {
        target.parentFile?.mkdirs()
        target.outputStream().use { out ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(40, 100), out)) {
                error("Failed to compress JPEG image")
            }
            out.flush()
        }
        if (!target.exists() || target.length() == 0L) {
            target.delete()
            error("Written image file is empty")
        }
    }

    fun atomicWriteJpeg(target: File, bitmap: Bitmap, quality: Int = 92) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.tmp.jpg")
        try {
            writeJpegFile(temp, bitmap, quality)
            replaceFileSafely(temp, target)
        } catch (t: Throwable) {
            temp.delete()
            throw t
        }
    }

    fun replaceFileSafely(source: File, destination: File) {
        destination.parentFile?.mkdirs()
        if (destination.exists()) {
            val backup = File(destination.parentFile, "${destination.name}.swap.bak")
            backup.delete()
            if (!destination.renameTo(backup)) {
                destination.copyTo(backup, overwrite = true)
                destination.delete()
            }
            try {
                if (!source.renameTo(destination)) {
                    source.copyTo(destination, overwrite = true)
                    source.delete()
                }
                backup.delete()
            } catch (t: Throwable) {
                if (!destination.exists() && backup.exists()) {
                    backup.renameTo(destination)
                }
                throw t
            }
        } else {
            if (!source.renameTo(destination)) {
                source.copyTo(destination, overwrite = true)
                source.delete()
            }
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

    fun renderEditedAndLabeledToTemp(
        context: Context,
        original: File,
        targetOutput: File,
        label: String,
        edits: PageEditParams = PageEditParams(),
        jpegQuality: Int = 92,
        maxDimension: Int = MAX_WORKING_DIMENSION
    ): File {
        targetOutput.parentFile?.mkdirs()
        val temp = File(targetOutput.parentFile, "${targetOutput.name}.${System.nanoTime()}.tmp.jpg")
        try {
            renderEditedAndLabeledInternal(context, original, temp, label, edits, jpegQuality, maxDimension)
            return temp
        } catch (t: Throwable) {
            temp.delete()
            throw t
        }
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
        val temp = renderEditedAndLabeledToTemp(context, original, output, label, edits, jpegQuality, maxDimension)
        try {
            replaceFileSafely(temp, output)
        } catch (t: Throwable) {
            temp.delete()
            throw t
        }
    }

    private fun renderEditedAndLabeledInternal(
        context: Context,
        original: File,
        output: File,
        label: String,
        edits: PageEditParams,
        jpegQuality: Int,
        maxDimension: Int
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

            val left = (working.width * params.cropLeft).roundToInt().coerceIn(0, (working.width - 16).coerceAtLeast(0))
            val top = (working.height * params.cropTop).roundToInt().coerceIn(0, (working.height - 16).coerceAtLeast(0))
            val rightCut = (working.width * params.cropRight).roundToInt()
            val bottomCut = (working.height * params.cropBottom).roundToInt()
            val cropW = (working.width - left - rightCut).coerceAtLeast(16)
            val cropH = (working.height - top - bottomCut).coerceAtLeast(16)
            if (left > 0 || top > 0 || cropW < working.width || cropH < working.height) {
                val safeW = cropW.coerceAtMost((working.width - left).coerceAtLeast(1))
                val safeH = cropH.coerceAtMost((working.height - top).coerceAtLeast(1))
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
                writeJpegFile(output, result, jpegQuality)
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
                        f.name.endsWith(".tmp.zip") ||
                        f.name.endsWith(".bak")
                    )
                if (isTemp && (now - f.lastModified() > staleMs)) {
                    f.delete()
                }
            }
        }
        // Clear stale trash and backup staging from previous sessions (keep pending_scans intact).
        File(cacheDir, "trash").deleteRecursively()
        File(cacheDir, "backup_staging").deleteRecursively()
    }
}
