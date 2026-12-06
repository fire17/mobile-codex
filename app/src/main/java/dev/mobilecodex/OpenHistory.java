package dev.mobilecodex;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Per-account history of everything opened in the app (pure Java, JVM-tested). One file per account
 * (dir/&lt;n&gt;.tsv in app-private storage), newest first, deduped on the canonical target: an absolute guest
 * path inside that account's home (already confined + symlink-resolved by Opener) or a normalized URL.
 * Reopening = Opener.open(target) again, so every reopen is re-validated; history is never a bypass.
 */
final class OpenHistory {
    static final int CAP = 200;
    private static final Object LOCK = new Object();

    static final class Entry {
        final String target, title, kind;
        final long time;

        Entry(String target, String title, String kind, long time) {
            this.target = target;
            this.title = title == null || title.isEmpty() ? target : title;
            this.kind = kind == null ? "file" : kind;
            this.time = time;
        }
    }

    private final File dir;

    OpenHistory(File dir) { this.dir = dir; }

    private File file(int n) { return new File(dir, n + ".tsv"); }

    /** Newest first. */
    List<Entry> list(int n) {
        synchronized (LOCK) { return load(n); }
    }

    /** Adds target, or moves it to the top with the new time (and title, if given). Keeps at most CAP entries. */
    void record(int n, String target, String title, String kind, long now) {
        if (n <= 0 || target == null || target.isEmpty()) return;
        synchronized (LOCK) {
            List<Entry> l = load(n);
            String keepTitle = title;
            for (int i = l.size() - 1; i >= 0; i--) {
                Entry e = l.get(i);
                if (e.target.equals(target)) {
                    if (keepTitle == null || keepTitle.isEmpty()) keepTitle = e.title;
                    l.remove(i);
                }
            }
            l.add(0, new Entry(target, keepTitle, kind, now));
            while (l.size() > CAP) l.remove(l.size() - 1);
            save(n, l);
        }
    }

    /** Sets the display title (e.g. the page's &lt;title&gt;) without changing order or time. */
    void retitle(int n, String target, String title) {
        if (target == null || title == null || title.trim().isEmpty()) return;
        synchronized (LOCK) {
            List<Entry> l = load(n);
            boolean changed = false;
            for (int i = 0; i < l.size(); i++) {
                Entry e = l.get(i);
                if (e.target.equals(target) && !e.title.equals(title.trim())) {
                    l.set(i, new Entry(e.target, title.trim(), e.kind, e.time));
                    changed = true;
                }
            }
            if (changed) save(n, l);
        }
    }

    boolean remove(int n, String target) {
        synchronized (LOCK) {
            List<Entry> l = load(n);
            boolean removed = false;
            for (int i = l.size() - 1; i >= 0; i--) if (l.get(i).target.equals(target)) { l.remove(i); removed = true; }
            if (removed) save(n, l);
            return removed;
        }
    }

    void clear(int n) {
        synchronized (LOCK) { file(n).delete(); }
    }

    // ------------------------------------------------------------ canonical keys

    /** Key of a confined home file: guestHome + its path below the canonical host home (same file = same key). */
    static String guestKey(File canonicalHostHome, String guestHome, File canonicalFile) {
        String rel = canonicalFile.getPath().substring(canonicalHostHome.getPath().length());
        return rel.isEmpty() ? guestHome : guestHome + rel;
    }

    /** Key of a web URL: scheme + host lower-cased, empty path = "/" (https://Example.com == https://example.com/). */
    static String webKey(String url) {
        String u = url.trim();
        int se = u.indexOf("://");
        if (se < 0) return u;
        int start = se + 3;
        int end = u.length();
        for (int i = start; i < u.length(); i++) {
            char ch = u.charAt(i);
            if (ch == '/' || ch == '?' || ch == '#') { end = i; break; }
        }
        String head = u.substring(0, end).toLowerCase(Locale.ROOT);
        String rest = u.substring(end);
        if (rest.isEmpty() || rest.charAt(0) != '/') rest = "/" + rest;
        return head + rest;
    }

    /** page (html), media (image/video/audio), folder, file. */
    static String kindOf(String name, boolean isDir) {
        if (isDir) return "folder";
        String m = OpenPath.mime(name);
        if (m.startsWith("text/html")) return "page";
        if (m.startsWith("image/") || m.startsWith("video/") || m.startsWith("audio/")) return "media";
        return "file";
    }

    /** host of a URL (display title until the page reports its own). */
    static String hostOf(String url) {
        int se = url.indexOf("://");
        if (se < 0) return url;
        String r = url.substring(se + 3);
        for (int i = 0; i < r.length(); i++) {
            char ch = r.charAt(i);
            if (ch == '/' || ch == '?' || ch == '#') return r.substring(0, i);
        }
        return r;
    }

    // ------------------------------------------------------------ storage (one TSV line per entry)

    private List<Entry> load(int n) {
        List<Entry> out = new ArrayList<>();
        File f = file(n);
        if (!f.isFile()) return out;
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int r; (r = in.read(buf)) > 0; ) b.write(buf, 0, r);
            for (String line : new String(b.toByteArray(), StandardCharsets.UTF_8).split("\n")) {
                String[] c = line.split("\t", -1);
                if (c.length != 4) continue;
                long t;
                try { t = Long.parseLong(c[0]); } catch (NumberFormatException e) { continue; }
                String target = unesc(c[3]);
                if (target.isEmpty()) continue;
                boolean dup = false;
                for (Entry e : out) if (e.target.equals(target)) { dup = true; break; }
                if (!dup) out.add(new Entry(target, unesc(c[2]), unesc(c[1]), t));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private void save(int n, List<Entry> l) {
        dir.mkdirs();
        StringBuilder sb = new StringBuilder();
        for (Entry e : l) sb.append(e.time).append('\t').append(esc(e.kind)).append('\t').append(esc(e.title)).append('\t').append(esc(e.target)).append('\n');
        File f = file(n), tmp = new File(dir, n + ".tsv.tmp");
        try (OutputStream o = new FileOutputStream(tmp)) {
            o.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return;
        }
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f); }
    }

    static String esc(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '\\': sb.append("\\\\"); break;
                case '\t': sb.append("\\t"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                default: sb.append(ch);
            }
        }
        return sb.toString();
    }

    static String unesc(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\\' && i + 1 < s.length()) {
                char x = s.charAt(++i);
                sb.append(x == 't' ? '\t' : x == 'n' ? '\n' : x == 'r' ? '\r' : x);
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }
}
