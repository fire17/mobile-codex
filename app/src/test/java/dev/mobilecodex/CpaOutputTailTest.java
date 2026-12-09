package dev.mobilecodex;

import org.junit.Test;
import java.nio.charset.StandardCharsets;
import static org.junit.Assert.*;

/** Pure tests: the start-failure tail is bounded and never carries saved keys, hashes or host paths. */
public class CpaOutputTailTest {
    private static void feed(CpaOutputTail tail, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8); tail.accept(bytes, 0, bytes.length);
    }
    @Test public void redactsSavedKeysHashesAssignedSecretsTokensAndHostPrefix() {
        CpaOutputTail tail = new CpaOutputTail(new String[]{"synthetic-mgmt-0123", "synthetic-client-4567"}, "/data/user/0/dev.mobilecodex");
        feed(tail, "\u001B[31mfailed to load config: open /data/user/0/dev.mobilecodex/files/x: permission denied\u001B[0m\r\n");
        feed(tail, "keys synthetic-mgmt-0123 synthetic-client-4567 $2a$10$PXK3OlpS0mwZh4Jk7drUuev8HkQUUVvTfGyxqFWD/eKfTQg.naadAB\n");
        feed(tail, "{\"secret-key\":\"plainvalue\"} token=abc eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.sig\n");
        tail.flush();
        String out = tail.render();
        assertTrue(out, out.contains("failed to load config: open <app>/files/x: permission denied"));
        for (String leaked : new String[]{"synthetic-mgmt-0123", "synthetic-client-4567", "$2a$10$", "plainvalue", "token=abc",
                "eyJhbGciOiJIUzI1NiJ9", "/data/user/0", "\u001B"}) assertFalse(leaked, out.contains(leaked));
        assertTrue(out.contains("[key]")); assertTrue(out.contains("[hash]"));
    }
    @Test public void keepsOnlyTheNewestBoundedLines() {
        CpaOutputTail tail = new CpaOutputTail(null, null);
        for (int i = 0; i < 100; i++) feed(tail, "line " + i + "\n");
        StringBuilder huge = new StringBuilder(); for (int i = 0; i < 5000; i++) huge.append('x');
        feed(tail, huge + "\n"); tail.flush();
        assertEquals(CpaOutputTail.MAX_LINES, tail.lines().size());
        String out = tail.render();
        assertTrue(out.startsWith("… 77 earlier lines omitted"));
        assertFalse(out.contains("line 76\n")); assertTrue(out.contains("line 99"));
        assertEquals(CpaOutputTail.OVERLONG_LINE, tail.lines().get(CpaOutputTail.MAX_LINES - 1));
        assertFalse(out.contains("xxxx")); // oversized line omitted, never a retained raw prefix
        for (String line : tail.lines()) assertTrue(line.length() <= CpaOutputTail.MAX_LINE_BYTES);
        assertTrue(out.length() <= CpaOutputTail.MAX_RENDER_CHARS + 1);
    }
    @Test public void unterminatedFinalLineIsKeptAndEmptyOutputRendersEmpty() {
        CpaOutputTail tail = new CpaOutputTail(null, null);
        assertEquals("", tail.render());
        feed(tail, "exec: not found"); tail.flush();
        assertEquals("exec: not found", tail.render());
    }
    @Test public void secretCutAtRawLimitOmitsWholeLineRatherThanLeakingPrefix() {
        String saved = "synthetic-sensitive-key-0123456789";
        CpaOutputTail tail = new CpaOutputTail(new String[]{saved}, null);
        feed(tail, "x".repeat(CpaOutputTail.MAX_LINE_BYTES - 5) + saved + "\n");
        assertEquals(java.util.Collections.singletonList(CpaOutputTail.OVERLONG_LINE), tail.lines());
        assertEquals(CpaOutputTail.OVERLONG_LINE, tail.render());
        assertFalse(tail.render().contains(saved.substring(0, 5)));
        assertFalse(tail.toString().contains(saved));
    }
    @Test public void chunkedOverflowWipesRawBufferAndDiscardsUntilNewline() throws Exception {
        String saved = "synthetic-sensitive-key-0123456789";
        CpaOutputTail tail = new CpaOutputTail(new String[]{saved}, null);
        byte[] input = ("x".repeat(CpaOutputTail.MAX_LINE_BYTES - 5) + saved + " discarded").getBytes(StandardCharsets.UTF_8);
        tail.accept(input, 0, CpaOutputTail.MAX_LINE_BYTES);
        assertEquals("", tail.render()); // unfinished raw line never rendered
        tail.accept(input, CpaOutputTail.MAX_LINE_BYTES, 1); // first excess byte invalidates ALL of it
        java.lang.reflect.Field field = CpaOutputTail.class.getDeclaredField("current");
        field.setAccessible(true);
        byte[] bounded = (byte[]) field.get(tail);
        assertEquals(CpaOutputTail.MAX_LINE_BYTES, bounded.length);
        for (byte value : bounded) assertEquals(0, value); // no cut saved-secret prefix retained
        for (int i = CpaOutputTail.MAX_LINE_BYTES + 1; i < input.length; i++) tail.accept(input, i, 1);
        feed(tail, "\n");
        assertEquals(CpaOutputTail.OVERLONG_LINE, tail.render());
    }
    @Test public void overlongFinalLineWithoutNewlineIsOmittedOnceOnFlush() {
        String saved = "synthetic-sensitive-key-0123456789";
        CpaOutputTail tail = new CpaOutputTail(new String[]{saved}, null);
        feed(tail, "x".repeat(CpaOutputTail.MAX_LINE_BYTES - 2) + saved);
        tail.flush(); tail.flush();
        assertEquals(java.util.Collections.singletonList(CpaOutputTail.OVERLONG_LINE), tail.lines());
        feed(tail, "next short line"); tail.flush();
        assertEquals(java.util.Arrays.asList(CpaOutputTail.OVERLONG_LINE, "next short line"), tail.lines());
    }
    @Test public void carriageReturnAndLfRecoverNextShortLinesWithoutDuplicateMarkers() {
        CpaOutputTail tail = new CpaOutputTail(null, null);
        feed(tail, "x".repeat(CpaOutputTail.MAX_LINE_BYTES + 1) + "\r");
        feed(tail, "\nshort one\r\nshort two\n"); tail.flush();
        assertEquals(java.util.Arrays.asList(CpaOutputTail.OVERLONG_LINE, "short one", "short two"), tail.lines());
    }
    @Test public void exactRawByteLimitStillRetainsAndRedactsWholeLine() {
        String saved = "synthetic-sensitive-key-0123456789";
        CpaOutputTail tail = new CpaOutputTail(new String[]{saved}, null);
        String prefix = "x".repeat(CpaOutputTail.MAX_LINE_BYTES - saved.getBytes(StandardCharsets.UTF_8).length);
        feed(tail, prefix + saved + "\n");
        assertEquals(prefix + "[key]", tail.render());
        assertFalse(tail.render().contains(saved));
    }
    @Test public void captureChunkedUtf8AndEofWithoutNewlineOmitsEntireRawLine() throws Exception {
        String saved = "synthetic-sensitive-秘密-key";
        CpaOutputTail tail = new CpaOutputTail(new String[]{saved}, null);
        byte[] bytes = ("x".repeat(CpaOutputTail.MAX_LINE_BYTES - 3) + saved).getBytes(StandardCharsets.UTF_8);
        java.io.InputStream input = new java.io.ByteArrayInputStream(bytes) {
            @Override public synchronized int read(byte[] buffer, int offset, int count) {
                return super.read(buffer, offset, Math.min(7, count));
            }
        };
        Thread capture = tail.capture(input, "synthetic-tail-capture");
        capture.join(2000);
        assertFalse(capture.isAlive());
        assertEquals(java.util.Collections.singletonList(CpaOutputTail.OVERLONG_LINE), tail.lines());
        assertEquals(CpaOutputTail.OVERLONG_LINE, tail.render());
    }
    @Test public void coreLogSecretsDieInBothRedactionPasses() {
        String bearer = "Zx9Fq2Lm7Rt4Vb8Nc1Kd";
        String sk = "s" + "k-" + "proj-AbCdEf123456GhIjKl"; // synthetic; split so the repo secret scan never matches
        String jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ4In0.c2lnbmF0dXJl";
        String[] raw = {
                "upstream request header Authorization: Bearer " + bearer,
                "authorization=Bearer " + bearer,
                "using api key " + sk + " for codex",
                "codex token " + jwt,
                "GET https://chatgpt.com/backend?access_token=" + bearer + "&x=1",
        };
        CpaOutputTail writer = new CpaOutputTail(null, null);
        for (String line : raw) {
            String written = writer.redact(line);                                   // pass 1: before disk
            String replied = GenieDiagnostics.redactAgain(java.util.Collections.singletonList(written)).get(0); // pass 2: reply
            for (String secret : new String[]{bearer, sk, jwt}) {
                assertFalse(line + " -> " + written, written.contains(secret));
                assertFalse(line + " -> " + replied, replied.contains(secret));
            }
            // pass 2 alone (as if pass 1 had missed it) must also kill it
            String direct = GenieDiagnostics.redactAgain(java.util.Collections.singletonList(line)).get(0);
            for (String secret : new String[]{bearer, sk, jwt}) assertFalse(line + " -> " + direct, direct.contains(secret));
        }
        assertEquals("core started on port 18318", writer.redact("core started on port 18318")); // plain lines intact
    }
    @Test public void renderWithHeadKeepsTheCrashStartAndEnd() {
        CpaOutputTail tail = new CpaOutputTail(null, null);
        StringBuilder b = new StringBuilder();
        for (int i = 1; i <= 600; i++) b.append("line ").append(i).append('\n');
        byte[] bytes = b.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        tail.accept(bytes, 0, bytes.length); tail.flush();
        String out = tail.renderWithHead();
        assertTrue(out.startsWith("line 1\n"));
        assertTrue(out.contains("\nline 40\n"));
        assertFalse(out.contains("\nline 41\n"));
        assertTrue(out.contains("… 536 lines in between"));
        assertTrue(out.endsWith("line 600"));
        CpaOutputTail small = new CpaOutputTail(null, null);
        byte[] few = "a\nb\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        small.accept(few, 0, few.length); small.flush();
        assertEquals(small.render(), small.renderWithHead());
    }
    @Test public void configJsonDropsOnlyTheSlashEscapeTheCoreRejects() throws Exception {
        // Android's org.json writes "/" as "\\/"; the core's YAML parser: "found unknown escape character".
        String android = "{\"oauth\":{\"auth-dir\":\"\\/mobilecodex\\/state\\/oauth\"},\"k\":\"a\\\"b\\\\c\\u0001\\n\"}";
        String fixed = CpaRuntime.yamlSafeJson(android);
        assertEquals("{\"oauth\":{\"auth-dir\":\"/mobilecodex/state/oauth\"},\"k\":\"a\\\"b\\\\c\\u0001\\n\"}", fixed);
        assertFalse(fixed.contains("\\/"));
        assertEquals(new org.json.JSONObject(android).toString(), new org.json.JSONObject(fixed).toString()); // same value
        assertEquals("\\\\/x", CpaRuntime.yamlSafeJson("\\\\/x")); // escaped backslash then a plain slash: unchanged
        assertTrue(CpaRuntime.needsConfigRepair(android));
        assertFalse(CpaRuntime.needsConfigRepair(fixed));
        assertFalse(CpaRuntime.needsConfigRepair("server:\n  host: \"a\\/b\"\n")); // YAML the core wrote: never touched
    }
    @Test public void failedStartDiagnosticSurvivesNoOpStop() {
        CpaRuntime.Snapshot failed = new CpaRuntime.Snapshot(CpaRuntime.State.FAILED, CpaRuntime.Reason.PROCESS_EXITED, 18318,
                "The core exited during startup (exit code 1).");
        assertTrue(CpaRuntime.keepsFailure(failed));
        assertTrue(CpaRuntime.keepsFailure(new CpaRuntime.Snapshot(CpaRuntime.State.STOPPED, CpaRuntime.Reason.PROCESS_EXITED, 18318, "The core exited (exit code 2).")));
        assertFalse(CpaRuntime.keepsFailure(new CpaRuntime.Snapshot(CpaRuntime.State.FAILED, CpaRuntime.Reason.PROCESS_EXITED, 18318)));
        assertFalse(CpaRuntime.keepsFailure(new CpaRuntime.Snapshot(CpaRuntime.State.RUNNING, CpaRuntime.Reason.NONE, 18318, "x")));
        assertFalse(CpaRuntime.keepsFailure(null));
    }
    @Test public void startDiagnosticNamesExitCodeOrHealthTimeout() {
        String exited = CpaRuntime.startDiagnostic(true, 1, "failed to load config: x");
        assertTrue(exited.contains("exit code 1")); assertTrue(exited.contains("Last core output:\nfailed to load config: x"));
        String silent = CpaRuntime.startDiagnostic(false, 0, "");
        assertTrue(silent.contains("health check")); assertTrue(silent.contains("printed no output"));
        assertEquals("bind_identity", CpaRuntime.safeStep(new java.io.IOException("bind_identity")));
        assertEquals("IOException", CpaRuntime.safeStep(new java.io.IOException("/data/user/0/secret path")));
    }
}
