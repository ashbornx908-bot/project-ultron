package com.projectultron.assistant;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;

/**
 * Minimal zero-dependency FileProvider serving full-resolution temporary camera JPEGs
 * strictly from app cacheDir/ultron_photos/ (prevents path traversal).
 */
public class UltronFileProvider extends ContentProvider {
    public static final String AUTHORITY = "com.projectultron.assistant.fileprovider";
    public static final String PHOTO_SUBDIR = "ultron_photos";

    public static Uri uriForFile(File file) {
        return new Uri.Builder()
            .scheme("content")
            .authority(AUTHORITY)
            .appendPath(PHOTO_SUBDIR)
            .appendPath(file.getName())
            .build();
    }

    private File resolveSafeFile(Uri uri) throws FileNotFoundException {
        if (getContext() == null) throw new FileNotFoundException("No context");
        String seg = uri.getLastPathSegment();
        if (seg == null || seg.contains("/") || seg.contains("..") || seg.trim().isEmpty()) {
            throw new FileNotFoundException("Invalid filename");
        }
        File dir = new File(getContext().getCacheDir(), PHOTO_SUBDIR);
        File target = new File(dir, seg);
        try {
            if (!target.getCanonicalPath().startsWith(dir.getCanonicalPath() + File.separator)) {
                throw new FileNotFoundException("Path traversal blocked");
            }
        } catch (Exception e) {
            throw new FileNotFoundException(e.getMessage());
        }
        return target;
    }

    @Override public boolean onCreate() { return true; }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File file = resolveSafeFile(uri);
        int flags = ParcelFileDescriptor.MODE_CREATE
            | ParcelFileDescriptor.MODE_READ_WRITE
            | ParcelFileDescriptor.MODE_TRUNCATE;
        if ("r".equals(mode)) {
            flags = ParcelFileDescriptor.MODE_READ_ONLY;
        }
        if (file.getParentFile() != null && !file.getParentFile().exists()) {
            file.getParentFile().mkdirs();
        }
        return ParcelFileDescriptor.open(file, flags);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String sel, String[] selArgs, String sort) {
        try {
            File f = resolveSafeFile(uri);
            MatrixCursor mc = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
            mc.addRow(new Object[]{f.getName(), f.exists() ? f.length() : 0L});
            return mc;
        } catch (Exception e) {
            return null;
        }
    }

    @Override public String getType(Uri uri) { return "image/jpeg"; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String sel, String[] selArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String sel, String[] selArgs) { return 0; }
}
