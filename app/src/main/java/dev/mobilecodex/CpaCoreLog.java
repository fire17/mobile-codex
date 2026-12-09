package dev.mobilecodex;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;

/**
 * Tami AC776096/AC7E6733: the core's COMPLETE redacted output for every run (start and setup), one
 * file per run in noBackupFilesDir/cpa-logs, newest KEEP per account, each capped by CpaOutputTail.
 * Read over the Genie Link (core_log, read-only). Never holds keys: lines arrive already redacted.
 */
final class CpaCoreLog {
    private CpaCoreLog() {}
    static final int KEEP = 4, MAX_READ_LINES = 3000, MAX_READ_BYTES = 700_000;

    static File dir(Context c) { return new File(c.getApplicationContext().getNoBackupFilesDir(), "cpa-logs"); }

    /** A fresh file for one run; older runs beyond KEEP are deleted (by exact name). Null if unavailable. */
    static synchronized File open(Context c, int n, String kind) {
        try {
            File d = dir(c);
            if (!d.isDirectory() && !d.mkdirs()) return null;
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(new Date());
            File f = new File(d, "core-" + n + "-" + stamp + "-" + kind + ".log");
            List<File> runs = runs(c, n);
            for (int i = KEEP - 1; i < runs.size(); i++) runs.get(i).delete();
            return f;
        } catch (Exception unavailable) { return null; }
    }

    /** Newest first. */
    static List<File> runs(Context c, int n) {
        File[] all = dir(c).listFiles();
        List<File> out = new ArrayList<>();
        if (all != null) for (File f : all) if (f.isFile() && f.getName().startsWith("core-" + n + "-") && f.getName().endsWith(".log")) out.add(f);
        out.sort((a, b) -> b.getName().compareTo(a.getName()));
        return out;
    }

    /** Lines of run #index (0 = newest): the first `lines` when head, else the last `lines`; byte-bounded. */
    static List<String> read(File f, int lines, boolean headFirst) throws IOException {
        int keep = Math.max(1, Math.min(lines, MAX_READ_LINES));
        byte[] data;
        try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
            data = new byte[(int) Math.min(in.length(), 2L << 20)];
            in.readFully(data);
        }
        String[] all = new String(data, StandardCharsets.UTF_8).split("\n");
        List<String> out = new ArrayList<>();
        int bytes = 0;
        if (headFirst) {
            for (int i = 0; i < all.length && out.size() < keep; i++) {
                bytes += all[i].length() + 1; if (bytes > MAX_READ_BYTES) break; out.add(all[i]);
            }
        } else {
            for (int i = all.length - 1; i >= 0 && out.size() < keep; i--) {
                bytes += all[i].length() + 1; if (bytes > MAX_READ_BYTES) break; out.add(0, all[i]);
            }
        }
        return out;
    }
}
