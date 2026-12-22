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
import java.util.concurrent.atomic.AtomicLong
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
    const val DEFAULT_ORPHAN_GRACE_MS = 5L * 60_000L
    private val fileSeq = AtomicLong(0L)

    fun newImmutablePageFile(directory: File, pageNumber: Int, suffix: String): File {
        directory.mkdirs()
        val seq = fileSeq.incrementAndGet()
        val token = "${System.currentTimeMillis()}_${System.nanoTime() % 1_000_000}_$seq"
        return File(directory, "page_${pageNumber}_${token}_${suffix}.jpg")
    }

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

    /**
     * Renders a new immutable labeled image for [label] while preserving legacy v1 baked-in edits.
     * - When explicit v2+ [edits] are non-identity, always re-renders deterministically from [original].
     * - When [original] is missing or corrupted, preserves [existingLabeled] by restamping [label] onto it.
     * - When [edits] are identity and [existingLabeled] differs materially from [original] outside the
     *   top-left badge region (legacy v1 edited scan), preserves [existingLabeled] and restamps [label].
     * Returns true if legacy baked edits were preserved, false if rendered fresh from [original].
     */
    fun renderLegacyPreservingLabel(
        context: Context,
        original: File,
        existingLabeled: File,
        output: File,
        label: String,
        edits: PageEditParams = PageEditParams(),
        jpegQuality: Int = 92,
        maxDimension: Int = MAX_WORKING_DIMENSION
    ): Boolean {
        val hasOrig = isReadableImage(original)
        val hasLab = isReadableImage(existingLabeled)
        val normalized = edits.normalized()

        if (!hasOrig) {
            if (!hasLab) {
                error("Both original and labeled image files are missing or corrupted")
            }
            stampLabelOntoExistingImage(context, existingLabeled, output, label, jpegQuality, maxDimension)
            return true
        }

        if (!normalized.isIdentity()) {
            renderEditedAndLabeledInternal(context, original, output, label, normalized, jpegQuality, maxDimension)
            return false
        }

        if (hasLab && isLikelyLegacyEdited(original, existingLabeled, context)) {
            stampLabelOntoExistingImage(context, existingLabeled, output, label, jpegQuality, maxDimension)
            return true
        }

        renderEditedAndLabeledInternal(context, original, output, label, normalized, jpegQuality, maxDimension)
        return false
    }

    internal fun isLikelyLegacyEdited(original: File, existingLabeled: File, context: Context): Boolean {
        val origDims = readImageDimensions(original) ?: return false
        val labDims = readImageDimensions(existingLabeled) ?: return false
        // If dimensions/aspect ratio changed beyond minor sampling rounding, edits (rotate/crop) were baked in.
        val origRatio = origDims.first.toFloat() / origDims.second.toFloat().coerceAtLeast(1f)
        val labRatio = labDims.first.toFloat() / labDims.second.toFloat().coerceAtLeast(1f)
        if (abs(origRatio - labRatio) > 0.04f) return true
        // Cropped down significantly without changing aspect ratio.
        val expectedMaxOrig = max(origDims.first, origDims.second).coerceAtMost(MAX_WORKING_DIMENSION)
        val labMax = max(labDims.first, labDims.second)
        if (expectedMaxOrig > 0 && labMax < expectedMaxOrig * 0.90f) return true

        // Sample low-res bitmaps and compare pixels outside the upper-left label area.
        val compareSize = 128
        var origBm: Bitmap? = null
        var labBm: Bitmap? = null
        try {
            origBm = decodeSampledBitmap(original, 256)
            labBm = decodeSampledBitmap(existingLabeled, 256)
            val scaledOrig = Bitmap.createScaledBitmap(origBm, compareSize, compareSize, true)
            val scaledLab = Bitmap.createScaledBitmap(labBm, compareSize, compareSize, true)
            try {
                // Skip top-left corner where the badge is drawn.
                val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
                val skipX = ((160f * density) / max(labDims.first, 1) * compareSize).roundToInt().coerceIn(28, compareSize / 2)
                val skipY = ((64f * density) / max(labDims.second, 1) * compareSize).roundToInt().coerceIn(18, compareSize / 3)
                var diffSum = 0L
                var count = 0L
                for (y in 0 until compareSize step 2) {
                    for (x in 0 until compareSize step 2) {
                        if (x < skipX && y < skipY) continue
                        val p1 = scaledOrig.getPixel(x, y)
                        val p2 = scaledLab.getPixel(x, y)
                        diffSum += abs(Color.red(p1) - Color.red(p2)) +
                            abs(Color.green(p1) - Color.green(p2)) +
                            abs(Color.blue(p1) - Color.blue(p2))
                        count += 3L
                    }
                }
                if (count == 0L) return false
                val meanAbsDiff = diffSum.toFloat() / count.toFloat()
                // Normal JPEG re-encoding without edits typically differs by < 4 levels per channel.
                return meanAbsDiff > 10f
            } finally {
                if (scaledOrig !== origBm && !scaledOrig.isRecycled) scaledOrig.recycle()
                if (scaledLab !== labBm && !scaledLab.isRecycled) scaledLab.recycle()
            }
        } catch (_: Throwable) {
            return false
        } finally {
            origBm?.let { if (!it.isRecycled) it.recycle() }
            labBm?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    private fun stampLabelOntoExistingImage(
        context: Context,
        sourceImage: File,
        output: File,
        label: String,
        jpegQuality: Int,
        maxDimension: Int
    ) {
        val source = decodeSampledBitmap(sourceImage, maxDimension)
        val result = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(result)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(source, 0f, 0f, paint)
            drawPaperLabel(context, canvas, label, opaqueBackdrop = true)
            writeJpegFile(output, result, jpegQuality)
        } finally {
            if (!result.isRecycled) result.recycle()
            if (!source.isRecycled) source.recycle()
        }
    }

    private fun drawPaperLabel(
        context: Context,
        canvas: Canvas,
        label: String,
        opaqueBackdrop: Boolean = false
    ) {
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 16f * density
            typeface = Typeface.DEFAULT_BOLD
        }
        val pad = 9f * density
        val height = 30f * density
        val minCoverWidth = if (opaqueBackdrop) textPaint.measureText("Paper 999") + 2f * pad else 0f
        val width = maxOf(textPaint.measureText(label) + 2f * pad, minCoverWidth)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(if (opaqueBackdrop) 245 else 190, 0, 0, 0)
        }
        val margin = 12f * density
        canvas.drawRoundRect(
            margin, margin, margin + width, margin + height,
            8f * density, 8f * density, bgPaint
        )
        canvas.drawText(label, margin + pad, margin + 21f * density, textPaint)
    }

    /**
     * Cleans up stale temp files and (only when [referencedPaths] was queried from Room) unreferenced
     * orphan files older than [orphanGraceMs]. NEVER deletes any path present in [referencedPaths].
     */
    fun cleanupStaleTempFiles(
        filesDir: File,
        cacheDir: File,
        referencedPaths: Set<String>? = null,
        staleTempMs: Long = 60_000L,
        orphanGraceMs: Long = DEFAULT_ORPHAN_GRACE_MS
    ) {
        val now = System.currentTimeMillis()
        val protectedPaths = referencedPaths?.flatMap { raw ->
            val f = File(raw)
            listOfNotNull(raw, f.absolutePath, runCatching { f.canonicalPath }.getOrNull())
        }?.toSet()

        fun isProtected(file: File): Boolean {
            if (protectedPaths == null) return true
            if (file.absolutePath in protectedPaths) return true
            val canon = runCatching { file.canonicalPath }.getOrNull()
            return canon != null && canon in protectedPaths
        }

        val scansRoot = File(filesDir, "scans")
        if (scansRoot.exists() && protectedPaths != null) {
            scansRoot.walkBottomUp().forEach { f ->
                if (f.isFile) {
                    if (isProtected(f)) return@forEach
                    val isTemp = f.name.endsWith(".tmp.jpg") || f.name.endsWith(".bak")
                    val age = now - f.lastModified()
                    if ((isTemp && age >= staleTempMs) || (!isTemp && age >= orphanGraceMs)) {
                        f.delete()
                    }
                } else if (f.isDirectory && f != scansRoot && f.listFiles().isNullOrEmpty()) {
                    f.delete()
                }
            }
        }

        val exportsRoot = File(cacheDir, "exports")
        if (exportsRoot.exists()) {
            exportsRoot.walkTopDown().forEach { f ->
                val isTemp = f.isFile && (
                    f.name.endsWith(".tmp.pdf") ||
                        f.name.endsWith(".tmp.zip") ||
                        f.name.endsWith(".tmp.jpg") ||
                        f.name.endsWith(".bak")
                    )
                if (isTemp && (now - f.lastModified() >= staleTempMs)) {
                    f.delete()
                }
            }
        }

        // Clear stale trash and backup staging from previous sessions (keep pending_scans intact).
        // Never remove a directory containing a DB-referenced file.
        listOf(File(cacheDir, "trash"), File(cacheDir, "backup_staging")).forEach { dir ->
            if (!dir.exists()) return@forEach
            if (protectedPaths == null) return@forEach
            dir.walkBottomUp().forEach { f ->
                if (f.isFile && !isProtected(f) && (now - f.lastModified() >= staleTempMs)) {
                    f.delete()
                } else if (f.isDirectory && f != dir && f.listFiles().isNullOrEmpty()) {
                    f.delete()
                }
            }
            if (dir.isDirectory && dir.listFiles().isNullOrEmpty()) {
                dir.delete()
            }
        }
    }
}
