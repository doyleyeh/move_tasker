package com.example.movetasker.util

import com.example.movetasker.data.entity.MoveSourceStage
import com.example.movetasker.storage.DELETE_STAGING_PREFIX
import com.example.movetasker.storage.ConflictNameGenerator
import com.example.movetasker.storage.StorageEndpoint
import com.example.movetasker.storage.StorageItem
import com.example.movetasker.storage.joinRelativePath
import com.example.movetasker.storage.parentRelativePath
import java.io.IOException

/** Only restore journalled renames. The private filename prefix alone is never proof of ownership. */
internal fun restoreInterruptedStage(stage: MoveSourceStage, source: StorageEndpoint): String? {
    require(source.canonicalIdentity == stage.sourceIdentity)
    if (!source.exists()) throw IOException("Source folder is unavailable during move recovery")
    val parent = parentRelativePath(stage.originalRelativePath)
    val originalName = stage.originalRelativePath.substringAfterLast('/')
    val siblings = if (stage.parentDocumentId == null) {
        source.listChildren(parent)
    } else {
        // Different SAF directories may have identical display paths.
        source.listChildren(StorageItem(parent.substringAfterLast('/'), parent, true, 0, 0, null, stage.parentDocumentId))
    }
    val token = stage.requestedName.substringAfter(DELETE_STAGING_PREFIX).substringBefore('_')
    val matches = siblings.filter { item ->
        if (item.isDirectory) return@filter false
        val knownId = stage.stagedDocumentId != null && stage.stagedDocumentId == item.nativeRef
        if (stage.actualName != null && stage.stagedDocumentId != null) {
            knownId && item.name == stage.actualName
        } else {
            item.name == stage.requestedName || (knownId && token.length == 24 && item.name.contains(token))
        }
    }
    if (matches.isEmpty()) {
        // An opaque provider can change both the requested name and the document ID. Ambiguous
        // evidence is retained for manual recovery instead of renaming a lookalike sibling.
        val possible = siblings.any { item ->
            (token.length == 24 && item.name.contains(token)) ||
                (item.nativeRef == stage.stagedDocumentId && item.name != originalName)
        }
        val originalStillPresent = siblings.any { !it.isDirectory && it.name == originalName &&
            it.nativeRef == stage.stagedDocumentId }
        // A provider can finish renaming before the process stores its returned name and ID.
        // In that interval, an empty lookup for the requested name cannot prove an unlink.
        val uncertainSafRename = source.isSafBacked && stage.actualName == null && !originalStillPresent
        if (possible || uncertainSafRename) throw IOException(
            "Cannot identify staged source safely for '${stage.originalRelativePath}' (requested '${stage.requestedName}'); check the source folder"
        )
        return null // The process stopped before rename or after unlink.
    }
    val staged = matches.singleOrNull() ?: throw IOException("Ambiguous staged source: ${stage.requestedName}")
    // A replacement may already occupy the original name. Never overwrite it to recover the interrupted file.
    val names = siblings.mapTo(hashSetOf()) { source.collisionKey(it.name, parent) }
    val name = ConflictNameGenerator.nextAvailableName(originalName, { source.collisionKey(it, parent) in names })
    val target = staged.copy(name = name, relativePath = joinRelativePath(parent, name), parentDocumentId = stage.parentDocumentId)
    val result = source.restoreStagedDeleteWithLocation(staged, target)
    if (!result.restored) throw IOException("Could not restore staged source at ${result.preservedLocation ?: result.lastKnownLocation ?: staged.relativePath}")
    return result.preservedLocation ?: source.displayPathFor(target.relativePath)
}
