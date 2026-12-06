package dev.mobilecodex;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Locale;

/**
 * Tiny loopback HTTP server for the in-app browser: serves ONE account's home (host path), read-only, on
 * 127.0.0.1:<random port>, only while its BrowserActivity is open. Pages get http://127.0.0.1:PORT/<token>/<path in
 * home>, so relative assets work. Every request is confined to the home after `..` and symlinks are resolved;
 * hidden files/dirs (.codex with auth.json, .mc-open, ...) are never served. The random token keeps other apps on
 * the phone (which can also reach 127.0.0.1) out. Pure JVM (no Android), so it is unit-tested.
 */
final class HomeServer {
    final File root;
    final String token;
    private final ServerSocket ss;
    private volatile boolean stopped;

    HomeServer(File root) throws IOException {
        this.root = root.getCanonicalFile();
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x & 0xff));
        token = sb.toString();
        ss = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(this::loop, "home-server");
        t.setDaemon(true);
        t.start();
    }

    int port() { return ss.getLocalPort(); }

    /** URL of a file inside root (rel = path relative to root, no leading slash needed). */
    String url(String rel) {
        String r = OpenPath.normalize("/" + (rel == null ? "" : rel));
        return "http://127.0.0.1:" + port() + "/" + token + OpenPath.encodePath(r);
    }

    void stop() {
        stopped = true;
        try { ss.close(); } catch (IOException ignored) {}
    }

    private void loop() {
        while (!stopped) {
            try {
                Socket s = ss.accept();
                Thread t = new Thread(() -> serve(s), "home-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (stopped) return;
            }
        }
    }

    /**
     * The file a request path maps to, or null (403/404). Pure: path = raw request target ("/<token>/a/b.html?x").
     */
    File resolve(String rawPath) {
        if (rawPath == null) return null;
        int q = rawPath.indexOf('?');
        if (q >= 0) rawPath = rawPath.substring(0, q);
        int h = rawPath.indexOf('#');
        if (h >= 0) rawPath = rawPath.substring(0, h);
        String prefix = "/" + token;
        if (!rawPath.equals(prefix) && !rawPath.startsWith(prefix + "/")) return null;
        String rel = OpenPath.percentDecode(rawPath.substring(prefix.length()));
        if (rel == null || rel.indexOf('\0') >= 0) return null;
        for (String seg : rel.split("/")) if (seg.equals("..") || (seg.startsWith(".") && !seg.equals("."))) return null;
        File f = OpenPath.within(root, rel);
        if (f == null) return null;
        // the canonical path (symlinks resolved) may not pass through hidden dirs either
        String sub = f.getPath().substring(root.getPath().length());
        for (String seg : sub.split("/")) if (seg.startsWith(".")) return null;
        return f;
    }

    private void serve(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(15000);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            String line = readLine(in);
            if (line == null) return;
            String range = null;
            for (String hl; (hl = readLine(in)) != null && !hl.isEmpty(); ) {
                if (hl.regionMatches(true, 0, "range:", 0, 6)) range = hl.substring(6).trim();
            }
            String[] parts = line.split(" ");
            OutputStream out = sock.getOutputStream();
            if (parts.length < 2) { status(out, 400, "Bad Request"); return; }
            boolean head = parts[0].equals("HEAD");
            if (!head && !parts[0].equals("GET")) { status(out, 405, "Method Not Allowed"); return; }
            File f = resolve(parts[1]);
            if (f == null) { status(out, 403, "Forbidden"); return; }
            if (f.isDirectory()) {
                File idx = new File(f, "index.html");
                if (idx.isFile()) f = idx;
                else { listing(out, f, head); return; }
            }
            if (!f.isFile()) { status(out, 404, "Not Found"); return; }
            sendFile(out, f, range, head);
        } catch (Exception ignored) {
        }
    }

    private static void sendFile(OutputStream out, File f, String range, boolean head) throws IOException {
        long len = f.length(), start = 0, end = len - 1;
        boolean partial = false;
        if (range != null && range.startsWith("bytes=") && len > 0) {
            String r = range.substring(6);
            int dash = r.indexOf('-');
            int comma = r.indexOf(',');
            if (dash > 0 && comma < 0) {
                try {
                    start = Long.parseLong(r.substring(0, dash).trim());
                    String e = r.substring(dash + 1).trim();
                    end = e.isEmpty() ? len - 1 : Math.min(Long.parseLong(e), len - 1);
                    partial = start <= end && start < len;
                } catch (NumberFormatException ignored) { start = 0; end = len - 1; }
            } else if (dash == 0 && comma < 0) {
                try {
                    long n = Long.parseLong(r.substring(1).trim());
                    start = Math.max(0, len - n);
                    partial = n > 0;
                } catch (NumberFormatException ignored) { }
            }
            if (!partial) { start = 0; end = len - 1; }
        }
        long count = len == 0 ? 0 : end - start + 1;
        StringBuilder h = new StringBuilder();
        h.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        h.append("Content-Type: ").append(OpenPath.mime(f.getName())).append("\r\n");
        h.append("Content-Length: ").append(count).append("\r\n");
        if (partial) h.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(len).append("\r\n");
        h.append("Accept-Ranges: bytes\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n");
        out.write(h.toString().getBytes(StandardCharsets.UTF_8));
        if (!head && count > 0) {
            try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
                raf.seek(start);
                byte[] buf = new byte[64 * 1024];
                long left = count;
                while (left > 0) {
                    int n = raf.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n <= 0) break;
                    out.write(buf, 0, n);
                    left -= n;
                }
            }
        }
        out.flush();
    }

    private static void listing(OutputStream out, File dir, boolean head) throws IOException {
        File[] fs = dir.listFiles();
        if (fs == null) fs = new File[0];
        Arrays.sort(fs, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        StringBuilder sb = new StringBuilder("<!doctype html><meta charset=utf-8><meta name=viewport content='width=device-width'>"
                + "<style>body{font:16px sans-serif;margin:12px}a{display:block;padding:8px 0}</style><a href='../'>..</a>");
        for (File x : fs) {
            if (x.getName().startsWith(".")) continue;
            String n = x.getName() + (x.isDirectory() ? "/" : "");
            sb.append("<a href='").append(OpenPath.encodePath(n)).append("'>").append(esc(n)).append("</a>");
        }
        byte[] body = sb.toString().getBytes(StandardCharsets.UTF_8);
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        if (!head) out.write(body);
        out.flush();
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("'", "&#39;").replace("\"", "&quot;");
    }

    private static void status(OutputStream out, int code, String msg) throws IOException {
        byte[] body = (code + " " + msg + "\n").getBytes(StandardCharsets.UTF_8);
        out.write(("HTTP/1.1 " + code + " " + msg + "\r\nContent-Type: text/plain\r\nContent-Length: " + body.length
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 8192) throw new IOException("header too long");
        }
        return c < 0 && sb.length() == 0 ? null : sb.toString();
    }
}
