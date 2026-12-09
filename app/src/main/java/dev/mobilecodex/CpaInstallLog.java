package dev.mobilecodex;

import android.content.Context;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Persistent per-account install/start step log (Tami AC71B1BA: "Core not installed" with no reason).
 * Survives process death, unlike the in-memory runtime snapshot. Lines carry ONLY fixed step names,
 * fixed reason codes and already-redacted output tails: never keys, config, URLs with credentials or raw exceptions.
 * Bounded: the file is trimmed to the last MAX_LINES lines and every line is capped.
 */
final class CpaInstallLog {
    static final int MAX_LINES = 200, MAX_LINE = 600, MAX_FILE = 64 * 1024;
    private CpaInstallLog() {}

    static File file(Context c, int n) { return new File(new File(c.getNoBackupFilesDir(), "cpa-logs"), "account-" + n + ".log"); }

    /** step = fixed identifier, detail = fixed code or redacted text. Never throws: logging must not break install. */
    /** Already-redacted, bounded start diagnostic, one "core.out" line per line (max 30). */
    static void diagnostic(Context c, int n, String text) {
        if (text == null || text.isEmpty()) return;
        String[] lines = text.split("\n");
        int kept = 0;
        for (String line : lines) {
            if (line.trim().isEmpty()) continue;
            if (++kept > 90) { step(c, n, "core.out", "(truncated; full log: core_log)"); return; }
            step(c, n, "core.out", line);
        }
    }
    static void step(Context c, int n, String step, String detail) {
        if (c == null || n < 1) return;
        try {
            File f = file(c.getApplicationContext(), n);
            File dir = f.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) return;
            String line = stamp() + " " + clean(step) + (detail == null || detail.isEmpty() ? "" : " · " + clean(detail));
            if (line.length() > MAX_LINE) line = line.substring(0, MAX_LINE) + "…";
            synchronized (CpaInstallLog.class) {
                try (FileOutputStream out = new FileOutputStream(f, true)) {
                    out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                }
                if (f.length() > MAX_FILE) trim(f);
            }
        } catch (Exception ignored) { /* diagnostics are best effort */ }
    }
    /** Lines of a multi-line redacted tail, each as its own entry under one step. */
    static void tail(Context c, int n, String step, String redactedTail) {
        if (redactedTail == null || redactedTail.trim().isEmpty()) return;
        for (String part : redactedTail.split("\n")) if (!part.trim().isEmpty()) step(c, n, step, part);
    }
    /** Newest last. Empty list when nothing was recorded. */
    static List<String> read(Context c, int n) {
        List<String> lines = new ArrayList<>();
        File f = file(c.getApplicationContext(), n);
        if (!f.isFile()) return lines;
        synchronized (CpaInstallLog.class) {
            try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
                long length = Math.min(in.length(), MAX_FILE * 2L);
                byte[] data = new byte[(int) length];
                in.seek(in.length() - length);
                in.readFully(data);
                for (String line : new String(data, StandardCharsets.UTF_8).split("\n")) if (!line.isEmpty()) lines.add(line);
            } catch (IOException ignored) { return lines; }
        }
        return lines.size() > MAX_LINES ? new ArrayList<>(lines.subList(lines.size() - MAX_LINES, lines.size())) : lines;
    }
    static String render(Context c, int n, int lastLines) {
        List<String> lines = read(c, n);
        int from = Math.max(0, lines.size() - Math.max(1, lastLines));
        StringBuilder out = new StringBuilder();
        for (int i = from; i < lines.size(); i++) out.append(lines.get(i)).append('\n');
        return out.toString().trim();
    }
    static void clear(Context c, int n) {
        synchronized (CpaInstallLog.class) {
            File f = file(c.getApplicationContext(), n);
            if (f.exists() && !f.delete()) { /* stays; bounded anyway */ }
        }
    }
    private static void trim(File f) throws IOException {
        List<String> lines = new ArrayList<>();
        byte[] data;
        try (RandomAccessFile in = new RandomAccessFile(f, "r")) { data = new byte[(int) in.length()]; in.readFully(data); }
        for (String line : new String(data, StandardCharsets.UTF_8).split("\n")) if (!line.isEmpty()) lines.add(line);
        int from = Math.max(0, lines.size() - MAX_LINES);
        StringBuilder out = new StringBuilder();
        for (int i = from; i < lines.size(); i++) out.append(lines.get(i)).append('\n');
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream w = new FileOutputStream(tmp, false)) { w.write(out.toString().getBytes(StandardCharsets.UTF_8)); }
        if (!tmp.renameTo(f)) throw new IOException("trim");
    }
    /** Control characters out, single line. */
    static String clean(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            out.append(ch == '\n' || ch == '\r' || ch == '\t' ? ' ' : Character.isISOControl(ch) ? '?' : ch);
        }
        return out.toString();
    }
    private static String stamp() {
        SimpleDateFormat f = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT);
        f.setTimeZone(TimeZone.getDefault());
        return f.format(new Date());
    }
}
