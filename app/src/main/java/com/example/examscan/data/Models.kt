package com.example.examscan.data

import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation

@Entity(tableName = "exams")
data class ExamEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val examDate: String,
    val pagesPerPaper: Int,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "papers",
    foreignKeys = [
        ForeignKey(
            entity = ExamEntity::class,
            parentColumns = ["id"],
            childColumns = ["examId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index("examId"),
        Index(value = ["examId", "paperNumber"], unique = true)
    ]
)
data class PaperEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val examId: Long,
    val paperNumber: Int,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val displayName: String = "",
    val sortOrder: Int = 0
) {
    fun effectiveTitle(): String = displayName.ifBlank { "Paper $paperNumber" }
}

@Entity(
    tableName = "pages",
    foreignKeys = [
        ForeignKey(
            entity = PaperEntity::class,
            parentColumns = ["id"],
            childColumns = ["paperId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("paperId")]
)
data class PageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val paperId: Long,
    val pageNumber: Int,
    val originalPath: String,
    val labeledPath: String,
    val createdAt: Long = System.currentTimeMillis(),
    val contentHash: String = "",
    val editRotation: Int = 0,
    val editStraighten: Float = 0f,
    val editFilter: String = "ORIGINAL",
    val editContrast: Float = 1f,
    val editBrightness: Float = 0f,
    val editCropLeft: Float = 0f,
    val editCropTop: Float = 0f,
    val editCropRight: Float = 0f,
    val editCropBottom: Float = 0f
) {
    fun editParams(): PageEditParams = PageEditParams(
        rotation = editRotation,
        straighten = editStraighten,
        filter = editFilter,
        contrast = editContrast,
        brightness = editBrightness,
        cropLeft = editCropLeft,
        cropTop = editCropTop,
        cropRight = editCropRight,
        cropBottom = editCropBottom
    )
}

data class PageEditParams(
    val rotation: Int = 0,
    val straighten: Float = 0f,
    val filter: String = "ORIGINAL",
    val contrast: Float = 1f,
    val brightness: Float = 0f,
    val cropLeft: Float = 0f,
    val cropTop: Float = 0f,
    val cropRight: Float = 0f,
    val cropBottom: Float = 0f
) {
    fun normalized(): PageEditParams {
        val normRot = ((rotation % 360) + 360) % 360
        val left = cropLeft.coerceIn(0f, 0.4f)
        val right = cropRight.coerceIn(0f, (0.85f - left).coerceAtLeast(0f))
        val top = cropTop.coerceIn(0f, 0.4f)
        val bottom = cropBottom.coerceIn(0f, (0.85f - top).coerceAtLeast(0f))
        val safeFilter = if (filter in AppSettings.ALLOWED_FILTERS) filter else "ORIGINAL"
        return copy(
            rotation = normRot,
            straighten = straighten.coerceIn(-15f, 15f),
            filter = safeFilter,
            contrast = contrast.coerceIn(0.5f, 2.0f),
            brightness = brightness.coerceIn(-60f, 60f),
            cropLeft = left,
            cropTop = top,
            cropRight = right,
            cropBottom = bottom
        )
    }

    fun isIdentity(): Boolean =
        ((rotation % 360) + 360) % 360 == 0 &&
            kotlin.math.abs(straighten) < 0.05f &&
            filter == "ORIGINAL" &&
            kotlin.math.abs(contrast - 1f) < 0.01f &&
            kotlin.math.abs(brightness) < 0.5f &&
            cropLeft < 0.005f &&
            cropTop < 0.005f &&
            cropRight < 0.005f &&
            cropBottom < 0.005f
}

data class PaperWithPages(
    @Embedded val paper: PaperEntity,
    @Relation(parentColumn = "id", entityColumn = "paperId") val pages: List<PageEntity>
)

enum class ExportFormat { PDF, ZIP }

enum class PdfQualityPreset(val label: String, val maxDimension: Int, val jpegQuality: Int) {
    COMPACT("Compact (smaller file)", 1000, 72),
    STANDARD("Standard (balanced)", 1400, 85),
    HIGH("High (sharpest text)", 2000, 94)
}

data class ExportOptions(
    val format: ExportFormat = ExportFormat.PDF,
    val pdfQuality: PdfQualityPreset = PdfQualityPreset.STANDARD,
    val includeLabeled: Boolean = true,
    val customFileName: String = "",
    val selectedPaperIds: Set<Long>? = null
)

data class ExportResult(
    val uri: android.net.Uri,
    val format: ExportFormat,
    val fileName: String,
    val mimeType: String,
    val pageCount: Int,
    val sizeBytes: Long
)

@Entity(tableName = "processed_scan_batches")
data class ProcessedScanBatchEntity(
    @PrimaryKey val batchId: String,
    val kind: String,
    val examId: Long,
    val targetId: Long = 0L,
    val completedAt: Long = System.currentTimeMillis(),
    val resultSummary: String = ""
)
