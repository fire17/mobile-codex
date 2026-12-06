package dev.mobilecodex;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * Watches every account's open outbox (/home/codexN/.mc-open/*.req, written by the guest's xdg-open shim) and hands
 * each request to Opener.open with THAT account's profile, so a request can only ever open its own account's files.
 * One daemon thread, ~500 ms poll (FileObserver misses files proot renames into place on some kernels).
 */
final class OpenOutbox {
    private OpenOutbox() {}

    private static Thread thread;

    static synchronized void start(Context ctx) {
        if (thread != null && thread.isAlive()) return;
        final Context c = ctx.getApplicationContext();
        thread = new Thread(() -> loop(c), "open-outbox");
        thread.setDaemon(true);
        thread.start();
    }

    private static void loop(Context c) {
        List<Profile> ps = null;
        long loaded = 0;
        while (true) {
            try {
                long now = System.currentTimeMillis();
                if (ps == null || now - loaded > 5000) { ps = Profile.load(c); loaded = now; }
                for (Profile p : ps) drain(c, p);
            } catch (Throwable ignored) {
            }
            try { Thread.sleep(500); } catch (InterruptedException e) { return; }
        }
    }

    static void drain(Context c, Profile p) {
        File dir = new File(p.hostHome(c), ".mc-open");
        String[] names = dir.list();
        if (names == null || names.length == 0) return;
        // the outbox (and each request) must really be inside this account's home: a symlinked .mc-open or .req
        // must not make the app read (and echo in a toast) another account's file
        File dirCanon = OpenPath.within(p.hostHome(c), ".mc-open");
        if (dirCanon == null) return;
        Arrays.sort(names);
        for (String name : names) {
            if (name.startsWith(".proot-meta-file.") && name.endsWith(".tmp")
                    && !new File(dir, name.substring(".proot-meta-file.".length())).exists()) { new File(dir, name).delete(); continue; }
            if (!name.endsWith(".req") || name.startsWith(".")) continue;
            File f = new File(dir, name);
            String target = null;
            try {
                if (f.getCanonicalPath().equals(new File(dirCanon, name).getPath()) && f.isFile()) target = read(f);
            } catch (Exception ignored) {}
            f.delete();
            new File(dir, ".proot-meta-file." + name).delete(); // USERLAND's ownership record of the request file
            if (target != null && !target.trim().isEmpty()) Opener.open(c, p, target.trim());
        }
    }

    private static String read(File f) {
        if (f.length() > 64 * 1024) return null;
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            int off = 0, n;
            while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) off += n;
            String s = new String(b, 0, off, StandardCharsets.UTF_8);
            int nl = s.indexOf('\n');
            return nl >= 0 ? s.substring(0, nl) : s;
        } catch (Exception e) {
            return null;
        }
    }
}
