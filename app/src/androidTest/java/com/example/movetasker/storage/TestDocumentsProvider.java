package com.example.movetasker.storage;

import android.Manifest;
import android.content.Context;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-test DocumentsProvider written in pure Java because AGP strips kotlin-stdlib from
 * the androidTest APK; providers declared in androidTest/AndroidManifest.xml run in the
 * com.example.movetasker.test process where kotlin-stdlib is absent.
 */
public class TestDocumentsProvider extends DocumentsProvider {

    public static final String AUTHORITY = "com.example.movetasker.test.documents";
    public static final String ROOT_ID = "root";
    public static final String ROOT_DOC_ID = "root:";

    public static final String METHOD_RESET = "test:reset";
    public static final String METHOD_CONFIGURE = "test:configure";
    public static final String METHOD_GET_STATS = "test:get_stats";
    public static final String METHOD_SEED_FILE = "test:seed_file";
    public static final String METHOD_FILE_INFO = "test:file_info";
    public static final String METHOD_LIST_NAMES = "test:list_names";
    public static final String METHOD_GET_DOC_ID = "test:get_doc_id";
    public static final String METHOD_ADD_VIRTUAL_DOC = "test:add_virtual_doc";
    public static final String METHOD_ADD_VIRTUAL_DIR = "test:add_virtual_dir";

    public static final String EXTRA_FAIL_WT_WRITES = "failWtWrites";
    public static final String EXTRA_FAIL_WRITE_PIPE = "failWritePipe";
    public static final String EXTRA_FAIL_SECURITY_ON_WT = "failSecurityOnWt";
    public static final String EXTRA_FAIL_RENAME = "failRename";
    public static final String EXTRA_HIDE_RENAME_FLAG = "hideRenameFlag";
    public static final String EXTRA_FAIL_SECOND_RENAME = "failSecondRename";
    public static final String EXTRA_FAIL_RENAME_AFTER_FIRST = "failRenameAfterFirst";
    public static final String EXTRA_FAIL_SECURITY_ON_RENAME = "failSecurityOnRename";
    public static final String EXTRA_FAIL_SECURITY_ON_SECOND_RENAME = "failSecurityOnSecondRename";
    public static final String EXTRA_SIMULATE_CONCURRENT_CREATE_ON_SECOND_RENAME = "simulateConcurrentCreateOnSecondRename";
    public static final String EXTRA_CONCURRENT_CONTENT = "concurrentContent";
    public static final String EXTRA_OPAQUE_IDS = "opaqueIds";
    public static final String EXTRA_CUSTOM_PREFIX_OPAQUE_IDS = "customPrefixOpaqueIds";
    public static final String EXTRA_PERMISSIVE_IS_CHILD = "permissiveIsChild";
    public static final String EXTRA_DENY_IS_CHILD = "denyIsChild";
    public static final String EXTRA_SUPPORT_FIND_PATH = "supportFindPath";
    public static final String EXTRA_LOADING_FOREVER = "loadingForever";
    public static final String EXTRA_LOADING_ONCE_THEN_NOTIFY = "loadingOnceThenNotify";
    public static final String EXTRA_FAIL_DELETE_DOC_ID = "failDeleteDocId";
    public static final String EXTRA_CORRUPT_PUBLISHED_BYTES = "corruptPublishedBytes";
    public static final String EXTRA_FAIL_READBACK_ON_NAME = "failReadbackOnName";
    public static final String EXTRA_MUTATE_ON_DELETE_BYTES = "mutateOnDeleteBytes";
    public static final String EXTRA_FAIL_CREATE = "failCreate";
    public static final String EXTRA_FAIL_SECURITY_ON_DELETE = "failSecurityOnDelete";
    public static final String EXTRA_REPLACE_ON_READBACK_NAME = "replaceOnReadbackName";
    public static final String EXTRA_REPLACE_ON_READBACK_BYTES = "replaceOnReadbackBytes";
    public static final String EXTRA_RELATIVE_PATH = "relativePath";
    public static final String EXTRA_PARENT_DOC_ID = "parentDocId";
    public static final String EXTRA_DISPLAY_NAME = "displayName";
    public static final String EXTRA_DOC_ID = "docId";
    public static final String EXTRA_BYTES = "bytes";
    public static final String EXTRA_LAST_MODIFIED = "lastModified";
    public static final String EXTRA_EXISTS = "exists";
    public static final String EXTRA_NAMES = "names";
    public static final String EXTRA_TOTAL_QUERY_CHILD = "totalQueryChildCount";
    public static final String EXTRA_QUERY_CHILD_BY_PARENT = "queryChildByParent";
    public static final String EXTRA_DELETE_COUNT = "deleteDocumentCount";
    public static final String EXTRA_CREATE_COUNT = "createDocumentCount";
    public static final String EXTRA_RENAME_COUNT = "renameDocumentCount";
    public static final String EXTRA_WT_OPEN_COUNT = "wtOpenCount";

    public static final Uri AUTHORITY_URI = Uri.parse("content://" + AUTHORITY);
    public static final Uri ROOT_TREE_URI =
            DocumentsContract.buildTreeDocumentUri(AUTHORITY, ROOT_DOC_ID);

    private static final String[] DEFAULT_ROOT_PROJECTION = new String[]{
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_FLAGS,
            Root.COLUMN_TITLE,
            Root.COLUMN_DOCUMENT_ID
    };

    private static final String[] DEFAULT_DOCUMENT_PROJECTION = new String[]{
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
            Document.COLUMN_SIZE
    };

    private static final class VirtualDoc {
        final String docId;
        final String parentDocId;
        String displayName;
        final boolean isDirectory;
        final File backingFile;
        final long lastModified;

        VirtualDoc(
                String docId,
                String parentDocId,
                String displayName,
                boolean isDirectory,
                File backingFile,
                long lastModified
        ) {
            this.docId = docId;
            this.parentDocId = parentDocId;
            this.displayName = displayName;
            this.isDirectory = isDirectory;
            this.backingFile = backingFile;
            this.lastModified = lastModified;
        }
    }

    private File baseDir;
    private volatile boolean failWtWrites = false;
    private volatile boolean failWritePipe = false;
    private volatile boolean failSecurityOnWt = false;
    private volatile boolean failRename = false;
    private volatile boolean hideRenameFlag = false;
    private volatile boolean failSecondRename = false;
    private volatile boolean failRenameAfterFirst = false;
    private volatile boolean failSecurityOnRename = false;
    private volatile boolean failSecurityOnSecondRename = false;
    private volatile boolean simulateConcurrentCreateOnSecondRename = false;
    private volatile byte[] concurrentContent = "third-party".getBytes();
    private volatile boolean opaqueIds = false;
    private volatile boolean customPrefixOpaqueIds = false;
    private volatile boolean permissiveIsChild = false;
    private volatile boolean denyIsChild = false;
    private volatile boolean supportFindPath = false;
    public static final String EXTRA_LISTING_FAULT = "listingFault";
    public static final String EXTRA_PARTIAL_DOC_ID_PREFIX = "partialDocIdPrefix";
    public static final String EXTRA_PARTIAL_ON_READ_PREFIX = "partialOnReadPrefix";
    public static final String EXTRA_FAIL_NEXT_QUERY_ID = "failNextQueryId";
    private volatile String partialDocIdPrefix;
    private volatile String partialOnReadPrefix;
    private volatile String failNextQueryId;
    public static final String EXTRA_ADJUST_BACKUP = "adjustBackup";
    private volatile boolean adjustBackup;
    private volatile String listingFault;
    private volatile boolean loadingForever = false;
    private volatile boolean loadingOnceThenNotify = false;
    private volatile String failDeleteDocId = null;
    private volatile byte[] corruptPublishedBytes = null;
    private volatile String failReadbackOnName = null;
    private volatile byte[] mutateOnDeleteBytes = null;
    private volatile boolean failCreate = false;
    private volatile boolean failSecurityOnDelete = false;
    private volatile String replaceOnReadbackName = null;
    private volatile byte[] replaceOnReadbackBytes = null;

    private final ConcurrentHashMap<String, String> relPathToOpaqueId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> opaqueIdToRelPath = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, VirtualDoc> virtualDocs = new ConcurrentHashMap<>();
    private final AtomicInteger opaqueIdSequence = new AtomicInteger(0);

    private final ConcurrentHashMap<String, AtomicInteger> queryChildCounts = new ConcurrentHashMap<>();
    private final AtomicInteger totalQueryChildCount = new AtomicInteger(0);
    private final AtomicInteger deleteDocumentCount = new AtomicInteger(0);
    private final AtomicInteger createDocumentCount = new AtomicInteger(0);
    private final AtomicInteger renameDocumentCount = new AtomicInteger(0);
    private final AtomicInteger wtOpenCount = new AtomicInteger(0);

    @Override
    public void attachInfo(Context context, ProviderInfo info) {
        ProviderInfo patchedInfo = null;
        if (info != null) {
            patchedInfo = new ProviderInfo(info);
            patchedInfo.exported = true;
            patchedInfo.grantUriPermissions = true;
            patchedInfo.readPermission = Manifest.permission.MANAGE_DOCUMENTS;
            patchedInfo.writePermission = Manifest.permission.MANAGE_DOCUMENTS;
        }
        super.attachInfo(context, patchedInfo);
        // Instrumentation tests run under the target app UID while this provider runs under the
        // test APK UID. Clearing in-process permissions after DocumentsProvider.attachInfo lets
        // tests exercise the real ContentResolver + DocumentsContract + DocumentsProvider IPC path.
        setReadPermission(null);
        setWritePermission(null);
    }

    @Override
    public boolean onCreate() {
        Context ctx = getContext();
        if (ctx == null) return false;
        baseDir = new File(ctx.getCacheDir(), "test_documents_provider_root");
        if (!baseDir.exists()) {
            baseDir.mkdirs();
        }
        return true;
    }

    @Override
    public boolean isChildDocument(String parentDocumentId, String documentId) {
        if (parentDocumentId == null || documentId == null) return false;
        if (parentDocumentId.equals(documentId)) return true;
        if (denyIsChild) return false;
        if (permissiveIsChild) return true;
        if (virtualDocs.containsKey(documentId)) {
            VirtualDoc cur = virtualDocs.get(documentId);
            int guard = 0;
            while (cur != null && guard++ < 64) {
                if (parentDocumentId.equals(cur.parentDocId)) {
                    return true;
                }
                cur = virtualDocs.get(cur.parentDocId);
            }
        }
        if (opaqueIds || customPrefixOpaqueIds) {
            try {
                File parentFile = docIdToFile(parentDocumentId).getCanonicalFile();
                File childFile = docIdToFile(documentId).getCanonicalFile();
                String parentPath = parentFile.getPath();
                String childPath = childFile.getPath();
                return childPath.startsWith(parentPath + File.separator);
            } catch (IOException e) {
                return false;
            }
        }
        if (ROOT_DOC_ID.equals(parentDocumentId)) {
            return documentId.startsWith(ROOT_DOC_ID);
        }
        return documentId.startsWith(parentDocumentId + "/");
    }

    @Override
    public DocumentsContract.Path findDocumentPath(String parentDocumentId, String childDocumentId)
            throws FileNotFoundException {
        if (!supportFindPath) {
            throw new UnsupportedOperationException("findDocumentPath not enabled in TestDocumentsProvider");
        }
        File parentFile = (parentDocumentId != null) ? docIdToFile(parentDocumentId) : baseDir;
        File childFile = docIdToFile(childDocumentId);
        if (!parentFile.exists() || !childFile.exists()) {
            throw new FileNotFoundException("Missing document for findDocumentPath");
        }
        try {
            String parentPath = parentFile.getCanonicalPath();
            String childPath = childFile.getCanonicalPath();
            if (!childPath.equals(parentPath) && !childPath.startsWith(parentPath + File.separator)) {
                throw new SecurityException("Not a descendant: " + childDocumentId);
            }
            List<String> pathIds = new ArrayList<>();
            File cursor = childFile.getCanonicalFile();
            File stopAt = parentFile.getCanonicalFile();
            while (true) {
                pathIds.add(0, docIdForFile(cursor));
                if (cursor.equals(stopAt)) break;
                cursor = cursor.getParentFile();
                if (cursor == null) {
                    throw new FileNotFoundException("Broken ancestry");
                }
            }
            return new DocumentsContract.Path(parentDocumentId == null ? ROOT_ID : null, pathIds);
        } catch (IOException e) {
            FileNotFoundException fnfe = new FileNotFoundException("Failed to resolve path");
            fnfe.initCause(e);
            throw fnfe;
        }
    }

    @Override
    public Cursor queryRoots(String[] projection) {
        MatrixCursor cursor = new MatrixCursor(
                projection != null ? projection : DEFAULT_ROOT_PROJECTION);
        cursor.newRow()
                .add(Root.COLUMN_ROOT_ID, ROOT_ID)
                .add(Root.COLUMN_DOCUMENT_ID, ROOT_DOC_ID)
                .add(Root.COLUMN_TITLE, "Test SAF Root")
                .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE | Root.FLAG_SUPPORTS_IS_CHILD);
        return cursor;
    }

    @Override
    public Cursor queryDocument(String documentId, String[] projection) throws FileNotFoundException {
        if (documentId.equals(failNextQueryId)) {
            failNextQueryId = null;
            throw new FileNotFoundException("Simulated document query failure");
        }
        VirtualDoc vdoc = virtualDocs.get(documentId);
        if (vdoc != null) {
            MatrixCursor cursor = new MatrixCursor(
                    projection != null ? projection : DEFAULT_DOCUMENT_PROJECTION);
            includeVirtualDoc(cursor, vdoc);
            return cursor;
        }
        File file = docIdToFile(documentId);
        if (!file.exists()) {
            throw new FileNotFoundException("Document not found: " + documentId);
        }
        MatrixCursor cursor = new MatrixCursor(
                projection != null ? projection : DEFAULT_DOCUMENT_PROJECTION);
        includeFile(cursor, documentId, file);
        return cursor;
    }

    @Override
    public Cursor queryChildDocuments(
            String parentDocumentId,
            String[] projection,
            String sortOrder
    ) throws FileNotFoundException {
        totalQueryChildCount.incrementAndGet();
        AtomicInteger counter = queryChildCounts.get(parentDocumentId);
        if (counter == null) {
            AtomicInteger created = new AtomicInteger(0);
            AtomicInteger existing = queryChildCounts.putIfAbsent(parentDocumentId, created);
            counter = existing != null ? existing : created;
        }
        counter.incrementAndGet();

        List<String> columns = new ArrayList<>(Arrays.asList(projection != null ? projection : DEFAULT_DOCUMENT_PROJECTION));
        if ("missing-size".equals(listingFault)) columns.remove(Document.COLUMN_SIZE);
        if ("missing-modified".equals(listingFault)) columns.remove(Document.COLUMN_LAST_MODIFIED);
        MatrixCursor cursor = new MatrixCursor(columns.toArray(new String[0]));
        if ("error".equals(listingFault)) {
            Bundle extras = new Bundle();
            extras.putString(DocumentsContract.EXTRA_ERROR, "Test backend unavailable");
            cursor.setExtras(extras);
            return cursor;
        }
        if ("missing-id".equals(listingFault)) {
            MatrixCursor.RowBuilder row = cursor.newRow();
            for (String column : cursor.getColumnNames()) {
                row.add(DocumentsContract.Document.COLUMN_DISPLAY_NAME.equals(column) ? "photo.txt" :
                        DocumentsContract.Document.COLUMN_MIME_TYPE.equals(column) ? "text/plain" : null);
            }
            return cursor;
        }
        if (loadingForever) {
            Bundle extras = new Bundle();
            extras.putBoolean(DocumentsContract.EXTRA_LOADING, true);
            cursor.setExtras(extras);
            return cursor;
        }
        if (loadingOnceThenNotify) {
            loadingOnceThenNotify = false;
            Bundle extras = new Bundle();
            extras.putBoolean(DocumentsContract.EXTRA_LOADING, true);
            cursor.setExtras(extras);
            final Context ctx = getContext();
            final Uri notifyUri = DocumentsContract.buildChildDocumentsUri(AUTHORITY, parentDocumentId);
            final Uri treeNotifyUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                    DocumentsContract.buildTreeDocumentUri(AUTHORITY, parentDocumentId),
                    parentDocumentId
            );
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(50L);
                    } catch (InterruptedException ignored) {
                    }
                    if (ctx != null) {
                        ctx.getContentResolver().notifyChange(notifyUri, null);
                        ctx.getContentResolver().notifyChange(treeNotifyUri, null);
                    }
                }
            }).start();
            return cursor;
        }
        VirtualDoc parentVdir = virtualDocs.get(parentDocumentId);
        if (parentVdir != null && parentVdir.isDirectory) {
            List<VirtualDoc> sortedVirtual = new ArrayList<>();
            for (VirtualDoc vdoc : virtualDocs.values()) {
                if (parentDocumentId.equals(vdoc.parentDocId)) {
                    sortedVirtual.add(vdoc);
                }
            }
            sortedVirtual.sort(new Comparator<VirtualDoc>() {
                @Override
                public int compare(VirtualDoc a, VirtualDoc b) {
                    return a.docId.compareTo(b.docId);
                }
            });
            for (VirtualDoc vdoc : sortedVirtual) {
                includeVirtualDoc(cursor, vdoc);
            }
            return cursor;
        }
        File parentFile = docIdToFile(parentDocumentId);
        if (!parentFile.exists() || !parentFile.isDirectory()) {
            throw new FileNotFoundException("Parent directory not found: " + parentDocumentId);
        }

        File[] children = parentFile.listFiles();
        if (children != null) {
            Arrays.sort(children, new Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    return a.getName().compareTo(b.getName());
                }
            });
            for (File child : children) {
                String childDocId = (opaqueIds || customPrefixOpaqueIds)
                        ? docIdForFile(child)
                        : childDocId(parentDocumentId, child.getName());
                includeFile(cursor, childDocId, child);
            }
        }
        if (!virtualDocs.isEmpty()) {
            List<VirtualDoc> sortedVirtual = new ArrayList<>();
            for (VirtualDoc vdoc : virtualDocs.values()) {
                if (parentDocumentId.equals(vdoc.parentDocId)) {
                    sortedVirtual.add(vdoc);
                }
            }
            sortedVirtual.sort(new Comparator<VirtualDoc>() {
                @Override
                public int compare(VirtualDoc a, VirtualDoc b) {
                    return a.docId.compareTo(b.docId);
                }
            });
            for (VirtualDoc vdoc : sortedVirtual) {
                includeVirtualDoc(cursor, vdoc);
            }
        }
        return cursor;
    }

    @Override
    public String createDocument(String parentDocumentId, String mimeType, String displayName)
            throws FileNotFoundException {
        if (failCreate) {
            throw new FileNotFoundException("Simulated provider refusing createDocument for " + displayName);
        }
        File parentFile = docIdToFile(parentDocumentId);
        if (!parentFile.exists() || !parentFile.isDirectory()) {
            throw new FileNotFoundException("Parent directory not found: " + parentDocumentId);
        }
        File target = new File(parentFile, displayName);
        if (Document.MIME_TYPE_DIR.equals(mimeType)) {
            if (!target.exists() && !target.mkdir()) {
                throw new FileNotFoundException("Failed to create directory: " + displayName);
            }
        } else {
            try {
                if (!target.exists() && !target.createNewFile()) {
                    throw new FileNotFoundException("Failed to create file: " + displayName);
                }
            } catch (IOException e) {
                FileNotFoundException fnfe = new FileNotFoundException("Failed to create file: " + displayName);
                fnfe.initCause(e);
                throw fnfe;
            }
        }
        createDocumentCount.incrementAndGet();
        return opaqueIds ? docIdForFile(target) : childDocId(parentDocumentId, target.getName());
    }

    @Override
    public String renameDocument(String documentId, String displayName) throws FileNotFoundException {
        if (failSecurityOnRename) {
            throw new SecurityException("Simulated revoked SAF permission on rename");
        }
        int attempt = renameDocumentCount.incrementAndGet();
        if (failSecurityOnSecondRename && attempt >= 2) {
            throw new SecurityException("Simulated revoked SAF permission during publish/restore");
        }
        if (failRename) {
            throw new UnsupportedOperationException("Simulated provider does not support renameDocument");
        }
        if (failRenameAfterFirst && attempt >= 2) {
            throw new FileNotFoundException("Simulated rename failure on attempt " + attempt);
        }
        if (failSecondRename && attempt == 2) {
            throw new FileNotFoundException("Simulated second rename failure for rollback test");
        }
        VirtualDoc vdoc = virtualDocs.get(documentId);
        if (vdoc != null) {
            vdoc.displayName = displayName;
            return vdoc.docId;
        }
        File source = docIdToFile(documentId);
        if (!source.exists()) {
            throw new FileNotFoundException("Document not found for rename: " + documentId);
        }
        File parent = source.getParentFile();
        if (parent == null) {
            throw new FileNotFoundException("Cannot rename root document: " + documentId);
        }
        if (simulateConcurrentCreateOnSecondRename && attempt == 2) {
            File racedFile = new File(parent, displayName);
            try (FileOutputStream fos = new FileOutputStream(racedFile)) {
                fos.write(concurrentContent != null ? concurrentContent : new byte[0]);
                fos.flush();
            } catch (IOException e) {
                FileNotFoundException fnfe = new FileNotFoundException("Failed to simulate raced file");
                fnfe.initCause(e);
                throw fnfe;
            }
            String disambiguated = disambiguateDisplayName(parent, displayName);
            File disambiguatedDest = new File(parent, disambiguated);
            if (!source.renameTo(disambiguatedDest)) {
                throw new FileNotFoundException("Failed to rename to disambiguated name: " + disambiguated);
            }
            if (source.getName().startsWith(".movetasker.tmp.")) {
                // The path-based URI returned below can now refer to another writer's file.
                try {
                    File peer = File.createTempFile("raced-sibling", ".tmp", parent);
                    java.nio.file.Files.write(peer.toPath(),
                            "peer at numbered path".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    java.nio.file.Files.move(peer.toPath(), disambiguatedDest.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    throw new FileNotFoundException("Failed to replace numbered fixture: " + e);
                }
            }
            if (opaqueIds) {
                return docIdForFile(disambiguatedDest);
            }
            String parentDocId = parentDocIdOf(documentId);
            return childDocId(parentDocId, disambiguatedDest.getName());
        }
        if (adjustBackup && displayName.startsWith(".movetasker.bak.")) {
            displayName += ".provider";
            failNextQueryId = childDocId(parentDocIdOf(documentId), displayName);
        }
        File dest = new File(parent, displayName);
        if (dest.exists()) {
            throw new FileNotFoundException("Target already exists for rename: " + displayName);
        }
        if (!source.renameTo(dest)) {
            throw new FileNotFoundException("Failed to rename " + documentId + " to " + displayName);
        }
        byte[] corrupt = corruptPublishedBytes;
        if (corrupt != null && attempt == 2) {
            corruptPublishedBytes = null;
            try (FileOutputStream fos = new FileOutputStream(dest)) {
                fos.write(corrupt);
                fos.flush();
            } catch (IOException ignored) {
            }
        }
        if (opaqueIds) {
            return docIdForFile(dest);
        }
        String parentDocId = parentDocIdOf(documentId);
        return childDocId(parentDocId, dest.getName());
    }

    @Override
    public void deleteDocument(String documentId) throws FileNotFoundException {
        if (failSecurityOnDelete) {
            throw new SecurityException("Simulated revoked SAF permission on deleteDocument");
        }
        String blockedId = failDeleteDocId;
        if (blockedId != null && blockedId.equals(documentId)) {
            throw new FileNotFoundException("Simulated transient delete failure for " + documentId);
        }
        VirtualDoc vdoc = virtualDocs.remove(documentId);
        if (vdoc != null) {
            if (vdoc.backingFile != null && vdoc.backingFile.exists()) {
                vdoc.backingFile.delete();
            }
            deleteDocumentCount.incrementAndGet();
            return;
        }
        File file = docIdToFile(documentId);
        if (!file.exists()) {
            throw new FileNotFoundException("Document not found: " + documentId);
        }
        byte[] mutateBytes = mutateOnDeleteBytes;
        if (mutateBytes != null && file.isFile()) {
            mutateOnDeleteBytes = null;
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file, "rw")) {
                raf.seek(0L);
                raf.write(mutateBytes);
                raf.setLength(mutateBytes.length);
                raf.getFD().sync();
            } catch (IOException ignored) {
            }
        }
        boolean deleted = deleteRecursively(file);
        if (!deleted) {
            throw new FileNotFoundException("Failed to delete document: " + documentId);
        }
        deleteDocumentCount.incrementAndGet();
    }

    @Override
    public ParcelFileDescriptor openDocument(
            String documentId,
            String mode,
            CancellationSignal signal
    ) throws FileNotFoundException {
        VirtualDoc vdoc = virtualDocs.get(documentId);
        if (vdoc != null) {
            return ParcelFileDescriptor.open(vdoc.backingFile, ParcelFileDescriptor.parseMode(mode));
        }
        File file = docIdToFile(documentId);
        if (!file.exists()) {
            throw new FileNotFoundException("Document not found: " + documentId);
        }
        boolean isWrite = mode != null && mode.contains("w");
        String prefix = partialOnReadPrefix;
        if (!isWrite && prefix != null && documentId.startsWith(prefix)) {
            partialDocIdPrefix = documentId;
            partialOnReadPrefix = null;
        }
        String blockedReadName = failReadbackOnName;
        if (!isWrite && blockedReadName != null && blockedReadName.equals(file.getName())) {
            throw new FileNotFoundException("Simulated unreadable published destination: " + documentId);
        }
        String replaceName = replaceOnReadbackName;
        byte[] replaceBytes = replaceOnReadbackBytes;
        if (!isWrite && replaceName != null && replaceBytes != null && replaceName.equals(file.getName())) {
            replaceOnReadbackName = null;
            replaceOnReadbackBytes = null;
            File parent = file.getParentFile();
            if (parent != null) {
                File thirdPartyTmp = new File(parent, ".thirdparty." + System.nanoTime());
                try (FileOutputStream fos = new FileOutputStream(thirdPartyTmp)) {
                    fos.write(replaceBytes);
                    fos.flush();
                } catch (IOException ignored) {
                }
                if (thirdPartyTmp.exists()) {
                    file.delete();
                    thirdPartyTmp.renameTo(file);
                }
            }
        }
        if (isWrite && mode.contains("t")) {
            wtOpenCount.incrementAndGet();
            if (failSecurityOnWt) {
                throw new SecurityException("Simulated revoked SAF permission");
            }
            if (failWtWrites) {
                throw new UnsupportedOperationException("Simulated provider does not support wt mode");
            }
        }
        if (isWrite && failWritePipe) {
            try {
                ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                // Close the read end immediately so client writes/flushes fail with EPIPE IOException.
                pipe[0].close();
                return pipe[1];
            } catch (IOException e) {
                FileNotFoundException fnfe = new FileNotFoundException("Failed to create failing pipe");
                fnfe.initCause(e);
                throw fnfe;
            }
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode));
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (METHOD_RESET.equals(method)) {
            resetState();
            return new Bundle();
        }
        if (METHOD_CONFIGURE.equals(method)) {
            if (extras != null) {
                if (extras.containsKey(EXTRA_PARTIAL_DOC_ID_PREFIX)) {
                    partialDocIdPrefix = extras.getString(EXTRA_PARTIAL_DOC_ID_PREFIX);
                }
                if (extras.containsKey(EXTRA_PARTIAL_ON_READ_PREFIX)) {
                    partialOnReadPrefix = extras.getString(EXTRA_PARTIAL_ON_READ_PREFIX);
                }
                if (extras.containsKey(EXTRA_ADJUST_BACKUP)) {
                    adjustBackup = extras.getBoolean(EXTRA_ADJUST_BACKUP);
                }
                if (extras.containsKey(EXTRA_FAIL_NEXT_QUERY_ID)) {
                    failNextQueryId = extras.getString(EXTRA_FAIL_NEXT_QUERY_ID);
                }
                if (extras.containsKey(EXTRA_FAIL_WT_WRITES)) {
                    failWtWrites = extras.getBoolean(EXTRA_FAIL_WT_WRITES);
                }
                if (extras.containsKey(EXTRA_FAIL_WRITE_PIPE)) {
                    failWritePipe = extras.getBoolean(EXTRA_FAIL_WRITE_PIPE);
                }
                if (extras.containsKey(EXTRA_FAIL_SECURITY_ON_WT)) {
                    failSecurityOnWt = extras.getBoolean(EXTRA_FAIL_SECURITY_ON_WT);
                }
                if (extras.containsKey(EXTRA_FAIL_RENAME)) {
                    failRename = extras.getBoolean(EXTRA_FAIL_RENAME);
                }
                if (extras.containsKey(EXTRA_HIDE_RENAME_FLAG)) {
                    hideRenameFlag = extras.getBoolean(EXTRA_HIDE_RENAME_FLAG);
                }
                if (extras.containsKey(EXTRA_FAIL_SECOND_RENAME)) {
                    failSecondRename = extras.getBoolean(EXTRA_FAIL_SECOND_RENAME);
                }
                if (extras.containsKey(EXTRA_FAIL_RENAME_AFTER_FIRST)) {
                    failRenameAfterFirst = extras.getBoolean(EXTRA_FAIL_RENAME_AFTER_FIRST);
                }
                if (extras.containsKey(EXTRA_FAIL_SECURITY_ON_RENAME)) {
                    failSecurityOnRename = extras.getBoolean(EXTRA_FAIL_SECURITY_ON_RENAME);
                }
                if (extras.containsKey(EXTRA_FAIL_SECURITY_ON_SECOND_RENAME)) {
                    failSecurityOnSecondRename = extras.getBoolean(EXTRA_FAIL_SECURITY_ON_SECOND_RENAME);
                }
                if (extras.containsKey(EXTRA_SIMULATE_CONCURRENT_CREATE_ON_SECOND_RENAME)) {
                    simulateConcurrentCreateOnSecondRename =
                            extras.getBoolean(EXTRA_SIMULATE_CONCURRENT_CREATE_ON_SECOND_RENAME);
                }
                if (extras.containsKey(EXTRA_CONCURRENT_CONTENT)) {
                    concurrentContent = extras.getByteArray(EXTRA_CONCURRENT_CONTENT);
                }
                if (extras.containsKey(EXTRA_OPAQUE_IDS)) {
                    opaqueIds = extras.getBoolean(EXTRA_OPAQUE_IDS);
                }
                if (extras.containsKey(EXTRA_CUSTOM_PREFIX_OPAQUE_IDS)) {
                    customPrefixOpaqueIds = extras.getBoolean(EXTRA_CUSTOM_PREFIX_OPAQUE_IDS);
                }
                if (extras.containsKey(EXTRA_PERMISSIVE_IS_CHILD)) {
                    permissiveIsChild = extras.getBoolean(EXTRA_PERMISSIVE_IS_CHILD);
                }
                if (extras.containsKey(EXTRA_DENY_IS_CHILD)) {
                    denyIsChild = extras.getBoolean(EXTRA_DENY_IS_CHILD);
                }
                if (extras.containsKey(EXTRA_SUPPORT_FIND_PATH)) {
                    supportFindPath = extras.getBoolean(EXTRA_SUPPORT_FIND_PATH);
                }
                if (extras.containsKey(EXTRA_LISTING_FAULT)) {
                    listingFault = extras.getString(EXTRA_LISTING_FAULT);
                }
                if (extras.containsKey(EXTRA_LOADING_FOREVER)) {
                    loadingForever = extras.getBoolean(EXTRA_LOADING_FOREVER);
                }
                if (extras.containsKey(EXTRA_LOADING_ONCE_THEN_NOTIFY)) {
                    loadingOnceThenNotify = extras.getBoolean(EXTRA_LOADING_ONCE_THEN_NOTIFY);
                }
                if (extras.containsKey(EXTRA_FAIL_DELETE_DOC_ID)) {
                    String val = extras.getString(EXTRA_FAIL_DELETE_DOC_ID);
                    failDeleteDocId = (val == null || val.isEmpty()) ? null : val;
                }
                if (extras.containsKey(EXTRA_CORRUPT_PUBLISHED_BYTES)) {
                    corruptPublishedBytes = extras.getByteArray(EXTRA_CORRUPT_PUBLISHED_BYTES);
                }
                if (extras.containsKey(EXTRA_FAIL_READBACK_ON_NAME)) {
                    String val = extras.getString(EXTRA_FAIL_READBACK_ON_NAME);
                    failReadbackOnName = (val == null || val.isEmpty()) ? null : val;
                }
                if (extras.containsKey(EXTRA_MUTATE_ON_DELETE_BYTES)) {
                    mutateOnDeleteBytes = extras.getByteArray(EXTRA_MUTATE_ON_DELETE_BYTES);
                }
                if (extras.containsKey(EXTRA_FAIL_CREATE)) {
                    failCreate = extras.getBoolean(EXTRA_FAIL_CREATE);
                }
                if (extras.containsKey(EXTRA_FAIL_SECURITY_ON_DELETE)) {
                    failSecurityOnDelete = extras.getBoolean(EXTRA_FAIL_SECURITY_ON_DELETE);
                }
                if (extras.containsKey(EXTRA_REPLACE_ON_READBACK_NAME)) {
                    String val = extras.getString(EXTRA_REPLACE_ON_READBACK_NAME);
                    replaceOnReadbackName = (val == null || val.isEmpty()) ? null : val;
                }
                if (extras.containsKey(EXTRA_REPLACE_ON_READBACK_BYTES)) {
                    replaceOnReadbackBytes = extras.getByteArray(EXTRA_REPLACE_ON_READBACK_BYTES);
                }
            }
            return new Bundle();
        }
        if (METHOD_GET_STATS.equals(method)) {
            Bundle byParent = new Bundle();
            for (Map.Entry<String, AtomicInteger> entry : queryChildCounts.entrySet()) {
                byParent.putInt(entry.getKey(), entry.getValue().get());
            }
            Bundle result = new Bundle();
            result.putInt(EXTRA_TOTAL_QUERY_CHILD, totalQueryChildCount.get());
            result.putInt(EXTRA_DELETE_COUNT, deleteDocumentCount.get());
            result.putInt(EXTRA_CREATE_COUNT, createDocumentCount.get());
            result.putInt(EXTRA_RENAME_COUNT, renameDocumentCount.get());
            result.putInt(EXTRA_WT_OPEN_COUNT, wtOpenCount.get());
            result.putBundle(EXTRA_QUERY_CHILD_BY_PARENT, byParent);
            return result;
        }
        if (METHOD_SEED_FILE.equals(method)) {
            String relPath = extras != null ? extras.getString(EXTRA_RELATIVE_PATH) : null;
            if (relPath == null) {
                throw new IllegalArgumentException("Missing relativePath");
            }
            byte[] bytes = extras.getByteArray(EXTRA_BYTES);
            if (bytes == null) bytes = new byte[0];
            File target = new File(baseDir, relPath);
            File parent = target.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            try (FileOutputStream fos = new FileOutputStream(target)) {
                fos.write(bytes);
                fos.flush();
            } catch (IOException e) {
                throw new RuntimeException("Failed to seed file: " + relPath, e);
            }
            if (extras.containsKey(EXTRA_LAST_MODIFIED)) {
                target.setLastModified(extras.getLong(EXTRA_LAST_MODIFIED));
            }
            return new Bundle();
        }
        if (METHOD_FILE_INFO.equals(method)) {
            String relPath = extras != null ? extras.getString(EXTRA_RELATIVE_PATH) : null;
            if (relPath == null) {
                throw new IllegalArgumentException("Missing relativePath");
            }
            File target = new File(baseDir, relPath);
            Bundle result = new Bundle();
            result.putBoolean(EXTRA_EXISTS, target.exists());
            if (target.exists() && target.isFile()) {
                result.putByteArray(EXTRA_BYTES, readAllBytes(target));
            }
            return result;
        }
        if (METHOD_LIST_NAMES.equals(method)) {
            String relPath = extras != null ? extras.getString(EXTRA_RELATIVE_PATH, "") : "";
            File dir = (relPath == null || relPath.isEmpty()) ? baseDir : new File(baseDir, relPath);
            String[] names = dir.exists() && dir.isDirectory() ? dir.list() : new String[0];
            if (names == null) {
                names = new String[0];
            }
            Arrays.sort(names);
            Bundle result = new Bundle();
            result.putStringArray(EXTRA_NAMES, names);
            return result;
        }
        if (METHOD_GET_DOC_ID.equals(method)) {
            String relPath = extras != null ? extras.getString(EXTRA_RELATIVE_PATH, "") : "";
            File target = (relPath == null || relPath.isEmpty()) ? baseDir : new File(baseDir, relPath);
            Bundle result = new Bundle();
            result.putString(EXTRA_DOC_ID, docIdForFile(target));
            return result;
        }
        if (METHOD_ADD_VIRTUAL_DOC.equals(method)) {
            String docId = extras != null ? extras.getString(EXTRA_DOC_ID) : null;
            String parentDocId = extras != null ? extras.getString(EXTRA_PARENT_DOC_ID, ROOT_DOC_ID) : ROOT_DOC_ID;
            String displayName = extras != null ? extras.getString(EXTRA_DISPLAY_NAME) : null;
            byte[] bytes = extras != null ? extras.getByteArray(EXTRA_BYTES) : null;
            long lastMod = extras != null ? extras.getLong(EXTRA_LAST_MODIFIED, 1_700_000_000_000L) : 1_700_000_000_000L;
            if (docId == null || displayName == null) {
                throw new IllegalArgumentException("Missing docId or displayName");
            }
            if (bytes == null) bytes = new byte[0];
            File virtualDir = new File(baseDir.getParentFile(), "test_documents_provider_virtual");
            if (!virtualDir.exists()) {
                virtualDir.mkdirs();
            }
            File backing = new File(virtualDir, docId.replaceAll("[^a-zA-Z0-9._-]", "_"));
            try (FileOutputStream fos = new FileOutputStream(backing)) {
                fos.write(bytes);
                fos.flush();
            } catch (IOException e) {
                throw new RuntimeException("Failed to create virtual doc backing file", e);
            }
            virtualDocs.put(docId, new VirtualDoc(docId, parentDocId, displayName, false, backing, lastMod));
            return new Bundle();
        }
        if (METHOD_ADD_VIRTUAL_DIR.equals(method)) {
            String docId = extras != null ? extras.getString(EXTRA_DOC_ID) : null;
            String parentDocId = extras != null ? extras.getString(EXTRA_PARENT_DOC_ID, ROOT_DOC_ID) : ROOT_DOC_ID;
            String displayName = extras != null ? extras.getString(EXTRA_DISPLAY_NAME) : null;
            if (docId == null || displayName == null) {
                throw new IllegalArgumentException("Missing docId or displayName");
            }
            virtualDocs.put(docId, new VirtualDoc(docId, parentDocId, displayName, true, null, 1_700_000_000_000L));
            return new Bundle();
        }
        return super.call(method, arg, extras);
    }

    private void resetState() {
        failWtWrites = false;
        failWritePipe = false;
        failSecurityOnWt = false;
        failRename = false;
        hideRenameFlag = false;
        failSecondRename = false;
        failRenameAfterFirst = false;
        failSecurityOnRename = false;
        failSecurityOnSecondRename = false;
        simulateConcurrentCreateOnSecondRename = false;
        concurrentContent = "third-party".getBytes();
        opaqueIds = false;
        customPrefixOpaqueIds = false;
        permissiveIsChild = false;
        denyIsChild = false;
        supportFindPath = false;
        listingFault = null;
        partialDocIdPrefix = null;
        partialOnReadPrefix = null;
        failNextQueryId = null;
        adjustBackup = false;
        loadingForever = false;
        loadingOnceThenNotify = false;
        failDeleteDocId = null;
        corruptPublishedBytes = null;
        failReadbackOnName = null;
        mutateOnDeleteBytes = null;
        failCreate = false;
        failSecurityOnDelete = false;
        replaceOnReadbackName = null;
        replaceOnReadbackBytes = null;
        relPathToOpaqueId.clear();
        opaqueIdToRelPath.clear();
        virtualDocs.clear();
        opaqueIdSequence.set(0);
        queryChildCounts.clear();
        totalQueryChildCount.set(0);
        deleteDocumentCount.set(0);
        createDocumentCount.set(0);
        renameDocumentCount.set(0);
        wtOpenCount.set(0);
        if (baseDir.exists()) {
            deleteRecursively(baseDir);
        }
        if (!baseDir.mkdirs() && !baseDir.isDirectory()) {
            throw new IllegalStateException("Failed to reset TestDocumentsProvider root dir");
        }
    }

    private String docIdForFile(File file) {
        String relPath = relativePathForFile(file);
        if (!opaqueIds && !customPrefixOpaqueIds) {
            return relPath.isEmpty() ? ROOT_DOC_ID : (ROOT_DOC_ID + relPath);
        }
        String existing = relPathToOpaqueId.get(relPath);
        if (existing != null) return existing;
        int seq = opaqueIdSequence.incrementAndGet();
        String generated = customPrefixOpaqueIds ? ("vol" + seq + ":node-" + seq) : ("opaque-" + seq);
        String prev = relPathToOpaqueId.putIfAbsent(relPath, generated);
        if (prev != null) return prev;
        opaqueIdToRelPath.put(generated, relPath);
        return generated;
    }

    private String relativePathForFile(File file) {
        try {
            String basePath = baseDir.getCanonicalPath();
            String targetPath = file.getCanonicalPath();
            if (targetPath.equals(basePath)) return "";
            if (targetPath.startsWith(basePath + File.separator)) {
                return targetPath.substring(basePath.length() + 1).replace(File.separatorChar, '/');
            }
        } catch (IOException ignored) {
        }
        return "";
    }

    private String disambiguateDisplayName(File parent, String displayName) {
        int dot = displayName.lastIndexOf('.');
        String stem = (dot > 0) ? displayName.substring(0, dot) : displayName;
        String ext = (dot > 0) ? displayName.substring(dot) : "";
        for (int i = 1; i < 1000; i++) {
            String candidate = stem + " (" + i + ")" + ext;
            if (!new File(parent, candidate).exists()) {
                return candidate;
            }
        }
        return displayName + "_conflict";
    }

    private File docIdToFile(String documentId) throws FileNotFoundException {
        if (documentId == null) {
            throw new FileNotFoundException("Null documentId");
        }
        if (opaqueIdToRelPath.containsKey(documentId)) {
            String rel = opaqueIdToRelPath.get(documentId);
            return (rel == null || rel.isEmpty()) ? baseDir : new File(baseDir, rel);
        }
        if (!documentId.startsWith(ROOT_DOC_ID)) {
            throw new FileNotFoundException("Unknown documentId: " + documentId);
        }
        String relPath = documentId.substring(ROOT_DOC_ID.length());
        while (relPath.startsWith("/")) {
            relPath = relPath.substring(1);
        }
        return relPath.isEmpty() ? baseDir : new File(baseDir, relPath);
    }

    private String childDocId(String parentDocumentId, String childName) {
        if (ROOT_DOC_ID.equals(parentDocumentId)) {
            return ROOT_DOC_ID + childName;
        }
        return parentDocumentId + "/" + childName;
    }

    private String parentDocIdOf(String documentId) {
        if (documentId == null || !documentId.startsWith(ROOT_DOC_ID)) {
            return ROOT_DOC_ID;
        }
        String rel = documentId.substring(ROOT_DOC_ID.length());
        int lastSlash = rel.lastIndexOf('/');
        if (lastSlash < 0) {
            return ROOT_DOC_ID;
        }
        return ROOT_DOC_ID + rel.substring(0, lastSlash);
    }

    private void includeVirtualDoc(MatrixCursor cursor, VirtualDoc vdoc) {
        String mimeType = vdoc.isDirectory ? Document.MIME_TYPE_DIR : guessMimeType(vdoc.displayName);
        int flags = Document.FLAG_SUPPORTS_DELETE | (hideRenameFlag ? 0 : Document.FLAG_SUPPORTS_RENAME);
        flags |= vdoc.isDirectory ? Document.FLAG_DIR_SUPPORTS_CREATE : Document.FLAG_SUPPORTS_WRITE;
        long size = (vdoc.isDirectory || vdoc.backingFile == null) ? 0L : vdoc.backingFile.length();
        cursor.newRow()
                .add(Document.COLUMN_DOCUMENT_ID, vdoc.docId)
                .add(Document.COLUMN_DISPLAY_NAME, vdoc.displayName)
                .add(Document.COLUMN_MIME_TYPE, mimeType)
                .add(Document.COLUMN_LAST_MODIFIED, vdoc.lastModified)
                .add(Document.COLUMN_FLAGS, flags)
                .add(Document.COLUMN_SIZE, size);
    }

    private void includeFile(MatrixCursor cursor, String documentId, File file) {
        boolean isDir = file.isDirectory();
        String mimeType = isDir ? Document.MIME_TYPE_DIR : guessMimeType(file.getName());
        int flags = Document.FLAG_SUPPORTS_DELETE | (hideRenameFlag ? 0 : Document.FLAG_SUPPORTS_RENAME);
        flags |= isDir ? Document.FLAG_DIR_SUPPORTS_CREATE : Document.FLAG_SUPPORTS_WRITE;
        String partialPrefix = partialDocIdPrefix;
        if (partialPrefix != null && documentId.startsWith(partialPrefix) &&
                android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            flags |= Document.FLAG_PARTIAL;
        }
        String displayName = ROOT_DOC_ID.equals(documentId) ? "Test SAF Root" : file.getName();
        cursor.newRow()
                .add(Document.COLUMN_DOCUMENT_ID, documentId)
                .add(Document.COLUMN_DISPLAY_NAME, displayName)
                .add(Document.COLUMN_MIME_TYPE, mimeType)
                .add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
                .add(Document.COLUMN_FLAGS, flags)
                .add(Document.COLUMN_SIZE, isDir ? 0L : file.length());
    }

    private String guessMimeType(String name) {
        int dot = name.lastIndexOf('.');
        String ext = (dot >= 0 && dot < name.length() - 1)
                ? name.substring(dot + 1).toLowerCase(Locale.US)
                : "";
        switch (ext) {
            case "jpg":
            case "jpeg":
                return "image/jpeg";
            case "png":
                return "image/png";
            case "webp":
                return "image/webp";
            case "txt":
                return "text/plain";
            default:
                return "application/octet-stream";
        }
    }

    private static boolean deleteRecursively(File file) {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    if (!deleteRecursively(child)) {
                        return false;
                    }
                }
            }
        }
        return file.delete();
    }

    private static byte[] readAllBytes(File file) {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) >= 0) {
                if (n > 0) out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new RuntimeException("Failed to read file: " + file.getAbsolutePath(), e);
        }
    }
}
