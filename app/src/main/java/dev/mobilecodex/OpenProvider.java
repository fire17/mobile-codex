package dev.mobilecodex;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.UUID;

/**
 * "Open with…" for files the in-app browser can't show (PDF, office documents, archives, ...): the file is COPIED
 * into the app's cache (cache/open/<random>/<name>) and handed to other apps as a read-only content:// URI with a
 * one-time read grant. No AndroidX FileProvider; nothing outside cache/open is ever reachable through this provider
 * (and the account home itself never is). Copies older than a day are removed.
 */
public class OpenProvider extends ContentProvider {
    static final String AUTHORITY = "dev.mobilecodex.open";

    static File dir(Context c) { return new File(c.getCacheDir(), "open"); }

    /** Copy f (already confined to its account home by the caller) and offer it to other apps. Any thread. */
    static void view(Context ctx, File f, String mime) {
        final Context c = ctx.getApplicationContext();
        final Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            try {
                cleanup(c);
                File d = new File(dir(c), UUID.randomUUID().toString());
                if (!d.mkdirs()) throw new java.io.IOException("cache");
                File out = new File(d, f.getName());
                try (InputStream in = new FileInputStream(f); OutputStream o = new FileOutputStream(out)) {
                    byte[] b = new byte[64 * 1024];
                    for (int n; (n = in.read(b)) > 0; ) o.write(b, 0, n);
                }
                Uri u = new Uri.Builder().scheme("content").authority(AUTHORITY)
                        .appendPath(d.getName()).appendPath(out.getName()).build();
                String type = mime == null ? OpenPath.mime(f.getName()) : mime;
                int semi = type.indexOf(';');
                if (semi >= 0) type = type.substring(0, semi).trim();
                Intent v = new Intent(Intent.ACTION_VIEW).setDataAndType(u, type)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                Intent chooser = Intent.createChooser(v, "Open " + f.getName() + " with…")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                main.post(() -> {
                    try { c.startActivity(chooser); } catch (Exception e) { Ui.toast(c, "No app can open " + f.getName()); }
                });
            } catch (Exception e) {
                main.post(() -> Ui.toast(c, "Can't open " + f.getName() + ": " + e.getMessage()));
            }
        }, "open-with").start();
    }

    private static void cleanup(Context c) {
        File[] ds = dir(c).listFiles();
        if (ds == null) return;
        long old = System.currentTimeMillis() - 24L * 3600 * 1000;
        for (File d : ds) {
            if (d.lastModified() > old) continue;
            File[] fs = d.listFiles();
            if (fs != null) for (File x : fs) x.delete();
            d.delete();
        }
    }

    private File file(Uri uri) throws FileNotFoundException {
        Context c = getContext();
        if (c == null || uri.getPathSegments().size() != 2) throw new FileNotFoundException();
        File f = OpenPath.within(dir(c), uri.getPathSegments().get(0) + "/" + uri.getPathSegments().get(1));
        if (f == null || !f.isFile()) throw new FileNotFoundException();
        return f;
    }

    @Override public boolean onCreate() { return true; }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (mode != null && !mode.equals("r")) throw new FileNotFoundException("read-only");
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        File f;
        try { f = file(uri); } catch (FileNotFoundException e) { return null; }
        String[] cols = projection == null ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : projection;
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) row[i] = f.getName();
            else if (OpenableColumns.SIZE.equals(cols[i])) row[i] = f.length();
        }
        MatrixCursor m = new MatrixCursor(cols, 1);
        m.addRow(row);
        return m;
    }

    @Override
    public String getType(Uri uri) {
        String t = OpenPath.mime(uri.getLastPathSegment() == null ? "" : uri.getLastPathSegment());
        int semi = t.indexOf(';');
        return semi >= 0 ? t.substring(0, semi).trim() : t;
    }

    @Override public Uri insert(Uri uri, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
