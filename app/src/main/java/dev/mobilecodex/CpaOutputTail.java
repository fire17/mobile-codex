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
 * Pure Java: no Android, no network. Tami AC776096/AC7E6733: every redacted line can also go to a
 * bounded per-run file (sink), and the first HEAD_LINES are kept so a crash's start is never lost.
 */
final class CpaOutputTail {
    static final int MAX_LINES = 24, MAX_LINE_BYTES = 400, MAX_RENDER_CHARS = 2400;
    static final int HEAD_LINES = 40, MAX_HEAD_CHARS = 2400;
    static final long MAX_SINK_BYTES = 1L << 20;
    static final String OVERLONG_LINE = "[overlong line omitted]";
    private static final Pattern ANSI = Pattern.compile("\u001B\\[[0-9;?]*[ -/]*[@-~]");
    private static final Pattern CONTROL = Pattern.compile("[\\x00-\\x08\\x0B-\\x1F\\x7F]");
    private static final Pattern BCRYPT = Pattern.compile("\\$2[abxy]?\\$\\d{2}\\$[./A-Za-z0-9]{20,60}");
    private static final Pattern ASSIGNED = Pattern.compile(
            "(?i)(token|secret|password|passwd|bearer|authorization|api[-_]?key|secret[-_]?key)(\"?\\s*[=:]\\s*\"?)[^\\s\",}]+");
    private static final Pattern JWT = Pattern.compile("ey[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]+\\.?[A-Za-z0-9_-]*");
    /** MIND 72b3cb16: an auth scheme's credential ("Bearer abc", "Basic abc"), API keys, and tokens in URLs. */
    private static final Pattern SCHEME = Pattern.compile("(?i)\\b(bearer|basic|token)\\s+[A-Za-z0-9._~+/=-]{6,}");
    private static final Pattern API_KEY = Pattern.compile("\\b(sk|rk|pk|ghp|gho|ghs|github_pat|xox[abp])[-_][A-Za-z0-9._-]{6,}");
    private static final Pattern URL_SECRET = Pattern.compile("(?i)([?&](?:access_token|token|key|api_key|apikey|code|sig|signature|secret|password)=)[^&\\s\"']+");

    private final String[] secrets;
    private final String hostPrefix;
    private final ArrayDeque<String> lines = new ArrayDeque<>();
    private final List<String> head = new ArrayList<>();
    private java.io.OutputStream sink;
    private long sinkBytes;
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

    /** Every redacted line is also appended to this file (bounded by MAX_SINK_BYTES); null = none. */
    synchronized CpaOutputTail sink(java.io.File file) {
        try { sink = file == null ? null : new java.io.BufferedOutputStream(new java.io.FileOutputStream(file, true)); }
        catch (IOException unavailable) { sink = null; }
        return this;
    }

    private void toSink(String line) {
        if (sink == null) return;
        try {
            byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
            if (sinkBytes + bytes.length > MAX_SINK_BYTES) {
                sink.write("[core log limit reached; later lines only in the in-memory tail]\n".getBytes(StandardCharsets.UTF_8));
                sink.close(); sink = null; return;
            }
            sink.write(bytes); sinkBytes += bytes.length;
        } catch (IOException failed) { try { sink.close(); } catch (IOException ignored) { } sink = null; }
    }

    private synchronized void closeSink() {
        if (sink == null) return;
        try { sink.close(); } catch (IOException ignored) { }
        sink = null;
    }

    /** Drains the stream until EOF on a daemon thread; content is only ever kept redacted. */
    Thread capture(InputStream in, String name) {
        Thread thread = new Thread(() -> {
            try (InputStream stream = in) {
                byte[] buffer = new byte[8192]; int n;
                while ((n = stream.read(buffer)) != -1) accept(buffer, 0, n);
            } catch (IOException ignored) { /* exit/owned cancellation only */ }
            finally { flush(); closeSink(); }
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
        if (head.size() < HEAD_LINES) head.add(line);
        toSink(line);
        lines.addLast(line);
        while (lines.size() > MAX_LINES) lines.removeFirst();
    }

    String redact(String text) {
        String out = ANSI.matcher(text).replaceAll("");
        out = CONTROL.matcher(out).replaceAll("");
        for (String secret : secrets) out = out.replace(secret, "[key]");
        out = BCRYPT.matcher(out).replaceAll("[hash]");
        // Credentials after an auth scheme first: ASSIGNED would otherwise eat "Bearer" and leave its token.
        out = SCHEME.matcher(out).replaceAll("$1 [redacted]");
        out = API_KEY.matcher(out).replaceAll("[key]");
        out = URL_SECRET.matcher(out).replaceAll("$1[redacted]");
        out = ASSIGNED.matcher(out).replaceAll("$1$2[redacted]");
        out = JWT.matcher(out).replaceAll("[token]");
        if (hostPrefix != null) out = out.replace(hostPrefix, "<app>");
        return out;
    }

    synchronized List<String> lines() { return new ArrayList<>(lines); }
    synchronized List<String> head() { return new ArrayList<>(head); }

    /**
     * The crash's START and its END: the first HEAD_LINES, then how many were skipped, then the last
     * lines. Each part is bounded; no line appears twice.
     */
    synchronized String renderWithHead() {
        if (totalLines <= HEAD_LINES) return render();
        StringBuilder top = new StringBuilder();
        for (String line : head) top.append(line).append('\n');
        String first = top.toString().trim();
        if (first.length() > MAX_HEAD_CHARS) first = first.substring(0, MAX_HEAD_CHARS) + "…";
        long after = totalLines - HEAD_LINES;
        int tailCount = (int) Math.min(lines.size(), after);
        List<String> all = new ArrayList<>(lines);
        StringBuilder bottom = new StringBuilder();
        for (int i = all.size() - tailCount; i < all.size(); i++) bottom.append(all.get(i)).append('\n');
        String last = bottom.toString().trim();
        if (last.length() > MAX_RENDER_CHARS) last = "…" + last.substring(last.length() - MAX_RENDER_CHARS);
        long skipped = after - tailCount;
        return first + "\n" + (skipped > 0 ? "… " + skipped + " lines in between (full log: core_log)\n" : "") + last;
    }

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
