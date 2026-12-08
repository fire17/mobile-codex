package dev.mobilecodex;

import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

/** Pure value/helper tests only. Process/USERLAND/service/Android acceptance remains UNRUN. */
public class CpaRuntimeTest {
    private static Profile profile(int n) { return new Profile(n, "synthetic-profile", 1); }
    @Test public void derivedPortRejectsOverflowNullAndInvalidSlots() {
        assertEquals(18318, CpaRuntime.port(profile(1)));
        assertEquals(65535, CpaRuntime.port(profile(65535 - 18317)));
        for (int n : new int[]{0, -1, 65535 - 18317 + 1, Integer.MAX_VALUE, Integer.MIN_VALUE}) {
            try { CpaRuntime.port(profile(n)); fail(); }
            catch (IllegalArgumentException expected) { assertEquals("CPA_INVALID_PROFILE", expected.getMessage()); }
        }
        try { CpaRuntime.port(null); fail(); } catch (IllegalArgumentException expected) { /* safe */ }
    }
    @Test public void initialJsonUsesLocalV8IdentityPrivateFreshKeysAndNoOptionalNetwork() throws Exception {
        Profile p = profile(1);
        CpaStore.Record record = new CpaStore.Record(1, "11111111-1111-4111-8111-111111111111",
                "22222222-2222-4222-8222-222222222222", "synthetic-management-key-00000000", "synthetic-client-key-000000000000");
        JSONObject config = new JSONObject(new String(CpaRuntime.initialConfig(p, record), java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(8, config.getInt("config-version"));
        JSONObject server = config.getJSONObject("server");
        assertEquals(record.serverId, server.getString("server-id"));
        assertEquals("127.0.0.1", server.getString("host")); assertEquals(18318, server.getInt("port"));
        assertFalse(server.getJSONObject("discovery").getBoolean("enabled"));
        assertFalse(config.getJSONObject("plugins").getBoolean("enabled"));
        JSONObject management = config.getJSONObject("management");
        assertFalse(management.getBoolean("allow-remote"));
        assertTrue(management.getBoolean("disable-control-panel")); assertTrue(management.getBoolean("disable-auto-update-panel"));
        assertEquals(record.managementKey, management.getString("secret-key"));
        assertEquals(record.clientKey, config.getJSONObject("access").getJSONArray("api-keys").getString(0));
        assertEquals("/run/mobilecodex-cpa/state/oauth", config.getJSONObject("oauth").getString("auth-dir"));
        assertFalse(config.getJSONObject("observability").getJSONObject("logs").getBoolean("logging-to-file"));
    }
    @Test public void crossProfileConfigConstructionFailsClosed() throws Exception {
        CpaStore.Record record = new CpaStore.Record(1, "11111111-1111-4111-8111-111111111111",
                "22222222-2222-4222-8222-222222222222", "synthetic-management-key-00000000", "synthetic-client-key-000000000000");
        try { CpaRuntime.initialConfig(profile(2), record); fail(); }
        catch (IllegalArgumentException expected) { assertEquals("CPA_INVALID_PROFILE", expected.getMessage()); }
    }
    private static java.util.List<String> argv(boolean root, int n) {
        java.util.List<String> args = new java.util.ArrayList<>();
        args.add("/synthetic/native/libproot.so");
        if (root) args.add("-0"); else { args.add("-i"); args.add((10000 + n) + ":" + (10000 + n)); }
        java.util.Collections.addAll(args, "-r", "/synthetic/rootfs", "-b", "/dev", "-w", root ? "/root" : "/home/codex" + n,
                "/usr/bin/env", "-i", "HOME=" + (root ? "/root" : "/home/codex" + n), "USER=" + (root ? "root" : "codex" + n),
                "LOGNAME=" + (root ? "root" : "codex" + n));
        if (!root) args.add("CODEX_HOME=/home/codex" + n + "/.codex");
        java.util.Collections.addAll(args, "PATH=/usr/bin:/bin", "BROWSER=/usr/local/bin/xdg-open", "/bin/sh", "-c", "synthetic-script");
        return args;
    }
    @Test public void narrowBindOnlyOneGenerationAndPrivateEmptyHomeOverrides() throws Exception {
        java.util.List<String> args = argv(false, 1);
        CpaRuntime.bindArguments(args, "/synthetic/private/profile-1/synthetic-generation", 10001, false);
        int env = args.indexOf("/usr/bin/env");
        assertEquals("-b", args.get(env - 2));
        assertEquals("/synthetic/private/profile-1/synthetic-generation:/run/mobilecodex-cpa", args.get(env - 1));
        assertTrue(args.contains("HOME=/run/mobilecodex-cpa/state/home"));
        assertTrue(args.contains("CODEX_HOME=/run/mobilecodex-cpa/state/codex-home"));
        assertTrue(args.contains("CLAUDE_CONFIG_DIR=/run/mobilecodex-cpa/state/claude-home"));
        assertTrue(args.contains("BROWSER=/bin/false"));
        assertFalse(args.contains("HOME=/home/codex1")); assertFalse(args.contains("CODEX_HOME=/home/codex1/.codex"));
        assertEquals("10001:10001", args.get(args.indexOf("-i") + 1));
    }
    @Test public void setupOnlyRootGetsSameNarrowBindNotRootCoreFallback() throws Exception {
        java.util.List<String> args = argv(true, 1);
        CpaRuntime.bindArguments(args, "/synthetic/private/profile-1/synthetic-generation", 10001, true);
        assertTrue(args.contains("-0")); assertTrue(args.contains("HOME=/run/mobilecodex-cpa/state/home"));
        assertTrue(args.contains("CODEX_HOME=/run/mobilecodex-cpa/state/codex-home"));
        try { CpaRuntime.bindArguments(argv(true, 1), "/synthetic/private/profile-1/synthetic-generation", 10001, false); fail(); }
        catch (java.io.IOException expected) { assertEquals("unexpected_identity", expected.getMessage()); }
    }
    @Test public void unexpectedBoundaryIdentityEnvironmentAndSourceFailClosed() throws Exception {
        for (String source : new String[]{"relative", "/synthetic:escape", "/synthetic\nescape"}) {
            try { CpaRuntime.bindArguments(argv(false, 1), source, 10001, false); fail(); }
            catch (java.io.IOException expected) { assertEquals("bind_input", expected.getMessage()); }
        }
        java.util.List<String> args = argv(false, 1); args.set(args.indexOf("/usr/bin/env"), "/synthetic/env");
        try { CpaRuntime.bindArguments(args, "/synthetic/private", 10001, false); fail(); } catch (java.io.IOException expected) { /* safe */ }
        args = argv(false, 1); args.add(args.indexOf("/bin/sh"), "SYNTHETIC_SURPRISE=synthetic-value");
        try { CpaRuntime.bindArguments(args, "/synthetic/private", 10001, false); fail(); } catch (java.io.IOException expected) { assertEquals("unexpected_environment", expected.getMessage()); }
        try { CpaRuntime.bindArguments(argv(false, 2), "/synthetic/private", 10001, false); fail(); } catch (java.io.IOException expected) { assertEquals("unexpected_identity", expected.getMessage()); }
    }
    @Test public void otherProfileNeverReceivesFirstProfilesBindSource() throws Exception {
        java.util.List<String> first = argv(false, 1), second = argv(false, 2);
        CpaRuntime.bindArguments(first, "/synthetic/private/profile-1/synthetic-generation-a", 10001, false);
        CpaRuntime.bindArguments(second, "/synthetic/private/profile-2/synthetic-generation-b", 10002, false);
        assertFalse(second.toString().contains("profile-1")); assertFalse(first.toString().contains("profile-2"));
        assertTrue(second.contains("10002:10002"));
    }
    @Test public void removalDecisionRejectsStaleSameNumberAndUnexpectedRegisteredProfile() {
        Profile old = new Profile(1, "synthetic-old", 10), replacement = new Profile(1, "synthetic-new", 11);
        assertTrue(CpaRuntime.removalIdentityMatches(old, 1, 10));
        assertFalse(CpaRuntime.removalIdentityMatches(replacement, 1, 10));
        assertFalse(CpaRuntime.removalIdentityMatches(old, 2, 10));
        assertFalse(CpaRuntime.removalIdentityMatches(null, 1, 10));
        assertTrue(CpaRuntime.removalIdentityMatches(null, 1, -1));
        assertFalse(CpaRuntime.removalIdentityMatches(old, 1, -1));
        assertFalse(CpaRuntime.removalIdentityMatches(null, 1, -2));
    }
    @Test public void readinessNeverReadySendsNoAuthenticatedVerify() throws Exception {
        java.util.concurrent.atomic.AtomicInteger probes = new java.util.concurrent.atomic.AtomicInteger(),
                verifies = new java.util.concurrent.atomic.AtomicInteger();
        long start = System.nanoTime(), deadline = start + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(300);
        String result = CpaRuntime.awaitReadyThenVerify(timeout -> { probes.incrementAndGet(); return 503; },
                () -> true, deadline, () -> { verifies.incrementAndGet(); return "synthetic-verify"; });
        assertNull(result);
        assertEquals(0, verifies.get());
        assertTrue(probes.get() >= 1);
        assertTrue(System.nanoTime() - start < java.util.concurrent.TimeUnit.SECONDS.toNanos(2));
    }
    @Test public void readinessAfterRetriesVerifiesExactlyOnce() throws Exception {
        java.util.concurrent.atomic.AtomicInteger probes = new java.util.concurrent.atomic.AtomicInteger(),
                verifies = new java.util.concurrent.atomic.AtomicInteger();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        String result = CpaRuntime.awaitReadyThenVerify(timeout -> probes.incrementAndGet() < 3 ? -1 : 200,
                () -> true, deadline, () -> { verifies.incrementAndGet(); return "synthetic-verify"; });
        assertEquals("synthetic-verify", result);
        assertEquals(1, verifies.get());
        assertEquals(3, probes.get());
    }
    @Test public void cancelledOrDeadProcessStopsBeforeAnyProbeOrVerify() throws Exception {
        java.util.concurrent.atomic.AtomicInteger probes = new java.util.concurrent.atomic.AtomicInteger(),
                verifies = new java.util.concurrent.atomic.AtomicInteger();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        assertNull(CpaRuntime.awaitReadyThenVerify(timeout -> { probes.incrementAndGet(); return 200; },
                () -> false, deadline, () -> { verifies.incrementAndGet(); return "synthetic-verify"; }));
        assertEquals(0, probes.get());
        assertEquals(0, verifies.get());
    }
    @Test public void serviceIdentityKeyIncludesBothCreatedAtAndOpaqueGeneration() {
        String a = "11111111-1111-4111-8111-111111111111", b = "22222222-2222-4222-8222-222222222222";
        String original = CpaService.identityKey(1, 10, a);
        assertNotEquals(original, CpaService.identityKey(1, 11, a));
        assertNotEquals(original, CpaService.identityKey(1, 10, b));
        assertNotEquals(original, CpaService.identityKey(2, 10, a));
        for (String invalid : new String[]{null, "", "synthetic-not-a-uuid"}) {
            try { CpaService.identityKey(1, 10, invalid); fail(); }
            catch (IllegalArgumentException expected) { assertEquals("CPA_STALE_REQUEST", expected.getMessage()); }
        }
    }
}
