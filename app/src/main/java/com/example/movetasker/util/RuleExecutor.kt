package com.example.movetasker.util

import android.os.SystemClock
import android.webkit.MimeTypeMap
import com.example.movetasker.data.entity.ConflictPolicy
import com.example.movetasker.data.entity.CopiedRecordEntity
import com.example.movetasker.data.entity.FileObservation
import com.example.movetasker.data.entity.MoveDestination
import com.example.movetasker.data.entity.MoveSourceStage
import com.example.movetasker.data.entity.MoveLogEntity
import com.example.movetasker.data.entity.MoveStatus
import com.example.movetasker.data.entity.OverwriteStage
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.data.entity.TransferMode
import com.example.movetasker.storage.ConflictNameGenerator
import com.example.movetasker.storage.DeleteStageResult
import com.example.movetasker.storage.EndpointResolver
import com.example.movetasker.storage.OverwriteJournal
import com.example.movetasker.storage.SafStorageEndpoint
import com.example.movetasker.storage.SafeDeleteResult
import com.example.movetasker.storage.StagedRestoreResult
import com.example.movetasker.storage.StorageEndpoint
import com.example.movetasker.storage.BACKUP_FILE_PREFIX
import com.example.movetasker.storage.WrittenFile
import com.example.movetasker.storage.StorageItem
import com.example.movetasker.storage.DELETE_STAGING_PREFIX
import com.example.movetasker.storage.buildSafeStagedName
import com.example.movetasker.storage.requireCurrentItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

class RuleChangedException : IllegalStateException("Rule settings changed or the rule was deleted. Run the updated rule to continue.")

interface RuleExecutionStore {
    suspend fun rulesWithPendingRecovery(): List<Long> = emptyList()
    fun saveOverwriteStage(stage: OverwriteStage) {}
    fun finishOverwriteStage(ruleId: Long, name: String) {}
    suspend fun overwriteStages(ruleId: Long): List<OverwriteStage> = emptyList()
    suspend fun reportOverwrite(stage: OverwriteStage, retire: Boolean = false) {}

    suspend fun moveStages(ruleId: Long): List<MoveSourceStage> = emptyList()
    suspend fun beginStage(rule: RuleEntity, stage: MoveSourceStage) {
        saveStage(stage)
        replaceCopiedRecords(rule, setOf(stage.sourceKey), null)
    }
    suspend fun saveStage(stage: MoveSourceStage) {}
    suspend fun finishStage(stage: MoveSourceStage) {}

    suspend fun fileObservations(ruleId: Long, keys: Set<String>?): List<FileObservation> = emptyList()

    suspend fun applyFileObservations(rule: RuleEntity, entries: List<FileObservation>, retired: Collection<String>) {}

    suspend fun ruleIsCurrent(rule: RuleEntity): Boolean = true
    suspend fun ruleWouldCycle(rule: RuleEntity): Boolean = false

    suspend fun <T> withCurrentRule(rule: RuleEntity, action: suspend () -> T): T {
        if (!ruleIsCurrent(rule)) throw RuleChangedException()
        return action()
    }

    suspend fun getCopiedRecord(
        ruleId: Long,
        sourceKey: String
    ): CopiedRecordEntity? = null

    suspend fun getCopiedRecordsForRule(ruleId: Long): List<CopiedRecordEntity> = emptyList()

    suspend fun moveDestination(id: Long, dir: String, name: String): MoveDestination? = null
    suspend fun lastMovedName(id: Long, sourceKey: String): String? = null
    suspend fun updateMoveDestination(rule: RuleEntity, slot: MoveDestination, replacement: MoveDestination?): Boolean = true

    suspend fun hasCopiedRecord(
        ruleId: Long,
        sourceKey: String,
        fileSize: Long,
        lastModified: Long
    ): Boolean

    suspend fun recordCopied(
        ruleId: Long,
        sourceKey: String,
        fileSize: Long,
        lastModified: Long,
        copiedAt: Long
    )

    suspend fun recordCopied(
        ruleId: Long,
        sourceKey: String,
        fileSize: Long,
        lastModified: Long,
        copiedAt: Long,
        destName: String?,
        transferMode: TransferMode = TransferMode.COPY
    ) {
        recordCopied(ruleId, sourceKey, fileSize, lastModified, copiedAt)
    }

    suspend fun recordCopied(
        ruleId: Long,
        sourceKey: String,
        fileSize: Long,
        lastModified: Long,
        copiedAt: Long,
        destName: String?,
        transferMode: TransferMode,
        destDir: String?
    ) {
        recordCopied(ruleId, sourceKey, fileSize, lastModified, copiedAt, destName, transferMode)
    }

    suspend fun replaceCopiedRecords(
        rule: RuleEntity,
        retiredSourceKeys: Set<String>,
        record: CopiedRecordEntity?,
        confirmedPending: CopiedRecordEntity? = null
    ) {
        for (key in retiredSourceKeys) deleteCopiedRecord(rule.id, key)
        if (record != null) {
            recordCopied(rule.id, record.sourceKey, record.fileSize, record.lastModified,
                record.copiedAt, record.destName, record.transferMode, record.destDir)
        }
    }

    suspend fun deleteCopiedRecord(ruleId: Long, sourceKey: String) {}

    suspend fun getLatestLogForRule(ruleId: Long): MoveLogEntity?

    suspend fun saveMoveResult(
        rule: RuleEntity,
        sourceFilePath: String,
        destinationFilePath: String,
        status: MoveStatus,
        error: String? = null,
        transferMode: TransferMode = TransferMode.MOVE
    )
}

data class RuleRunResult(
    val transferred: Int,
    val skipped: Int,
    val failed: Int,
    val error: String? = null,
    val deferredForWifi: Boolean = false,
    val waitingForStability: Int = 0,
    val waitingForDestination: Int = 0
)

class RuleExecutor(
    private val store: RuleExecutionStore,
    private val endpointFactory: (RuleEntity) -> Pair<StorageEndpoint, StorageEndpoint>,
    private val isWifiConnected: () -> Boolean,
    private val hasLocalStoragePermission: () -> Boolean = { true },
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val elapsedRealtimeMillis: () -> Long = SystemClock::elapsedRealtime
) {

    private enum class FileOutcome {
        TRANSFERRED,
        WAITING_FOR_DESTINATION,
        SKIPPED,
        FAILED
    }

    private class RootReadFailure(message: String) : Exception(message)

    private val ruleMutexes = ConcurrentHashMap<Long, Mutex>()

    suspend fun recoverInterruptedMoves(resolveSource: (RuleEntity) -> StorageEndpoint) {
        for (ruleId in store.rulesWithPendingRecovery()) {
            ruleMutexes.computeIfAbsent(ruleId) { Mutex() }.withLock {
                // The original rule or its provider grant may already be gone.
                for (stage in store.overwriteStages(ruleId)) store.reportOverwrite(stage)
                for (stage in store.moveStages(ruleId)) {
                    recoverStage(stage) { resolveSource(stage.sourceRule()) }
                }
            }
        }
    }

    private suspend fun checkInterruptedOverwrite(stage: OverwriteStage, dest: StorageEndpoint): String? {
        if (!EndpointResolver.sameLocation(stage.destinationIdentity, dest.canonicalIdentity)) {
            store.reportOverwrite(stage, retire = true)
            return null
        }
        // A pre-commit backup has no trusted digest. Names and IDs can both be reused,
        // so they can point the user to a file but never authorize an automatic deletion.
        val backup = try {
            dest.findUniqueChild(stage.relativeDir, stage.backupName) ?: stage.backupDocumentId?.let { id ->
                dest.listChildren(stage.relativeDir).firstOrNull { it.nativeRef == id && it.name != stage.targetName }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            store.reportOverwrite(stage)
            return stage.warning()
        }
        if (backup == null) {
            store.reportOverwrite(stage, retire = true)
            return null
        }
        val current = if (backup.name == stage.backupName) stage else {
            val path = dest.displayPathFor(joinRelative(stage.relativeDir, backup.name))
            stage.copy(backupName = backup.name, backupPath = path, reported = false).also(store::saveOverwriteStage)
        }
        store.reportOverwrite(current)
        return current.warning()
    }

    private suspend fun recoverStage(stage: MoveSourceStage, resolve: () -> StorageEndpoint): String? {
        val rule = stage.sourceRule()
        return try {
            val restored = restoreInterruptedStage(stage, resolve())
            store.finishStage(stage)
            if (restored != null) {
                store.saveMoveResult(rule, restored, stage.destination, MoveStatus.FAILED,
                    "Move was interrupted; restored the source at '$restored'")
            }
            null
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            val message = "Interrupted move needs recovery: ${formatException(e)}"
            val previous = store.getLatestLogForRule(rule.id)
            if (previous?.sourcePath != stage.originalRelativePath || previous.errorMessage != message) {
                store.saveMoveResult(rule, stage.originalRelativePath, stage.destination, MoveStatus.FAILED, message)
            }
            message
        }
    }

    suspend fun executeRule(
        rule: RuleEntity,
        respectWifiOnly: Boolean = false,
        skipIfLocked: Boolean = false
    ): RuleRunResult {
        val mutex = ruleMutexes.computeIfAbsent(rule.id) { Mutex() }
        if (skipIfLocked) {
            if (!mutex.tryLock()) {
                return RuleRunResult(transferred = 0, skipped = 0, failed = 0)
            }
            return try {
                executeRuleLocked(rule, respectWifiOnly)
            } finally {
                mutex.unlock()
            }
        }
        return mutex.withLock {
            executeRuleLocked(rule, respectWifiOnly)
        }
    }

    /** A queued FileObserver event belongs to one local root and the rule that registered it. */
    suspend fun executeObservedFiles(
        rule: RuleEntity,
        sourceIdentity: String,
        relativePaths: Set<String>,
        isPathCurrent: (String) -> Boolean = { true },
        canRun: suspend () -> Boolean = { true }
    ): RuleRunResult {
        val paths = relativePaths.filterTo(LinkedHashSet()) { path ->
            val parts = path.split('/')
            val depth = parts.lastIndex
            depth <= MAX_DEPTH && (depth == 0 || rule.includeSubfolders) &&
                parts.all(::isSafeEntryName) && FileRuleEvaluator.matches(rule, parts.last(), isDirectory = false)
        }
        if (!rule.enabled || paths.isEmpty()) return RuleRunResult(0, 0, 0)
        val mutex = ruleMutexes.computeIfAbsent(rule.id) { Mutex() }
        return mutex.withLock {
            if (!canRun()) return@withLock RuleRunResult(0, 0, 0)
            executeRuleLocked(
                rule, respectWifiOnly = true, observedPaths = paths, sourceIdentity = sourceIdentity,
                isPathCurrent = isPathCurrent
            )
        }
    }

    private suspend fun executeRuleLocked(
        rule: RuleEntity,
        respectWifiOnly: Boolean,
        observedPaths: Set<String>? = null,
        sourceIdentity: String? = null,
        isPathCurrent: (String) -> Boolean = { true }
    ): RuleRunResult {
        coroutineContext.ensureActive()
        if (!store.ruleIsCurrent(rule)) return RuleRunResult(0, 0, 0, error = RuleChangedException().message)
        if (store.ruleWouldCycle(rule)) {
            recordRuleLevelError(rule, rule.sourcePath.ifBlank { rule.sourceUri.orEmpty() },
                rule.destinationPath.ifBlank { rule.destinationUri.orEmpty() }, RULE_CYCLE_MESSAGE)
            return RuleRunResult(0, 0, 0, error = RULE_CYCLE_MESSAGE)
        }

        val sourceMissingConfig = rule.sourcePath.isBlank() && rule.sourceUri.isNullOrBlank()
        val destMissingConfig = rule.destinationPath.isBlank() && rule.destinationUri.isNullOrBlank()
        val fallbackSourceLabel = rule.sourcePath.ifBlank { rule.sourceUri.orEmpty() }
        val fallbackDestLabel = rule.destinationPath.ifBlank { rule.destinationUri.orEmpty() }
        if (sourceMissingConfig || destMissingConfig) {
            val errorMsg = "Source or destination folder is not configured."
            recordRuleLevelError(rule, fallbackSourceLabel, fallbackDestLabel, errorMsg)
            return RuleRunResult(transferred = 0, skipped = 0, failed = 0, error = errorMsg)
        }

        val uriInvolvesSaf = EndpointResolver.isNonPrimarySafUri(rule.sourceUri) ||
            EndpointResolver.isNonPrimarySafUri(rule.destinationUri)
        if (respectWifiOnly && rule.wifiOnly && uriInvolvesSaf && !isWifiConnected()) {
            return RuleRunResult(
                transferred = 0,
                skipped = 0,
                failed = 0,
                deferredForWifi = true
            )
        }

        val (source, dest) = try {
            endpointFactory(rule)
        } catch (ce: CancellationException) {
            throw ce
        } catch (se: SecurityException) {
            val errorMsg = formatSecurityError(se)
            recordRuleLevelError(rule, fallbackSourceLabel, fallbackDestLabel, errorMsg)
            return RuleRunResult(transferred = 0, skipped = 0, failed = 0, error = errorMsg)
        } catch (e: Exception) {
            val errorMsg = formatException(e)
            recordRuleLevelError(rule, fallbackSourceLabel, fallbackDestLabel, errorMsg)
            return RuleRunResult(transferred = 0, skipped = 0, failed = 0, error = errorMsg)
        }

        if (observedPaths != null &&
            (source.isSafBacked || !source.supportsRealtimeWatch || source.canonicalIdentity != sourceIdentity)
        ) return RuleRunResult(0, 0, 0)
        val involvesSaf = source.isSafBacked || dest.isSafBacked
        if (respectWifiOnly && rule.wifiOnly && involvesSaf && !isWifiConnected()) {
            return RuleRunResult(
                transferred = 0,
                skipped = 0,
                failed = 0,
                deferredForWifi = true
            )
        }

        if ((!source.isSafBacked || !dest.isSafBacked) && !hasLocalStoragePermission()) {
            val errorMsg = ERROR_LOCAL_STORAGE_PERMISSION_REQUIRED
            recordRuleLevelError(rule, source.displayLabel, dest.displayLabel, errorMsg)
            return RuleRunResult(transferred = 0, skipped = 0, failed = 0, error = errorMsg)
        }

        val overlapError = EndpointResolver.checkOverlapError(source, dest, rule.includeSubfolders)
        if (overlapError != null) {
            recordRuleLevelError(rule, source.displayLabel, dest.displayLabel, overlapError)
            return RuleRunResult(transferred = 0, skipped = 0, failed = 0, error = overlapError)
        }

        try {
            if (!source.exists()) {
                val errorMsg = "Source folder does not exist: ${source.displayLabel}"
                recordRuleLevelError(rule, source.displayLabel, dest.displayLabel, errorMsg)
                return RuleRunResult(transferred = 0, skipped = 0, failed = 0, error = errorMsg)
            }
            if (dest.isSafBacked) {
                if (!dest.exists()) {
                    val errorMsg = "Destination folder does not exist: ${dest.displayLabel}"
                    recordRuleLevelError(rule, source.displayLabel, dest.displayLabel, errorMsg)
                    return RuleRunResult(transferred = 0, skipped = 0, failed = 0, error = errorMsg)
                }
            } else if (!dest.exists()) {
                dest.ensureDirectory("")
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (se: SecurityException) {
            val errorMsg = formatSecurityError(se)
            recordRuleLevelError(rule, source.displayLabel, dest.displayLabel, errorMsg)
            return RuleRunResult(transferred = 0, skipped = 0, failed = 0, error = errorMsg)
        } catch (e: Exception) {
            val errorMsg = formatException(e)
            recordRuleLevelError(rule, source.displayLabel, dest.displayLabel, errorMsg)
            return RuleRunResult(transferred = 0, skipped = 0, failed = 0, error = errorMsg)
        }

        for (stage in store.overwriteStages(rule.id)) {
            val warning = checkInterruptedOverwrite(stage, dest)
            if (warning != null) return RuleRunResult(0, 0, 1, error = warning)
        }

        for (stage in store.moveStages(rule.id)) {
            if (stage.sourceIdentity != source.canonicalIdentity) continue
            val error = recoverStage(stage) { source }
            if (error != null) return RuleRunResult(0, 0, 1, error = error)
        }

        val visitedLocalDirs = HashSet<String>()
        source.localRootDir?.let { visitedLocalDirs.add(canonicalPathOrAbsolute(it)) }
        val visitedSafDirDocIds = HashSet<String>()
        if (source is SafStorageEndpoint) {
            visitedSafDirDocIds.add(source.safRootDocId)
        }
        val destSafRootDocId = if (source is SafStorageEndpoint &&
            dest is SafStorageEndpoint &&
            source.safAuthority == dest.safAuthority
        ) {
            dest.safRootDocId
        } else {
            null
        }
        val batchWrittenNamesByDestDir = HashMap<String, MutableSet<String>>()
        val claimedDestOwnersByDir = HashMap<String, MutableMap<String, MutableSet<String>>>()
        val observedByParent = observedPaths?.groupBy(
            keySelector = { it.substringBeforeLast('/', "") },
            valueTransform = { it.substringAfterLast('/') }
        )
        val observedDestDirs = observedByParent?.keys?.mapTo(HashSet()) { dest.collisionKey(it, "") }
        val directoryKeys = HashMap<String, String>()
        val records = store.getCopiedRecordsForRule(rule.id)
        val unvisitedCopies = if (observedPaths == null && dest.isSafBacked) {
            records.filter { it.fileSize == PENDING_COPY_SIZE && it.transferMode == TransferMode.COPY }
                .associateBy { it.sourceKey }.toMutableMap()
        } else mutableMapOf()
        val stability = if (rule.waitForStableFiles) {
            FileStabilityScan(rule, store, store.fileObservations(rule.id, observedPaths), elapsedRealtimeMillis)
        } else null
        for (rec in records) {
            val destName = rec.destName?.takeIf { isSafeEntryName(it) } ?: continue
            val dir = extractRecordDir(rec, sourceIsSaf = source.isSafBacked)
            val dirKey = directoryKeys.getOrPut(dir) { dest.collisionKey(dir, "") }
            if (observedDestDirs != null && dirKey !in observedDestDirs) continue
            val nameKey = dest.collisionKey(destName, dir)
            claimedDestOwnersByDir.getOrPut(dirKey) { HashMap() }.getOrPut(nameKey) { HashSet() }.add(rec.sourceKey)
        }

        // Older databases can contain multiple claims for one live target. Invalidate every
        // claimant's metadata before transferring anything. A crash mid-repair must not leave
        // the last remaining claimant looking safely deduplicated against somebody else's bytes.
        val disputedKeys = claimedDestOwnersByDir.values
            .flatMap { ownersByName -> ownersByName.values.filter { it.size > 1 } }
            .flatten().toSet()
        for (record in records) {
            if (record.sourceKey in disputedKeys && record.fileSize != UNVERIFIED_CLAIM_SIZE) {
                store.replaceCopiedRecords(rule, emptySet(), record.copy(fileSize = UNVERIFIED_CLAIM_SIZE))
            }
        }

        var transferred = 0
        var waitingForDestination = 0
        var skipped = 0
        var failed = 0

        suspend fun processDirectory(
            relativeDir: String,
            sourceDirItem: StorageItem? = null,
            inDuplicateDir: Boolean = false,
            depth: Int = 0,
            observedNames: List<String>? = null
        ) {
            coroutineContext.ensureActive()

            val children = try {
                when {
                    observedNames != null -> observedNames.mapNotNull { name ->
                        source.findChild(relativeDir, name)?.takeUnless { it.isDirectory }
                    }
                    sourceDirItem != null -> source.listChildren(sourceDirItem)
                    else -> source.listChildren(relativeDir)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (se: SecurityException) {
                throw se
            } catch (e: Exception) {
                val errorMsg = formatException(e)
                if (depth == 0) {
                    throw RootReadFailure(errorMsg)
                }
                failed++
                store.saveMoveResult(
                    rule = rule,
                    sourceFilePath = source.displayPathFor(relativeDir),
                    destinationFilePath = dest.displayPathFor(relativeDir),
                    status = MoveStatus.FAILED,
                    error = errorMsg,
                    transferMode = rule.transferMode
                )
                return
            }

            val sortedChildren = children.sortedWith(
                compareBy<StorageItem> { it.name }.thenBy { it.nativeRef.toString() }
            )
            val destDirKey = dest.collisionKey(relativeDir, "")
            val fileNameCounts = sortedChildren
                .filter { !it.isDirectory }
                .groupingBy { dest.collisionKey(it.name, relativeDir) }
                .eachCount()
            val dirNameCounts = sortedChildren
                .filter { it.isDirectory }
                .groupingBy { dest.collisionKey(it.name, relativeDir) }
                .eachCount()
            val batchWrittenNames = batchWrittenNamesByDestDir.getOrPut(destDirKey) { HashSet() }
            val claimedDestOwners = claimedDestOwnersByDir.getOrPut(destDirKey) { HashMap() }

            for (rawItem in sortedChildren) {
                coroutineContext.ensureActive()

                if (!isSafeEntryName(rawItem.name)) {
                    failed++
                    store.saveMoveResult(
                        rule = rule,
                        sourceFilePath = rawItem.relativePath.ifBlank { rawItem.name },
                        destinationFilePath = dest.displayLabel,
                        status = MoveStatus.FAILED,
                        error = "Unsafe entry name rejected: '${rawItem.name}'",
                        transferMode = rule.transferMode
                    )
                    continue
                }

                val safeRelPath = joinRelative(relativeDir, rawItem.name)
                if (observedNames != null && !isPathCurrent(safeRelPath)) continue
                val item = if (rawItem.relativePath == safeRelPath) {
                    rawItem
                } else {
                    rawItem.copy(relativePath = safeRelPath)
                }

                val localFile = source.localRootDir?.let { item.nativeRef as? File ?: File(it, safeRelPath) }
                if (localFile != null && isSymbolicLinkSafe(localFile)) continue
                if (item.isDirectory) {
                    if (!rule.includeSubfolders || depth >= MAX_DEPTH) {
                        continue
                    }
                    if (localFile != null) {
                        if (!visitedLocalDirs.add(canonicalPathOrAbsolute(localFile))) {
                            continue
                        }
                    } else {
                        val childDocId = item.nativeRef as? String
                        if (destSafRootDocId != null && childDocId == destSafRootDocId) {
                            throw RootReadFailure(
                                "Destination folder cannot be inside the source folder when subfolders are included."
                            )
                        }
                        if (childDocId != null && !visitedSafDirDocIds.add(childDocId)) {
                            continue
                        }
                    }
                    val childInDuplicateDir = inDuplicateDir ||
                        ((dirNameCounts[dest.collisionKey(item.name, relativeDir)] ?: 0) > 1)
                    processDirectory(
                        relativeDir = safeRelPath,
                        sourceDirItem = item,
                        inDuplicateDir = childInDuplicateDir,
                        depth = depth + 1
                    )
                } else {
                    if (!FileRuleEvaluator.matches(rule, item.name, isDirectory = false)) {
                        continue
                    }
                    if (unvisitedCopies.isNotEmpty()) unvisitedCopies.remove(sourceObservationKey(source, item))
                    when (
                        processFile(
                            rule = rule,
                            source = source,
                            dest = dest,
                            item = item,
                            relativeDir = relativeDir,
                            hasDuplicateName = inDuplicateDir ||
                                ((fileNameCounts[dest.collisionKey(item.name, relativeDir)] ?: 0) > 1),
                            batchWrittenNames = batchWrittenNames,
                            claimedDestOwners = claimedDestOwners,
                            stability = stability,
                            isPathCurrent = { path ->
                                if (!store.ruleIsCurrent(rule)) throw RuleChangedException()
                                isPathCurrent(path)
                            }
                        )
                    ) {
                        FileOutcome.TRANSFERRED -> transferred++
                        FileOutcome.SKIPPED -> skipped++
                        FileOutcome.WAITING_FOR_DESTINATION -> {
                            waitingForDestination++
                            skipped++
                        }
                        FileOutcome.FAILED -> failed++
                    }
                }
            }
        }

        return try {
            if (observedByParent == null) {
                processDirectory(relativeDir = "")
                for (record in unvisitedCopies.values) {
                    coroutineContext.ensureActive()
                    if (record.sourceKey in disputedKeys || store.getCopiedRecord(rule.id, record.sourceKey) != record) continue
                    val dir = extractRecordDir(record, source.isSafBacked)
                    val name = record.destName?.takeIf(::isSafeEntryName) ?: continue
                    val path = if (source.isSafBacked) encodedSafPath(record.sourceKey) ?: stripSafDocIdSuffix(record.sourceKey)
                        else record.sourceKey
                    val targetPath = dest.displayPathFor(joinRelative(dir, name))
                    try {
                        val target = dest.findUniqueChild(dir, name)
                            ?: throw IOException("Pending copy '$name' is missing from the destination")
                        if (record.lastModified >= 0) throw IOException("Source is unavailable to verify this legacy copy")
                        val hash = confirmedPublication(rule, dest, dir, target, record)
                        if (hash == null) {
                            waitingForDestination++
                            skipped++
                        } else {
                            store.saveMoveResult(rule, source.displayPathFor(path), targetPath,
                                MoveStatus.SUCCESS, transferMode = TransferMode.COPY)
                            transferred++
                        }
                    } catch (e: IOException) {
                        store.saveMoveResult(rule, source.displayPathFor(path), targetPath,
                            MoveStatus.FAILED, error = formatException(e), transferMode = TransferMode.COPY)
                        failed++
                    }
                }
            } else {
                for ((parent, names) in observedByParent) {
                    val depth = if (parent.isEmpty()) 0 else parent.count { it == '/' } + 1
                    processDirectory(relativeDir = parent, depth = depth, observedNames = names)
                }
            }
            stability?.finish(pruneMissing = failed == 0)
            RuleRunResult(transferred, skipped, failed, waitingForStability = stability?.waitingForStability ?: 0,
                waitingForDestination = waitingForDestination)
        } catch (ce: CancellationException) {
            throw ce
        } catch (se: SecurityException) {
            val errorMsg = formatSecurityError(se)
            recordRuleLevelError(rule, source.displayLabel, dest.displayLabel, errorMsg)
            RuleRunResult(
                transferred = transferred,
                skipped = skipped,
                failed = failed,
                error = errorMsg,
                waitingForStability = stability?.waitingForStability ?: 0,
                waitingForDestination = waitingForDestination
            )
        } catch (changed: RuleChangedException) {
            RuleRunResult(transferred, skipped, failed, error = changed.message,
                waitingForStability = stability?.waitingForStability ?: 0,
                waitingForDestination = waitingForDestination)
        } catch (rootFailure: RootReadFailure) {
            val errorMsg = rootFailure.message ?: "Failed to read source folder"
            recordRuleLevelError(rule, source.displayLabel, dest.displayLabel, errorMsg)
            RuleRunResult(
                transferred = transferred,
                skipped = skipped,
                failed = failed,
                error = errorMsg,
                waitingForStability = stability?.waitingForStability ?: 0,
                waitingForDestination = waitingForDestination
            )
        }
    }

    private fun sourceObservationKey(source: StorageEndpoint, item: StorageItem): String =
        if (source.isSafBacked) encodeSafSourceKey(item.relativePath, item.nativeRef.toString()) else item.relativePath

    private suspend fun processFile(
        rule: RuleEntity,
        source: StorageEndpoint,
        dest: StorageEndpoint,
        item: StorageItem,
        relativeDir: String,
        hasDuplicateName: Boolean = false,
        batchWrittenNames: MutableSet<String> = HashSet(),
        claimedDestOwners: MutableMap<String, MutableSet<String>> = HashMap(),
        stability: FileStabilityScan?,
        isPathCurrent: suspend (String) -> Boolean
    ): FileOutcome {
        val sourceDisplayPath = source.displayPathFor(item.relativePath)
        var intendedDestDisplayPath = dest.displayPathFor(joinRelative(relativeDir, item.name))

        return try {
            if (!isPathCurrent(item.relativePath)) return FileOutcome.SKIPPED
            val primarySourceKey = sourceObservationKey(source, item)
            if (stability != null && !stability.isReady(primarySourceKey, item)) return FileOutcome.SKIPPED
            if (item.isPartial) return FileOutcome.SKIPPED
            val oldQualifiedKey = if (source.isSafBacked) "${item.relativePath}#id=${item.nativeRef}" else null
            val oldPathKey = item.relativePath.takeIf {
                source.isSafBacked && !hasDuplicateName && !it.contains("#id=")
            }
            val persistedRecord = store.getCopiedRecord(rule.id, primarySourceKey)
                ?: oldQualifiedKey?.let { key ->
                    store.getCopiedRecord(rule.id, key)?.takeIf {
                        matchesLegacySafPath(it, item.relativePath)
                    }
                }
                ?: oldPathKey?.let { store.getCopiedRecord(rule.id, it) }
            val ownerKey = persistedRecord?.sourceKey ?: primarySourceKey
            val previousName = persistedRecord?.destName ?: if (rule.conflictPolicy == ConflictPolicy.OVERWRITE) {
                store.lastMovedName(rule.id, primarySourceKey)
            } else null
            val rememberedDestName = previousName?.takeIf(::isSafeEntryName)
            // In RENAME mode, always base fresh version names on the original filename (item.name)
            // so repeated updates produce "doc (1).txt", "doc (2).txt" instead of "doc (1) (1).txt".
            val desiredName = if (rule.conflictPolicy == ConflictPolicy.RENAME) {
                item.name
            } else {
                rememberedDestName ?: item.name
            }
            val hasReliableCopyMetadata = item.size >= 0L && item.lastModified > 0L
            val fingerprintCopy = rule.transferMode == TransferMode.COPY &&
                (rule.conflictPolicy == ConflictPolicy.OVERWRITE || persistedRecord?.lastModified?.let { it < 0L } == true)

            var precomputedSourceHash: SourceHashResult? = null
            fun sourceHash(): SourceHashResult =
                precomputedSourceHash ?: computeSourceSha256(source, item).also { precomputedSourceHash = it }

            fun destKey(name: String): String = dest.collisionKey(name, relativeDir)

            val directoryKey = dest.collisionKey(relativeDir, "")
            fun moveClaim(name: String) = MoveDestination(rule.id, directoryKey, destKey(name), primarySourceKey, name)

            suspend fun isClaimedByOtherSource(candidate: String): Boolean {
                val key = destKey(candidate)
                if (claimedDestOwners[key].orEmpty().any { it != ownerKey && it != primarySourceKey }) return true
                val owner = store.moveDestination(rule.id, directoryKey, key)?.sourceKey
                return owner != null && owner != ownerKey && owner != primarySourceKey
            }

            // The record change commits only after the destination write succeeds. Reusing a
            // vacated filename invalidates every old claim on that same destination.
            suspend fun commitDestination(actualName: String, record: CopiedRecordEntity?) {
                val actualKey = destKey(actualName)
                val previousOwners = claimedDestOwners[actualKey].orEmpty()
                val retired = previousOwners.toMutableSet()
                persistedRecord?.let { retired.add(it.sourceKey) }
                if (record != null) retired.remove(record.sourceKey)
                if (record != null || retired.isNotEmpty()) store.replaceCopiedRecords(rule, retired, record)
                if (rememberedDestName != null) {
                    claimedDestOwners[destKey(rememberedDestName)]?.remove(ownerKey)
                }
                claimedDestOwners[actualKey] = mutableSetOf(primarySourceKey)
            }

            fun verifiedSourceAt(name: String): Pair<StorageItem, SourceHashResult>? {
                val target = dest.findUniqueChild(relativeDir, name)?.takeUnless { it.isDirectory } ?: return null
                val sourceHash = sourceHash()
                val destHash = computeSourceSha256(dest, target)
                if (destHash.bytesRead != sourceHash.bytesRead || !destHash.digest.contentEquals(sourceHash.digest)) return null
                if (dest.isSafBacked) {
                    dest.requireCurrentItem(target).requireComplete()
                }
                return target to sourceHash
            }

            val reservedName = rememberedDestName ?: item.name
            val uncontested = persistedRecord == null || !isClaimedByOtherSource(reservedName)
            if (dest.isSafBacked && persistedRecord?.transferMode == TransferMode.COPY && uncontested &&
                (rule.transferMode == TransferMode.COPY || persistedRecord.fileSize == PENDING_COPY_SIZE)) {
                val backup = dest.findChild(relativeDir, reservedName)?.let(dest::statFile)
                if (backup?.isPartial == true) {
                    if (persistedRecord.fileSize != PENDING_COPY_SIZE) {
                        store.replaceCopiedRecords(rule, emptySet(), persistedRecord.copy(fileSize = PENDING_COPY_SIZE))
                    }
                    return FileOutcome.WAITING_FOR_DESTINATION
                }
                if (persistedRecord.fileSize == PENDING_COPY_SIZE) {
                    if (backup != null) {
                        val published = dest.findUniqueChild(relativeDir, reservedName)
                            ?: throw IOException("Could not recheck pending copy '$reservedName'")
                        val publishedHash = confirmedPublication(rule, dest, relativeDir, published, persistedRecord, ::sourceHash)
                            ?: return FileOutcome.WAITING_FOR_DESTINATION
                        if (rule.transferMode == TransferMode.COPY && sourceHash().digest.contentEquals(publishedHash.digest)) {
                            batchWrittenNames.add(destKey(published.name))
                            store.saveMoveResult(rule, sourceDisplayPath, dest.displayPathFor(published.relativePath),
                                MoveStatus.SUCCESS, transferMode = TransferMode.COPY)
                            return FileOutcome.TRANSFERRED
                        }
                        // The uploaded version was accepted, but the source changed while we waited.
                        // Apply the current conflict policy to that new version below.
                    } else if (persistedRecord.pendingBackupName != null) {
                        throw IOException("Pending destination '$reservedName' disappeared; previous file preserved at " +
                            dest.displayPathFor(joinRelative(relativeDir, persistedRecord.pendingBackupName)))
                    }
                }
            }

            // A successful upload can be fingerprinted during its original stream. Hash an
            // unchanged-size source only when an existing fingerprint needs comparison.
            val useStoredFingerprint = persistedRecord != null && persistedRecord.lastModified < 0 &&
                (item.size < 0 || item.size == persistedRecord.fileSize)
            val currentHash = if (!hasReliableCopyMetadata || useStoredFingerprint) sourceHash() else null
            val currentRecordSize = currentHash?.bytesRead ?: item.size
            val currentFingerprintOrMtime = currentHash?.let { digestToNegativeFingerprint(it.digest) } ?: item.lastModified
            val matchesPersistedRecord = if (persistedRecord != null) {
                persistedRecord.fileSize == currentRecordSize && persistedRecord.lastModified == currentFingerprintOrMtime
            } else {
                store.hasCopiedRecord(rule.id, primarySourceKey, currentRecordSize, currentFingerprintOrMtime)
            }
            if (rule.transferMode == TransferMode.COPY && matchesPersistedRecord && persistedRecord == null &&
                rule.conflictPolicy != ConflictPolicy.OVERWRITE) {
                // A metadata-only store can confirm this encoded source key without knowing
                // which name its previous copy received. Do not claim another sibling's name.
                return FileOutcome.SKIPPED
            }

            if (rule.transferMode == TransferMode.COPY && matchesPersistedRecord && uncontested) {
                if (persistedRecord != null && (ownerKey == oldPathKey ||
                        fingerprintCopy && persistedRecord.lastModified >= 0)) {
                    // v2 stored only the relative path: another document can now occupy it
                    // with identical metadata. Bind the new ID only after proving the bytes.
                    val verifiedTarget = verifiedSourceAt(reservedName)?.first
                    if (verifiedTarget != null) {
                        val upgraded = persistedRecord.copy(sourceKey = primarySourceKey,
                            lastModified = if (fingerprintCopy) digestToNegativeFingerprint(sourceHash().digest)
                                else currentFingerprintOrMtime,
                            destName = verifiedTarget.name, destDir = relativeDir)
                        commitDestination(verifiedTarget.name, upgraded)
                        batchWrittenNames.add(destKey(verifiedTarget.name))
                        return FileOutcome.SKIPPED
                    }
                } else if (persistedRecord != null) {
                    val backup = dest.findChild(relativeDir, reservedName)
                    if (backup != null && !backup.isDirectory && (backup.size < 0 || backup.size == currentRecordSize)) {
                        val reservedKey = destKey(reservedName)
                        batchWrittenNames.add(reservedKey)
                        claimedDestOwners.getOrPut(reservedKey) { HashSet() }.add(ownerKey)
                        return FileOutcome.SKIPPED
                    }
                    // Old records may refer to a provider-renamed copy whose name was never saved.
                    if (rememberedDestName == null) return FileOutcome.SKIPPED
                }
            }

            // A completed COPY must not authorize deletion after switching the rule to MOVE+SKIP.
            if (rule.transferMode == TransferMode.MOVE &&
                persistedRecord?.transferMode == TransferMode.MOVE && uncontested &&
                (matchesPersistedRecord || persistedRecord.fileSize == UNVERIFIED_CLAIM_SIZE) &&
                rememberedDestName != null
            ) {
                if (stability != null && !stability.recheck(primarySourceKey, source, item)) return FileOutcome.SKIPPED
                if (!isPathCurrent(item.relativePath)) return FileOutcome.SKIPPED
                val verified = verifiedSourceAt(rememberedDestName)
                if (verified != null) {
                    val (target, sourceHash) = verified
                    batchWrittenNames.add(destKey(target.name))
                    if (!isPathCurrent(item.relativePath)) return FileOutcome.SKIPPED
                    val claim = moveClaim(target.name)
                    if (!store.updateMoveDestination(rule, claim, claim)) return FileOutcome.SKIPPED
                    stability?.beforeMove(primarySourceKey)
                    if (!isPathCurrent(item.relativePath)) return FileOutcome.SKIPPED
                    return completeMoveAfterVerifiedCopy(
                        rule = rule, source = source, item = item, sourceDisplayPath = sourceDisplayPath,
                        writtenDisplayPath = dest.displayPathFor(target.relativePath),
                        writtenBytes = sourceHash.bytesRead, expectedDigest = sourceHash.digest,
                        primarySourceKey = ownerKey, skipWhenStageUnsupported = true, isPathCurrent = isPathCurrent
                    )
                }
            }

            fun isNameOccupied(candidate: String): Boolean {
                return batchWrittenNames.contains(destKey(candidate)) ||
                    dest.findChild(relativeDir, candidate) != null
            }

            val existing = dest.findChild(relativeDir, desiredName)
            val collidesInBatch = batchWrittenNames.contains(destKey(desiredName))
            // Only treat a persisted claim as an active collision while the destination file still
            // exists; if the old backup was moved away, SKIP must not skip an empty destination.
            val collidesWithActiveClaim = existing != null && isClaimedByOtherSource(desiredName)
            val collidesInBatchOrClaimed = collidesInBatch || collidesWithActiveClaim
            val targetName: String
            val overwriteExisting: Boolean

            if (existing == null && !collidesInBatchOrClaimed) {
                targetName = desiredName
                overwriteExisting = false
            } else if (existing != null && existing.isDirectory) {
                when (rule.conflictPolicy) {
                    ConflictPolicy.SKIP -> return FileOutcome.SKIPPED
                    ConflictPolicy.OVERWRITE -> {
                        store.saveMoveResult(
                            rule = rule,
                            sourceFilePath = sourceDisplayPath,
                            destinationFilePath = dest.displayPathFor(joinRelative(relativeDir, desiredName)),
                            status = MoveStatus.FAILED,
                            error = ERROR_DEST_IS_DIRECTORY,
                            transferMode = rule.transferMode
                        )
                        return FileOutcome.FAILED
                    }
                    ConflictPolicy.RENAME -> {
                        targetName = ConflictNameGenerator.nextAvailableName(
                            desiredName = item.name,
                            exists = ::isNameOccupied
                        )
                        overwriteExisting = false
                    }
                }
            } else {
                when (rule.conflictPolicy) {
                    ConflictPolicy.SKIP -> return FileOutcome.SKIPPED
                    ConflictPolicy.OVERWRITE -> {
                        // Never overwrite a filename written earlier in this batch OR already
                        // claimed by a different persisted source record (e.g., a newly added
                        // duplicate-named file sorting before an existing backed-up sibling).
                        if (collidesInBatchOrClaimed) {
                            targetName = ConflictNameGenerator.nextAvailableName(
                                desiredName = item.name,
                                exists = ::isNameOccupied
                            )
                            overwriteExisting = false
                        } else {
                            targetName = desiredName
                            overwriteExisting = true
                        }
                    }
                    ConflictPolicy.RENAME -> {
                        targetName = ConflictNameGenerator.nextAvailableName(
                            desiredName = item.name,
                            exists = ::isNameOccupied
                        )
                        overwriteExisting = false
                    }
                }
            }

            intendedDestDisplayPath = dest.displayPathFor(joinRelative(relativeDir, targetName))

            if (stability != null && !stability.recheck(primarySourceKey, source, item)) return FileOutcome.SKIPPED
            if (!isPathCurrent(item.relativePath)) return FileOutcome.SKIPPED
            if (rule.transferMode == TransferMode.MOVE) stability?.beforeMove(primarySourceKey)
            if (rule.transferMode == TransferMode.MOVE &&
                !overwriteExisting &&
                source.localRootDir != null &&
                dest.localRootDir != null
            ) {
                val sourceFile = item.nativeRef as? File
                if (sourceFile != null) {
                    // A rename removes the source in the same filesystem operation. Reserve its
                    // destination first so a crash after the rename cannot expose the only copy.
                    val claim = moveClaim(targetName)
                    val previous = store.moveDestination(rule.id, directoryKey, claim.nameKey)
                    if (!store.updateMoveDestination(rule, claim, claim)) return FileOutcome.SKIPPED
                    var fastMoved: WrittenFile? = null
                    try {
                        if (!isPathCurrent(item.relativePath)) return FileOutcome.SKIPPED
                        fastMoved = store.withCurrentRule(rule) {
                            if (isPathCurrent(item.relativePath)) dest.tryFastLocalMove(sourceFile, relativeDir, targetName)
                            else null
                        }
                    } finally {
                        if (fastMoved == null) store.updateMoveDestination(rule, claim, previous)
                    }
                    if (fastMoved != null) {
                        batchWrittenNames.add(destKey(targetName))
                        batchWrittenNames.add(destKey(fastMoved.displayName))
                        commitDestination(fastMoved.displayName, null)
                        store.saveMoveResult(
                            rule = rule,
                            sourceFilePath = sourceDisplayPath,
                            destinationFilePath = fastMoved.displayPath,
                            status = MoveStatus.SUCCESS,
                            transferMode = rule.transferMode
                        )
                        return FileOutcome.TRANSFERRED
                    }
                }
            }

            val mimeType = item.mimeType?.takeIf { it.isNotBlank() } ?: inferMimeType(targetName)
            val needsCopyDigest = rule.transferMode == TransferMode.MOVE || !hasReliableCopyMetadata ||
                fingerprintCopy || dest.isSafBacked
            val copyDigest = if (needsCopyDigest) {
                MessageDigest.getInstance("SHA-256")
            } else {
                null
            }
            if (stability == null && overwriteExisting && source.isSafBacked && source.requireCurrentItem(item).isPartial) {
                return FileOutcome.SKIPPED
            }
            if (!isPathCurrent(item.relativePath)) return FileOutcome.SKIPPED
            val written = source.openInputStream(item).use { rawInput ->
                val input = if (copyDigest != null) DigestInputStream(rawInput, copyDigest) else rawInput
                fun write() = dest.writeFile(
                    relativeDir = relativeDir,
                    displayName = targetName,
                    mimeType = mimeType,
                    input = input,
                    expectedSize = item.size,
                    overwriteExisting = overwriteExisting,
                    verifyAfterWrite = (rule.transferMode == TransferMode.MOVE)
                )
                if (overwriteExisting && dest.isSafBacked && rule.transferMode == TransferMode.COPY) {
                    val journal = object : OverwriteJournal {
                        override fun record(requestedName: String, backupName: String, documentId: String?) {
                            store.saveOverwriteStage(OverwriteStage(
                                ruleId = rule.id, requestedName = requestedName, sourcePath = sourceDisplayPath,
                                destinationIdentity = dest.canonicalIdentity, relativeDir = relativeDir, targetName = targetName,
                                backupPath = dest.displayPathFor(joinRelative(relativeDir, backupName)),
                                backupName = backupName, backupDocumentId = documentId
                            ))
                        }

                        override fun clear(requestedName: String) = store.finishOverwriteStage(rule.id, requestedName)
                    }
                    dest.withOverwriteJournal(journal, ::write)
                } else write()
            }

            if (item.size >= 0L && written.bytesWritten != item.size) {
                throw IOException(
                    "Byte count mismatch for '${item.name}': expected ${item.size}, wrote ${written.bytesWritten}"
                )
            }

            val copiedDigestBytes = copyDigest?.digest()
            val pendingCopy = rule.transferMode == TransferMode.COPY && dest.isSafBacked &&
                (written.isPartial ?: (dest.findUniqueChild(relativeDir, written.displayName)
                    ?: throw IOException("Could not recheck published copy '${written.displayName}'")).isPartial)

            // For MOVE mode, guarantee the actually published destination file is read back and
            // matches length + SHA-256 BEFORE persisting copied state or deleting source.
            // (SafStorageEndpoint & LocalStorageEndpoint already verify inside writeFile before
            // deleting backup; this fallback covers custom/in-memory endpoints too.)
            if (rule.transferMode == TransferMode.MOVE && !written.contentVerified) {
                val publishedDest = dest.findUniqueChild(relativeDir, written.displayName)
                    ?: throw IOException(
                        "Destination verification failed for '${written.displayName}': published file could not be found"
                    )
                val destReadBack = try {
                    computeSourceSha256(dest, publishedDest).also {
                        if (dest.isSafBacked) dest.requireCurrentItem(publishedDest).requireComplete()
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (se: SecurityException) {
                    throw se
                } catch (e: Exception) {
                    throw IOException(
                        "Destination verification failed for '${written.displayName}': could not read back file (${formatException(e)})",
                        e
                    )
                }
                if (destReadBack.bytesRead != written.bytesWritten ||
                    !destReadBack.digest.contentEquals(copiedDigestBytes!!)
                ) {
                    throw IOException(
                        "Destination verification failed for '${written.displayName}': read-back content mismatch"
                    )
                }
            }

            batchWrittenNames.add(destKey(targetName))
            batchWrittenNames.add(destKey(written.displayName))

            val recordSize = if (pendingCopy) PENDING_COPY_SIZE else written.bytesWritten
            val recordModOrFp = if (hasReliableCopyMetadata && !fingerprintCopy && !pendingCopy) {
                item.lastModified
            } else {
                digestToNegativeFingerprint(copiedDigestBytes!!)
            }

            // Persist destination mapping immediately after verified write so retries (for both
            // MOVE delete-failures and COPY updates) always resolve back to this item's own target.
            val retained = written.retainedBackup
            val retainedDigest = if (retained != null) {
                // A provider can recycle a path-based document ID. Verify both the identity
                // and the bytes before eventually deleting this old version.
                try {
                    java.util.Base64.getEncoder().encodeToString(
                        computeSourceSha256(dest, dest.requireCurrentItem(retained)).digest
                    )
                } catch (_: IOException) {
                    null
                }
            } else null
            val record = CopiedRecordEntity(
                ruleId = rule.id,
                sourceKey = primarySourceKey,
                fileSize = recordSize,
                lastModified = recordModOrFp,
                copiedAt = nowMillis(),
                destName = written.displayName,
                transferMode = rule.transferMode,
                destDir = relativeDir,
                pendingBackupName = retained?.name,
                pendingBackupDocumentId = retained?.nativeRef as? String,
                pendingBackupSha256 = retainedDigest
            )
            commitDestination(written.displayName, record)
            if (pendingCopy) return FileOutcome.WAITING_FOR_DESTINATION

            val publishedClaim = moveClaim(written.displayName)
            if (rule.transferMode == TransferMode.MOVE) {
                if (!store.updateMoveDestination(rule, publishedClaim, publishedClaim)) return FileOutcome.SKIPPED
                if (!isPathCurrent(item.relativePath)) return FileOutcome.SKIPPED
                return completeMoveAfterVerifiedCopy(
                    rule = rule,
                    source = source,
                    item = item,
                    sourceDisplayPath = sourceDisplayPath,
                    writtenDisplayPath = written.displayPath,
                    writtenBytes = written.bytesWritten,
                    expectedDigest = copiedDigestBytes!!,
                    primarySourceKey = primarySourceKey,
                    skipWhenStageUnsupported = false, isPathCurrent = isPathCurrent
                )
            }

            // A new COPY can reuse a vacated name. Its copied record now owns the target.
            if (store.moveDestination(rule.id, directoryKey, publishedClaim.nameKey) != null) {
                store.updateMoveDestination(rule, publishedClaim, null)
            }
            store.saveMoveResult(
                rule = rule,
                sourceFilePath = sourceDisplayPath,
                destinationFilePath = written.displayPath,
                status = MoveStatus.SUCCESS,
                transferMode = rule.transferMode
            )
            FileOutcome.TRANSFERRED
        } catch (ce: CancellationException) {
            throw ce
        } catch (se: SecurityException) {
            throw se
        } catch (changed: RuleChangedException) {
            throw changed
        } catch (e: Exception) {
            store.saveMoveResult(
                rule = rule,
                sourceFilePath = sourceDisplayPath,
                destinationFilePath = intendedDestDisplayPath,
                status = MoveStatus.FAILED,
                error = formatException(e),
                transferMode = rule.transferMode
            )
            FileOutcome.FAILED
        }
    }

    private suspend fun completeMoveAfterVerifiedCopy(
        rule: RuleEntity,
        source: StorageEndpoint,
        item: StorageItem,
        sourceDisplayPath: String,
        writtenDisplayPath: String,
        writtenBytes: Long,
        expectedDigest: ByteArray,
        primarySourceKey: String,
        skipWhenStageUnsupported: Boolean,
        isPathCurrent: suspend (String) -> Boolean
    ): FileOutcome {
        val currentSource = try {
            source.statFile(item)
        } catch (ce: CancellationException) {
            throw ce
        } catch (se: SecurityException) {
            throw se
        } catch (e: Exception) {
            store.saveMoveResult(
                rule = rule,
                sourceFilePath = sourceDisplayPath,
                destinationFilePath = writtenDisplayPath,
                status = MoveStatus.FAILED,
                error = "Copied to destination, but could not verify source before deleting: ${formatException(e)}",
                transferMode = rule.transferMode
            )
            return FileOutcome.FAILED
        }
        val metadataUnchanged = currentSource != null &&
            !currentSource.isDirectory &&
            !currentSource.isPartial &&
            currentSource.size == item.size &&
            currentSource.lastModified == item.lastModified
        if (!metadataUnchanged) {
            store.saveMoveResult(
                rule = rule,
                sourceFilePath = sourceDisplayPath,
                destinationFilePath = writtenDisplayPath,
                status = MoveStatus.FAILED,
                error = "Source file changed during transfer; kept both source and destination to prevent data loss",
                transferMode = rule.transferMode
            )
            return FileOutcome.FAILED
        }

        // Isolate the source file under a hidden sibling name BEFORE final SHA-256
        // verification and deletion so any new file written at the original path after
        // staging can never be deleted.
        if (!isPathCurrent(item.relativePath)) return FileOutcome.SKIPPED
        val stage = MoveSourceStage(rule.id, buildSafeStagedName(DELETE_STAGING_PREFIX, item.name),
            rule.sourcePath, rule.sourceUri, source.canonicalIdentity, primarySourceKey,
            item.relativePath, item.parentDocumentId, writtenDisplayPath,
            stagedDocumentId = if (source.isSafBacked) item.nativeRef as? String else null)
        val retryRecord = store.getCopiedRecord(rule.id, primarySourceKey)

        suspend fun finishRestored() {
            // Only an explicitly restored source may keep the original retry. A process death
            // between unlink and cleanup must never authorize removal of the next occupant.
            if (retryRecord != null) {
                try {
                    store.withCurrentRule(rule) { store.replaceCopiedRecords(rule, emptySet(), retryRecord) }
                } catch (_: RuleChangedException) {
                    // A rule edit must not re-arm the old deletion retry.
                }
            }
            store.finishStage(stage)
        }

        val stageResult = try {
            store.withCurrentRule(rule) {
                if (!isPathCurrent(item.relativePath)) return@withCurrentRule null
                store.beginStage(rule, stage)
                source.stageForSafeDelete(item, stage.requestedName)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (se: SecurityException) {
            throw se
        } catch (changed: RuleChangedException) {
            throw changed
        } catch (e: Exception) {
            DeleteStageResult.Failed(formatException(e), e)
        }

        when (stageResult) {
            null -> return FileOutcome.SKIPPED
            is DeleteStageResult.Failed -> {
                store.saveMoveResult(
                    rule = rule,
                    sourceFilePath = sourceDisplayPath,
                    destinationFilePath = writtenDisplayPath,
                    status = MoveStatus.FAILED,
                    error = "Copied to destination, but could not isolate source before deleting: ${stageResult.reason}",
                    transferMode = rule.transferMode
                )
                return FileOutcome.FAILED
            }

            is DeleteStageResult.Staged -> {
                val stagedItem = stageResult.stagedItem

                if (source.isSafBacked || stagedItem.name != stage.requestedName) {
                    store.saveStage(stage.copy(actualName = stagedItem.name,
                        stagedDocumentId = stagedItem.nativeRef as? String))
                }

                suspend fun restoreSource(): StagedRestoreResult = try {
                    source.restoreStagedDeleteWithLocation(stagedItem, item).also {
                        if (it.restored) finishRestored()
                    }
                } catch (_: Exception) {
                    StagedRestoreResult(false, null)
                }

                fun recoveryDetail(result: StagedRestoreResult): String = when {
                    result.restored -> ""
                    result.preservedLocation != null -> "; source recovery location: '${result.preservedLocation}'"
                    else -> "; source location could not be verified; last known location: '${result.lastKnownLocation ?: source.displayPathFor(stagedItem.relativePath)}'"
                }

                suspend fun restoreAfterPermissionError(error: SecurityException): SecurityException {
                    val result = restoreSource()
                    return if (result.restored) error else SecurityException(
                        "${formatSecurityError(error)}; failed to restore '${item.name}'${recoveryDetail(result)}",
                        error
                    )
                }
                val stagedHashResult = try {
                    computeSourceSha256(source, stagedItem)
                } catch (ce: CancellationException) {
                    restoreSource()
                    throw ce
                } catch (se: SecurityException) {
                    throw restoreAfterPermissionError(se)
                } catch (_: FileNotFoundException) {
                    null
                } catch (e: Exception) {
                    val detail = "Copied to destination, but could not verify source content before deleting: ${formatException(e)}" +
                        recoveryDetail(restoreSource())
                    store.saveMoveResult(
                        rule = rule,
                        sourceFilePath = sourceDisplayPath,
                        destinationFilePath = writtenDisplayPath,
                        status = MoveStatus.FAILED,
                        error = detail,
                        transferMode = rule.transferMode
                    )
                    return FileOutcome.FAILED
                }

                val stagedUnchanged = stagedHashResult != null &&
                    stagedHashResult.bytesRead == writtenBytes &&
                    stagedHashResult.digest.contentEquals(expectedDigest)
                if (!stagedUnchanged) {
                    val detail = "Source file changed during transfer; destination holds the earlier copy" +
                        recoveryDetail(restoreSource())
                    store.saveMoveResult(
                        rule = rule,
                        sourceFilePath = sourceDisplayPath,
                        destinationFilePath = writtenDisplayPath,
                        status = MoveStatus.FAILED,
                        error = detail,
                        transferMode = rule.transferMode
                    )
                    return FileOutcome.FAILED
                }

                val deleteOutcome = try {
                    store.withCurrentRule(rule) {
                        source.deleteStagedIfUnchanged(
                            stagedItem = stagedItem,
                            originalItem = item,
                            expectedSize = writtenBytes,
                            expectedSha256 = expectedDigest
                        )
                    }
                } catch (changed: RuleChangedException) {
                    restoreSource()
                    throw changed
                } catch (ce: CancellationException) {
                    // The provider may have completed the unlink. Recover the logged stage, never
                    // re-arm the retry using only the original filename.
                    throw ce
                } catch (se: SecurityException) {
                    throw restoreAfterPermissionError(se)
                } catch (e: Exception) {
                    val detail = "Copied to destination, but failed to delete source: ${formatException(e)}" +
                        recoveryDetail(restoreSource())
                    store.saveMoveResult(
                        rule = rule,
                        sourceFilePath = sourceDisplayPath,
                        destinationFilePath = writtenDisplayPath,
                        status = MoveStatus.FAILED,
                        error = detail,
                        transferMode = rule.transferMode
                    )
                    return FileOutcome.FAILED
                }

                when (deleteOutcome) {
                    SafeDeleteResult.Deleted -> {
                        store.finishStage(stage)
                        store.saveMoveResult(
                            rule = rule,
                            sourceFilePath = sourceDisplayPath,
                            destinationFilePath = writtenDisplayPath,
                            status = MoveStatus.SUCCESS,
                            transferMode = rule.transferMode
                        )
                        return FileOutcome.TRANSFERRED
                    }
                    is SafeDeleteResult.ModifiedOrBusy -> {
                        if (deleteOutcome.restored) finishRestored()
                        val detail = when {
                            deleteOutcome.restored ->
                                "Source file changed or was open in another app during transfer; kept both source and destination to prevent data loss"
                            deleteOutcome.preservedDisplayPath != null ->
                                "Source file changed or was open in another app during transfer; kept modified source at '${deleteOutcome.preservedDisplayPath}' and destination to prevent data loss"
                            deleteOutcome.lastKnownLocation != null ->
                                "Source changed or was busy; current recovery location could not be verified; last known location: '${deleteOutcome.lastKnownLocation}'"
                            else ->
                                "Source file changed right before deletion and rescue failed; modified source could not be saved (destination still holds earlier copy)"
                        }
                        store.saveMoveResult(
                            rule = rule,
                            sourceFilePath = sourceDisplayPath,
                            destinationFilePath = writtenDisplayPath,
                            status = MoveStatus.FAILED,
                            error = detail,
                            transferMode = rule.transferMode
                        )
                        return FileOutcome.FAILED
                    }
                    is SafeDeleteResult.Failed -> {
                        if (deleteOutcome.restored) finishRestored()
                        val detail = when {
                            deleteOutcome.restored -> "Copied to destination, but failed to delete source"
                            deleteOutcome.preservedDisplayPath != null ->
                                "Copied to destination, but failed to delete staged source '${deleteOutcome.preservedDisplayPath}'"
                            deleteOutcome.lastKnownLocation != null ->
                                "Copied to destination, but source location could not be verified; last known location: '${deleteOutcome.lastKnownLocation}'"
                            else -> "Copied to destination, but source location could not be verified"
                        }
                        store.saveMoveResult(
                            rule = rule,
                            sourceFilePath = sourceDisplayPath,
                            destinationFilePath = writtenDisplayPath,
                            status = MoveStatus.FAILED,
                            error = detail,
                            transferMode = rule.transferMode
                        )
                        return FileOutcome.FAILED
                    }
                }
            }

            DeleteStageResult.Unsupported -> {
                if (source.isSafBacked) {
                    finishRestored()
                    if (skipWhenStageUnsupported) {
                        return FileOutcome.SKIPPED
                    }
                    store.saveMoveResult(
                        rule = rule,
                        sourceFilePath = sourceDisplayPath,
                        destinationFilePath = writtenDisplayPath,
                        status = MoveStatus.FAILED,
                        error = "Copied to destination, but kept source because SAF provider does not support safe staged deletion",
                        transferMode = rule.transferMode
                    )
                    return FileOutcome.FAILED
                }

                val currentHashResult = try {
                    computeSourceSha256(source, currentSource!!)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (se: SecurityException) {
                    throw se
                } catch (_: FileNotFoundException) {
                    null
                } catch (e: Exception) {
                    store.saveMoveResult(
                        rule = rule,
                        sourceFilePath = sourceDisplayPath,
                        destinationFilePath = writtenDisplayPath,
                        status = MoveStatus.FAILED,
                        error = "Copied to destination, but could not verify source content before deleting: ${formatException(e)}",
                        transferMode = rule.transferMode
                    )
                    return FileOutcome.FAILED
                }
                val contentUnchanged = currentHashResult != null &&
                    currentHashResult.bytesRead == writtenBytes &&
                    currentHashResult.digest.contentEquals(expectedDigest)
                if (!contentUnchanged) {
                    store.saveMoveResult(
                        rule = rule,
                        sourceFilePath = sourceDisplayPath,
                        destinationFilePath = writtenDisplayPath,
                        status = MoveStatus.FAILED,
                        error = "Source file changed during transfer; kept both source and destination to prevent data loss",
                        transferMode = rule.transferMode
                    )
                    return FileOutcome.FAILED
                }

                val deleted = try {
                    store.withCurrentRule(rule) { source.deleteFile(item) }
                } catch (changed: RuleChangedException) {
                    store.finishStage(stage)
                    throw changed
                } catch (ce: CancellationException) {
                    throw ce
                } catch (se: SecurityException) {
                    throw se
                } catch (e: Exception) {
                    store.saveMoveResult(
                        rule = rule,
                        sourceFilePath = sourceDisplayPath,
                        destinationFilePath = writtenDisplayPath,
                        status = MoveStatus.FAILED,
                        error = "Copied to destination, but failed to delete source: ${formatException(e)}",
                        transferMode = rule.transferMode
                    )
                    return FileOutcome.FAILED
                }
                if (!deleted) {
                    finishRestored()
                    store.saveMoveResult(
                        rule = rule,
                        sourceFilePath = sourceDisplayPath,
                        destinationFilePath = writtenDisplayPath,
                        status = MoveStatus.FAILED,
                        error = "Copied to destination, but failed to delete source",
                        transferMode = rule.transferMode
                    )
                    return FileOutcome.FAILED
                }

                store.finishStage(stage)
                store.saveMoveResult(
                    rule = rule,
                    sourceFilePath = sourceDisplayPath,
                    destinationFilePath = writtenDisplayPath,
                    status = MoveStatus.SUCCESS,
                    transferMode = rule.transferMode
                )
                return FileOutcome.TRANSFERRED
            }
        }
    }

    private suspend fun recordRuleLevelError(
        rule: RuleEntity,
        sourceLabel: String,
        destLabel: String,
        errorMessage: String
    ) {
        val latest = store.getLatestLogForRule(rule.id)
        if (latest != null &&
            latest.status == MoveStatus.FAILED &&
            latest.errorMessage == errorMessage
        ) {
            return
        }
        store.saveMoveResult(
            rule = rule,
            sourceFilePath = sourceLabel,
            destinationFilePath = destLabel,
            status = MoveStatus.FAILED,
            error = errorMessage,
            transferMode = rule.transferMode
        )
    }

    private fun joinRelative(relativeDir: String, name: String): String {
        return if (relativeDir.isEmpty()) name else "$relativeDir/$name"
    }

    private data class SourceHashResult(
        val bytesRead: Long,
        val digest: ByteArray
    )

    private fun computeSourceSha256(
        source: StorageEndpoint,
        item: StorageItem
    ): SourceHashResult {
        item.requireComplete()
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var totalBytes = 0L
        source.openInputStream(item).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) {
                    digest.update(buffer, 0, read)
                    totalBytes += read
                }
            }
        }
        return SourceHashResult(bytesRead = totalBytes, digest = digest.digest())
    }

    private fun confirmedRecord(record: CopiedRecordEntity, hash: SourceHashResult) = record.copy(
        fileSize = hash.bytesRead, lastModified = digestToNegativeFingerprint(hash.digest),
        pendingBackupName = null, pendingBackupDocumentId = null, pendingBackupSha256 = null
    )

    private suspend fun confirmedPublication(
        rule: RuleEntity, dest: StorageEndpoint, dir: String, target: StorageItem,
        record: CopiedRecordEntity, legacySource: (() -> SourceHashResult)? = null
    ): SourceHashResult? {
        if (target.isPartial) return null
        val backup = verifiedRetainedBackup(dest, dir, record)
        val hash = computeSourceSha256(dest, target)
        if (dest.requireCurrentItem(target).isPartial) return null
        val matchesExpected = if (record.lastModified < 0) {
            digestToNegativeFingerprint(hash.digest) == record.lastModified
        } else {
            legacySource?.invoke()?.digest?.contentEquals(hash.digest) == true
        }
        if (!matchesExpected) {
            throw IOException("Destination '${target.name}' differs from the pending copy; keep the source and move the conflicting destination aside before retrying")
        }
        store.withCurrentRule(rule) {
            if (backup != null) {
                val live = dest.findUniqueChild(dir, backup.name)
                if (live != null && (live.nativeRef != backup.nativeRef || live.isPartial ||
                        live.size != backup.size || live.lastModified != backup.lastModified ||
                        !dest.deleteFile(live))) {
                    throw IOException("Could not retire verified backup '${dest.displayPathFor(backup.relativePath)}'")
                }
            }
            store.replaceCopiedRecords(rule, emptySet(), confirmedRecord(record, hash), confirmedPending = record)
        }
        return hash
    }

    private fun verifiedRetainedBackup(dest: StorageEndpoint, dir: String, record: CopiedRecordEntity): StorageItem? {
        val name = record.pendingBackupName ?: return null
        val location = dest.displayPathFor(joinRelative(dir, name))
        if (!name.startsWith(BACKUP_FILE_PREFIX) || !isSafeEntryName(name)) {
            throw IOException("Invalid backup name in pending copy")
        }
        val backup = dest.findUniqueChild(dir, name) ?: return null
        if (backup.nativeRef != record.pendingBackupDocumentId || backup.isDirectory || backup.isPartial ||
            record.pendingBackupSha256 == null ||
            java.util.Base64.getEncoder().encodeToString(computeSourceSha256(dest, backup).digest) != record.pendingBackupSha256) {
            throw IOException("Backup '$location' changed or could not be verified; move it aside before retrying")
        }
        return backup
    }

    private fun digestToNegativeFingerprint(digest: ByteArray): Long {
        var acc = 0L
        val count = minOf(8, digest.size)
        for (i in 0 until count) {
            acc = (acc shl 8) or (digest[i].toLong() and 0xFFL)
        }
        // Force bit 63 = 1 so fingerprint is always strictly negative (< 0L) and never collides
        // with real epoch lastModified values (> 0L) or missing timestamps (0L).
        return acc or Long.MIN_VALUE
    }

    private fun canonicalPathOrAbsolute(file: File): String {
        return try {
            file.canonicalPath
        } catch (_: IOException) {
            file.absolutePath
        }
    }

    private fun isSymbolicLinkSafe(file: File): Boolean {
        return try {
            Files.isSymbolicLink(file.toPath())
        } catch (_: Exception) {
            false
        }
    }

    private fun formatSecurityError(se: SecurityException): String {
        return se.message?.takeIf { it.isNotBlank() } ?: "Storage access permission denied"
    }

    private fun formatException(e: Exception): String {
        return e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName
    }

    companion object {
        const val MAX_DEPTH = 32
        const val DEFAULT_MIME_TYPE = "application/octet-stream"
        const val ERROR_DEST_IS_DIRECTORY = "Destination path is a directory"
        const val ERROR_LOCAL_STORAGE_PERMISSION_REQUIRED =
            "Storage permission required for local folder access"

        private val COMMON_MIME_TYPES = mapOf(
            "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg",
            "png" to "image/png",
            "gif" to "image/gif",
            "webp" to "image/webp",
            "heic" to "image/heic",
            "heif" to "image/heif",
            "bmp" to "image/bmp",
            "mp4" to "video/mp4",
            "mov" to "video/quicktime",
            "avi" to "video/x-msvideo",
            "mkv" to "video/x-matroska",
            "webm" to "video/webm",
            "mp3" to "audio/mpeg",
            "wav" to "audio/wav",
            "m4a" to "audio/mp4",
            "pdf" to "application/pdf",
            "txt" to "text/plain",
            "json" to "application/json",
            "xml" to "application/xml",
            "zip" to "application/zip",
            "doc" to "application/msword",
            "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        )

        // Legacy keys are relative paths and cannot start with '/'. A length field separates
        // the path from the opaque document ID even when either contains the old "#id=" marker.
        private const val UNVERIFIED_CLAIM_SIZE = Long.MIN_VALUE
        // Such a COPY owns its published name; it only counts as successful after read-back.
        private const val PENDING_COPY_SIZE = -2L
        private const val SAF_KEY_PREFIX = "/saf2/"

        internal fun encodeSafSourceKey(relativePath: String, docId: String): String =
            "$SAF_KEY_PREFIX${relativePath.length}:$relativePath$docId"

        private fun encodedSafPath(key: String): String? {
            if (!key.startsWith(SAF_KEY_PREFIX)) return null
            val delimiter = key.indexOf(':', SAF_KEY_PREFIX.length)
            if (delimiter < 0) return null
            val length = key.substring(SAF_KEY_PREFIX.length, delimiter).toIntOrNull() ?: return null
            if (length <= 0 || length > key.length - delimiter - 1) return null
            return key.substring(delimiter + 1, delimiter + 1 + length)
        }

        private fun matchesLegacySafPath(record: CopiedRecordEntity, relativePath: String): Boolean {
            // v3-v5 qualified records have a destination name. Earlier indistinguishable
            // qualified/path-only records must be copied again rather than hiding another file.
            if (record.destName == null) return false
            val marker = "#id="
            val key = record.sourceKey
            var split = key.indexOf(marker)
            var possiblePath: String? = null
            while (split >= 0) {
                val path = key.substring(0, split)
                if (record.destDir == null || path.substringBeforeLast('/', "") == record.destDir) {
                    if (possiblePath != null) return false
                    possiblePath = path
                }
                split = key.indexOf(marker, split + marker.length)
            }
            return possiblePath == relativePath
        }

        internal fun extractRecordDir(rec: CopiedRecordEntity, sourceIsSaf: Boolean): String {
            rec.destDir?.let { savedDir ->
                return savedDir.trim('/')
            }
            val rawRel = if (sourceIsSaf) {
                encodedSafPath(rec.sourceKey) ?: stripSafDocIdSuffix(rec.sourceKey)
            } else {
                rec.sourceKey
            }
            val slash = rawRel.lastIndexOf('/')
            return if (slash < 0) "" else rawRel.substring(0, slash)
        }

        internal fun stripSafDocIdSuffix(sourceKey: String): String {
            val marker = "#id="
            val firstIdx = sourceKey.indexOf(marker)
            if (firstIdx < 0) return sourceKey
            val lastIdx = sourceKey.lastIndexOf(marker)
            if (firstIdx == lastIdx) return sourceKey.substring(0, firstIdx)

            // Multiple "#id=" occurrences (e.g., folder "album#id=1/same.txt#id=vdoc-Z" or
            // path-based docId "album#id=1/same.txt#id=primary:album#id=1/same.txt").
            // Prefer a split whose right side (the docId) ends with "/<fileName>" or ":<fileName>",
            // otherwise fall back to the last "#id=" so directory names containing "#id=" are intact.
            var idx = firstIdx
            var matchedSplit: Int? = null
            while (idx >= 0) {
                val left = sourceKey.substring(0, idx)
                val right = sourceKey.substring(idx + marker.length)
                val leftSlash = left.lastIndexOf('/')
                val fileName = if (leftSlash < 0) left else left.substring(leftSlash + 1)
                if (fileName.isNotEmpty() &&
                    (right == fileName || right.endsWith("/$fileName") || right.endsWith(":$fileName"))
                ) {
                    matchedSplit = idx
                }
                idx = sourceKey.indexOf(marker, idx + marker.length)
            }
            return sourceKey.substring(0, matchedSplit ?: lastIdx)
        }

        internal fun isSafeEntryName(name: String): Boolean {
            if (name.isBlank()) return false
            if (name == "." || name == "..") return false
            if (name.contains('/') || name.contains('\\') || name.contains('\u0000')) return false
            return true
        }

        internal fun inferMimeType(fileName: String): String {
            val dotIndex = fileName.lastIndexOf('.')
            if (dotIndex <= 0 || dotIndex >= fileName.lastIndex) {
                return DEFAULT_MIME_TYPE
            }
            val extension = fileName.substring(dotIndex + 1).lowercase(Locale.US)
            COMMON_MIME_TYPES[extension]?.let { return it }
            val androidMime = try {
                MimeTypeMap.getSingleton()?.getMimeTypeFromExtension(extension)
            } catch (_: Exception) {
                null
            }
            return androidMime?.takeIf { it.isNotBlank() } ?: DEFAULT_MIME_TYPE
        }
    }
}
