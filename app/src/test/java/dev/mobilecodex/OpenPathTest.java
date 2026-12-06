package dev.mobilecodex;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Isolation rule of "open in the app": a request of codex1 only ever reaches files inside /home/codex1 (after ..
 * and symlinks are resolved on the host), and the loopback HomeServer only serves inside that root.
 */
public class OpenPathTest {
    private File tmp, rootfs, home1, home2;

    @Before public void setUp() throws Exception {
        tmp = Files.createTempDirectory("openpath").toFile().getCanonicalFile();
        rootfs = new File(tmp, "rootfs");
        home1 = new File(rootfs, "home/codex1");
        home2 = new File(rootfs, "home/codex2");
        new File(home1, "work/sub").mkdirs();
        new File(home1, ".codex").mkdirs();
        home2.mkdirs();
        write(new File(home1, "work/snake.html"), "<title>snake</title><script src='app.js'></script>");
        write(new File(home1, "work/app.js"), "console.log(1)");
        write(new File(home1, "work/sub/My File #1.html"), "x");
        write(new File(home1, ".codex/auth.json"), "SECRET1");
        write(new File(home2, "secret.txt"), "SECRET2");
        write(new File(rootfs, "etc/passwd"), "root:x:0:0");
    }

    @After public void tearDown() { del(tmp); }

    private static void write(File f, String s) throws Exception {
        f.getParentFile().mkdirs();
        try (OutputStream o = new FileOutputStream(f)) { o.write(s.getBytes(StandardCharsets.UTF_8)); }
    }

    private static void del(File f) {
        File[] k = f.isDirectory() && !Files.isSymbolicLink(f.toPath()) ? f.listFiles() : null;
        if (k != null) for (File x : k) del(x);
        f.delete();
    }

    private File open(String target) {
        return OpenPath.confine(home1, "/home/codex1", OpenPath.guestPath(target, "/home/codex1/work"));
    }

    // ------------------------------------------------------------ what a target means

    @Test public void guestPathForms() {
        assertEquals("/home/codex1/work/snake.html", OpenPath.guestPath("/home/codex1/work/snake.html", "/home/codex1/work"));
        assertEquals("/home/codex1/work/snake.html", OpenPath.guestPath("snake.html", "/home/codex1/work"));
        assertEquals("/home/codex1/work/snake.html", OpenPath.guestPath("./sub/../snake.html", "/home/codex1/work"));
        assertEquals("/home/codex1/work/snake.html", OpenPath.guestPath("file:///home/codex1/work/snake.html", "/x"));
        assertEquals("/home/codex1/work/snake.html", OpenPath.guestPath("file://localhost/home/codex1/work/snake.html", "/x"));
        assertEquals("/home/codex1/work/a b.html", OpenPath.guestPath("file:///home/codex1/work/a%20b.html#top", "/x"));
        assertEquals("/home/codex1/work/snake.html", OpenPath.guestPath("file:/home/codex1/work/snake.html", "/x"));
        assertNull(OpenPath.guestPath("file://evil.example/home/codex1/x", "/x"));
        assertNull(OpenPath.guestPath("https://example.com/", "/x"));
        assertNull(OpenPath.guestPath("mailto:a@b.c", "/x"));
        assertNull(OpenPath.guestPath("", "/x"));
        assertNull(OpenPath.guestPath("file:///home/codex1/%zz", "/x"));
    }

    @Test public void urlsAreWebNotFiles() {
        assertTrue(OpenPath.isWeb("https://example.com"));
        assertTrue(OpenPath.isWeb("HTTP://127.0.0.1:8000/"));
        assertFalse(OpenPath.isWeb("file:///home/codex1/x.html"));
        assertFalse(OpenPath.isWeb("/home/codex1/x.html"));
        assertTrue(OpenPath.hasOtherScheme("mailto:a@b.c"));
        assertTrue(OpenPath.hasOtherScheme("sandbox:/mnt/data/x"));
        assertFalse(OpenPath.hasOtherScheme("file:///x"));
        assertFalse(OpenPath.hasOtherScheme("/a:b"));
        assertFalse(OpenPath.hasOtherScheme("snake.html"));
        assertEquals("http://127.0.0.1:8000/x", OpenPath.webUrl("http://0.0.0.0:8000/x"));
        assertEquals("http://127.0.0.1:3000", OpenPath.webUrl("http://[::]:3000"));
        assertEquals("https://0.0.0.0.example.com/", OpenPath.webUrl("https://0.0.0.0.example.com/"));
    }

    // ------------------------------------------------------------ isolation

    @Test public void ownFilesAllowed() throws Exception {
        assertEquals(new File(home1, "work/snake.html").getCanonicalFile(), open("/home/codex1/work/snake.html"));
        assertEquals(new File(home1, "work/snake.html").getCanonicalFile(), open("snake.html"));
        assertEquals(new File(home1, "work/snake.html").getCanonicalFile(), open("file:///home/codex1/work/snake.html"));
        assertNotNull(open("/home/codex1"));
    }

    @Test public void dotDotEscapesRefused() {
        assertNull(open("../../codex2/secret.txt"));
        assertNull(open("/home/codex1/../codex2/secret.txt"));
        assertNull(open("/home/codex1/work/../../../etc/passwd"));
        assertNull(open("file:///home/codex1/%2e%2e/codex2/secret.txt"));
        assertNull(open("../../../../../../etc/passwd"));
    }

    @Test public void otherHomesAndSystemPathsRefused() {
        assertNull(open("/home/codex2/secret.txt"));
        assertNull(open("/home/codex10/x"));       // prefix trick: codex10 is not inside codex1
        assertNull(open("/home/codex1x/x"));
        assertNull(open("/etc/passwd"));
        assertNull(open("/tmp/x.html"));
        assertNull(open("/"));
    }

    @Test public void symlinksOutOfTheHomeRefused() throws Exception {
        Files.createSymbolicLink(new File(home1, "work/evil").toPath(), home2.toPath());
        Files.createSymbolicLink(new File(home1, "work/evil.html").toPath(), new File(home2, "secret.txt").toPath());
        Files.createSymbolicLink(new File(home1, "work/ok.html").toPath(), new File(home1, "work/snake.html").toPath());
        assertNull(open("/home/codex1/work/evil/secret.txt"));
        assertNull(open("evil.html"));
        assertEquals(new File(home1, "work/snake.html").getCanonicalFile(), open("ok.html")); // inside -> fine
    }

    @Test public void symlinkLikeNamesAreJustNames() throws Exception {
        write(new File(home1, "work/..evil"), "x");
        write(new File(home1, "work/a..b.html"), "x");
        assertNotNull(open("..evil"));
        assertNotNull(open("a..b.html"));
        assertEquals(new File(home1, "work").getCanonicalFile(), open("sub/.."));  // lexical .. that stays inside
    }

    // ------------------------------------------------------------ loopback server

    @Test public void homeServerServesOnlyTheHome() throws Exception {
        Files.createSymbolicLink(new File(home1, "work/evil").toPath(), home2.toPath());
        HomeServer s = new HomeServer(home1);
        try {
            String base = "/" + s.token;
            assertNotNull(s.resolve(base + "/work/snake.html"));
            assertNotNull(s.resolve(base + "/work/sub/My%20File%20%231.html"));
            assertNotNull(s.resolve(base + "/work/app.js?v=1"));
            assertNull(s.resolve("/work/snake.html"));                      // no token
            assertNull(s.resolve("/wrongtoken/work/snake.html"));
            assertNull(s.resolve(base + "/../codex2/secret.txt"));
            assertNull(s.resolve(base + "/work/%2e%2e/%2e%2e/codex2/secret.txt"));
            assertNull(s.resolve(base + "/work/evil/secret.txt"));          // symlink out of the home
            assertNull(s.resolve(base + "/.codex/auth.json"));              // hidden: never served
            assertNull(s.resolve(base + "/work/%00x"));

            assertEquals(200, get(s.url("work/snake.html")));
            assertEquals("<title>snake</title><script src='app.js'></script>", body(s.url("work/snake.html")));
            assertEquals(200, get(s.url("work/sub/My File #1.html")));
            assertEquals(200, get("http://127.0.0.1:" + s.port() + base + "/work/app.js")); // relative asset of snake.html
            assertEquals(403, get("http://127.0.0.1:" + s.port() + base + "/.codex/auth.json"));
            assertEquals(403, get("http://127.0.0.1:" + s.port() + base + "/work/evil/secret.txt"));
            assertEquals(403, get("http://127.0.0.1:" + s.port() + "/work/snake.html"));
            assertEquals(404, get(s.url("work/nope.html")));
        } finally {
            s.stop();
        }
    }

    @Test public void encodePathRoundTrips() {
        String p = "/work/sub/My File #1?.html";
        assertEquals(p, OpenPath.percentDecode(OpenPath.encodePath(p)));
        assertEquals("/a%20b/%D7%A9.html", OpenPath.encodePath("/a b/ש.html"));
    }

    @Test public void mimeTypes() {
        assertTrue(OpenPath.mime("x.HTML").startsWith("text/html"));
        assertEquals("image/png", OpenPath.mime("a.png"));
        assertEquals("application/pdf", OpenPath.mime("a.pdf"));
        assertTrue(OpenPath.mime("README.md").startsWith("text/plain"));
        assertEquals("application/octet-stream", OpenPath.mime("a.zip"));
        // in the WebView: pages, images, text/markdown, media; elsewhere ("Open with…"): PDF, archives, documents
        for (String n : new String[]{"a.html", "a.svg", "a.png", "a.jpg", "README.md", "a.txt", "a.json", "a.mp4", "a.mp3", "Makefile"})
            assertTrue(n, OpenPath.inBrowser(n));
        for (String n : new String[]{"a.pdf", "a.zip", "a.docx", "a.apk", "a.tar.gz"})
            assertFalse(n, OpenPath.inBrowser(n));
    }

    private static int get(String u) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        try { return c.getResponseCode(); } finally { c.disconnect(); }
    }

    private static String body(String u) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        try (InputStream in = c.getInputStream()) {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            c.disconnect();
        }
    }
}
