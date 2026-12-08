package com.example.movetasker.data.local

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.movetasker.data.entity.ConflictPolicy
import com.example.movetasker.data.entity.CopiedRecordEntity
import com.example.movetasker.data.entity.FileTypeFilter
import com.example.movetasker.data.entity.MoveLogEntity
import com.example.movetasker.data.entity.MoveStatus
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.data.entity.TransferMode
import com.example.movetasker.data.repository.MoveTaskerRepository
import com.example.movetasker.storage.LocalStorageEndpoint
import com.example.movetasker.util.RuleExecutionStore
import com.example.movetasker.util.RuleExecutor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class AppDatabaseMigrationTest {

    @Test
    fun endpointEditInvalidatesOldClaimsAndRejectsRecordsFromAnInFlightCopy() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val folders = context.cacheDir.resolve("endpoint-edit-${System.nanoTime()}").apply { check(mkdir()) }
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val src = folders.resolve("source").apply { check(mkdir()) }
            val file = src.resolve("photo.txt").apply { writeText("new") }
            val oldDest = folders.resolve("old")
            val newDest = folders.resolve("new").apply { check(mkdir()) }
            val newTarget = newDest.resolve(file.name).apply { writeText("old") }
            val store = MoveTaskerRepository(db.ruleDao(), db.moveLogDao(), db.copiedRecordDao())
            val original = RuleEntity(id = 1, name = "Photos", sourcePath = src.path, destinationPath = oldDest.path,
                transferMode = TransferMode.COPY, conflictPolicy = ConflictPolicy.OVERWRITE)
            val edited = original.copy(destinationPath = newDest.path)
            store.insertRule(original)
            val unrelated = CopiedRecordEntity(original.id, "other", 1, 1, 1)
            store.replaceCopiedRecords(original, emptySet(), unrelated)
            val destinationPublished = CompletableDeferred<Unit>()
            val allowOldClaim = CompletableDeferred<Unit>()
            val pausingStore = object : RuleExecutionStore by store {
                override suspend fun replaceCopiedRecords(
                    rule: RuleEntity, retiredSourceKeys: Set<String>, record: CopiedRecordEntity?
                ) {
                    destinationPublished.complete(Unit)
                    allowOldClaim.await()
                    store.replaceCopiedRecords(rule, retiredSourceKeys, record)
                }
            }
            val executor = RuleExecutor(pausingStore, {
                LocalStorageEndpoint(File(it.sourcePath)) to LocalStorageEndpoint(File(it.destinationPath))
            }, { true })
            val oldRun = async { executor.executeRule(original) }
            destinationPublished.await()
            store.updateRule(edited)
            allowOldClaim.complete(Unit)
            assertEquals(1, oldRun.await().transferred)
            assertTrue(store.getCopiedRecordsForRule(original.id).isEmpty())
            assertNotNull(store.getLatestLogForRule(original.id))
            assertNotNull(executor.executeRule(original).error)

            assertEquals(1, executor.executeRule(edited).transferred)
            assertEquals("new", newTarget.readText())
            val latest = store.getCopiedRecord(edited.id, file.name)
            assertNotNull(latest)
            store.replaceCopiedRecords(original, setOf(file.name), unrelated)
            assertEquals(latest, store.getCopiedRecord(edited.id, file.name))
            assertNull(store.getCopiedRecord(edited.id, unrelated.sourceKey))
            store.updateRule(edited.copy(name = "Renamed"))
            assertEquals(latest, store.getCopiedRecord(edited.id, file.name))
        } finally {
            db.close()
            folders.deleteRecursively()
        }
    }

    @Test
    fun migrate1To2PreservesLegacyDataSetsDefaultsAndCreatesCopiedRecords() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbFile = File(context.cacheDir, "migration-test-${System.nanoTime()}.db")
        var migratedDb: AppDatabase? = null

        try {
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { rawDb ->
                rawDb.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `rules` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `name` TEXT NOT NULL,
                        `sourcePath` TEXT NOT NULL,
                        `destinationPath` TEXT NOT NULL,
                        `fileTypeFilter` TEXT NOT NULL,
                        `extensionsFilter` TEXT,
                        `enabled` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                rawDb.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `move_logs` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `sourcePath` TEXT NOT NULL,
                        `destinationPath` TEXT NOT NULL,
                        `ruleId` INTEGER NOT NULL,
                        `status` TEXT NOT NULL,
                        `errorMessage` TEXT
                    )
                    """.trimIndent()
                )
                rawDb.execSQL(
                    """
                    INSERT INTO rules (id, name, sourcePath, destinationPath, fileTypeFilter, extensionsFilter, enabled)
                    VALUES (1, 'Legacy Rule', '/storage/emulated/0/Download', '/storage/emulated/0/Dest', 'IMAGE', 'jpg,png', 1)
                    """.trimIndent()
                )
                rawDb.execSQL(
                    """
                    INSERT INTO move_logs (id, timestamp, sourcePath, destinationPath, ruleId, status, errorMessage)
                    VALUES (1, 1700000000000, '/storage/emulated/0/Download/a.jpg', '/storage/emulated/0/Dest/a.jpg', 1, 'SUCCESS', NULL)
                    """.trimIndent()
                )
                rawDb.version = 1
            }

            migratedDb = Room.databaseBuilder(
                context,
                AppDatabase::class.java,
                dbFile.absolutePath
            )
                .addMigrations(
                    AppDatabase.MIGRATION_1_2,
                    AppDatabase.MIGRATION_2_3,
                    AppDatabase.MIGRATION_3_4,
                    AppDatabase.MIGRATION_4_5
                )
                .build()

            val ruleDao = migratedDb.ruleDao()
            val moveLogDao = migratedDb.moveLogDao()
            val copiedRecordDao = migratedDb.copiedRecordDao()

            val migratedRule = ruleDao.getRuleById(1L)
            assertNotNull(migratedRule)
            requireNotNull(migratedRule)
            assertEquals("Legacy Rule", migratedRule.name)
            assertEquals("/storage/emulated/0/Download", migratedRule.sourcePath)
            assertEquals("/storage/emulated/0/Dest", migratedRule.destinationPath)
            assertEquals(FileTypeFilter.IMAGE, migratedRule.fileTypeFilter)
            assertEquals("jpg,png", migratedRule.extensionsFilter)
            assertTrue(migratedRule.enabled)
            assertNull(migratedRule.sourceUri)
            assertNull(migratedRule.destinationUri)
            assertEquals(TransferMode.MOVE, migratedRule.transferMode)
            assertFalse(migratedRule.includeSubfolders)
            assertEquals(ConflictPolicy.OVERWRITE, migratedRule.conflictPolicy)
            assertFalse(migratedRule.wifiOnly)
            assertFalse(migratedRule.isSafCapable())

            val latestLog = moveLogDao.getLatestLogForRule(1L)
            assertNotNull(latestLog)
            requireNotNull(latestLog)
            assertEquals(1700000000000L, latestLog.timestamp)
            assertEquals("/storage/emulated/0/Download/a.jpg", latestLog.sourcePath)
            assertEquals("/storage/emulated/0/Dest/a.jpg", latestLog.destinationPath)
            assertEquals(MoveStatus.SUCCESS, latestLog.status)
            assertEquals(TransferMode.MOVE, latestLog.transferMode)

            copiedRecordDao.upsert(
                CopiedRecordEntity(
                    ruleId = 1L,
                    sourceKey = "sub/photo.jpg",
                    fileSize = 123L,
                    lastModified = 456L,
                    copiedAt = 1000L
                )
            )
            assertTrue(copiedRecordDao.hasMatchingRecord(1L, "sub/photo.jpg", 123L, 456L))
            assertFalse(copiedRecordDao.hasMatchingRecord(1L, "sub/photo.jpg", 124L, 456L))
            assertFalse(copiedRecordDao.hasMatchingRecord(1L, "sub/photo.jpg", 123L, 457L))

            copiedRecordDao.deleteForRule(1L)
            assertFalse(copiedRecordDao.hasMatchingRecord(1L, "sub/photo.jpg", 123L, 456L))

            copiedRecordDao.upsert(
                CopiedRecordEntity(
                    ruleId = 1L,
                    sourceKey = "sub/photo.jpg",
                    fileSize = 123L,
                    lastModified = 456L,
                    copiedAt = 2000L
                )
            )
            assertTrue(copiedRecordDao.hasMatchingRecord(1L, "sub/photo.jpg", 123L, 456L))

            ruleDao.deleteRule(migratedRule)
            assertFalse(copiedRecordDao.hasMatchingRecord(1L, "sub/photo.jpg", 123L, 456L))
        } finally {
            migratedDb?.close()
            SQLiteDatabase.deleteDatabase(dbFile)
        }
    }

    @Test
    fun newRuleDefaultsAndLatestLogOrderingWorkInV2() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()

        try {
            val newRule = RuleEntity(
                name = "SAF Copy Rule",
                sourcePath = "DCIM/Camera",
                destinationPath = "Backup/Camera",
                sourceUri = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera",
                destinationUri = "content://com.android.externalstorage.documents/tree/primary%3ABackup%2FCamera"
            )
            assertEquals(TransferMode.MOVE, newRule.transferMode)
            assertFalse(newRule.includeSubfolders)
            assertEquals(ConflictPolicy.RENAME, newRule.conflictPolicy)
            assertFalse(newRule.wifiOnly)
            assertTrue(newRule.isSafCapable())

            val ruleId = db.ruleDao().insertRule(newRule)
            val saved = db.ruleDao().getRuleById(ruleId)
            assertNotNull(saved)
            requireNotNull(saved)
            assertEquals(ConflictPolicy.RENAME, saved.conflictPolicy)
            assertTrue(saved.isSafCapable())

            db.moveLogDao().insertLog(
                MoveLogEntity(
                    timestamp = 1000L,
                    sourcePath = "a.jpg",
                    destinationPath = "b.jpg",
                    ruleId = ruleId,
                    status = MoveStatus.SUCCESS,
                    transferMode = TransferMode.MOVE
                )
            )
            db.moveLogDao().insertLog(
                MoveLogEntity(
                    timestamp = 2000L,
                    sourcePath = "c.jpg",
                    destinationPath = "d.jpg",
                    ruleId = ruleId,
                    status = MoveStatus.SUCCESS,
                    transferMode = TransferMode.COPY
                )
            )

            val latest = db.moveLogDao().getLatestLogForRule(ruleId)
            assertNotNull(latest)
            requireNotNull(latest)
            assertEquals("c.jpg", latest.sourcePath)
            assertEquals(TransferMode.COPY, latest.transferMode)
        } finally {
            db.close()
        }
    }

    @Test
    fun migrate2To3AddsDestNameColumnAndPreservesExistingCopiedRecords() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbFile = File(context.cacheDir, "migration-2-3-${System.nanoTime()}.db")
        var migratedDb: AppDatabase? = null

        try {
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { rawDb ->
                rawDb.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `rules` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `name` TEXT NOT NULL,
                        `sourcePath` TEXT NOT NULL,
                        `destinationPath` TEXT NOT NULL,
                        `sourceUri` TEXT,
                        `destinationUri` TEXT,
                        `fileTypeFilter` TEXT NOT NULL,
                        `extensionsFilter` TEXT,
                        `enabled` INTEGER NOT NULL,
                        `transferMode` TEXT NOT NULL,
                        `includeSubfolders` INTEGER NOT NULL,
                        `conflictPolicy` TEXT NOT NULL,
                        `wifiOnly` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                rawDb.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `move_logs` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `sourcePath` TEXT NOT NULL,
                        `destinationPath` TEXT NOT NULL,
                        `ruleId` INTEGER NOT NULL,
                        `status` TEXT NOT NULL,
                        `errorMessage` TEXT,
                        `transferMode` TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                rawDb.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `copied_records` (
                        `ruleId` INTEGER NOT NULL,
                        `sourceKey` TEXT NOT NULL,
                        `fileSize` INTEGER NOT NULL,
                        `lastModified` INTEGER NOT NULL,
                        `copiedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`ruleId`, `sourceKey`),
                        FOREIGN KEY(`ruleId`) REFERENCES `rules`(`id`) ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                rawDb.execSQL("CREATE INDEX IF NOT EXISTS index_copied_records_ruleId ON copied_records(ruleId)")
                rawDb.execSQL(
                    """
                    INSERT INTO rules (id, name, sourcePath, destinationPath, sourceUri, destinationUri, fileTypeFilter, extensionsFilter, enabled, transferMode, includeSubfolders, conflictPolicy, wifiOnly)
                    VALUES (1, 'V2 Rule', '/src', '/dst', NULL, NULL, 'ALL', NULL, 1, 'COPY', 0, 'OVERWRITE', 0)
                    """.trimIndent()
                )
                rawDb.execSQL(
                    """
                    INSERT INTO copied_records (ruleId, sourceKey, fileSize, lastModified, copiedAt)
                    VALUES (1, 'old.txt', 10, 1700000000000, 1700000001000)
                    """.trimIndent()
                )
                rawDb.version = 2
            }

            migratedDb = Room.databaseBuilder(
                context,
                AppDatabase::class.java,
                dbFile.absolutePath
            )
                .addMigrations(
                    AppDatabase.MIGRATION_1_2,
                    AppDatabase.MIGRATION_2_3,
                    AppDatabase.MIGRATION_3_4,
                    AppDatabase.MIGRATION_4_5
                )
                .build()

            val dao = migratedDb.copiedRecordDao()
            val legacy = dao.getRecord(1L, "old.txt")
            assertNotNull(legacy)
            assertNull(legacy!!.destName)
            assertEquals(10L, legacy.fileSize)

            dao.upsert(
                CopiedRecordEntity(
                    ruleId = 1L,
                    sourceKey = "dup.txt#id=doc-2",
                    fileSize = 20L,
                    lastModified = 1700000005000L,
                    copiedAt = 1700000006000L,
                    destName = "dup (1).txt"
                )
            )
            val saved = dao.getRecord(1L, "dup.txt#id=doc-2")
            assertNotNull(saved)
            assertEquals("dup (1).txt", saved!!.destName)

            dao.deleteRecord(1L, "dup.txt#id=doc-2")
            assertNull(dao.getRecord(1L, "dup.txt#id=doc-2"))
        } finally {
            migratedDb?.close()
            SQLiteDatabase.deleteDatabase(dbFile)
        }
    }

    @Test
    fun migrate3To4AddsTransferModeColumnDefaultingToCopy() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbFile = File(context.cacheDir, "migration-3-4-${System.nanoTime()}.db")
        var migratedDb: AppDatabase? = null

        try {
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { rawDb ->
                rawDb.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `rules` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `name` TEXT NOT NULL,
                        `sourcePath` TEXT NOT NULL,
                        `destinationPath` TEXT NOT NULL,
                        `sourceUri` TEXT,
                        `destinationUri` TEXT,
                        `fileTypeFilter` TEXT NOT NULL,
                        `extensionsFilter` TEXT,
                        `enabled` INTEGER NOT NULL,
                        `transferMode` TEXT NOT NULL,
                        `includeSubfolders` INTEGER NOT NULL,
                        `conflictPolicy` TEXT NOT NULL,
                        `wifiOnly` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                rawDb.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `move_logs` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `sourcePath` TEXT NOT NULL,
                        `destinationPath` TEXT NOT NULL,
                        `ruleId` INTEGER NOT NULL,
                        `status` TEXT NOT NULL,
                        `errorMessage` TEXT,
                        `transferMode` TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                rawDb.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `copied_records` (
                        `ruleId` INTEGER NOT NULL,
                        `sourceKey` TEXT NOT NULL,
                        `fileSize` INTEGER NOT NULL,
                        `lastModified` INTEGER NOT NULL,
                        `copiedAt` INTEGER NOT NULL,
                        `destName` TEXT,
                        PRIMARY KEY(`ruleId`, `sourceKey`),
                        FOREIGN KEY(`ruleId`) REFERENCES `rules`(`id`) ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                rawDb.execSQL("CREATE INDEX IF NOT EXISTS index_copied_records_ruleId ON copied_records(ruleId)")
                rawDb.execSQL(
                    """
                    INSERT INTO rules (id, name, sourcePath, destinationPath, sourceUri, destinationUri, fileTypeFilter, extensionsFilter, enabled, transferMode, includeSubfolders, conflictPolicy, wifiOnly)
                    VALUES (1, 'V3 Rule', '/src', '/dst', NULL, NULL, 'ALL', NULL, 1, 'COPY', 0, 'OVERWRITE', 0)
                    """.trimIndent()
                )
                rawDb.execSQL(
                    """
                    INSERT INTO copied_records (ruleId, sourceKey, fileSize, lastModified, copiedAt, destName)
                    VALUES (1, 'same.txt#id=doc-Z', 4, 1700000000000, 1700000001000, 'same.txt')
                    """.trimIndent()
                )
                rawDb.version = 3
            }

            migratedDb = Room.databaseBuilder(
                context,
                AppDatabase::class.java,
                dbFile.absolutePath
            )
                .addMigrations(
                    AppDatabase.MIGRATION_1_2,
                    AppDatabase.MIGRATION_2_3,
                    AppDatabase.MIGRATION_3_4,
                    AppDatabase.MIGRATION_4_5
                )
                .build()

            val dao = migratedDb.copiedRecordDao()
            val records = dao.getRecordsForRule(1L)
            assertEquals(1, records.size)
            assertEquals("same.txt", records.single().destName)
            assertEquals(TransferMode.COPY, records.single().transferMode)
            assertNull(records.single().destDir)
        } finally {
            migratedDb?.close()
            SQLiteDatabase.deleteDatabase(dbFile)
        }
    }

    @Test
    fun migrate4To5AddsDestDirColumnAndPreservesExistingRecords() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbFile = File(context.cacheDir, "migration-4-5-${System.nanoTime()}.db")
        var migratedDb: AppDatabase? = null

        try {
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { rawDb ->
                rawDb.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `rules` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `name` TEXT NOT NULL,
                        `sourcePath` TEXT NOT NULL,
                        `destinationPath` TEXT NOT NULL,
                        `sourceUri` TEXT,
                        `destinationUri` TEXT,
                        `fileTypeFilter` TEXT NOT NULL,
                        `extensionsFilter` TEXT,
                        `enabled` INTEGER NOT NULL,
                        `transferMode` TEXT NOT NULL,
                        `includeSubfolders` INTEGER NOT NULL,
                        `conflictPolicy` TEXT NOT NULL,
                        `wifiOnly` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                rawDb.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `move_logs` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `sourcePath` TEXT NOT NULL,
                        `destinationPath` TEXT NOT NULL,
                        `ruleId` INTEGER NOT NULL,
                        `status` TEXT NOT NULL,
                        `errorMessage` TEXT,
                        `transferMode` TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                rawDb.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `copied_records` (
                        `ruleId` INTEGER NOT NULL,
                        `sourceKey` TEXT NOT NULL,
                        `fileSize` INTEGER NOT NULL,
                        `lastModified` INTEGER NOT NULL,
                        `copiedAt` INTEGER NOT NULL,
                        `destName` TEXT,
                        `transferMode` TEXT NOT NULL DEFAULT 'COPY',
                        PRIMARY KEY(`ruleId`, `sourceKey`),
                        FOREIGN KEY(`ruleId`) REFERENCES `rules`(`id`) ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                rawDb.execSQL("CREATE INDEX IF NOT EXISTS index_copied_records_ruleId ON copied_records(ruleId)")
                rawDb.execSQL(
                    """
                    INSERT INTO rules (id, name, sourcePath, destinationPath, sourceUri, destinationUri, fileTypeFilter, extensionsFilter, enabled, transferMode, includeSubfolders, conflictPolicy, wifiOnly)
                    VALUES (1, 'V4 Rule', '/src', '/dst', NULL, NULL, 'ALL', NULL, 1, 'COPY', 1, 'OVERWRITE', 0)
                    """.trimIndent()
                )
                rawDb.execSQL(
                    """
                    INSERT INTO copied_records (ruleId, sourceKey, fileSize, lastModified, copiedAt, destName, transferMode)
                    VALUES (1, 'album#id=1/same.txt#id=vdoc-Z', 9, 1700000000000, 1700000001000, 'same.txt', 'COPY')
                    """.trimIndent()
                )
                rawDb.version = 4
            }

            migratedDb = Room.databaseBuilder(
                context,
                AppDatabase::class.java,
                dbFile.absolutePath
            )
                .addMigrations(
                    AppDatabase.MIGRATION_1_2,
                    AppDatabase.MIGRATION_2_3,
                    AppDatabase.MIGRATION_3_4,
                    AppDatabase.MIGRATION_4_5
                )
                .build()

            val dao = migratedDb.copiedRecordDao()
            val legacy = dao.getRecord(1L, "album#id=1/same.txt#id=vdoc-Z")
            assertNotNull(legacy)
            assertNull(legacy!!.destDir)
            assertEquals("same.txt", legacy.destName)

            dao.upsert(
                CopiedRecordEntity(
                    ruleId = 1L,
                    sourceKey = "album#id=1/same.txt#id=vdoc-A",
                    fileSize = 9L,
                    lastModified = 1700000002000L,
                    copiedAt = 1700000003000L,
                    destName = "same (1).txt",
                    transferMode = TransferMode.COPY,
                    destDir = "album#id=1"
                )
            )
            val saved = dao.getRecord(1L, "album#id=1/same.txt#id=vdoc-A")
            assertNotNull(saved)
            assertEquals("album#id=1", saved!!.destDir)
        } finally {
            migratedDb?.close()
            SQLiteDatabase.deleteDatabase(dbFile)
        }
    }
}
