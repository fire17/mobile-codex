package dev.mobilecodex;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure path logic behind Opener and HomeServer (no Android, JVM-tested): what an "open" target means, and the
 * isolation rule - a request of account codexN only ever reaches files inside /home/codexN, after `..` AND symlinks
 * are resolved on the host.
 */
final class OpenPath {
    private OpenPath() {}

    static boolean isWeb(String t) {
        String l = t.toLowerCase(Locale.ROOT);
        return l.startsWith("http://") || l.startsWith("https://");
    }

    /** "scheme:..." other than file: (mailto:, intent:, sandbox:, ...). */
    static boolean hasOtherScheme(String t) {
        int c = t.indexOf(':');
        if (c <= 0 || t.startsWith("/")) return false;
        String s = t.substring(0, c);
        if (!s.matches("[A-Za-z][A-Za-z0-9+.-]*")) return false;
        return !s.equalsIgnoreCase("file");
    }

    /** A server Codex started in the guest listens on 0.0.0.0 / [::]: the network is shared, so that is 127.0.0.1. */
    static String webUrl(String t) {
        String l = t.toLowerCase(Locale.ROOT);
        for (String p : new String[]{"http://", "https://"}) {
            if (!l.startsWith(p)) continue;
            for (String h : new String[]{"0.0.0.0", "[::]", "[::1]"}) {
                if (l.startsWith(p + h)) {
                    String rest = t.substring(p.length() + h.length());
                    if (rest.isEmpty() || rest.startsWith(":") || rest.startsWith("/") || rest.startsWith("?") || rest.startsWith("#"))
                        return t.substring(0, p.length()) + "127.0.0.1" + rest;
                }
            }
        }
        return t;
    }

    /**
     * Guest absolute, normalized path of a file target: file:// URL (percent-decoded), absolute path, or a path
     * relative to workDir. null when the target is not a file (URL with another scheme, file://otherhost/...).
     */
    static String guestPath(String target, String workDir) {
        String t = target == null ? "" : target.trim();
        if (t.isEmpty()) return null;
        if (t.regionMatches(true, 0, "file:", 0, 5)) {
            t = t.substring(5);
            if (t.startsWith("//")) {
                t = t.substring(2);
                int s = t.indexOf('/');
                if (s < 0) return null;
                String host = t.substring(0, s);
                if (!host.isEmpty() && !host.equalsIgnoreCase("localhost")) return null;
                t = t.substring(s);
            }
            int q = indexOfAny(t, '?', '#');
            if (q >= 0) t = t.substring(0, q);
            t = percentDecode(t);
            if (t == null) return null;
        } else if (hasOtherScheme(t)) {
            return null;
        }
        if (t.indexOf('\0') >= 0) return null;
        if (!t.startsWith("/")) t = (workDir == null ? "" : workDir) + "/" + t;
        return normalize(t);
    }

    /** Lexical normalization: collapses //, ., .. (never above /). */
    static String normalize(String p) {
        List<String> out = new ArrayList<>();
        for (String s : p.split("/")) {
            if (s.isEmpty() || s.equals(".")) continue;
            if (s.equals("..")) { if (!out.isEmpty()) out.remove(out.size() - 1); continue; }
            out.add(s);
        }
        StringBuilder sb = new StringBuilder();
        for (String s : out) sb.append('/').append(s);
        return sb.length() == 0 ? "/" : sb.toString();
    }

    static boolean insideGuest(String guestPath, String guestHome) {
        return guestPath.equals(guestHome) || guestPath.startsWith(guestHome + "/");
    }

    /**
     * Host file of guestPath when it is inside guestHome, confined after canonicalization (.. and symlinks resolved
     * on the host) to the canonical hostHome. null = refused.
     */
    static File confine(File hostHome, String guestHome, String guestPath) {
        if (guestPath == null || !insideGuest(guestPath, guestHome)) return null;
        return within(hostHome, guestPath.substring(guestHome.length()));
    }

    /** root/rel canonicalized, or null when it resolves outside root (rel may hold ../ or cross a symlink). */
    static File within(File root, String rel) {
        if (rel == null || rel.indexOf('\0') >= 0) return null;
        try {
            String base = root.getCanonicalPath();
            File f = new File(base, normalize("/" + rel)).getCanonicalFile();
            String fp = f.getPath();
            if (fp.equals(base) || fp.startsWith(base.endsWith(File.separator) ? base : base + File.separator)) return f;
            return null;
        } catch (IOException e) {
            return null;
        }
    }

    /** UTF-8 percent-decoding ('+' stays '+'); null on malformed escapes. */
    static String percentDecode(String s) {
        if (s.indexOf('%') < 0) return s;
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] in = s.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < in.length; i++) {
            if (in[i] == '%') {
                if (i + 2 >= in.length) return null;
                int h = Character.digit(in[i + 1], 16), l = Character.digit(in[i + 2], 16);
                if (h < 0 || l < 0) return null;
                b.write(h * 16 + l);
                i += 2;
            } else {
                b.write(in[i]);
            }
        }
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    /** Path for a URL: each segment percent-encoded (spaces, #, ?, %, non-ASCII), '/' kept. */
    static String encodePath(String path) {
        StringBuilder sb = new StringBuilder();
        for (byte by : path.getBytes(StandardCharsets.UTF_8)) {
            int c = by & 0xff;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || "/-._~!$&'()*+,;=:@".indexOf(c) >= 0)
                sb.append((char) c);
            else sb.append('%').append(String.format(Locale.ROOT, "%02X", c));
        }
        return sb.toString();
    }

    private static int indexOfAny(String s, char a, char b) {
        int i = s.indexOf(a), j = s.indexOf(b);
        if (i < 0) return j;
        if (j < 0) return i;
        return Math.min(i, j);
    }

    /**
     * Shown inside the in-app browser (WebView): pages, images, SVG, text/code/markdown/JSON (as text), video and audio.
     * Everything else (PDF, archives, office documents, APKs, unknown binaries) goes to "Open with…" another app.
     */
    static boolean inBrowser(String name) {
        String m = mime(name);
        return m.startsWith("text/") || m.startsWith("image/") || m.startsWith("video/") || m.startsWith("audio/")
                || m.startsWith("application/json") || m.startsWith("application/xml") || m.startsWith("application/wasm")
                || m.startsWith("font/");
    }

    /** Content type by extension; text-like files are text/plain so the WebView shows them instead of downloading. */
    static String mime(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        int dot = n.lastIndexOf('.');
        String e = dot < 0 ? "" : n.substring(dot + 1);
        switch (e) {
            case "html": case "htm": return "text/html; charset=utf-8";
            case "css": return "text/css; charset=utf-8";
            case "js": case "mjs": return "text/javascript; charset=utf-8";
            case "json": case "map": return "application/json; charset=utf-8";
            case "svg": return "image/svg+xml";
            case "png": return "image/png";
            case "jpg": case "jpeg": return "image/jpeg";
            case "gif": return "image/gif";
            case "webp": return "image/webp";
            case "bmp": return "image/bmp";
            case "ico": return "image/x-icon";
            case "avif": return "image/avif";
            case "pdf": return "application/pdf";
            case "mp4": case "m4v": return "video/mp4";
            case "webm": return "video/webm";
            case "mov": return "video/quicktime";
            case "mp3": return "audio/mpeg";
            case "m4a": return "audio/mp4";
            case "wav": return "audio/wav";
            case "ogg": case "oga": return "audio/ogg";
            case "flac": return "audio/flac";
            case "wasm": return "application/wasm";
            case "xml": return "application/xml; charset=utf-8";
            case "woff": return "font/woff";
            case "woff2": return "font/woff2";
            case "ttf": return "font/ttf";
            case "otf": return "font/otf";
            case "txt": case "md": case "markdown": case "csv": case "tsv": case "log": case "py": case "sh": case "c": case "h":
            case "cpp": case "java": case "kt": case "rs": case "go": case "ts": case "tsx": case "jsx": case "toml": case "yaml":
            case "yml": case "ini": case "conf": case "rb": case "php": case "sql": case "diff": case "patch": case "":
                return "text/plain; charset=utf-8";
            default: return "application/octet-stream";
        }
    }
}
