package com.example.examscan.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [ExamEntity::class, PaperEntity::class, PageEntity::class],
    version = 2,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun examDao(): ExamDao
    abstract fun paperDao(): PaperDao
    abstract fun pageDao(): PageDao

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

        fun create(context: Context): AppDatabase = Room.databaseBuilder(
            context,
            AppDatabase::class.java,
            "exam_scan.db"
        )
            .addMigrations(MIGRATION_1_2)
            .build()
    }
}
