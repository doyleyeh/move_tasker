package com.example.movetasker.util

import android.webkit.MimeTypeMap
import com.example.movetasker.data.entity.ConflictPolicy
import com.example.movetasker.data.entity.CopiedRecordEntity
import com.example.movetasker.data.entity.MoveLogEntity
import com.example.movetasker.data.entity.MoveStatus
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.data.entity.TransferMode
import com.example.movetasker.storage.ConflictNameGenerator
import com.example.movetasker.storage.DeleteStageResult
import com.example.movetasker.storage.EndpointResolver
import com.example.movetasker.storage.SafStorageEndpoint
import com.example.movetasker.storage.SafeDeleteResult
import com.example.movetasker.storage.StagedRestoreResult
import com.example.movetasker.storage.StorageEndpoint
import com.example.movetasker.storage.StorageItem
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

interface RuleExecutionStore {
    suspend fun ruleFoldersAreCurrent(rule: RuleEntity): Boolean = true

    suspend fun getCopiedRecord(
        ruleId: Long,
        sourceKey: String
    ): CopiedRecordEntity? = null

    suspend fun getCopiedRecordsForRule(ruleId: Long): List<CopiedRecordEntity> = emptyList()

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
        record: CopiedRecordEntity?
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
    val deferredForWifi: Boolean = false
)

class RuleExecutor(
    private val store: RuleExecutionStore,
    private val endpointFactory: (RuleEntity) -> Pair<StorageEndpoint, StorageEndpoint>,
    private val isUnmeteredNetwork: () -> Boolean,
    private val hasLocalStoragePermission: () -> Boolean = { true },
    private val nowMillis: () -> Long = System::currentTimeMillis
) {

    private enum class FileOutcome {
        TRANSFERRED,
        SKIPPED,
        FAILED
    }

    private class RootReadFailure(message: String) : Exception(message)

    private val ruleMutexes = ConcurrentHashMap<Long, Mutex>()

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

    private suspend fun executeRuleLocked(
        rule: RuleEntity,
        respectWifiOnly: Boolean
    ): RuleRunResult {
        coroutineContext.ensureActive()
        if (!store.ruleFoldersAreCurrent(rule)) {
            return RuleRunResult(0, 0, 0, error = "Rule folders changed or the rule was deleted.")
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
        if (respectWifiOnly && rule.wifiOnly && uriInvolvesSaf && !isUnmeteredNetwork()) {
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

        val involvesSaf = source.isSafBacked || dest.isSafBacked
        if (respectWifiOnly && rule.wifiOnly && involvesSaf && !isUnmeteredNetwork()) {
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
        val records = store.getCopiedRecordsForRule(rule.id)
        for (rec in records) {
            val destName = rec.destName?.takeIf { isSafeEntryName(it) } ?: continue
            val dir = extractRecordDir(rec, sourceIsSaf = source.isSafBacked)
            val dirKey = dest.collisionKey(dir, "")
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
        var skipped = 0
        var failed = 0

        suspend fun processDirectory(
            relativeDir: String,
            sourceDirItem: StorageItem? = null,
            inDuplicateDir: Boolean = false,
            depth: Int = 0
        ) {
            coroutineContext.ensureActive()

            val children = try {
                if (sourceDirItem != null) {
                    source.listChildren(sourceDirItem)
                } else {
                    source.listChildren(relativeDir)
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
                            claimedDestOwners = claimedDestOwners
                        )
                    ) {
                        FileOutcome.TRANSFERRED -> transferred++
                        FileOutcome.SKIPPED -> skipped++
                        FileOutcome.FAILED -> failed++
                    }
                }
            }
        }

        return try {
            processDirectory(relativeDir = "", sourceDirItem = null, inDuplicateDir = false, depth = 0)
            RuleRunResult(transferred = transferred, skipped = skipped, failed = failed)
        } catch (ce: CancellationException) {
            throw ce
        } catch (se: SecurityException) {
            val errorMsg = formatSecurityError(se)
            recordRuleLevelError(rule, source.displayLabel, dest.displayLabel, errorMsg)
            RuleRunResult(
                transferred = transferred,
                skipped = skipped,
                failed = failed,
                error = errorMsg
            )
        } catch (rootFailure: RootReadFailure) {
            val errorMsg = rootFailure.message ?: "Failed to read source folder"
            recordRuleLevelError(rule, source.displayLabel, dest.displayLabel, errorMsg)
            RuleRunResult(
                transferred = transferred,
                skipped = skipped,
                failed = failed,
                error = errorMsg
            )
        }
    }

    private suspend fun processFile(
        rule: RuleEntity,
        source: StorageEndpoint,
        dest: StorageEndpoint,
        item: StorageItem,
        relativeDir: String,
        hasDuplicateName: Boolean = false,
        batchWrittenNames: MutableSet<String> = HashSet(),
        claimedDestOwners: MutableMap<String, MutableSet<String>> = HashMap()
    ): FileOutcome {
        val sourceDisplayPath = source.displayPathFor(item.relativePath)
        var intendedDestDisplayPath = dest.displayPathFor(joinRelative(relativeDir, item.name))

        return try {
            val primarySourceKey = if (source.isSafBacked) {
                encodeSafSourceKey(item.relativePath, item.nativeRef.toString())
            } else {
                item.relativePath
            }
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
            val rememberedDestName = persistedRecord?.destName?.takeIf { isSafeEntryName(it) }
            // In RENAME mode, always base fresh version names on the original filename (item.name)
            // so repeated updates produce "doc (1).txt", "doc (2).txt" instead of "doc (1) (1).txt".
            val desiredName = if (rule.conflictPolicy == ConflictPolicy.RENAME) {
                item.name
            } else {
                rememberedDestName ?: item.name
            }
            val hasReliableCopyMetadata = item.size >= 0L && item.lastModified > 0L

            var precomputedSourceHash: SourceHashResult? = null
            val currentFingerprintOrMtime: Long
            val currentRecordSize: Long
            if (hasReliableCopyMetadata) {
                currentRecordSize = item.size
                currentFingerprintOrMtime = item.lastModified
            } else {
                val hash = computeSourceSha256(source, item)
                precomputedSourceHash = hash
                currentRecordSize = hash.bytesRead
                currentFingerprintOrMtime = digestToNegativeFingerprint(hash.digest)
            }

            val matchesPersistedRecord = if (persistedRecord != null) {
                persistedRecord.fileSize == currentRecordSize && persistedRecord.lastModified == currentFingerprintOrMtime
            } else {
                store.hasCopiedRecord(rule.id, primarySourceKey, currentRecordSize, currentFingerprintOrMtime)
            }

            fun destKey(name: String): String = dest.collisionKey(name, relativeDir)

            fun isClaimedByOtherSource(candidate: String): Boolean =
                claimedDestOwners[destKey(candidate)].orEmpty().any { it != ownerKey && it != primarySourceKey }

            // The record change commits only after the destination write succeeds. Reusing a
            // vacated filename invalidates every old claim on that same destination.
            suspend fun commitDestination(actualName: String, record: CopiedRecordEntity?) {
                val actualKey = destKey(actualName)
                val previousOwners = claimedDestOwners[actualKey].orEmpty()
                val retired = (previousOwners + ownerKey + primarySourceKey).toMutableSet()
                if (record != null) retired.remove(record.sourceKey)
                store.replaceCopiedRecords(rule, retired, record)
                if (rememberedDestName != null) {
                    claimedDestOwners[destKey(rememberedDestName)]?.remove(ownerKey)
                }
                claimedDestOwners[actualKey] = mutableSetOf(primarySourceKey)
            }

            fun verifiedSourceAt(name: String): Pair<StorageItem, SourceHashResult>? {
                val target = dest.findUniqueChild(relativeDir, name)?.takeUnless { it.isDirectory } ?: return null
                val sourceHash = precomputedSourceHash ?: computeSourceSha256(source, item).also { precomputedSourceHash = it }
                val destHash = computeSourceSha256(dest, target)
                if (destHash.bytesRead != sourceHash.bytesRead || !destHash.digest.contentEquals(sourceHash.digest)) return null
                return target to sourceHash
            }

            if (rule.transferMode == TransferMode.COPY && matchesPersistedRecord && persistedRecord == null) {
                // A metadata-only store can confirm this encoded source key without knowing
                // which name its previous copy received. Do not claim another sibling's name.
                return FileOutcome.SKIPPED
            }

            val reservedName = rememberedDestName ?: item.name
            val uncontested = !isClaimedByOtherSource(reservedName)
            if (rule.transferMode == TransferMode.COPY && matchesPersistedRecord && uncontested) {
                if (persistedRecord != null && ownerKey == oldPathKey) {
                    // v2 stored only the relative path: another document can now occupy it
                    // with identical metadata. Bind the new ID only after proving the bytes.
                    val verifiedTarget = verifiedSourceAt(reservedName)?.first
                    if (verifiedTarget != null) {
                        val upgraded = persistedRecord.copy(sourceKey = primarySourceKey,
                            destName = verifiedTarget.name, destDir = relativeDir)
                        commitDestination(verifiedTarget.name, upgraded)
                        batchWrittenNames.add(destKey(verifiedTarget.name))
                        return FileOutcome.SKIPPED
                    }
                } else {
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
                val verified = verifiedSourceAt(rememberedDestName)
                if (verified != null) {
                    val (target, sourceHash) = verified
                    batchWrittenNames.add(destKey(target.name))
                    return completeMoveAfterVerifiedCopy(
                        rule = rule, source = source, item = item, sourceDisplayPath = sourceDisplayPath,
                        writtenDisplayPath = dest.displayPathFor(target.relativePath),
                        writtenBytes = sourceHash.bytesRead, expectedDigest = sourceHash.digest,
                        primarySourceKey = ownerKey, skipWhenStageUnsupported = true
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

            if (rule.transferMode == TransferMode.MOVE &&
                !overwriteExisting &&
                source.localRootDir != null &&
                dest.localRootDir != null
            ) {
                val sourceFile = item.nativeRef as? File
                if (sourceFile != null) {
                    val fastMoved = dest.tryFastLocalMove(sourceFile, relativeDir, targetName)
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
            val needsCopyDigest = rule.transferMode == TransferMode.MOVE || !hasReliableCopyMetadata
            val copyDigest = if (needsCopyDigest) {
                MessageDigest.getInstance("SHA-256")
            } else {
                null
            }
            val written = source.openInputStream(item).use { rawInput ->
                val input = if (copyDigest != null) DigestInputStream(rawInput, copyDigest) else rawInput
                dest.writeFile(
                    relativeDir = relativeDir,
                    displayName = targetName,
                    mimeType = mimeType,
                    input = input,
                    expectedSize = item.size,
                    overwriteExisting = overwriteExisting,
                    verifyAfterWrite = (rule.transferMode == TransferMode.MOVE)
                )
            }

            if (item.size >= 0L && written.bytesWritten != item.size) {
                throw IOException(
                    "Byte count mismatch for '${item.name}': expected ${item.size}, wrote ${written.bytesWritten}"
                )
            }

            val copiedDigestBytes = copyDigest?.digest()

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
                    computeSourceSha256(dest, publishedDest)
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

            val recordSize = if (hasReliableCopyMetadata) item.size else written.bytesWritten
            val recordModOrFp = if (hasReliableCopyMetadata) {
                item.lastModified
            } else {
                digestToNegativeFingerprint(copiedDigestBytes!!)
            }

            // Persist destination mapping immediately after verified write so retries (for both
            // MOVE delete-failures and COPY updates) always resolve back to this item's own target.
            val record = CopiedRecordEntity(
                ruleId = rule.id,
                sourceKey = primarySourceKey,
                fileSize = recordSize,
                lastModified = recordModOrFp,
                copiedAt = nowMillis(),
                destName = written.displayName,
                transferMode = rule.transferMode,
                destDir = relativeDir
            )
            commitDestination(written.displayName, record)

            if (rule.transferMode == TransferMode.MOVE) {
                return completeMoveAfterVerifiedCopy(
                    rule = rule,
                    source = source,
                    item = item,
                    sourceDisplayPath = sourceDisplayPath,
                    writtenDisplayPath = written.displayPath,
                    writtenBytes = written.bytesWritten,
                    expectedDigest = copiedDigestBytes!!,
                    primarySourceKey = primarySourceKey,
                    skipWhenStageUnsupported = false
                )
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
        skipWhenStageUnsupported: Boolean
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
        val stageResult = try {
            source.stageForSafeDelete(item)
        } catch (ce: CancellationException) {
            throw ce
        } catch (se: SecurityException) {
            throw se
        } catch (e: Exception) {
            DeleteStageResult.Failed(formatException(e), e)
        }

        when (stageResult) {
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

                fun restoreSource(): StagedRestoreResult = try {
                    source.restoreStagedDeleteWithLocation(stagedItem, item)
                } catch (_: Exception) {
                    StagedRestoreResult(false, null)
                }

                fun recoveryDetail(result: StagedRestoreResult): String = when {
                    result.restored -> ""
                    result.preservedLocation != null -> "; source recovery location: '${result.preservedLocation}'"
                    else -> "; source location could not be verified; last known location: '${result.lastKnownLocation ?: source.displayPathFor(stagedItem.relativePath)}'"
                }

                fun restoreAfterPermissionError(error: SecurityException): SecurityException {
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
                    source.deleteStagedIfUnchanged(
                        stagedItem = stagedItem,
                        originalItem = item,
                        expectedSize = writtenBytes,
                        expectedSha256 = expectedDigest
                    )
                } catch (ce: CancellationException) {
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
                        store.replaceCopiedRecords(rule, setOf(primarySourceKey), null)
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
                    source.deleteFile(item)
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

                store.replaceCopiedRecords(rule, setOf(primarySourceKey), null)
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
