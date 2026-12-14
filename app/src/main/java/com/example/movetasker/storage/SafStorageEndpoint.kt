package com.example.movetasker.storage

import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SafStorageEndpoint(
    context: Context,
    private val treeUri: Uri,
    override val displayLabel: String
) : StorageEndpoint {

    private val appContext: Context = context.applicationContext ?: context
    private val contentResolver: ContentResolver = appContext.contentResolver
    private val rootDocId: String = DocumentsContract.getTreeDocumentId(treeUri)

    private data class Directory(val docId: String, val relativePath: String)
    private val directories = mutableMapOf("" to Directory(rootDocId, ""))
    private val stagedLocations = mutableMapOf<String, String>()
    private val dirChildrenByDocId: MutableMap<String, MutableList<StorageItem>> = mutableMapOf()

    // Like the directory cache, this is scoped to the endpoint of a single rule run.
    private var overwriteJournal: OverwriteJournal? = null

    override fun withOverwriteJournal(journal: OverwriteJournal, write: () -> WrittenFile): WrittenFile {
        check(overwriteJournal == null)
        overwriteJournal = journal
        return try {
            write()
        } finally {
            overwriteJournal = null
        }
    }

    internal val safAuthority: String get() = treeUri.authority.orEmpty()
    internal val safRootDocId: String get() = rootDocId

    override val canonicalIdentity: String = "saf://${treeUri.authority}/$rootDocId"
    override val supportsRealtimeWatch: Boolean = false
    override val localRootDir: File? = null
    override val isSafBacked: Boolean = true

    override fun exists(): Boolean {
        val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        return try {
            contentResolver.query(
                rootDocUri,
                arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return false
                val mimeCol = cursor.getColumnIndex(Document.COLUMN_MIME_TYPE)
                if (mimeCol >= 0 && !cursor.isNull(mimeCol)) {
                    cursor.getString(mimeCol) == Document.MIME_TYPE_DIR
                } else {
                    true
                }
            } ?: false
        } catch (se: SecurityException) {
            throw se
        } catch (_: FileNotFoundException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: NullPointerException) {
            false
        }
    }

    override fun listChildren(relativeDir: String): List<StorageItem> {
        val normalized = normalizeRelativePath(relativeDir)
        val directory = resolveDirectory(normalized, createMissing = false) ?: return emptyList()
        return loadChildrenByDocId(directory.relativePath, directory.docId).toList()
    }

    override fun listChildren(directory: StorageItem): List<StorageItem> {
        val dirDocId = directory.nativeRef as? String
            ?: return listChildren(directory.relativePath)
        val normalized = normalizeRelativePath(directory.relativePath)
        return loadChildrenByDocId(normalized, dirDocId).toList()
    }

    override fun openInputStream(item: StorageItem): InputStream {
        val docId = item.nativeRef as? String
            ?: throw IllegalArgumentException("Expected SAF document ID in nativeRef for ${item.relativePath}")
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        return contentResolver.openInputStream(docUri)
            ?: throw IOException("Failed to open SAF input stream for ${item.relativePath}")
    }

    override fun ensureDirectory(relativeDir: String): String {
        val normalized = normalizeRelativePath(relativeDir)
        return resolveDirectory(normalized, createMissing = true)?.relativePath
            ?: throw IOException("Failed to resolve or create SAF directory '$normalized'")
    }

    override fun isCaseInsensitive(relativeDir: String): Boolean {
        return safAuthority == EXTERNAL_STORAGE_AUTHORITY
    }

    private fun matchesName(actual: String?, requested: String, relativeDir: String): Boolean =
        actual != null && collisionKey(actual, relativeDir) == collisionKey(requested, relativeDir)

    private fun findMatchingChild(
        children: List<StorageItem>,
        displayName: String,
        normalizedDir: String
    ): StorageItem? {
        val key = collisionKey(displayName, normalizedDir)
        return children.firstOrNull { collisionKey(it.name, normalizedDir) == key }
    }

    override fun findChild(relativeDir: String, displayName: String): StorageItem? {
        val normalized = normalizeRelativePath(relativeDir)
        val dir = resolveDirectory(normalized, createMissing = false) ?: return null
        return findMatchingChild(loadChildrenByDocId(dir.relativePath, dir.docId), displayName, dir.relativePath)
    }

    override fun findUniqueChild(relativeDir: String, displayName: String): StorageItem? {
        val dir = resolveDirectory(normalizeRelativePath(relativeDir), createMissing = false) ?: return null
        // A previous lookup only established existence; recheck the live IDs before
        // using a single document as evidence that a pending source can be deleted.
        dirChildrenByDocId.remove(dir.docId)
        val children = loadChildrenByDocId(dir.relativePath, dir.docId)
        val match = findMatchingChild(children, displayName, dir.relativePath) ?: return null
        if (children.any { it.nativeRef != match.nativeRef && matchesName(it.name, displayName, dir.relativePath) }) {
            throw IOException("Multiple SAF entries match '$displayName' in '${dir.relativePath}'; cannot verify a unique file")
        }
        return match
    }

    override fun writeFile(
        relativeDir: String,
        displayName: String,
        mimeType: String,
        input: InputStream,
        expectedSize: Long,
        overwriteExisting: Boolean
    ): WrittenFile = writeFile(
        relativeDir = relativeDir,
        displayName = displayName,
        mimeType = mimeType,
        input = input,
        expectedSize = expectedSize,
        overwriteExisting = overwriteExisting,
        verifyAfterWrite = false
    )

    override fun writeFile(
        relativeDir: String,
        displayName: String,
        mimeType: String,
        input: InputStream,
        expectedSize: Long,
        overwriteExisting: Boolean,
        verifyAfterWrite: Boolean
    ): WrittenFile {
        val dir = resolveDirectory(normalizeRelativePath(relativeDir), createMissing = true)
            ?: throw IOException("Could not resolve SAF directory '$relativeDir'")
        return writeFileInto(dir, displayName, mimeType, input, expectedSize, overwriteExisting, verifyAfterWrite)
    }

    private fun writeFileInto(
        dir: Directory,
        displayName: String,
        mimeType: String,
        input: InputStream,
        expectedSize: Long,
        overwriteExisting: Boolean,
        verifyAfterWrite: Boolean
    ): WrittenFile {
        val normalizedDir = dir.relativePath
        val parentDocId = dir.docId
        val childrenList = loadChildrenByDocId(normalizedDir, parentDocId)
        val existing = findMatchingChild(childrenList, displayName, normalizedDir)
        val effectiveMimeType = mimeType.ifBlank { DEFAULT_MIME_TYPE }

        if (existing != null && existing.isDirectory) {
            throw IOException("Target '$displayName' in '$normalizedDir' is a directory")
        }
        if (existing != null && !overwriteExisting) {
            throw IOException("Target '$displayName' in '$normalizedDir' already exists")
        }

        if (overwriteExisting && existing != null) {
            if (childrenList.any { it.nativeRef != existing.nativeRef && matchesName(it.name, displayName, normalizedDir) }) {
                throw IOException("Multiple SAF entries match '$displayName' in '$normalizedDir'; cannot safely overwrite")
            }
            return writeOverwriteStaged(
                parentDocId = parentDocId,
                normalizedDir = normalizedDir,
                childrenList = childrenList,
                existing = existing,
                displayName = existing.name,
                effectiveMimeType = effectiveMimeType,
                input = input,
                expectedSize = expectedSize,
                verifyAfterWrite = verifyAfterWrite
            )
        }

        // Publication can succeed at the provider even if writing or verification then fails.
        dirChildrenByDocId.remove(parentDocId)
        val (resolvedTargetUri, bytesWritten, writtenDigest) = writeFreshDocument(
            dir, effectiveMimeType, displayName, input, expectedSize, verifyAfterWrite
        )
        val resolvedTargetDocId = DocumentsContract.getDocumentId(resolvedTargetUri)

        if (verifyAfterWrite) {
            try {
                verifyPublishedSafUriContent(
                    docUri = resolvedTargetUri,
                    expectedBytes = bytesWritten,
                    expectedDigest = writtenDigest!!,
                    displayName = displayName
                )
            } catch (ce: CancellationException) {
                // Never delete resolvedTargetUri after publish: on path-based SAF providers a
                // concurrent writer may have replaced displayName at the same URI.
                throw ce
            } catch (err: Error) {
                throw err
            } catch (se: SecurityException) {
                throw SecurityException(
                    "${se.message ?: "SAF permission denied"} during destination verification for '$displayName'; current destination file was preserved without deletion",
                    se
                )
            } catch (e: Exception) {
                val detail = e.message ?: e::class.java.simpleName
                throw IOException(
                    "Destination verification conflict for '$displayName' ($detail); kept current destination file without deleting it because ownership could not be confirmed",
                    e
                )
            }
        }

        val (actualName, isPartial) = confirmCreatedName(resolvedTargetUri, displayName, normalizedDir, parentDocId,
            requireComplete = verifyAfterWrite)
        val relPath = joinRelativePath(normalizedDir, actualName)
        childrenList.removeAll { it.nativeRef == resolvedTargetDocId }
        childrenList.add(
            StorageItem(
                name = actualName,
                relativePath = relPath,
                isDirectory = false,
                size = bytesWritten,
                lastModified = System.currentTimeMillis(),
                mimeType = effectiveMimeType,
                nativeRef = resolvedTargetDocId,
                parentDocumentId = parentDocId,
                isPartial = isPartial
            )
        )
        dirChildrenByDocId[parentDocId] = childrenList

        return WrittenFile(
            displayName = actualName,
            relativePath = relPath,
            displayPath = displayPathFor(relPath),
            bytesWritten = bytesWritten,
            contentVerified = verifyAfterWrite,
            isPartial = isPartial
        )
    }

    private data class FreshDocument(val uri: Uri, val bytes: Long, val digest: ByteArray?)

    private fun writeFreshDocument(
        dir: Directory,
        mimeType: String,
        name: String,
        input: InputStream,
        expectedSize: Long,
        computeDigest: Boolean
    ): FreshDocument {
        fun requireAvailableName() {
            if (queryChildNameExistsFresh(dir.docId, name, dir.relativePath) != false) {
                dirChildrenByDocId.remove(dir.docId)
                throw IOException("Cannot confirm that destination '${displayPathFor(joinRelativePath(dir.relativePath, name))}' is available")
            }
        }

        fun writeDirectly(stream: InputStream, size: Long): FreshDocument {
            requireAvailableName()
            val (uri, _) = createNewDocument(dir.docId, mimeType, name, dir.relativePath)
            val path = displayPathFor(joinRelativePath(dir.relativePath, name))
            // This URI can be a pathname which already denotes a different file when a write
            // fails. Only private staging documents can safely be cleaned up here.
            val (bytes, digest) = streamDocument(uri, path, stream, size, computeDigest, privateStage = false)
            return FreshDocument(uri, bytes, digest)
        }

        val tempName = buildSafeStagedName(TEMP_FILE_PREFIX, name)
        val tempUri = try {
            createNewDocument(dir.docId, mimeType, tempName, dir.relativePath).first
        } catch (_: UnsupportedOperationException) {
            return writeDirectly(input, expectedSize)
        } catch (_: IOException) {
            // Some providers reject temporary sibling names but accept the user's public name.
            return writeDirectly(input, expectedSize)
        }
        var knownPrivate = true
        try {
            if (!mayRename(tempUri)) return writeDirectly(input, expectedSize)
            val (bytes, digest) = streamDocument(tempUri, tempName, input, expectedSize, computeDigest)
            requireAvailableName()
            val finalUri = try {
                // A provider can finish a rename before its reply fails. A stable document
                // URI would then identify the public file, so stop treating it as private.
                knownPrivate = false
                renameDocument(tempUri, name)
            } catch (e: Exception) {
                if (e is SecurityException || e is CancellationException) throw e
                // A provider may advertise rename but reject it for this document. The original
                // input can be a one-shot stream; read the completed staging document instead.
                confirmCreatedName(tempUri, tempName, dir.relativePath, dir.docId)
                knownPrivate = true
                val staged = contentResolver.openInputStream(tempUri)
                    ?: throw IOException("Could not reopen staged SAF document '$tempName'")
                val copied = staged.use { writeDirectly(it, bytes) }
                return copied.copy(digest = digest)
            }
            confirmCreatedName(finalUri, name, dir.relativePath, dir.docId)
            return FreshDocument(finalUri, bytes, digest)
        } finally {
            if (knownPrivate) deleteQuietly(tempUri)
        }
    }

    private fun mayRename(uri: Uri): Boolean {
        val flags = try {
            contentResolver.query(uri, arrayOf(Document.COLUMN_FLAGS), null, null, null)?.use { cursor ->
                val column = cursor.getColumnIndex(Document.COLUMN_FLAGS)
                if (column >= 0 && cursor.moveToFirst() && !cursor.isNull(column)) cursor.getLong(column) else null
            }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: UnsupportedOperationException) {
            null
        }
        return flags == null || (flags and Document.FLAG_SUPPORTS_RENAME.toLong()) != 0L
    }

    private fun writeOverwriteStaged(
        parentDocId: String,
        normalizedDir: String,
        childrenList: MutableList<StorageItem>,
        existing: StorageItem,
        displayName: String,
        effectiveMimeType: String,
        input: InputStream,
        expectedSize: Long,
        verifyAfterWrite: Boolean
    ): WrittenFile {
        val existingDocId = existing.nativeRef as String
        val existingUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, existingDocId)

        // 1. Stage the full replacement into a bounded-length temporary sibling document first so
        // any read, write, cancellation, or size-mismatch failure leaves the existing file untouched.
        val tempName = buildSafeStagedName(TEMP_FILE_PREFIX, displayName)
        val (tempUri, _) = createNewDocument(
            parentDocId = parentDocId,
            mimeType = effectiveMimeType,
            displayName = tempName,
            normalizedDir = normalizedDir
        )
        val (bytesWritten, writtenDigest) = try {
            streamDocument(tempUri, tempName, input, expectedSize, verifyAfterWrite)
        } catch (failure: Throwable) {
            deleteQuietly(tempUri)
            throw failure
        }

        // 1b. Verify the private staged temp file BEFORE touching the existing destination so
        // any write corruption is caught while existingUri is still untouched.
        if (verifyAfterWrite) {
            try {
                verifyPublishedSafUriContent(
                    docUri = tempUri,
                    expectedBytes = bytesWritten,
                    expectedDigest = writtenDigest!!,
                    displayName = tempName
                )
            } catch (ce: CancellationException) {
                deleteQuietly(tempUri)
                throw ce
            } catch (err: Error) {
                deleteQuietly(tempUri)
                throw err
            } catch (se: SecurityException) {
                deleteQuietly(tempUri)
                throw se
            } catch (e: Exception) {
                deleteQuietly(tempUri)
                throw if (e is IOException) e else IOException(
                    "Staged destination verification failed for '$displayName': ${e.message}",
                    e
                )
            }
        }

        // 2. Move the existing document aside to a bounded-length backup name before publishing.
        val backupName = buildSafeStagedName(BACKUP_FILE_PREFIX, displayName)
        val journal = overwriteJournal
        try {
            journal?.record(backupName, backupName, null)
        } catch (failure: Throwable) {
            deleteQuietly(tempUri)
            throw failure
        }
        val backupUri = try {
            renameDocument(existingUri, backupName)
        } catch (ce: CancellationException) {
            deleteQuietly(tempUri)
            throw ce
        } catch (err: Error) {
            deleteQuietly(tempUri)
            throw err
        } catch (se: SecurityException) {
            deleteQuietly(tempUri)
            throw se
        } catch (e: Exception) {
            deleteQuietly(tempUri)
            // Some providers throw after performing the rename. Only clear a journal
            // when the original is still public and the requested backup is absent.
            if (journal != null && queryActualDisplayName(existingUri) == displayName &&
                queryChildNameExistsFresh(parentDocId, backupName, normalizedDir) == false) {
                journal.clear(backupName)
            }
            throw IOException("SAF provider could not safely rename '$displayName' for overwrite", e)
        }
        val backupId = DocumentsContract.getDocumentId(backupUri)
        // A provider can adjust the requested name and briefly fail the metadata query.
        // Reconcile by the returned ID in a fresh listing before publishing the replacement.
        var actualBackupName = queryActualDisplayName(backupUri)

        fun rollback(): RestoreResult {
            val result = restoreBackup(backupUri, actualBackupName ?: backupName, displayName, normalizedDir, childrenList, existing)
            deleteQuietly(tempUri)
            if (result.restored) journal?.clear(backupName)
            else if (result.otherName != null) journal?.record(backupName, result.otherName, result.documentId)
            return result
        }

        // 3. Publish the verified temp document under the target name; roll back backup on failure.
        val finalUri = try {
            if (journal != null) {
                if (actualBackupName == null) {
                    journal.record(backupName, backupName, backupId)
                    dirChildrenByDocId.remove(parentDocId)
                    try {
                        actualBackupName = loadChildrenByDocId(normalizedDir, parentDocId)
                            .singleOrNull { it.nativeRef == backupId }?.name
                            ?: throw IOException("Provider could not confirm the backup name for '$backupUri'")
                    } finally {
                        dirChildrenByDocId.remove(parentDocId)
                    }
                }
                journal.record(backupName, actualBackupName, backupId)
            }
            renameDocument(tempUri, displayName)
        } catch (ce: CancellationException) {
            rollback()
            throw ce
        } catch (err: Error) {
            rollback()
            throw err
        } catch (se: SecurityException) {
            val restoreResult = rollback()
            if (restoreResult.restored) {
                throw se
            }
            throw SecurityException(
                "${se.message ?: "SAF permission denied"}; failed to restore '$displayName', original content is preserved at '${restoreResult.preservedDisplayPath}'",
                se
            )
        } catch (e: Exception) {
            val restoreResult = rollback()
            if (restoreResult.restored) {
                throw IOException(
                    "Failed to publish replacement SAF document '$displayName'; original file restored",
                    e
                )
            } else {
                throw IOException(
                    "Failed to publish replacement SAF document '$displayName' and failed to restore original file; original content is preserved at '${restoreResult.preservedDisplayPath}'",
                    e
                )
            }
        }

        val publishedBackupName = actualBackupName ?: backupName
        val backupDisplayPath = displayPathFor(joinRelativePath(normalizedDir, publishedBackupName))

        // Invalidate the old public name as soon as publication succeeds.
        dirChildrenByDocId.remove(parentDocId)

        // 4. Read back the actually published document and verify byte length + SHA-256 BEFORE
        // deleting the backup copy. Never delete finalUri on post-publish failure because on
        // path-based SAF providers a concurrent writer may have replaced displayName at finalUri.
        if (verifyAfterWrite) {
            try {
                verifyPublishedSafUriContent(
                    docUri = finalUri,
                    expectedBytes = bytesWritten,
                    expectedDigest = writtenDigest!!,
                    displayName = displayName
                )
            } catch (ce: CancellationException) {
                val targetMissing = queryChildNameExistsFresh(parentDocId, displayName, normalizedDir) == false
                if (targetMissing) {
                    restoreBackup(backupUri, publishedBackupName, displayName, normalizedDir, childrenList, existing)
                }
                throw ce
            } catch (err: Error) {
                val targetMissing = queryChildNameExistsFresh(parentDocId, displayName, normalizedDir) == false
                if (targetMissing) {
                    restoreBackup(backupUri, publishedBackupName, displayName, normalizedDir, childrenList, existing)
                }
                throw err
            } catch (se: SecurityException) {
                throw SecurityException(
                    "${se.message ?: "SAF permission denied"} during destination verification for '$displayName'; kept current destination file without deleting it and preserved previous file at '$backupDisplayPath'",
                    se
                )
            } catch (e: Exception) {
                val detail = e.message ?: e::class.java.simpleName
                val targetMissing = queryChildNameExistsFresh(parentDocId, displayName, normalizedDir) == false
                if (targetMissing) {
                    val restoreResult = restoreBackup(
                        backupUri = backupUri,
                        backupDisplayName = publishedBackupName,
                        originalDisplayName = displayName,
                        normalizedDir = normalizedDir,
                        childrenList = childrenList,
                        originalItem = existing
                    )
                    if (restoreResult.restored) {
                        throw IOException(
                            "Destination verification failed for '$displayName' ($detail); original destination restored",
                            e
                        )
                    }
                    throw IOException(
                        "Destination verification failed for '$displayName' ($detail) and failed to restore original file; original content is preserved at '${restoreResult.preservedDisplayPath}'",
                        e
                    )
                }
                throw IOException(
                    "Destination verification conflict for '$displayName' ($detail); kept current destination file without deleting it because ownership could not be confirmed, and preserved previous file at '$backupDisplayPath'",
                    e
                )
            }
        }

        // A provider can rename the file or mark it incomplete while its bytes are being read.
        val publishedInfo = queryDocumentNameAndFlags(finalUri)
        val actualName = publishedInfo?.name
        if (actualName == null || !matchesName(actualName, displayName, normalizedDir)) {
            if (actualName != null) {
                throw IOException(
                    "SAF overwrite conflict for '$displayName': provider published replacement as '$actualName' instead; kept that file and preserved previous file at '$backupDisplayPath'"
                )
            }
            throw IOException(
                "Could not verify published SAF display name for '$displayName'; preserved previous file at '$backupDisplayPath'"
            )
        }
        if (verifyAfterWrite && publishedInfo.isPartial) {
            throw IOException("Document provider marked '$actualName' incomplete; preserved previous file at '$backupDisplayPath'")
        }

        // An asynchronous provider can accept all bytes before the published document is ready.
        // Keep the old version until the executor has verified the completed public copy.
        val retainedBackup = if (publishedInfo.isPartial) {
            existing.copy(
                name = publishedBackupName,
                relativePath = joinRelativePath(normalizedDir, publishedBackupName),
                nativeRef = backupId
            )
        } else {
            if (deleteQuietly(backupUri)) {
                journal?.clear(backupName)
            } else if (journal != null) {
                throw IOException("Could not remove previous version at '$backupDisplayPath'. Check it before retrying.")
            }
            null
        }

        val finalDocId = DocumentsContract.getDocumentId(finalUri)
        val relPath = joinRelativePath(normalizedDir, actualName)
        childrenList.removeAll { it.nativeRef == existingDocId || it.nativeRef == finalDocId }
        childrenList.add(
            StorageItem(
                name = actualName,
                relativePath = relPath,
                isDirectory = false,
                size = bytesWritten,
                lastModified = System.currentTimeMillis(),
                mimeType = effectiveMimeType,
                nativeRef = finalDocId,
                parentDocumentId = parentDocId,
                isPartial = publishedInfo.isPartial
            )
        )
        dirChildrenByDocId[parentDocId] = childrenList

        return WrittenFile(
            displayName = actualName,
            relativePath = relPath,
            displayPath = displayPathFor(relPath),
            bytesWritten = bytesWritten,
            contentVerified = verifyAfterWrite,
            isPartial = publishedInfo.isPartial,
            retainedBackup = retainedBackup
        )
    }

    private fun verifyPublishedSafUriContent(
        docUri: Uri,
        expectedBytes: Long,
        expectedDigest: ByteArray,
        displayName: String
    ) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        var readBytes = 0L
        val stream = contentResolver.openInputStream(docUri)
            ?: throw IOException("Could not open published SAF document '$displayName' for verification")
        stream.use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (n > 0) {
                    digest.update(buffer, 0, n)
                    readBytes += n
                }
            }
        }
        if (readBytes != expectedBytes || !digest.digest().contentEquals(expectedDigest)) {
            throw IOException(
                "Published SAF document '$displayName' content mismatch (expected $expectedBytes bytes, read $readBytes bytes)"
            )
        }
    }

    private fun streamDocument(
        targetUri: Uri,
        displayName: String,
        input: InputStream,
        expectedSize: Long,
        computeDigest: Boolean = false,
        privateStage: Boolean = true
    ): Pair<Long, ByteArray?> {
        var bytesWritten = 0L
        val digest = if (computeDigest) MessageDigest.getInstance("SHA-256") else null
        try {
            val stream = openWriteStreamForNewDocument(targetUri, displayName)
            var closed = false
            try {
                val buffer = ByteArray(COPY_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > 0) {
                        stream.write(buffer, 0, read)
                        digest?.update(buffer, 0, read)
                        bytesWritten += read
                    }
                }
                stream.flush()
                closed = true
                stream.close()
            } catch (t: Throwable) {
                if (!closed) {
                    try {
                        stream.close()
                    } catch (_: Exception) {
                    }
                }
                throw t
            }

            if (expectedSize >= 0L && bytesWritten != expectedSize) {
                throw IOException(
                    "Byte count mismatch for SAF document '$displayName': expected $expectedSize, wrote $bytesWritten"
                )
            }
            return bytesWritten to digest?.digest()
        } catch (failure: Throwable) {
            if (privateStage) {
                throw failure
            }
            val detail = "Failed to write '$displayName'; the public destination was retained and may be incomplete"
            when (failure) {
                is CancellationException, is Error -> {
                    failure.addSuppressed(IOException(detail))
                    throw failure
                }
                is SecurityException -> throw SecurityException("$detail: ${failure.message}", failure)
                else -> throw IOException("$detail: ${failure.message}", failure)
            }
        }
    }

    override fun statFile(item: StorageItem): StorageItem? {
        val docId = item.nativeRef as? String ?: return null
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        return try {
            contentResolver.query(docUri, CHILD_PROJECTION, null, null, null)?.use { cursor ->
                if (cursor.extras?.containsKey(DocumentsContract.EXTRA_ERROR) == true ||
                    cursor.extras?.getBoolean(DocumentsContract.EXTRA_LOADING, false) == true) {
                    throw IOException("Could not recheck SAF document '${item.name}'")
                }
                if (!cursor.moveToFirst()) return null
                val nameCol = cursor.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(Document.COLUMN_MIME_TYPE)
                val sizeCol = cursor.getColumnIndex(Document.COLUMN_SIZE)
                val modCol = cursor.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
                val flagsCol = cursor.getColumnIndex(Document.COLUMN_FLAGS)
                val currentName = if (nameCol >= 0 && !cursor.isNull(nameCol)) cursor.getString(nameCol) else item.name
                val currentMime = if (mimeCol >= 0 && !cursor.isNull(mimeCol)) cursor.getString(mimeCol) else null
                val currentSize = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else -1L
                val currentMod = if (modCol >= 0 && !cursor.isNull(modCol)) cursor.getLong(modCol) else 0L
                val isDir = currentMime == Document.MIME_TYPE_DIR
                StorageItem(
                    name = currentName,
                    relativePath = item.relativePath,
                    isDirectory = isDir,
                    size = if (isDir) 0L else currentSize,
                    lastModified = currentMod,
                    mimeType = currentMime,
                    nativeRef = docId,
                    parentDocumentId = item.parentDocumentId,
                    isPartial = cursor.isPartialDocument(flagsCol)
                )
            }
        } catch (_: FileNotFoundException) {
            null
        }
    }

    override fun stageForSafeDelete(item: StorageItem, stagedName: String): DeleteStageResult {
        require(stagedName.startsWith(DELETE_STAGING_PREFIX) && '/' !in stagedName && '\\' !in stagedName &&
            '\u0000' !in stagedName) { "Invalid staged name" }
        val docId = item.nativeRef as? String ?: return DeleteStageResult.Unsupported
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        val stagedUri = try {
            DocumentsContract.renameDocument(contentResolver, docUri, stagedName)
        } catch (se: SecurityException) {
            throw se
        } catch (_: UnsupportedOperationException) {
            return DeleteStageResult.Unsupported
        } catch (e: Exception) {
            return DeleteStageResult.Failed("Failed to isolate SAF source '${item.name}' before deletion", e)
        } ?: return DeleteStageResult.Failed("SAF provider returned null when isolating '${item.name}'")

        val stagedDocId = DocumentsContract.getDocumentId(stagedUri)
        val stagedInfo = queryDocumentNameAndFlags(stagedUri)
        val actualStagedName = stagedInfo?.name
        val parentDir = parentRelativePath(item.relativePath)
        val stagedRel = joinRelativePath(parentDir, actualStagedName ?: stagedName)
        pruneCacheForDeletedItem(item)
        stagedLocations[stagedDocId] = if (actualStagedName == null) stagedUri.toString() else displayPathFor(stagedRel)
        return DeleteStageResult.Staged(
            item.copy(
                name = actualStagedName ?: stagedName,
                relativePath = stagedRel,
                nativeRef = stagedDocId,
                isPartial = stagedInfo?.isPartial == true
            )
        )
    }

    override fun restoreStagedDelete(stagedItem: StorageItem, originalItem: StorageItem): Boolean =
        restoreStagedDeleteWithLocation(stagedItem, originalItem).restored

    override fun restoreStagedDeleteWithLocation(stagedItem: StorageItem, originalItem: StorageItem): StagedRestoreResult {
        val stagedDocId = stagedItem.nativeRef as? String ?: return StagedRestoreResult(false, null)
        val parentDir = parentRelativePath(originalItem.relativePath)
        val stagedUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, stagedDocId)
        fun stagedLocation(): StagedRestoreResult {
            val verified = queryActualDisplayName(stagedUri)?.let { displayPathFor(joinRelativePath(parentDir, it)) }
            return StagedRestoreResult(false, verified, stagedLocations[stagedDocId] ?: stagedUri.toString())
        }
        return try {
            val parentDocId = originalItem.parentDocumentId ?: resolveDirectory(parentDir, createMissing = false)?.docId
                ?: return stagedLocation()
            if (queryChildNameExistsFresh(parentDocId, originalItem.name, parentDir) != false) return stagedLocation()
            val restoredUri = DocumentsContract.renameDocument(contentResolver, stagedUri, originalItem.name)
                ?: return stagedLocation()
            stagedLocations.remove(stagedDocId)
            val actualRestoredName = queryActualDisplayName(restoredUri)
                ?: return StagedRestoreResult(false, null, restoredUri.toString())
            val actualRelativePath = joinRelativePath(parentDir, actualRestoredName)
            val actualLocation = displayPathFor(actualRelativePath)
            if (matchesName(actualRestoredName, originalItem.name, parentDir)) {
                val restoredDocId = DocumentsContract.getDocumentId(restoredUri)
                dirChildrenByDocId[parentDocId]?.let { list ->
                    list.removeAll { it.nativeRef == stagedDocId || it.nativeRef == restoredDocId }
                    list.add(originalItem.copy(
                        name = actualRestoredName,
                        relativePath = actualRelativePath,
                        nativeRef = restoredDocId
                    ))
                }
                StagedRestoreResult(true, actualLocation)
            } else {
                dirChildrenByDocId.remove(parentDocId)
                StagedRestoreResult(false, actualLocation)
            }
        } catch (_: Exception) {
            stagedLocation()
        }
    }

    override fun deleteStagedIfUnchanged(
        stagedItem: StorageItem,
        originalItem: StorageItem,
        expectedSize: Long,
        expectedSha256: ByteArray
    ): SafeDeleteResult {
        val stagedDocId = stagedItem.nativeRef as? String ?: return super.deleteStagedIfUnchanged(
            stagedItem,
            originalItem,
            expectedSize,
            expectedSha256
        )
        val stagedUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, stagedDocId)
        fun checkProviderStatus() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) requireCurrentItem(stagedItem).requireComplete()
        }
        fun deleteStreamingSource(): SafeDeleteResult {
            checkProviderStatus()
            return super.deleteStagedIfUnchanged(stagedItem, originalItem, expectedSize, expectedSha256)
        }
        val pfd = try {
            contentResolver.openFileDescriptor(stagedUri, "r")
        } catch (se: SecurityException) {
            throw se
        } catch (_: Exception) {
            null
        } ?: return deleteStreamingSource()

        var leaseAcquired = false
        try {
            val fd = pfd.fileDescriptor
            if (!isRegularFileFd(fd)) {
                // Streaming/pipe SAF provider: cannot inspect inode leases or seek post-delete.
                pfd.closeSafely(leaseAcquired = false)
                return deleteStreamingSource()
            }

            // Layer 1 (Android API 30+): Try exclusive kernel write lease on the regular file fd
            // returned by the DocumentsProvider. Returns BUSY (EAGAIN) immediately if any external
            // writer holds an open descriptor to the same underlying file.
            val leaseStatus = tryAcquireWriteLease(fd)
            leaseAcquired = (leaseStatus == LeaseStatus.ACQUIRED)
            if (leaseStatus == LeaseStatus.BUSY) {
                pfd.closeSafely(leaseAcquired = false)
                val result = restoreStagedDeleteWithLocation(stagedItem, originalItem)
                return SafeDeleteResult.ModifiedOrBusy(result.restored, result.preservedLocation, result.lastKnownLocation)
            }

            // Layer 2: Hash via this same open fd, keep fd open across deleteDocument, and
            // re-verify post-delete so a concurrent write right before delete is detected & rescued.
            val channel = FileInputStream(fd).channel
            val (preBytes, preDigest) = hashChannel(channel)
            val preMatches = preBytes == expectedSize && preDigest.contentEquals(expectedSha256)
            // A provider query can block or cause another open. Recheck the lease after it returns.
            if (preMatches) checkProviderStatus()
            val leaseIntact = !leaseAcquired || isWriteLeaseStillHeld(fd)
            if (!preMatches || !leaseIntact) {
                pfd.closeSafely(leaseAcquired)
                leaseAcquired = false
                val result = restoreStagedDeleteWithLocation(stagedItem, originalItem)
                return SafeDeleteResult.ModifiedOrBusy(result.restored, result.preservedLocation, result.lastKnownLocation)
            }

            val deleted = deleteFile(stagedItem)
            if (!deleted) {
                pfd.closeSafely(leaseAcquired)
                leaseAcquired = false
                val result = restoreStagedDeleteWithLocation(stagedItem, originalItem)
                return SafeDeleteResult.Failed("Failed to delete staged SAF source", result.restored, result.preservedLocation, result.lastKnownLocation)
            }

            val (postBytes, postDigest) = hashChannel(channel)
            val postMatches = postBytes == expectedSize && postDigest.contentEquals(expectedSha256)
            if (postMatches) {
                return SafeDeleteResult.Deleted
            }

            val (restored, preservedPath) = rescueDeletedSafChannel(channel, originalItem)
            return SafeDeleteResult.ModifiedOrBusy(restored = restored, preservedDisplayPath = preservedPath)
        } finally {
            pfd.closeSafely(leaseAcquired)
        }
    }

    private enum class LeaseStatus {
        ACQUIRED,
        BUSY,
        UNSUPPORTED
    }

    private fun isRegularFileFd(fd: FileDescriptor): Boolean {
        return try {
            val st = Os.fstat(fd)
            OsConstants.S_ISREG(st.st_mode)
        } catch (_: Throwable) {
            false
        }
    }

    private fun tryAcquireWriteLease(fd: FileDescriptor): LeaseStatus {
        return try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return LeaseStatus.UNSUPPORTED
            Os.fcntlInt(fd, LINUX_F_SETLEASE, LINUX_F_WRLCK)
            LeaseStatus.ACQUIRED
        } catch (ee: ErrnoException) {
            if (ee.errno == OsConstants.EAGAIN) {
                LeaseStatus.BUSY
            } else {
                LeaseStatus.UNSUPPORTED
            }
        } catch (_: Throwable) {
            LeaseStatus.UNSUPPORTED
        }
    }

    private fun isWriteLeaseStillHeld(fd: FileDescriptor): Boolean {
        return try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return true
            Os.fcntlInt(fd, LINUX_F_GETLEASE, 0) == LINUX_F_WRLCK
        } catch (_: Throwable) {
            true
        }
    }

    private fun ParcelFileDescriptor.closeSafely(leaseAcquired: Boolean) {
        try {
            if (leaseAcquired && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    Os.fcntlInt(fileDescriptor, LINUX_F_SETLEASE, LINUX_F_UNLCK)
                } catch (_: Throwable) {
                }
            }
            close()
        } catch (_: Throwable) {
        }
    }

    private fun hashChannel(channel: FileChannel): Pair<Long, ByteArray> {
        channel.position(0L)
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteBuffer.allocate(COPY_BUFFER_SIZE)
        var total = 0L
        while (true) {
            buffer.clear()
            val read = channel.read(buffer)
            if (read < 0) break
            if (read > 0) {
                buffer.flip()
                digest.update(buffer)
                total += read
            }
        }
        return total to digest.digest()
    }

    private fun rescueDeletedSafChannel(
        channel: FileChannel,
        originalItem: StorageItem
    ): Pair<Boolean, String?> {
        val parentDir = parentRelativePath(originalItem.relativePath)
        val parentDocId = originalItem.parentDocumentId ?: resolveDirectory(parentDir, createMissing = false)?.docId
            ?: return false to null
        val origExists = queryChildNameExistsFresh(parentDocId, originalItem.name, parentDir)
        val rescueName = if (origExists == false) {
            originalItem.name
        } else {
            buildSafeStagedName(BACKUP_FILE_PREFIX, originalItem.name)
        }
        return try {
            channel.position(0L)
            val input = object : InputStream() {
                private val single = ByteBuffer.allocate(1)
                override fun read(): Int {
                    single.clear()
                    val n = channel.read(single)
                    return if (n <= 0) -1 else (single.get(0).toInt() and 0xFF)
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val buf = ByteBuffer.wrap(b, off, len)
                    return channel.read(buf)
                }
            }
            val written = writeFileInto(
                dir = Directory(parentDocId, parentDir),
                displayName = rescueName,
                mimeType = originalItem.mimeType ?: DEFAULT_MIME_TYPE,
                input = input,
                expectedSize = -1L,
                overwriteExisting = false,
                verifyAfterWrite = true
            )
            // writeFileInto verified the bytes and display name on the returned document URI.
            val restoredToOriginal = matchesName(written.displayName, originalItem.name, parentDir)
            restoredToOriginal to written.displayPath
        } catch (_: Exception) {
            false to null
        }
    }

    override fun deleteFile(item: StorageItem): Boolean {
        val docId = item.nativeRef as? String ?: return false
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        val deleted = try {
            DocumentsContract.deleteDocument(contentResolver, docUri)
        } catch (_: FileNotFoundException) {
            pruneCacheForDeletedItem(item)
            return false
        }
        if (deleted) {
            pruneCacheForDeletedItem(item)
        }
        return deleted
    }

    private fun pruneCacheForDeletedItem(item: StorageItem) {
        val itemDocId = item.nativeRef
        if (itemDocId is String) stagedLocations.remove(itemDocId)
        dirChildrenByDocId.values.forEach { list ->
            list.removeAll { it.nativeRef == itemDocId }
        }
        if (item.isDirectory) {
            if (itemDocId is String) {
                dirChildrenByDocId.remove(itemDocId)
            }
            val key = collisionKey(normalizeRelativePath(item.relativePath))
            if (directories[key]?.docId == itemDocId) {
                directories.keys.removeAll { it == key || it.startsWith("$key/") }
            }
        }
    }

    override fun tryFastLocalMove(
        sourceFile: File,
        relativeDir: String,
        targetName: String
    ): WrittenFile? = null

    override fun displayPathFor(relativePath: String): String {
        val normalized = normalizeRelativePath(relativePath)
        val base = displayLabel.trimEnd('/')
        return if (normalized.isEmpty()) base else "$base/$normalized"
    }

    private fun resolveDirectory(normalizedDir: String, createMissing: Boolean): Directory? {
        directories[collisionKey(normalizedDir)]?.let { return it }
        var parent = directories.getValue("")
        for (segment in normalizedDir.split('/')) {
            val nextRel = joinRelativePath(parent.relativePath, segment)
            val key = collisionKey(nextRel)
            val cached = directories[key]
            if (cached != null) {
                parent = cached
                continue
            }

            val children = loadChildrenByDocId(parent.relativePath, parent.docId)
            val segmentKey = collisionKey(segment, parent.relativePath)
            val matches = children.filter { collisionKey(it.name, parent.relativePath) == segmentKey }
            val matchingDirectories = matches.filter { it.isDirectory }
            if (matchingDirectories.size > 1) {
                throw IOException("Multiple SAF directories match '$nextRel'; cannot choose a destination")
            }
            val existing = matchingDirectories.singleOrNull()
            if (existing != null) {
                parent = Directory(existing.nativeRef as String, existing.relativePath)
            } else {
                if (!createMissing) return null
                if (matches.isNotEmpty()) {
                    throw IOException("SAF path segment '$nextRel' exists and is not a directory")
                }
                val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parent.docId)
                val uri = DocumentsContract.createDocument(contentResolver, parentUri, Document.MIME_TYPE_DIR, segment)
                    ?: throw IOException("Failed to create SAF directory '$nextRel'")
                confirmCreatedName(uri, segment, parent.relativePath, parent.docId)
                // SAF permits same-name directories. A second creator may have appeared
                // since the initial listing, so confirm our ID is the only matching directory.
                dirChildrenByDocId.remove(parent.docId)
                val refreshed = loadChildrenByDocId(parent.relativePath, parent.docId)
                val created = refreshed.singleOrNull { it.isDirectory && matchesName(it.name, segment, parent.relativePath) }
                val createdId = DocumentsContract.getDocumentId(uri)
                if (created == null || created.nativeRef != createdId) {
                    throw IOException("Could not uniquely confirm the created SAF directory '$nextRel'")
                }
                parent = Directory(createdId, created.relativePath)
            }
            directories[key] = parent
        }
        return parent
    }

    internal class DirectoryLoadingException(message: String) : IOException(message)

    private fun loadChildrenByDocId(
        normalizedDir: String,
        dirDocId: String
    ): MutableList<StorageItem> {
        dirChildrenByDocId[dirDocId]?.let { return it }

        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirDocId)
        for (attempt in 0..MAX_LOADING_RETRIES) {
            val changeLatch = CountDownLatch(1)
            val observer = object : ContentObserver(null) {
                override fun onChange(selfChange: Boolean) {
                    changeLatch.countDown()
                }
            }
            var registered = false
            try {
                try {
                    contentResolver.registerContentObserver(childrenUri, false, observer)
                    registered = true
                } catch (_: Exception) {
                    registered = false
                }

                val result = ArrayList<StorageItem>()
                var isLoading = false
                contentResolver.query(childrenUri, CHILD_PROJECTION, null, null, null)?.use { cursor ->
                    if (cursor.extras?.containsKey(DocumentsContract.EXTRA_ERROR) == true) {
                        throw IOException("SAF provider reported an error listing '$normalizedDir'")
                    }
                    isLoading = cursor.extras?.getBoolean(DocumentsContract.EXTRA_LOADING, false) == true
                    if (isLoading) return@use
                    val idCol = cursor.getColumnIndex(Document.COLUMN_DOCUMENT_ID)
                    val nameCol = cursor.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
                    val mimeCol = cursor.getColumnIndex(Document.COLUMN_MIME_TYPE)
                    val sizeCol = cursor.getColumnIndex(Document.COLUMN_SIZE)
                    val modCol = cursor.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
                    val flagsCol = cursor.getColumnIndex(Document.COLUMN_FLAGS)
                    if (idCol < 0 || nameCol < 0 || mimeCol < 0) {
                        throw IOException("SAF listing for '$normalizedDir' is missing required document columns")
                    }

                    while (cursor.moveToNext()) {
                        val childDocId = cursor.getString(idCol)
                        val childName = cursor.getString(nameCol)
                        val childMime = cursor.getString(mimeCol)
                        if (childDocId.isNullOrEmpty() || childName.isNullOrBlank() || childMime.isNullOrBlank()) {
                            throw IOException("SAF listing for '$normalizedDir' contains incomplete document metadata")
                        }
                        val childSize = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) {
                            cursor.getLong(sizeCol)
                        } else {
                            -1L
                        }
                        val childMod = if (modCol >= 0 && !cursor.isNull(modCol)) {
                            cursor.getLong(modCol)
                        } else {
                            0L
                        }
                        val isDir = childMime == Document.MIME_TYPE_DIR
                        val relPath = joinRelativePath(normalizedDir, childName)
                        val item = StorageItem(
                            name = childName,
                            relativePath = relPath,
                            isDirectory = isDir,
                            size = if (isDir) 0L else childSize,
                            lastModified = childMod,
                            mimeType = childMime,
                            nativeRef = childDocId,
                            parentDocumentId = dirDocId,
                            isPartial = cursor.isPartialDocument(flagsCol)
                        )
                        result.add(item)
                    }
                } ?: throw IOException("Failed to list SAF children for directory '$normalizedDir'")

                if (!isLoading) {
                    dirChildrenByDocId[dirDocId] = result
                    return result
                }

                // Cloud provider reported EXTRA_LOADING=true: NEVER cache incomplete results.
                if (attempt < MAX_LOADING_RETRIES) {
                    try {
                        changeLatch.await(LOADING_RETRY_WAIT_MS, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw DirectoryLoadingException(
                            "SAF directory '$normalizedDir' is still loading; please retry later"
                        )
                    }
                }
            } finally {
                if (registered) {
                    try {
                        contentResolver.unregisterContentObserver(observer)
                    } catch (_: Exception) {
                    }
                }
            }
        }

        throw DirectoryLoadingException(
            "SAF directory '$normalizedDir' is still loading; please retry later"
        )
    }

    private fun queryChildNameExistsFresh(parentDocId: String, displayName: String, relativeDir: String): Boolean? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val key = collisionKey(displayName, relativeDir)
        return try {
            contentResolver.query(
                childrenUri,
                arrayOf(Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.extras?.containsKey(DocumentsContract.EXTRA_ERROR) == true ||
                    cursor.extras?.getBoolean(DocumentsContract.EXTRA_LOADING, false) == true
                ) {
                    return null
                }
                val nameCol = cursor.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
                if (nameCol < 0) return null
                var incomplete = false
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol)
                    if (name.isNullOrBlank()) {
                        incomplete = true
                    } else if (collisionKey(name, relativeDir) == key) {
                        return true
                    }
                }
                if (incomplete) null else false
            }
        } catch (_: Exception) {
            null
        }
    }

    internal enum class ContainmentProbe {
        INSIDE,
        NOT_INSIDE,
        UNKNOWN
    }

    internal fun probeDescendantByFindPath(targetDocId: String): ContainmentProbe {
        if (targetDocId == rootDocId) return ContainmentProbe.NOT_INSIDE
        val candidateUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, targetDocId)
        return try {
            val found = DocumentsContract.findDocumentPath(contentResolver, candidateUri)
            val ids = found?.path
            if (ids.isNullOrEmpty()) {
                ContainmentProbe.UNKNOWN
            } else {
                val rootIdx = ids.indexOf(rootDocId)
                val targetIdx = ids.lastIndexOf(targetDocId)
                if (rootIdx >= 0 && targetIdx > rootIdx) {
                    ContainmentProbe.INSIDE
                } else {
                    ContainmentProbe.NOT_INSIDE
                }
            }
        } catch (_: SecurityException) {
            ContainmentProbe.UNKNOWN
        } catch (_: UnsupportedOperationException) {
            ContainmentProbe.UNKNOWN
        } catch (_: IllegalArgumentException) {
            ContainmentProbe.UNKNOWN
        } catch (_: Exception) {
            ContainmentProbe.UNKNOWN
        }
    }

    internal fun isDocumentAccessibleInTree(targetDocId: String): Boolean {
        if (targetDocId == rootDocId) return true
        val candidateUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, targetDocId)
        return try {
            contentResolver.query(
                candidateUri,
                arrayOf(Document.COLUMN_DOCUMENT_ID),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return false
                val idCol = cursor.getColumnIndex(Document.COLUMN_DOCUMENT_ID)
                if (idCol >= 0 && !cursor.isNull(idCol)) {
                    cursor.getString(idCol) == targetDocId
                } else {
                    true
                }
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    internal enum class WalkContainmentResult {
        FOUND,
        NOT_FOUND,
        INCOMPLETE
    }

    internal fun containsDescendantByWalk(
        targetDocId: String,
        maxDirsVisited: Int = 2000
    ): WalkContainmentResult {
        if (targetDocId == rootDocId) return WalkContainmentResult.NOT_FOUND
        val queue = ArrayDeque<Pair<String, String>>()
        val visitedDocIds = HashSet<String>()
        queue.addLast("" to rootDocId)
        visitedDocIds.add(rootDocId)
        var visitedCount = 0
        var encounteredError = false

        while (queue.isNotEmpty() && visitedCount < maxDirsVisited) {
            val (currentRel, currentDocId) = queue.removeFirst()
            visitedCount++
            val children = try {
                loadChildrenByDocId(currentRel, currentDocId)
            } catch (_: Exception) {
                encounteredError = true
                continue
            }
            for (child in children) {
                if (!child.isDirectory) continue
                val childDocId = child.nativeRef as? String ?: continue
                if (childDocId == targetDocId) return WalkContainmentResult.FOUND
                if (visitedDocIds.add(childDocId)) {
                    queue.addLast(child.relativePath to childDocId)
                }
            }
        }
        return if (encounteredError || queue.isNotEmpty()) {
            WalkContainmentResult.INCOMPLETE
        } else {
            WalkContainmentResult.NOT_FOUND
        }
    }

    private data class RestoreResult(
        val restored: Boolean,
        val preservedDisplayPath: String,
        val otherName: String? = null,
        val documentId: String? = null
    )

    private fun renameDocument(docUri: Uri, newDisplayName: String): Uri {
        return DocumentsContract.renameDocument(contentResolver, docUri, newDisplayName)
            ?: throw IOException("Failed to rename SAF document to '$newDisplayName'")
    }

    private fun restoreBackup(
        backupUri: Uri,
        backupDisplayName: String,
        originalDisplayName: String,
        normalizedDir: String,
        childrenList: MutableList<StorageItem>,
        originalItem: StorageItem
    ): RestoreResult {
        val defaultBackupPath = displayPathFor(joinRelativePath(normalizedDir, backupDisplayName))
        val originalDocId = originalItem.nativeRef
        return try {
            val parentId = originalItem.parentDocumentId ?: resolveDirectory(normalizedDir, createMissing = false)?.docId
            if (parentId == null || queryChildNameExistsFresh(parentId, originalDisplayName, normalizedDir) != false) {
                childrenList.removeAll { it.nativeRef == originalDocId }
                return RestoreResult(restored = false, preservedDisplayPath = defaultBackupPath)
            }
            val restoredUri = DocumentsContract.renameDocument(contentResolver, backupUri, originalDisplayName)
            if (restoredUri == null) {
                childrenList.removeAll { it.nativeRef == originalDocId }
                return RestoreResult(restored = false, preservedDisplayPath = defaultBackupPath)
            }
            val actualRestoredName = queryActualDisplayName(restoredUri)
            if (actualRestoredName != null && matchesName(actualRestoredName, originalDisplayName, normalizedDir)) {
                val restoredDocId = DocumentsContract.getDocumentId(restoredUri)
                childrenList.removeAll { it.nativeRef == originalDocId || it.nativeRef == restoredDocId }
                childrenList.add(
                    originalItem.copy(
                        name = actualRestoredName,
                        relativePath = joinRelativePath(normalizedDir, actualRestoredName),
                        nativeRef = restoredDocId
                    )
                )
                RestoreResult(
                    restored = true,
                    preservedDisplayPath = displayPathFor(joinRelativePath(normalizedDir, actualRestoredName))
                )
            } else {
                childrenList.removeAll { it.nativeRef == originalDocId }
                val preservedPath = if (!actualRestoredName.isNullOrBlank()) {
                    displayPathFor(joinRelativePath(normalizedDir, actualRestoredName))
                } else {
                    restoredUri.toString()
                }
                RestoreResult(restored = false, preservedDisplayPath = preservedPath,
                    otherName = actualRestoredName, documentId = DocumentsContract.getDocumentId(restoredUri))
            }
        } catch (_: Exception) {
            childrenList.removeAll { it.nativeRef == originalDocId }
            RestoreResult(restored = false, preservedDisplayPath = defaultBackupPath)
        }
    }

    private fun createNewDocument(
        parentDocId: String,
        mimeType: String,
        displayName: String,
        normalizedDir: String
    ): Pair<Uri, String> {
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val createdUri = DocumentsContract.createDocument(
            contentResolver,
            parentUri,
            mimeType,
            displayName
        ) ?: throw IOException("Failed to create SAF document '$displayName' in '$normalizedDir'")
        confirmCreatedName(createdUri, displayName, normalizedDir, parentDocId)
        val createdDocId = DocumentsContract.getDocumentId(createdUri)
        return createdUri to createdDocId
    }

    private fun confirmCreatedName(
        uri: Uri, requested: String, relativeDir: String, parentDocId: String, requireComplete: Boolean = false
    ): Pair<String, Boolean> {
        val info = queryDocumentNameAndFlags(uri)
        val actual = info?.name
        if (actual == null || !matchesName(actual, requested, relativeDir)) {
            // A provider may publish a numbered sibling if the requested name was claimed
            // concurrently. Do not cache it as the requested path or delete someone else's entry.
            dirChildrenByDocId.remove(parentDocId)
            val path = displayPathFor(joinRelativePath(relativeDir, requested))
            if (actual == null) throw IOException("Could not confirm the SAF name for '$path'")
            throw IOException("SAF provider returned '$actual' for '$path'; the requested path was not confirmed")
        }
        if (requireComplete) info.requireComplete()
        return actual to info.isPartial
    }

    private fun openWriteStreamForNewDocument(targetUri: Uri, displayName: String): OutputStream {
        try {
            contentResolver.openOutputStream(targetUri, "w")?.let { return it }
        } catch (se: SecurityException) {
            throw se
        } catch (_: UnsupportedOperationException) {
            // Try "wt" fallback below
        } catch (_: IllegalArgumentException) {
            // Try "wt" fallback below
        }

        return contentResolver.openOutputStream(targetUri, "wt")
            ?: throw IOException("Failed to open SAF output stream for '$displayName'")
    }

    private fun Cursor.isPartialDocument(flagsColumn: Int): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && flagsColumn >= 0 && !isNull(flagsColumn) &&
            (getInt(flagsColumn) and Document.FLAG_PARTIAL) != 0

    private data class DocumentNameAndFlags(val name: String?, val isPartial: Boolean) {
        fun requireComplete() {
            if (isPartial) throw IOException("Document provider marked '$name' incomplete")
        }
    }

    private fun queryActualDisplayName(docUri: Uri): String? = queryDocumentNameAndFlags(docUri)?.name

    private fun queryDocumentNameAndFlags(docUri: Uri): DocumentNameAndFlags? {
        return try {
            contentResolver.query(
                docUri,
                arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_FLAGS),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val col = cursor.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
                    val name = if (col >= 0 && !cursor.isNull(col)) {
                        cursor.getString(col)?.takeIf { it.isNotBlank() }
                    } else {
                        null
                    }
                    DocumentNameAndFlags(name, cursor.isPartialDocument(cursor.getColumnIndex(Document.COLUMN_FLAGS)))
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun deleteQuietly(docUri: Uri): Boolean = try {
        DocumentsContract.deleteDocument(contentResolver, docUri)
    } catch (_: Exception) {
        false
    }

    companion object {
        private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
        private const val DEFAULT_MIME_TYPE = "application/octet-stream"
        private const val MAX_LOADING_RETRIES = 3
        private const val LOADING_RETRY_WAIT_MS = 250L
        private const val LINUX_F_SETLEASE = 1024
        private const val LINUX_F_GETLEASE = 1025
        private const val LINUX_F_WRLCK = 1
        private const val LINUX_F_UNLCK = 2

        private val CHILD_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_FLAGS,
            Document.COLUMN_LAST_MODIFIED
        )
    }
}
