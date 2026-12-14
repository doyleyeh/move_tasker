package com.example.movetasker.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.movetasker.data.dao.CopiedRecordDao
import com.example.movetasker.data.dao.MoveLogDao
import com.example.movetasker.data.dao.RuleDao
import com.example.movetasker.data.entity.CopiedRecordEntity
import com.example.movetasker.data.entity.FileObservation
import com.example.movetasker.data.entity.MoveDestination
import com.example.movetasker.data.entity.MoveSourceStage
import com.example.movetasker.data.entity.MoveLogEntity
import com.example.movetasker.data.entity.OverwriteStage
import com.example.movetasker.data.entity.RuleEntity

@Database(
    entities = [RuleEntity::class, MoveLogEntity::class, CopiedRecordEntity::class, FileObservation::class, MoveDestination::class, MoveSourceStage::class, OverwriteStage::class],
    version = 8,
    exportSchema = false
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun ruleDao(): RuleDao
    abstract fun moveLogDao(): MoveLogDao
    abstract fun copiedRecordDao(): CopiedRecordDao

    companion object {
        private const val DB_NAME = "movetasker-db"
        private const val LEGACY_DB_NAME = "autosorter-db"

        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE rules ADD COLUMN sourceUri TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE rules ADD COLUMN destinationUri TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE rules ADD COLUMN transferMode TEXT NOT NULL DEFAULT 'MOVE'")
                db.execSQL("ALTER TABLE rules ADD COLUMN includeSubfolders INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE rules ADD COLUMN conflictPolicy TEXT NOT NULL DEFAULT 'OVERWRITE'")
                db.execSQL("ALTER TABLE rules ADD COLUMN wifiOnly INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE move_logs ADD COLUMN transferMode TEXT NOT NULL DEFAULT 'MOVE'")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS copied_records (
                        ruleId INTEGER NOT NULL,
                        sourceKey TEXT NOT NULL,
                        fileSize INTEGER NOT NULL,
                        lastModified INTEGER NOT NULL,
                        copiedAt INTEGER NOT NULL,
                        PRIMARY KEY(ruleId, sourceKey),
                        FOREIGN KEY(ruleId) REFERENCES rules(id) ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_copied_records_ruleId ON copied_records(ruleId)")
            }
        }

        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE copied_records ADD COLUMN destName TEXT DEFAULT NULL")
            }
        }

        val MIGRATION_3_4: Migration = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE copied_records ADD COLUMN transferMode TEXT NOT NULL DEFAULT 'COPY'")
            }
        }

        val MIGRATION_4_5: Migration = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE copied_records ADD COLUMN destDir TEXT DEFAULT NULL")
            }
        }

        private fun ensureMoveDestinations(db: SupportSQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS move_destinations (
                    ruleId INTEGER NOT NULL, directoryKey TEXT NOT NULL, nameKey TEXT NOT NULL,
                    sourceKey TEXT NOT NULL, displayName TEXT NOT NULL,
                    PRIMARY KEY(ruleId, directoryKey, nameKey),
                    FOREIGN KEY(ruleId) REFERENCES rules(id) ON DELETE CASCADE
                )
            """.trimIndent())
            db.execSQL("CREATE INDEX IF NOT EXISTS index_move_destinations_ruleId_sourceKey ON move_destinations(ruleId, sourceKey)")
        }

        val MIGRATION_5_6: Migration = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                ensureMoveDestinations(db)
                db.execSQL("ALTER TABLE rules ADD COLUMN waitForStableFiles INTEGER NOT NULL DEFAULT 0")
                db.execSQL("""
                    CREATE TABLE file_observations (
                        ruleId INTEGER NOT NULL, sourceKey TEXT NOT NULL,
                        size INTEGER NOT NULL, modified INTEGER NOT NULL, unchangedSince INTEGER NOT NULL,
                        PRIMARY KEY(ruleId, sourceKey),
                        FOREIGN KEY(ruleId) REFERENCES rules(id) ON DELETE CASCADE
                    )
                """.trimIndent())
            }
        }

        val MIGRATION_6_7: Migration = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Some v6 installations predate destination ownership tracking.
                ensureMoveDestinations(db)
                db.execSQL("ALTER TABLE copied_records ADD COLUMN pendingBackupName TEXT")
                db.execSQL("ALTER TABLE copied_records ADD COLUMN pendingBackupDocumentId TEXT")
                db.execSQL("ALTER TABLE copied_records ADD COLUMN pendingBackupSha256 TEXT")
                db.execSQL("""
                    CREATE TABLE move_source_stages (
                        ruleId INTEGER NOT NULL, requestedName TEXT NOT NULL, sourcePath TEXT NOT NULL,
                        sourceUri TEXT, sourceIdentity TEXT NOT NULL, sourceKey TEXT NOT NULL,
                        originalRelativePath TEXT NOT NULL, parentDocumentId TEXT, destination TEXT NOT NULL,
                        actualName TEXT, stagedDocumentId TEXT, PRIMARY KEY(ruleId, requestedName)
                    )
                """.trimIndent())
            }
        }

        val MIGRATION_7_8: Migration = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE overwrite_stages (
                        ruleId INTEGER NOT NULL, requestedName TEXT NOT NULL, sourcePath TEXT NOT NULL,
                        destinationIdentity TEXT NOT NULL, relativeDir TEXT NOT NULL, targetName TEXT NOT NULL,
                        backupPath TEXT NOT NULL, backupName TEXT NOT NULL, backupDocumentId TEXT,
                        reported INTEGER NOT NULL, PRIMARY KEY(ruleId, requestedName)
                    )
                """.trimIndent())
            }
        }

        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: buildDatabase(context.applicationContext).also { INSTANCE = it }
            }
        }

        private fun buildDatabase(context: Context): AppDatabase {
            migrateLegacyDatabaseIfNeeded(context)
            return Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)
                .build()
        }

        private fun migrateLegacyDatabaseIfNeeded(context: Context) {
            val legacyDb = context.getDatabasePath(LEGACY_DB_NAME)
            val newDb = context.getDatabasePath(DB_NAME)
            if (legacyDb.exists() && !newDb.exists()) {
                legacyDb.parentFile?.mkdirs()
                legacyDb.renameTo(newDb)
                migrateSidecarFile(context, LEGACY_DB_NAME, DB_NAME, "-wal")
                migrateSidecarFile(context, LEGACY_DB_NAME, DB_NAME, "-shm")
            }
        }

        private fun migrateSidecarFile(
            context: Context,
            legacyName: String,
            newName: String,
            suffix: String
        ) {
            val oldFile = context.getDatabasePath(legacyName + suffix)
            if (!oldFile.exists()) return
            val newFile = context.getDatabasePath(newName + suffix)
            if (newFile.exists()) newFile.delete()
            oldFile.renameTo(newFile)
        }
    }
}
