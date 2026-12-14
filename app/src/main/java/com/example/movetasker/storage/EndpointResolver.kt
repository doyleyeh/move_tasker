package com.example.movetasker.storage

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.util.PermissionHelper
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale

object EndpointResolver {

    const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
    const val PRIMARY_STORAGE_ROOT = "/storage/emulated/0"

    private data class ParsedSafTreeUri(
        val authority: String,
        val treeDocId: String
    )

    private sealed interface NormalizedLocation {
        data class Local(val path: String) : NormalizedLocation
        data class Saf(val authority: String, val docId: String) : NormalizedLocation
    }

    fun resolveSource(context: Context, rule: RuleEntity): StorageEndpoint {
        return resolveEndpoint(context, rule.sourcePath, rule.sourceUri)
    }

    fun resolveDestination(context: Context, rule: RuleEntity): StorageEndpoint {
        return resolveEndpoint(context, rule.destinationPath, rule.destinationUri)
    }

    fun formatSafDisplayName(context: Context, treeUri: Uri): String {
        val docId = DocumentsContract.getTreeDocumentId(treeUri)
        val authority = treeUri.authority.orEmpty()

        if (isPrimaryExternalStorage(authority, docId)) {
            return primaryDocIdToLocalPath(docId)
        }

        val colonIndex = docId.indexOf(':')
        if (colonIndex >= 0) {
            val root = docId.substring(0, colonIndex)
            val subPath = docId.substring(colonIndex + 1).trim('/')
            if (root.isNotBlank() && subPath.isNotEmpty()) {
                return "$root/$subPath"
            }
            val queriedName = queryTreeDisplayName(context, treeUri, docId)
            return when {
                root.isNotBlank() && !queriedName.isNullOrBlank() && !queriedName.equals(root, ignoreCase = true) ->
                    "$root ($queriedName)"
                root.isNotBlank() -> root
                !queriedName.isNullOrBlank() -> queriedName
                else -> docId
            }
        }

        val queriedName = queryTreeDisplayName(context, treeUri, docId)
        if (!queriedName.isNullOrBlank()) {
            return queriedName
        }

        return if (authority.isNotBlank()) "$authority/$docId" else docId
    }

    fun isNonPrimarySafUri(uriString: String?): Boolean {
        if (uriString.isNullOrBlank()) return false
        val parsed = parseSafTreeUriString(uriString) ?: return true
        return !isPrimaryExternalStorage(parsed.authority, parsed.treeDocId)
    }

    fun usesDocumentProvider(uri: String?, hasAllFilesAccess: Boolean): Boolean =
        !uri.isNullOrBlank() && (!hasAllFilesAccess || isNonPrimarySafUri(uri))

    fun checkOverlapError(
        source: StorageEndpoint,
        dest: StorageEndpoint,
        includeSubfolders: Boolean
    ): String? {
        val srcLocation = normalizeIdentity(source.canonicalIdentity)
        val dstLocation = normalizeIdentity(dest.canonicalIdentity)
        val staticError = checkNormalizedOverlap(srcLocation, dstLocation, includeSubfolders)
        if (staticError != null) return staticError

        if (includeSubfolders && source is SafStorageEndpoint && dest is SafStorageEndpoint) {
            return checkLiveSafContainmentOverlap(source, dest)
        }
        return null
    }

    fun checkOverlapError(
        context: Context,
        sourcePath: String,
        sourceUri: String?,
        destPath: String,
        destUri: String?,
        includeSubfolders: Boolean
    ): String? {
        val staticError = checkOverlapError(
            sourcePath = sourcePath,
            sourceUri = sourceUri,
            destPath = destPath,
            destUri = destUri,
            includeSubfolders = includeSubfolders
        )
        if (staticError != null) return staticError
        if (!includeSubfolders || sourceUri.isNullOrBlank() || destUri.isNullOrBlank()) return null

        val srcParsed = parseSafTreeUriString(sourceUri) ?: return null
        val dstParsed = parseSafTreeUriString(destUri) ?: return null
        if (srcParsed.authority != dstParsed.authority) return null
        if (isPrimaryExternalStorage(srcParsed.authority, srcParsed.treeDocId)) return null

        val sourceEndpoint = SafStorageEndpoint(context, Uri.parse(sourceUri), sourcePath)
        val destEndpoint = SafStorageEndpoint(context, Uri.parse(destUri), destPath)
        return checkLiveSafContainmentOverlap(sourceEndpoint, destEndpoint)
    }

    private fun checkLiveSafContainmentOverlap(
        source: SafStorageEndpoint,
        dest: SafStorageEndpoint
    ): String? {
        if (source.safAuthority != dest.safAuthority) return null
        if (source.safRootDocId == dest.safRootDocId) {
            return "Source and destination folders cannot be the same."
        }

        // 1. Exact path check via DocumentsContract.findDocumentPath (API 26+)
        val destInSrcByPath = source.probeDescendantByFindPath(dest.safRootDocId)
        if (destInSrcByPath == SafStorageEndpoint.ContainmentProbe.INSIDE) {
            return "Destination folder cannot be inside the source folder when subfolders are included."
        }
        val srcInDestByPath = dest.probeDescendantByFindPath(source.safRootDocId)
        if (srcInDestByPath == SafStorageEndpoint.ContainmentProbe.INSIDE) {
            return "Source folder cannot be inside the destination folder when subfolders are included."
        }
        if (destInSrcByPath == SafStorageEndpoint.ContainmentProbe.NOT_INSIDE &&
            srcInDestByPath == SafStorageEndpoint.ContainmentProbe.NOT_INSIDE
        ) {
            return null
        }

        // 2. O(1) provider enforceTree / isChildDocument bidirectional probe
        val destAccessibleInSrc = source.isDocumentAccessibleInTree(dest.safRootDocId)
        val srcAccessibleInDest = dest.isDocumentAccessibleInTree(source.safRootDocId)
        if (destAccessibleInSrc && !srcAccessibleInDest) {
            return "Destination folder cannot be inside the source folder when subfolders are included."
        }
        if (srcAccessibleInDest && !destAccessibleInSrc) {
            return "Source folder cannot be inside the destination folder when subfolders are included."
        }

        // 3. Fallback walk whenever probe is inconclusive (both true OR both false).
        // Per Android DocumentsContract, document IDs are opaque to clients, so we never assume
        // differing colon prefixes imply disjoint trees.
        when (source.containsDescendantByWalk(dest.safRootDocId)) {
            SafStorageEndpoint.WalkContainmentResult.FOUND ->
                return "Destination folder cannot be inside the source folder when subfolders are included."
            SafStorageEndpoint.WalkContainmentResult.INCOMPLETE ->
                return "Cannot verify that SAF source and destination folders do not overlap when subfolders are included."
            SafStorageEndpoint.WalkContainmentResult.NOT_FOUND -> Unit
        }
        when (dest.containsDescendantByWalk(source.safRootDocId)) {
            SafStorageEndpoint.WalkContainmentResult.FOUND ->
                return "Source folder cannot be inside the destination folder when subfolders are included."
            SafStorageEndpoint.WalkContainmentResult.INCOMPLETE ->
                return "Cannot verify that SAF source and destination folders do not overlap when subfolders are included."
            SafStorageEndpoint.WalkContainmentResult.NOT_FOUND -> Unit
        }
        return null
    }

    fun checkOverlapError(
        sourcePath: String,
        sourceUri: String?,
        destPath: String,
        destUri: String?,
        includeSubfolders: Boolean
    ): String? {
        val srcLocation = locationFromPathAndUri(sourcePath, sourceUri)
        val dstLocation = locationFromPathAndUri(destPath, destUri)
        return checkNormalizedOverlap(srcLocation, dstLocation, includeSubfolders)
    }

    internal data class RuleFolder(val storage: String, val parts: List<String>)

    internal fun ruleFolder(path: String, uri: String?): RuleFolder {
        val location = locationFromPathAndUri(path, uri)
        if (location is NormalizedLocation.Saf) {
            if (location.authority == EXTERNAL_STORAGE_AUTHORITY && ':' in location.docId) {
                return volumeFolder(location.docId.substringBefore(':'), normalizedParts(location.docId.substringAfter(':')))
            }
            // Different tree pickers can label the same document differently. Only its provider
            // can tell whether two distinct opaque IDs denote nested directories.
            return RuleFolder("saf:" + location.authority, listOf(location.docId))
        }
        val parts = normalizedParts(primaryAlias((location as NormalizedLocation.Local).path))
        val primary = listOf("storage", "emulated", "0")
        if (parts.take(primary.size) == primary) return volumeFolder("primary", parts.drop(primary.size))
        if (parts.size >= 2 && parts[0] == "storage" && parts[1] != "emulated" && parts[1] != "self") {
            return volumeFolder(parts[1], parts.drop(2))
        }
        return RuleFolder("local", parts)
    }

    private fun volumeFolder(volume: String, parts: List<String>) =
        RuleFolder("volume:" + volume.lowercase(Locale.ROOT), parts.map(::caseFoldStorageName))

    private fun normalizedParts(path: String): List<String> {
        val parts = mutableListOf<String>()
        for (component in path.split('/')) {
            when (component) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts.add(component)
            }
        }
        return parts
    }

    // Match legacy spellings in persisted rules and compare them to picker grants.
    @android.annotation.SuppressLint("SdCardPath")
    private fun primaryAlias(path: String): String {
        for (alias in listOf("/sdcard", "/storage/self/primary")) {
            if (path == alias || path.startsWith("$alias/")) return PRIMARY_STORAGE_ROOT + path.removePrefix(alias)
        }
        return path
    }

    private fun resolveEndpoint(
        context: Context,
        path: String,
        uriString: String?
    ): StorageEndpoint {
        if (uriString.isNullOrBlank()) {
            return LocalStorageEndpoint(File(path))
        }

        val treeUri = Uri.parse(uriString)
        if (!usesDocumentProvider(uriString, PermissionHelper.hasAllFilesAccess(context))) {
            val localPath = primaryDocIdToLocalPath(DocumentsContract.getTreeDocumentId(treeUri))
            return LocalStorageEndpoint(File(localPath))
        }

        val label = path.ifBlank { formatSafDisplayName(context, treeUri) }
        return SafStorageEndpoint(context, treeUri, label)
    }

    private fun locationFromPathAndUri(path: String, uriString: String?): NormalizedLocation {
        if (!uriString.isNullOrBlank()) {
            val parsed = parseSafTreeUriString(uriString)
            if (parsed != null) {
                return if (isPrimaryExternalStorage(parsed.authority, parsed.treeDocId)) {
                    NormalizedLocation.Local(normalizeLocalPath(primaryDocIdToLocalPath(parsed.treeDocId)))
                } else {
                    NormalizedLocation.Saf(parsed.authority, parsed.treeDocId)
                }
            }
        }
        return NormalizedLocation.Local(normalizeLocalPath(path))
    }

    // A primary-storage tree may be opened directly after All files access is granted.
    internal fun sameLocation(first: String, second: String): Boolean =
        first == second || normalizeIdentity(first) == normalizeIdentity(second)

    private fun normalizeIdentity(identity: String): NormalizedLocation {
        if (identity.startsWith("saf://")) {
            val remainder = identity.removePrefix("saf://")
            val slashIndex = remainder.indexOf('/')
            if (slashIndex > 0) {
                val authority = remainder.substring(0, slashIndex)
                val docId = remainder.substring(slashIndex + 1)
                return if (isPrimaryExternalStorage(authority, docId)) {
                    NormalizedLocation.Local(normalizeLocalPath(primaryDocIdToLocalPath(docId)))
                } else {
                    NormalizedLocation.Saf(authority, docId)
                }
            }
        }
        return NormalizedLocation.Local(normalizeLocalPath(identity))
    }

    private fun checkNormalizedOverlap(
        source: NormalizedLocation,
        dest: NormalizedLocation,
        includeSubfolders: Boolean
    ): String? {
        return when {
            source is NormalizedLocation.Local && dest is NormalizedLocation.Local -> {
                if (source.path == dest.path) {
                    "Source and destination folders cannot be the same."
                } else if (includeSubfolders && isStrictLocalDescendant(parent = source.path, child = dest.path)) {
                    "Destination folder cannot be inside the source folder when subfolders are included."
                } else if (includeSubfolders && isStrictLocalDescendant(parent = dest.path, child = source.path)) {
                    "Source folder cannot be inside the destination folder when subfolders are included."
                } else {
                    null
                }
            }
            source is NormalizedLocation.Saf && dest is NormalizedLocation.Saf -> {
                if (source.authority != dest.authority) return null
                checkSafDocIdOverlap(source.docId, dest.docId, includeSubfolders)
            }
            else -> null
        }
    }

    private fun checkSafDocIdOverlap(
        sourceDocId: String,
        destDocId: String,
        includeSubfolders: Boolean
    ): String? {
        val srcColon = sourceDocId.indexOf(':')
        val dstColon = destDocId.indexOf(':')

        if (srcColon >= 0 && dstColon >= 0) {
            val srcRoot = sourceDocId.substring(0, srcColon)
            val dstRoot = destDocId.substring(0, dstColon)
            if (srcRoot != dstRoot) return null

            val srcSub = normalizeSubPath(sourceDocId.substring(srcColon + 1))
            val dstSub = normalizeSubPath(destDocId.substring(dstColon + 1))

            if (srcSub == dstSub) {
                return "Source and destination folders cannot be the same."
            }
            if (includeSubfolders && isStrictSubPathDescendant(parent = srcSub, child = dstSub)) {
                return "Destination folder cannot be inside the source folder when subfolders are included."
            }
            if (includeSubfolders && isStrictSubPathDescendant(parent = dstSub, child = srcSub)) {
                return "Source folder cannot be inside the destination folder when subfolders are included."
            }
            return null
        }

        val srcNorm = normalizeSubPath(sourceDocId)
        val dstNorm = normalizeSubPath(destDocId)
        if (srcNorm == dstNorm) {
            return "Source and destination folders cannot be the same."
        }
        if (includeSubfolders && isStrictSubPathDescendant(parent = srcNorm, child = dstNorm)) {
            return "Destination folder cannot be inside the source folder when subfolders are included."
        }
        if (includeSubfolders && isStrictSubPathDescendant(parent = dstNorm, child = srcNorm)) {
            return "Source folder cannot be inside the destination folder when subfolders are included."
        }
        return null
    }

    private fun isStrictLocalDescendant(parent: String, child: String): Boolean {
        if (parent == child) return false
        if (parent == "/") return child.startsWith("/") && child.length > 1
        return child.startsWith("$parent/")
    }

    private fun isStrictSubPathDescendant(parent: String, child: String): Boolean {
        if (parent == child) return false
        if (parent.isEmpty()) return child.isNotEmpty()
        return child.startsWith("$parent/")
    }

    private fun normalizeLocalPath(path: String): String {
        val unified = path.trim().replace('\\', '/').replace(Regex("/+"), "/")
        return if (unified.length > 1) unified.trimEnd('/') else unified
    }

    private fun normalizeSubPath(subPath: String): String {
        return subPath.replace('\\', '/').replace(Regex("/+"), "/").trim('/')
    }

    private fun isPrimaryExternalStorage(authority: String, docId: String): Boolean {
        return authority == EXTERNAL_STORAGE_AUTHORITY &&
            docId.lowercase(Locale.ROOT).startsWith("primary:")
    }

    private fun primaryDocIdToLocalPath(docId: String): String {
        val colonIndex = docId.indexOf(':')
        val relative = if (colonIndex >= 0) docId.substring(colonIndex + 1).trim('/') else ""
        return if (relative.isEmpty()) {
            PRIMARY_STORAGE_ROOT
        } else {
            "$PRIMARY_STORAGE_ROOT/$relative"
        }
    }

    private fun parseSafTreeUriString(uriString: String): ParsedSafTreeUri? {
        return try {
            val uri = URI(uriString)
            if (!"content".equals(uri.scheme, ignoreCase = true)) return null
            val authority = uri.rawAuthority?.takeIf { it.isNotBlank() } ?: return null
            val rawPath = uri.rawPath ?: return null
            val segments = rawPath.trimStart('/').split('/')
            if (segments.size < 2 || segments[0] != "tree") return null
            val encodedDocId = segments[1].replace("+", "%2B")
            val docId = URLDecoder.decode(encodedDocId, StandardCharsets.UTF_8.name())
            ParsedSafTreeUri(authority = authority, treeDocId = docId)
        } catch (_: Exception) {
            null
        }
    }

    private fun queryTreeDisplayName(context: Context, treeUri: Uri, docId: String): String? {
        return try {
            val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            context.contentResolver.query(
                rootDocUri,
                arrayOf(Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val col = cursor.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
                    if (col >= 0 && !cursor.isNull(col)) {
                        cursor.getString(col)?.takeIf { it.isNotBlank() }
                    } else {
                        null
                    }
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }
}
