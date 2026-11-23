package com.autodp.payload;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.graphics.Point;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.Arrays;

/**
 * A self-contained {@link DocumentsProvider} that exposes the host application's private
 * data directory (/data/data/&lt;package&gt;) through the Storage Access Framework.
 *
 * <p>This class is injected, as a pre-compiled dex, into a target APK. It is deliberately
 * authority-agnostic (the authority is read from the ProviderInfo at attach time) and
 * references framework classes only, so one dex works for every target package.</p>
 */
public final class DataDocumentsProvider extends DocumentsProvider {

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

    /** Absolute path of the data directory that acts as the single root. */
    private String rootPath() {
        // getApplicationInfo().dataDir is available on all API levels, unlike getDataDir() (API 24+).
        return getContext().getApplicationInfo().dataDir;
    }

    private String rootTitle() {
        String pkg = getContext().getPackageName();
        return "Data: " + pkg;
    }

    @Override
    public Cursor queryRoots(String[] projection) {
        MatrixCursor result = new MatrixCursor(resolve(projection, DEFAULT_ROOT_PROJECTION));
        File root = new File(rootPath());
        MatrixCursor.RowBuilder row = result.newRow();
        row.add(Root.COLUMN_ROOT_ID, rootPath());
        row.add(Root.COLUMN_DOCUMENT_ID, rootPath());
        row.add(Root.COLUMN_TITLE, rootTitle());
        row.add(Root.COLUMN_SUMMARY, root.getAbsolutePath());
        row.add(Root.COLUMN_FLAGS,
                Root.FLAG_SUPPORTS_CREATE
                        | Root.FLAG_SUPPORTS_IS_CHILD
                        | Root.FLAG_LOCAL_ONLY);
        row.add(Root.COLUMN_MIME_TYPES, "*/*");
        row.add(Root.COLUMN_AVAILABLE_BYTES, root.getFreeSpace());
        row.add(Root.COLUMN_ICON, getContext().getApplicationInfo().icon);
        return result;
    }

    @Override
    public Cursor queryDocument(String documentId, String[] projection) throws FileNotFoundException {
        MatrixCursor result = new MatrixCursor(resolve(projection, DEFAULT_DOCUMENT_PROJECTION));
        addFileRow(result, new File(documentId));
        return result;
    }

    @Override
    public Cursor queryChildDocuments(String parentDocumentId, String[] projection, String sortOrder)
            throws FileNotFoundException {
        MatrixCursor result = new MatrixCursor(resolve(projection, DEFAULT_DOCUMENT_PROJECTION));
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
        File file = new File(documentId);
        if (!deleteRecursive(file)) {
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
        String parent = parentDocumentId.endsWith("/") ? parentDocumentId : parentDocumentId + "/";
        return documentId.startsWith(parent);
    }

    @Override
    public String getDocumentType(String documentId) throws FileNotFoundException {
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
        row.add(Document.COLUMN_DISPLAY_NAME, file.getName());
        row.add(Document.COLUMN_SIZE, file.length());
        row.add(Document.COLUMN_MIME_TYPE, mimeOf(file));
        row.add(Document.COLUMN_LAST_MODIFIED, file.lastModified());
        row.add(Document.COLUMN_FLAGS, flags);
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
