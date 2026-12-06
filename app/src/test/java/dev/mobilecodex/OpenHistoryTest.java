package dev.mobilecodex;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

/**
 * Per-account open history: one entry per canonical target (path forms and symlinks collapse), reopen moves to top,
 * capped, accounts never see each other's entries, survives a reload from disk, and a stored entry outside the home
 * is still refused by the same confinement Opener applies on every reopen.
 */
public class OpenHistoryTest {
    private File tmp, store, home1, home2;

    @Before public void setUp() throws Exception {
        tmp = Files.createTempDirectory("openhist").toFile().getCanonicalFile();
        store = new File(tmp, "files/open-history");
        home1 = new File(tmp, "rootfs/home/codex1");
        home2 = new File(tmp, "rootfs/home/codex2");
        new File(home1, "work/sub").mkdirs();
        home2.mkdirs();
        write(new File(home1, "work/snake.html"), "<title>snake</title>");
        write(new File(home1, "work/a.png"), "x");
        write(new File(home2, "secret.txt"), "SECRET2");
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

    /** The key Opener records for a target of codex1 (null = refused, never recorded). */
    private String key1(String target) {
        File f = OpenPath.confine(home1, "/home/codex1", OpenPath.guestPath(target, "/home/codex1/work"));
        return f == null ? null : OpenHistory.guestKey(home1, "/home/codex1", f);
    }

    @Test public void dedupeAcrossPathForms() throws Exception {
        String[] forms = {
                "snake.html", "./snake.html", "/home/codex1/work/snake.html", "file:///home/codex1/work/snake.html",
                "file://localhost/home/codex1/work/snake.html", "sub/../snake.html", "/home/codex1//work/./snake.html",
                "file:///home/codex1/work/%73nake.html",
        };
        Files.createSymbolicLink(new File(home1, "work/link.html").toPath(), new File(home1, "work/snake.html").toPath());
        OpenHistory h = new OpenHistory(store);
        long t = 1000;
        for (String f : forms) {
            assertEquals(f, "/home/codex1/work/snake.html", key1(f));
            h.record(1, key1(f), "snake.html", "page", t++);
        }
        h.record(1, key1("link.html"), "snake.html", "page", t++); // a symlink to the same file is the same entry
        List<OpenHistory.Entry> l = h.list(1);
        assertEquals(1, l.size());
        assertEquals("/home/codex1/work/snake.html", l.get(0).target);
        assertEquals(t - 1, l.get(0).time);
    }

    @Test public void urlKeysDedupe() {
        assertEquals("https://example.com/", OpenHistory.webKey("https://Example.COM"));
        assertEquals("https://example.com/", OpenHistory.webKey("HTTPS://example.com/"));
        assertEquals("http://127.0.0.1:8000/?q=A", OpenHistory.webKey("http://127.0.0.1:8000?q=A"));
        assertEquals("http://127.0.0.1:8000/Path/X", OpenHistory.webKey("http://127.0.0.1:8000/Path/X"));
        assertEquals("127.0.0.1:8000", OpenHistory.hostOf("http://127.0.0.1:8000/x?y"));
        OpenHistory h = new OpenHistory(store);
        h.record(1, OpenHistory.webKey("https://Example.com"), "example.com", "url", 1);
        h.record(1, OpenHistory.webKey("https://example.com/"), "example.com", "url", 2);
        assertEquals(1, h.list(1).size());
    }

    @Test public void reopenMovesToTopAndKeepsTitle() {
        OpenHistory h = new OpenHistory(store);
        h.record(1, "/home/codex1/work/a", "a", "file", 1);
        h.record(1, "/home/codex1/work/b", "b", "file", 2);
        h.record(1, "/home/codex1/work/c", "c", "file", 3);
        h.retitle(1, "/home/codex1/work/a", "Snake Game");
        h.record(1, "/home/codex1/work/a", null, "page", 4);
        List<OpenHistory.Entry> l = h.list(1);
        assertEquals(3, l.size());
        assertEquals("/home/codex1/work/a", l.get(0).target);
        assertEquals("Snake Game", l.get(0).title); // a reopen without a title keeps the page's title
        assertEquals(4, l.get(0).time);
        assertEquals("/home/codex1/work/c", l.get(1).target);
        assertEquals("/home/codex1/work/b", l.get(2).target);
    }

    @Test public void capDropsOldest() {
        OpenHistory h = new OpenHistory(store);
        for (int i = 0; i < OpenHistory.CAP + 25; i++) h.record(1, "/home/codex1/work/f" + i, null, "file", i);
        List<OpenHistory.Entry> l = h.list(1);
        assertEquals(OpenHistory.CAP, l.size());
        assertEquals("/home/codex1/work/f" + (OpenHistory.CAP + 24), l.get(0).target);
        assertEquals("/home/codex1/work/f25", l.get(l.size() - 1).target);
        for (OpenHistory.Entry e : l) assertFalse(e.target.equals("/home/codex1/work/f0"));
    }

    @Test public void accountsAreSeparate() {
        OpenHistory h = new OpenHistory(store);
        h.record(1, "/home/codex1/work/snake.html", "snake", "page", 1);
        h.record(2, "/home/codex2/secret.txt", "secret", "file", 2);
        h.record(10, "/home/codex10/x", "x", "file", 3);
        assertEquals(1, h.list(1).size());
        assertEquals("/home/codex1/work/snake.html", h.list(1).get(0).target);
        assertEquals("/home/codex2/secret.txt", h.list(2).get(0).target);
        assertEquals(1, h.list(10).size());
        h.clear(2);
        assertTrue(h.list(2).isEmpty());
        assertEquals(1, h.list(1).size());
        assertFalse(h.remove(1, "/home/codex2/secret.txt"));
        assertTrue(h.list(3).isEmpty());
        h.record(0, "/x", "x", "file", 1); // no account: never recorded
        assertTrue(h.list(0).isEmpty());
    }

    @Test public void persistenceRoundTrip() {
        OpenHistory h = new OpenHistory(store);
        String odd = "/home/codex1/work/we\tird\nna\\me #1.html";
        h.record(1, "https://example.com/", "Example\tDomain", "url", 11);
        h.record(1, odd, "line1\nline2 \\ x", "page", 12);
        h.record(1, "/home/codex1/work", "work", "folder", 13);
        List<OpenHistory.Entry> l = new OpenHistory(store).list(1); // a fresh instance reads the file back
        assertEquals(3, l.size());
        assertEquals("/home/codex1/work", l.get(0).target);
        assertEquals("folder", l.get(0).kind);
        assertEquals(13, l.get(0).time);
        assertEquals(odd, l.get(1).target);
        assertEquals("line1\nline2 \\ x", l.get(1).title);
        assertEquals("Example\tDomain", l.get(2).title);
        assertEquals("url", l.get(2).kind);
        assertTrue(new OpenHistory(store).remove(1, odd));
        assertEquals(2, new OpenHistory(store).list(1).size());
    }

    @Test public void corruptFileIsTolerated() throws Exception {
        store.mkdirs();
        write(new File(store, "1.tsv"), "garbage\nnot\ta\tnumber\tx\n5\tfile\tok\t/home/codex1/work/ok\n");
        List<OpenHistory.Entry> l = new OpenHistory(store).list(1);
        assertEquals(1, l.size());
        assertEquals("/home/codex1/work/ok", l.get(0).target);
    }

    /** History is not a bypass: a stored entry pointing outside the home is refused by the same confinement on reopen. */
    @Test public void reopenStillConfined() throws Exception {
        OpenHistory h = new OpenHistory(store);
        h.record(1, "/home/codex2/secret.txt", "planted", "file", 1);
        h.record(1, "/home/codex1/../codex2/secret.txt", "planted2", "file", 2);
        h.record(1, "/etc/passwd", "planted3", "file", 3);
        Files.createSymbolicLink(new File(home1, "work/out").toPath(), home2.toPath());
        h.record(1, "/home/codex1/work/out/secret.txt", "planted4", "file", 4);
        assertEquals(4, h.list(1).size());
        for (OpenHistory.Entry e : h.list(1)) assertNull(e.target, key1(e.target));
    }

    @Test public void kinds() {
        assertEquals("page", OpenHistory.kindOf("snake.html", false));
        assertEquals("media", OpenHistory.kindOf("a.png", false));
        assertEquals("media", OpenHistory.kindOf("v.mp4", false));
        assertEquals("file", OpenHistory.kindOf("doc.pdf", false));
        assertEquals("folder", OpenHistory.kindOf("work", true));
        assertEquals("/home/codex1", OpenHistory.guestKey(home1, "/home/codex1", home1));
    }
}
