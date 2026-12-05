package dev.mobilecodex;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import org.tukaani.xz.XZInputStream;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/** First-run setup: unpack the bundled Debian rootfs (assets/debian-rootfs.tar.xz). No network. */
final class Bootstrap {
    interface Listener {
        void onProgress(String line);
        void onDone(boolean ok, String error);
    }

    static final String ASSET = "debian-rootfs.tar.xz";

    private Bootstrap() {}

    static File rootfs(Context c) { return new File(c.getFilesDir(), "debian"); }

    /** Marker is tied to the app version so a new APK with a new rootfs re-unpacks. */
    static File marker(Context c) {
        long v;
        try {
            v = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionCode;
        } catch (Exception e) {
            v = 0;
        }
        return new File(c.getFilesDir(), ".debian-ready-" + v);
    }

    static boolean isReady(Context c) { return marker(c).exists(); }

    /** Runtime glue that must exist on every launch (cheap, idempotent). */
    static void prepareRuntime(Context c) throws IOException {
        File lib = new File(c.getFilesDir(), "lib");
        mkdirs(lib);
        mkdirs(new File(c.getFilesDir(), "tmp"));
        File talloc = new File(lib, "libtalloc.so.2");
        String target = c.getApplicationInfo().nativeLibraryDir + "/libtalloc.so";
        try {
            String cur = null;
            try { cur = Os.readlink(talloc.getPath()); } catch (ErrnoException ignored) {}
            if (!target.equals(cur)) {
                try { Os.remove(talloc.getPath()); } catch (ErrnoException ignored) {}
                Os.symlink(target, talloc.getPath());
            }
        } catch (ErrnoException e) {
            throw new IOException("symlink libtalloc: " + e.getMessage());
        }
        File root = rootfs(c);
        if (root.isDirectory()) {
            File t = new File(root, "tmp");
            mkdirs(t);
            try { Os.chmod(t.getPath(), 01777); } catch (ErrnoException ignored) {}
        }
    }

    static void run(final Context ctx, final Listener l) {
        final Context c = ctx.getApplicationContext();
        new Thread(() -> {
            try {
                if (!isReady(c)) {
                    File root = rootfs(c);
                    l.onProgress("Unpacking Linux… 0%");
                    // drop markers from older versions and any half-unpacked tree
                    File[] olds = c.getFilesDir().listFiles();
                    if (olds != null) for (File f : olds) if (f.getName().startsWith(".debian-ready-")) f.delete();
                    if (root.exists()) deleteRecursive(root);
                    deleteRecursive(new File(c.getFilesDir(), "rootfs")); // old Alpine tree
                    mkdirs(root);
                    long total = assetLength(c);
                    try (CountingStream counted = new CountingStream(c.getAssets().open(ASSET), total, l);
                         InputStream xz = new XZInputStream(new BufferedInputStream(counted, 1 << 16), -1)) {
                        Tar.extract(xz, root, null);
                    }
                    writeConfig(root);
                    new FileOutputStream(marker(c)).close();
                }
                prepareRuntime(c);
                l.onDone(true, null);
            } catch (Throwable t) {
                l.onDone(false, t.toString());
            }
        }, "bootstrap").start();
    }

    private static long assetLength(Context c) {
        try (AssetFileDescriptor fd = c.getAssets().openFd(ASSET)) {
            return fd.getLength();
        } catch (IOException e) {
            return -1; // compressed asset: no length, show no percentage
        }
    }

    /** Reports percent of compressed bytes consumed. */
    private static final class CountingStream extends FilterInputStream {
        private final long total;
        private final Listener l;
        private long read;
        private int lastPct = -1;

        CountingStream(InputStream in, long total, Listener l) {
            super(in);
            this.total = total;
            this.l = l;
        }

        private void count(long n) {
            if (n <= 0) return;
            read += n;
            if (total > 0) {
                int pct = (int) Math.min(99, read * 100 / total);
                if (pct != lastPct) {
                    lastPct = pct;
                    l.onProgress("Unpacking Linux… " + pct + "%");
                }
            }
        }

        @Override public int read() throws IOException {
            int b = super.read();
            if (b >= 0) count(1);
            return b;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            count(n);
            return n;
        }

        @Override public long skip(long n) throws IOException {
            long s = super.skip(n);
            count(s);
            return s;
        }
    }

    /** Android-side touches: DNS (docker export leaves these empty) and a writable tmp. */
    private static void writeConfig(File root) throws IOException {
        mkdirs(new File(root, "tmp"));
        mkdirs(new File(root, "root/work"));
        mkdirs(new File(root, "root/.config"));
        try { Os.chmod(new File(root, "root").getPath(), 0700); } catch (ErrnoException ignored) {}
        try { Os.chmod(new File(root, "tmp").getPath(), 01777); } catch (ErrnoException ignored) {}
        writeString(new File(root, "etc/resolv.conf"), "nameserver 1.1.1.1\nnameserver 8.8.8.8\n");
        writeString(new File(root, "etc/hosts"), "127.0.0.1 localhost mobile-codex\n::1 localhost\n");
    }

    private static void writeString(File f, String s) throws IOException {
        try { Os.remove(f.getPath()); } catch (ErrnoException ignored) {} // may be a dangling symlink
        try (OutputStream out = new FileOutputStream(f)) {
            out.write(s.getBytes(StandardCharsets.UTF_8));
        }
    }

    static void mkdirs(File d) throws IOException {
        if (!d.isDirectory() && !d.mkdirs() && !d.isDirectory()) throw new IOException("mkdir " + d);
    }

    /** Deletes without following symlinks. */
    static void deleteRecursive(File f) {
        try {
            StructStat st = Os.lstat(f.getPath());
            if (OsConstants.S_ISDIR(st.st_mode)) {
                try { Os.chmod(f.getPath(), 0700); } catch (ErrnoException ignored) {}
                String[] kids = f.list();
                if (kids != null) for (String k : kids) deleteRecursive(new File(f, k));
            }
            Os.remove(f.getPath());
        } catch (ErrnoException ignored) {
        }
    }
}
