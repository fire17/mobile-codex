package dev.mobilecodex;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Bounded, redacted tail of the core's combined stdout/stderr (Tami AC121394: a failed start must
 * explain itself). Keeps only the last MAX_LINES redacted lines. Raw lines exceeding MAX_LINE_BYTES
 * are omitted ENTIRELY: truncating first could expose a saved-secret prefix that exact redaction
 * cannot match. Raw buffering is bounded and wiped on overflow/end; discard mode lasts until CR/LF
 * or explicit EOF flush. Exact saved secrets, bcrypt hashes, key=value secrets, JWT-shaped tokens
 * and the host app-data prefix are redacted before storage/rendering.
 * Pure Java: no Android, no network, no files.
 */
final class CpaOutputTail {
    static final int MAX_LINES = 24, MAX_LINE_BYTES = 400, MAX_RENDER_CHARS = 2400;
    static final String OVERLONG_LINE = "[overlong line omitted]";
    private static final Pattern ANSI = Pattern.compile("\u001B\\[[0-9;?]*[ -/]*[@-~]");
    private static final Pattern CONTROL = Pattern.compile("[\\x00-\\x08\\x0B-\\x1F\\x7F]");
    private static final Pattern BCRYPT = Pattern.compile("\\$2[abxy]?\\$\\d{2}\\$[./A-Za-z0-9]{20,60}");
    private static final Pattern ASSIGNED = Pattern.compile(
            "(?i)(token|secret|password|passwd|bearer|authorization|api[-_]?key|secret[-_]?key)(\"?\\s*[=:]\\s*\"?)[^\\s\",}]+");
    private static final Pattern JWT = Pattern.compile("ey[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]+\\.?[A-Za-z0-9_-]*");

    private final String[] secrets;
    private final String hostPrefix;
    private final ArrayDeque<String> lines = new ArrayDeque<>();
    private final byte[] current = new byte[MAX_LINE_BYTES];
    private int currentSize;
    private boolean overlong;
    private long totalLines;

    CpaOutputTail(String[] secrets, String hostPrefix) {
        List<String> kept = new ArrayList<>();
        if (secrets != null) for (String s : secrets) if (s != null && s.length() >= 4) kept.add(s);
        this.secrets = kept.toArray(new String[0]);
        this.hostPrefix = hostPrefix == null || hostPrefix.length() < 2 ? null : hostPrefix;
    }

    /** Drains the stream until EOF on a daemon thread; content is only ever kept redacted. */
    Thread capture(InputStream in, String name) {
        Thread thread = new Thread(() -> {
            try (InputStream stream = in) {
                byte[] buffer = new byte[8192]; int n;
                while ((n = stream.read(buffer)) != -1) accept(buffer, 0, n);
            } catch (IOException ignored) { /* exit/owned cancellation only */ }
            finally { flush(); }
        }, name);
        thread.setDaemon(true); thread.start(); return thread;
    }

    synchronized void accept(byte[] buffer, int offset, int length) {
        for (int i = offset; i < offset + length; i++) {
            byte b = buffer[i];
            if (b == '\n' || b == '\r') { endLine(); continue; }
            if (overlong) continue;
            if (currentSize == MAX_LINE_BYTES) {
                // Forget the ENTIRE raw prefix, including any cut secret; never decode/redact it.
                Arrays.fill(current, (byte) 0);
                currentSize = 0;
                overlong = true;
            } else current[currentSize++] = b;
        }
    }

    synchronized void flush() { endLine(); }

    private void endLine() {
        if (currentSize == 0 && !overlong) return;
        String line = overlong ? OVERLONG_LINE : redact(new String(current, 0, currentSize, StandardCharsets.UTF_8));
        Arrays.fill(current, 0, currentSize, (byte) 0);
        currentSize = 0;
        overlong = false;
        if (line.trim().isEmpty()) return;
        totalLines++;
        lines.addLast(line);
        while (lines.size() > MAX_LINES) lines.removeFirst();
    }

    String redact(String text) {
        String out = ANSI.matcher(text).replaceAll("");
        out = CONTROL.matcher(out).replaceAll("");
        for (String secret : secrets) out = out.replace(secret, "[key]");
        out = BCRYPT.matcher(out).replaceAll("[hash]");
        out = ASSIGNED.matcher(out).replaceAll("$1$2[redacted]");
        out = JWT.matcher(out).replaceAll("[token]");
        if (hostPrefix != null) out = out.replace(hostPrefix, "<app>");
        return out;
    }

    synchronized List<String> lines() { return new ArrayList<>(lines); }

    /** Newest lines last, total bounded; empty string when the core printed nothing. */
    synchronized String render() {
        if (lines.isEmpty()) return "";
        StringBuilder out = new StringBuilder();
        if (totalLines > lines.size()) out.append("… ").append(totalLines - lines.size()).append(" earlier lines omitted\n");
        for (String line : lines) out.append(line).append('\n');
        String text = out.toString().trim();
        return text.length() <= MAX_RENDER_CHARS ? text : "…" + text.substring(text.length() - MAX_RENDER_CHARS);
    }
}
