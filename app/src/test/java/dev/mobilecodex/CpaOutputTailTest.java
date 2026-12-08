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
        for (String line : tail.lines()) assertTrue(line.length() <= CpaOutputTail.MAX_LINE_BYTES);
        assertTrue(out.length() <= CpaOutputTail.MAX_RENDER_CHARS + 1);
    }
    @Test public void unterminatedFinalLineIsKeptAndEmptyOutputRendersEmpty() {
        CpaOutputTail tail = new CpaOutputTail(null, null);
        assertEquals("", tail.render());
        feed(tail, "exec: not found"); tail.flush();
        assertEquals("exec: not found", tail.render());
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
