package dev.mobilecodex;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** First-run setup: download + verify + extract the Alpine minirootfs, then install helper scripts. */
final class Bootstrap {
    interface Listener {
        void onProgress(String line);
        void onDone(boolean ok, String error);
    }

    static final String ROOTFS_URL =
            "https://dl-cdn.alpinelinux.org/alpine/v3.25/releases/aarch64/alpine-minirootfs-3.25.0-aarch64.tar.gz";
    static final long ROOTFS_SIZE = 4043683L;
    static final String ROOTFS_SHA256 = "d5b86450b26f7c28fd3a9384615e5b7054d1fb16addcabd8444478598dfb7672";
    static final int LAYOUT_VERSION = 1;

    private Bootstrap() {}

    static File rootfs(Context c) { return new File(c.getFilesDir(), "rootfs"); }
    static File marker(Context c) { return new File(c.getFilesDir(), ".rootfs-ready-v" + LAYOUT_VERSION); }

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
                File root = rootfs(c);
                File archive = new File(c.getCacheDir(), "rootfs.tar.gz");
                if (!marker(c).exists()) {
                    if (!(archive.length() == ROOTFS_SIZE && sha256(archive).equals(ROOTFS_SHA256))) {
                        download(archive, l);
                    }
                    l.onProgress("Verifying checksum…");
                    String sum = sha256(archive);
                    if (!sum.equals(ROOTFS_SHA256)) {
                        archive.delete();
                        throw new IOException("Checksum mismatch: " + sum);
                    }
                    l.onProgress("Extracting Alpine Linux…");
                    if (root.exists()) deleteRecursive(root);
                    mkdirs(root);
                    TarGz.extract(archive, root, (n, name) -> l.onProgress("Extracting… " + n + " files"));
                    writeConfig(c, root);
                    archive.delete();
                    new FileOutputStream(marker(c)).close();
                } else {
                    writeConfig(c, root); // refresh helper scripts on update
                }
                prepareRuntime(c);
                l.onDone(true, null);
            } catch (Throwable t) {
                l.onDone(false, t.toString());
            }
        }, "bootstrap").start();
    }

    private static void writeConfig(Context c, File root) throws IOException {
        mkdirs(new File(root, "etc/profile.d"));
        mkdirs(new File(root, "usr/local/bin"));
        mkdirs(new File(root, "root"));
        mkdirs(new File(root, "tmp"));
        try { Os.chmod(new File(root, "tmp").getPath(), 01777); } catch (ErrnoException ignored) {}
        writeString(new File(root, "etc/resolv.conf"), "nameserver 1.1.1.1\nnameserver 8.8.8.8\n");
        writeString(new File(root, "etc/hosts"), "127.0.0.1 localhost\n::1 localhost\n");
        copyAsset(c, "mc-open", new File(root, "usr/local/bin/mc-open"), 0755);
        copyAsset(c, "mc-app", new File(root, "usr/local/bin/mc-app"), 0755); // open phone apps
        copyAsset(c, "mobilecodex.sh", new File(root, "etc/profile.d/mobilecodex.sh"), 0644);
        // the guest has no browser: every "open" command is the mc-open shim (-> the app's in-app browser)
        for (String name : new String[]{"xdg-open", "sensible-browser", "x-www-browser", "www-browser"}) {
            File link = new File(root, "usr/local/bin/" + name);
            try {
                String cur = null;
                try { cur = Os.readlink(link.getPath()); } catch (ErrnoException ignored) {}
                if ("mc-open".equals(cur)) continue;
                try { Os.remove(link.getPath()); } catch (ErrnoException ignored) {}
                Os.symlink("mc-open", link.getPath());
            } catch (ErrnoException e) {
                throw new IOException("symlink " + name + ": " + e.getMessage());
            }
        }
    }

    private static void download(File dest, Listener l) throws IOException {
        l.onProgress("Downloading Alpine Linux (4 MB)…");
        HttpURLConnection conn = (HttpURLConnection) new URL(ROOTFS_URL).openConnection();
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(30000);
        conn.setInstanceFollowRedirects(true);
        int code = conn.getResponseCode();
        if (code != 200) throw new IOException("HTTP " + code + " for rootfs");
        try (InputStream in = conn.getInputStream(); OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[65536];
            long total = 0;
            int lastPct = -1, n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                total += n;
                int pct = (int) (total * 100 / ROOTFS_SIZE);
                if (pct != lastPct) {
                    lastPct = pct;
                    l.onProgress("Downloading Alpine Linux… " + Math.min(pct, 100) + "%");
                }
            }
        } finally {
            conn.disconnect();
        }
    }

    static String sha256(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private static void copyAsset(Context c, String name, File dest, int mode) throws IOException {
        try (InputStream in = c.getAssets().open(name); OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        try { Os.chmod(dest.getPath(), mode); } catch (ErrnoException ignored) {}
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
