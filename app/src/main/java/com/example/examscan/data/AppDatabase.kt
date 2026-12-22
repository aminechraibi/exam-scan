package com.example.examscan.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [ExamEntity::class, PaperEntity::class, PageEntity::class, ProcessedScanBatchEntity::class],
    version = 4,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun examDao(): ExamDao
    abstract fun paperDao(): PaperDao
    abstract fun pageDao(): PageDao
    abstract fun processedScanBatchDao(): ProcessedScanBatchDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `papers` ADD COLUMN `displayName` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `papers` ADD COLUMN `sortOrder` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE `papers` SET `sortOrder` = `paperNumber`")

                db.execSQL("ALTER TABLE `pages` ADD COLUMN `contentHash` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `pages` ADD COLUMN `editRotation` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `pages` ADD COLUMN `editStraighten` REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE `pages` ADD COLUMN `editFilter` TEXT NOT NULL DEFAULT 'ORIGINAL'")
                db.execSQL("ALTER TABLE `pages` ADD COLUMN `editContrast` REAL NOT NULL DEFAULT 1.0")
                db.execSQL("ALTER TABLE `pages` ADD COLUMN `editBrightness` REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE `pages` ADD COLUMN `editCropLeft` REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE `pages` ADD COLUMN `editCropTop` REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE `pages` ADD COLUMN `editCropRight` REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE `pages` ADD COLUMN `editCropBottom` REAL NOT NULL DEFAULT 0.0")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Ensure existing data cannot violate the new unique (examId, paperNumber) constraint.
                val updates = mutableListOf<Pair<Long, Int>>()
                val maxByExam = mutableMapOf<Long, Int>()
                val usedByExam = mutableMapOf<Long, MutableSet<Int>>()
                db.query("SELECT `id`, `examId`, `paperNumber` FROM `papers` ORDER BY `examId` ASC, `paperNumber` ASC, `id` ASC").use { cursor ->
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(0)
                        val examId = cursor.getLong(1)
                        val number = cursor.getInt(2)
                        val currentMax = maxByExam[examId] ?: 0
                        if (number > currentMax) maxByExam[examId] = number
                        val used = usedByExam.getOrPut(examId) { mutableSetOf() }
                        if (!used.add(number)) {
                            val next = (maxByExam[examId] ?: 0) + 1
                            maxByExam[examId] = next
                            used.add(next)
                            updates += id to next
                        }
                    }
                }
                updates.forEach { (paperId, newNumber) ->
                    db.execSQL("UPDATE `papers` SET `paperNumber` = ? WHERE `id` = ?", arrayOf<Any>(newNumber, paperId))
                }
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_papers_examId_paperNumber` ON `papers` (`examId`, `paperNumber`)"
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `processed_scan_batches` (
                        `batchId` TEXT NOT NULL,
                        `kind` TEXT NOT NULL,
                        `examId` INTEGER NOT NULL,
                        `targetId` INTEGER NOT NULL,
                        `completedAt` INTEGER NOT NULL,
                        `resultSummary` TEXT NOT NULL,
                        PRIMARY KEY(`batchId`)
                    )
                    """.trimIndent()
                )
            }
        }

        fun create(context: Context): AppDatabase = Room.databaseBuilder(
            context,
            AppDatabase::class.java,
            "exam_scan.db"
        )
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
            .build()
    }
}
