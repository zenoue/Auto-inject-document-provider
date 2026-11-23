package com.autodp.payload;

import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A self-contained {@link DocumentsProvider} that exposes the host application's own private
 * directories through the Storage Access Framework, so they appear in the system Files app
 * sidebar and any SAF client.
 *
 * <p>This is injected as a standalone pre-compiled dex into a target APK. It is a clean-room
 * implementation of the well-known MT Manager / "InjectDocumentsProvider" technique: a single
 * root whose children are the app's own data locations.</p>
 *
 * <p>Exposed top-level folders (whichever exist at runtime):</p>
 * <ul>
 *   <li><b>data</b>          &rarr; {@code /data/data/&lt;pkg&gt;} (credential-encrypted data dir)</li>
 *   <li><b>android_data</b>  &rarr; {@code Android/data/&lt;pkg&gt;} on external storage</li>
 *   <li><b>android_obb</b>   &rarr; {@code Android/obb/&lt;pkg&gt;} on external storage</li>
 *   <li><b>user_de_data</b>  &rarr; device-protected data dir (API 24+)</li>
 * </ul>
 *
 * <p>References framework classes only (no AndroidX / Kotlin), so one dex works for every
 * target package. The authority is declared in the injected manifest; this class reads all
 * paths from the runtime {@link Context}, so it is package-agnostic.</p>
 */
public final class DataDocumentsProvider extends DocumentsProvider {

    /** Synthetic document id for the single virtual root (not a real filesystem path). */
    private static final String ROOT_DOC = "autodp:root";

    private static final String[] DEFAULT_ROOT_PROJECTION = new String[]{
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_MIME_TYPES,
            Root.COLUMN_FLAGS,
            Root.COLUMN_ICON,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_AVAILABLE_BYTES,
    };

    private static final String[] DEFAULT_DOCUMENT_PROJECTION = new String[]{
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
            Document.COLUMN_SIZE,
    };

    @Override
    public boolean onCreate() {
        return true;
    }

    /** Builds the map of {absolute base path -> friendly label} for the directories that exist. */
    private Map<String, String> baseDirs() {
        Map<String, String> dirs = new LinkedHashMap<>();
        Context ctx = getContext();
        if (ctx == null) return dirs;

        // /data/data/<pkg> (or /data/user/0/<pkg>)
        File data = ctx.getFilesDir() != null ? ctx.getFilesDir().getParentFile() : null;
        if (data == null) {
            String dir = ctx.getApplicationInfo().dataDir;
            if (dir != null) data = new File(dir);
        }
        if (data != null) dirs.put(data.getAbsolutePath(), "data");

        // Android/data/<pkg>
        File ext = ctx.getExternalFilesDir(null);
        if (ext != null && ext.getParentFile() != null) {
            dirs.put(ext.getParentFile().getAbsolutePath(), "android_data");
        }

        // Android/obb/<pkg>
        File obb = ctx.getObbDir();
        if (obb != null) dirs.put(obb.getAbsolutePath(), "android_obb");

        // Device-protected (user_de) data dir, API 24+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                Context de = ctx.createDeviceProtectedStorageContext();
                File deData = de.getDataDir();
                if (deData != null) dirs.put(deData.getAbsolutePath(), "user_de_data");
            } catch (Throwable ignored) {
                // Device-protected storage not available; skip.
            }
        }
        return dirs;
    }

    @Override
    public Cursor queryRoots(String[] projection) {
        MatrixCursor result = new MatrixCursor(resolve(projection, DEFAULT_ROOT_PROJECTION));
        Context ctx = getContext();
        String pkg = ctx != null ? ctx.getPackageName() : "app";

        File anchor = new File(ctx != null ? ctx.getApplicationInfo().dataDir : "/data");

        MatrixCursor.RowBuilder row = result.newRow();
        row.add(Root.COLUMN_ROOT_ID, ROOT_DOC);
        row.add(Root.COLUMN_DOCUMENT_ID, ROOT_DOC);
        row.add(Root.COLUMN_TITLE, "Data: " + pkg);
        row.add(Root.COLUMN_SUMMARY, pkg);
        row.add(Root.COLUMN_FLAGS,
                Root.FLAG_SUPPORTS_CREATE
                        | Root.FLAG_SUPPORTS_IS_CHILD
                        | Root.FLAG_LOCAL_ONLY);
        row.add(Root.COLUMN_MIME_TYPES, "*/*");
        row.add(Root.COLUMN_AVAILABLE_BYTES, anchor.getFreeSpace());
        if (ctx != null) row.add(Root.COLUMN_ICON, ctx.getApplicationInfo().icon);
        return result;
    }

    @Override
    public Cursor queryDocument(String documentId, String[] projection) throws FileNotFoundException {
        MatrixCursor result = new MatrixCursor(resolve(projection, DEFAULT_DOCUMENT_PROJECTION));
        if (ROOT_DOC.equals(documentId)) {
            MatrixCursor.RowBuilder row = result.newRow();
            row.add(Document.COLUMN_DOCUMENT_ID, ROOT_DOC);
            row.add(Document.COLUMN_DISPLAY_NAME, "Data");
            row.add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR);
            row.add(Document.COLUMN_FLAGS, 0);
            row.add(Document.COLUMN_SIZE, 0L);
            return result;
        }
        addFileRow(result, new File(documentId));
        return result;
    }

    @Override
    public Cursor queryChildDocuments(String parentDocumentId, String[] projection, String sortOrder)
            throws FileNotFoundException {
        MatrixCursor result = new MatrixCursor(resolve(projection, DEFAULT_DOCUMENT_PROJECTION));
        if (ROOT_DOC.equals(parentDocumentId)) {
            for (String basePath : baseDirs().keySet()) {
                File base = new File(basePath);
                if (base.exists()) addFileRow(result, base);
            }
            return result;
        }
        File parent = new File(parentDocumentId);
        File[] children = parent.listFiles();
        if (children != null) {
            for (File child : children) {
                addFileRow(result, child);
            }
        }
        return result;
    }

    @Override
    public ParcelFileDescriptor openDocument(String documentId, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        File file = new File(documentId);
        int flags = ParcelFileDescriptor.parseMode(mode);
        return ParcelFileDescriptor.open(file, flags);
    }

    @Override
    public String createDocument(String parentDocumentId, String mimeType, String displayName)
            throws FileNotFoundException {
        File parent = new File(parentDocumentId);
        File target = new File(parent, displayName);
        try {
            if (Document.MIME_TYPE_DIR.equals(mimeType)) {
                if (!target.mkdirs() && !target.isDirectory()) {
                    throw new IOException("Failed to create directory: " + target);
                }
            } else {
                if (!target.createNewFile()) {
                    throw new IOException("Failed to create file: " + target);
                }
            }
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
        return target.getAbsolutePath();
    }

    @Override
    public void deleteDocument(String documentId) throws FileNotFoundException {
        if (!deleteRecursive(new File(documentId))) {
            throw new FileNotFoundException("Failed to delete: " + documentId);
        }
    }

    @Override
    public String renameDocument(String documentId, String displayName) throws FileNotFoundException {
        File file = new File(documentId);
        File target = new File(file.getParentFile(), displayName);
        if (!file.renameTo(target)) {
            throw new FileNotFoundException("Failed to rename: " + documentId);
        }
        return target.getAbsolutePath();
    }

    @Override
    public boolean isChildDocument(String parentDocumentId, String documentId) {
        if (ROOT_DOC.equals(parentDocumentId)) {
            return true;
        }
        String parent = parentDocumentId.endsWith("/") ? parentDocumentId : parentDocumentId + "/";
        return documentId.startsWith(parent);
    }

    @Override
    public String getDocumentType(String documentId) throws FileNotFoundException {
        if (ROOT_DOC.equals(documentId)) return Document.MIME_TYPE_DIR;
        return mimeOf(new File(documentId));
    }

    private void addFileRow(MatrixCursor cursor, File file) throws FileNotFoundException {
        if (!file.exists()) {
            throw new FileNotFoundException("Missing: " + file.getAbsolutePath());
        }
        int flags = 0;
        if (file.isDirectory()) {
            if (file.canWrite()) {
                flags |= Document.FLAG_DIR_SUPPORTS_CREATE;
            }
        } else if (file.canWrite()) {
            flags |= Document.FLAG_SUPPORTS_WRITE;
        }
        File parent = file.getParentFile();
        if (parent != null && parent.canWrite()) {
            flags |= Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME;
        }

        MatrixCursor.RowBuilder row = cursor.newRow();
        row.add(Document.COLUMN_DOCUMENT_ID, file.getAbsolutePath());
        row.add(Document.COLUMN_DISPLAY_NAME, displayNameFor(file));
        row.add(Document.COLUMN_SIZE, file.length());
        row.add(Document.COLUMN_MIME_TYPE, mimeOf(file));
        row.add(Document.COLUMN_LAST_MODIFIED, file.lastModified());
        row.add(Document.COLUMN_FLAGS, flags);
    }

    /** Uses the friendly label for the top-level base dirs, the real file name otherwise. */
    private String displayNameFor(File file) {
        String label = baseDirs().get(file.getAbsolutePath());
        return label != null ? label : file.getName();
    }

    private String mimeOf(File file) {
        if (file.isDirectory()) {
            return Document.MIME_TYPE_DIR;
        }
        String name = file.getName();
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && dot < name.length() - 1) {
            String ext = name.substring(dot + 1).toLowerCase();
            String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (mime != null) {
                return mime;
            }
        }
        return "application/octet-stream";
    }

    private static boolean deleteRecursive(File file) {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        return file.delete();
    }

    private static String[] resolve(String[] projection, String[] fallback) {
        return projection != null ? projection : fallback;
    }
}
