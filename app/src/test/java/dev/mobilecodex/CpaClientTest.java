package dev.mobilecodex;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.Test;
import static org.junit.Assert.*;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;

/** Counted synthetic HTTP integration fixtures. No provider/inference or non-loopback traffic. */
public class CpaClientTest {
    private static final String ID = "cc788ea9-62ab-405f-ae22-6b157ec25eef";
    private static final String GEN = "b3a1ef77-1fac-4ad1-b6ef-6ce38b0b32e4";
    private static final String KEY = "CPA_SYNTHETIC_MANAGEMENT";
    private static final String CLIENT = "CPA_SYNTHETIC_CLIENT";
    private static final String ETAG = "\"" + String.join("", Collections.nCopies(64, "a")) + "\"";
    private static final String NEXT = "\"" + String.join("", Collections.nCopies(64, "b")) + "\"";
    private static final String CONFIG = "{\"config-version\":8,\"server\":{\"server-id\":\"" + ID
            + "\"},\"management\":{\"secret-key\":\"CPA_SYNTHETIC_CONFIG_SECRET\"},\"access\":{\"api-keys\":[\"" + CLIENT + "\"]}}";
    private static final String ACK = "{\"status\":\"ok\",\"config-version\":8,\"server-id\":\"" + ID + "\"}";
    private static final class Gate implements CpaClient.Control {
        final AtomicBoolean current = new AtomicBoolean(true), rejected = new AtomicBoolean(false);
        final AtomicInteger checks = new AtomicInteger();
        final CountDownLatch checkedTwice = new CountDownLatch(1);
        public boolean current() { if (checks.incrementAndGet() >= 2) checkedTwice.countDown(); return current.get(); }
        public boolean rejected() { return rejected.get(); }
        volatile java.nio.file.Path targetDir;
        volatile Runnable afterFinish;
        volatile boolean failRejectedWrite;
        public void reject() { rejected.set(true); }
        private java.nio.file.Path target(int port, String id) {
            if (targetDir == null) throw new IllegalStateException("CPA_SYNTHETIC_TARGET_UNWIRED");
            return targetDir.resolve("target-" + port + "-" + id);
        }
        private static final Object TARGETS = new Object();
        private int state(int port, String id) {
            try {
                java.nio.file.Path p = target(port, id);
                if (!java.nio.file.Files.exists(p)) return 0;
                byte[] bytes = java.nio.file.Files.readAllBytes(p);
                return bytes.length == 1 ? bytes[0] : 2;
            } catch (Exception e) { return 2; }
        }
        private void write(int port, String id, int state) {
            try { java.nio.file.Files.write(target(port, id), new byte[]{(byte) state}); }
            catch (Exception e) { throw new IllegalStateException("CPA_SYNTHETIC_TARGET_IO"); }
        }
        public boolean targetRejected(int port, String id) { synchronized (TARGETS) { return state(port, id) != 0; } }
        public void beginTargetRequest(int port, String id) {
            synchronized (TARGETS) { if (state(port, id) != 0) throw new IllegalStateException("CPA_SYNTHETIC_TARGET_REJECTED"); write(port, id, 1); }
        }
        public void finishTargetRequest(int port, String id, boolean authRejected) {
            synchronized (TARGETS) {
                if (authRejected && failRejectedWrite) throw new IllegalStateException("CPA_SYNTHETIC_REJECT_WRITE_FAILED");
                if (authRejected || state(port, id) != 2) write(port, id, authRejected ? 2 : 0);
            }
            Runnable hook = afterFinish; if (hook != null) hook.run();
        }
        public void clearTargetRejection(int port, String id) { synchronized (TARGETS) { write(port, id, 0); } }
    }
    private interface Handler { MockResponse handle(RecordedRequest r) throws Exception; }
    /** okhttp3.mockwebserver on 127.0.0.1 only; android.jar unit-test classpath lacks the JDK HTTP server. */
    private static final class Fixture implements AutoCloseable {
        final MockWebServer server = new MockWebServer();
        final java.nio.file.Path targetDir;
        final AtomicInteger requests = new AtomicInteger(), config = new AtomicInteger(), lists = new AtomicInteger(), puts = new AtomicInteger();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        volatile Handler handler;
        Fixture() throws Exception {
            targetDir = java.nio.file.Files.createTempDirectory("CPA_SYNTHETIC_TARGET_");
            handler = r -> resp(200, isConfig(r) ? CONFIG : "[\"" + CLIENT + "\"]", ETAG);
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest r) {
                    requests.incrementAndGet();
                    if (isConfig(r)) config.incrementAndGet(); else if ("PUT".equals(r.getMethod())) puts.incrementAndGet(); else lists.incrementAndGet();
                    try { return handler.handle(r); } catch (Throwable ex) { failure.compareAndSet(null, ex); return drop(); }
                }
            });
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0);
        }
        int port() { return server.getPort(); }
        CpaClient client(Gate gate) { return client(gate, KEY, new CpaClient.Limits(1000, 1000, 1000, 1048576)); }
        CpaClient client(Gate gate, String key, CpaClient.Limits limits) {
            gate.targetDir = targetDir; return new CpaClient(port(), GEN, ID, key, gate, limits);
        }
        public void close() {
            try { server.shutdown(); } catch (Exception ignored) { /* test teardown */ }
            try (java.util.stream.Stream<java.nio.file.Path> paths = java.nio.file.Files.walk(targetDir)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { java.nio.file.Files.deleteIfExists(p); } catch (Exception ignored) {} });
            } catch (Exception ignored) {}
            if (failure.get() != null) throw new AssertionError("Synthetic fixture failed", failure.get());
        }
    }
    private interface SocketHandler { void handle(java.net.Socket socket, int request, String headers) throws Exception; }
    private static final class RawFixture implements AutoCloseable {
        final java.net.ServerSocket server = new java.net.ServerSocket();
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        final AtomicInteger requests = new AtomicInteger();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final java.nio.file.Path targetDir;
        volatile java.net.Socket owned;
        volatile boolean closing;
        RawFixture(SocketHandler handler) throws Exception {
            targetDir = java.nio.file.Files.createTempDirectory("CPA_SYNTHETIC_RAW_TARGET_");
            server.setReceiveBufferSize(1024); server.bind(new InetSocketAddress("127.0.0.1", 0), 4);
            executor.submit(() -> {
                while (!closing) {
                    try (java.net.Socket socket = server.accept()) {
                        owned = socket; socket.setSoTimeout(2500);
                        int index = requests.incrementAndGet();
                        ByteArrayOutputStream headers = new ByteArrayOutputStream(); int tail = 0;
                        while (headers.size() < 16384) {
                            int b = socket.getInputStream().read(); if (b < 0) throw new java.io.EOFException();
                            headers.write(b); tail = (tail << 8) | b; if (tail == 0x0d0a0d0a) break;
                        }
                        handler.handle(socket, index, headers.toString("US-ASCII"));
                    } catch (java.io.IOException expectedFault) { /* deliberate drip/cancel/closed socket */ }
                    catch (InterruptedException interrupted) { if (!closing) failure.compareAndSet(null, interrupted); Thread.currentThread().interrupt(); return; }
                    catch (Throwable ex) { failure.compareAndSet(null, ex); return; }
                    finally { owned = null; }
                }
            });
        }
        int port() { return server.getLocalPort(); }
        CpaClient client(Gate gate, CpaClient.Limits limits) {
            gate.targetDir = targetDir; return new CpaClient(port(), GEN, ID, KEY, gate, limits);
        }
        public void close() throws Exception {
            closing = true; server.close(); java.net.Socket socket = owned; if (socket != null) socket.close(); executor.shutdownNow();
            assertTrue(executor.awaitTermination(1, TimeUnit.SECONDS));
            try (java.util.stream.Stream<java.nio.file.Path> paths = java.nio.file.Files.walk(targetDir)) {
                for (java.nio.file.Path p : (Iterable<java.nio.file.Path>) paths.sorted(java.util.Comparator.reverseOrder())::iterator)
                    java.nio.file.Files.deleteIfExists(p);
            }
            if (failure.get() != null) throw new AssertionError("Synthetic raw fixture failed", failure.get());
        }
    }
    private static byte[] rawHeaders(int length) {
        return ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + length
                + "\r\nX-CPA-SERVER-ID: " + ID + "\r\nETag: " + ETAG + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
    }
    private static void rawConfig(java.net.Socket socket) throws Exception {
        byte[] data = CONFIG.getBytes(StandardCharsets.UTF_8);
        socket.getOutputStream().write(rawHeaders(data.length)); socket.getOutputStream().write(data); socket.getOutputStream().flush();
    }
    private static boolean isConfig(RecordedRequest r) { return "/v8/management/config".equals(r.getPath()); }
    private static MockResponse resp(int status, String body, String etag) {
        MockResponse m = new MockResponse().setResponseCode(status)
                .setHeader("X-CPA-SERVER-ID", ID).setHeader("X-CPA-VERSION", "8.1.18").setHeader("X-CPA-SUPPORT-PLUGIN", "false")
                .setBody(body);
        if (etag != null) m.setHeader("ETag", etag);
        return m;
    }
    /** Server already read the full request (a write may be committed) then drops: no status, no identity. */
    private static MockResponse drop() { return new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST); }
    private static String body(RecordedRequest r) { return r.getBody().readUtf8(); }
    @Test public void rawShapesHeadersStoredEtagAndSafeDto() throws Exception {
        try (Fixture f = new Fixture()) {
            AtomicReference<String> submitted = new AtomicReference<>();
            f.handler = r -> {
                assertEquals("Bearer " + KEY, r.getHeader("Authorization"));
                assertNull(r.getHeader("X-Management-Key")); assertNull(r.getRequestUrl().query());
                if (isConfig(r)) { assertEquals("GET", r.getMethod()); return resp(200, CONFIG, ETAG); }
                if ("PUT".equals(r.getMethod())) {
                    assertTrue(r.getHeader("Content-Type").startsWith("application/json"));
                    assertEquals(ETAG, r.getHeader("If-Match")); submitted.set(body(r)); return resp(200, ACK, NEXT);
                }
                return resp(200, "[\"" + CLIENT + "\"]", ETAG);
            };
            CpaClient c = f.client(new Gate()); assertTrue(c.explicitRetry());
            CpaClient.Reply read = c.readClientKeys(new CpaClient.Cancel());
            assertTrue(read.ok()); assertEquals(ETAG, read.etag); assertEquals(Collections.singletonList(CLIENT), read.keys);
            assertEquals(1, f.config.get()); assertEquals(1, f.lists.get());
            CpaClient.Reply write = c.replaceClientKeys(Arrays.asList(CLIENT, "CPA_SYNTHETIC_SECOND"), read.etag, new CpaClient.Cancel());
            assertEquals(CpaClient.Reason.PERSISTED_RUNTIME_UNVERIFIED, write.reason);
            assertTrue(write.persisted); assertTrue(write.runtimeUnverified); assertFalse(write.ambiguous); assertEquals(NEXT, write.etag);
            assertEquals(2, new JSONArray(submitted.get()).length()); assertTrue(submitted.get().startsWith("["));
            assertEquals(1, f.puts.get()); assertEquals(1, f.config.get());
            CpaClient.Reply meta = c.verify(new CpaClient.Cancel()); assertEquals(ID, meta.metadata.serverId);
            assertEquals("8.1.18", meta.metadata.version); assertFalse(meta.metadata.pluginSupported); assertTrue(meta.keys.isEmpty());
            for (String text : Arrays.asList(c.toString(), read.toString(), read.keys.toString(), write.toString(), meta.toString(), meta.metadata.toString())) {
                assertFalse(text.contains("CPA_SYNTHETIC")); assertFalse(text.contains(ID)); assertFalse(text.contains(GEN));
            }
            try { read.keys.add("CPA_SYNTHETIC_FORBIDDEN"); fail(); } catch (UnsupportedOperationException expected) { assertNotNull(expected); }
        }
    }
    @Test public void blankKeyAndInvalidConditionalWritesDispatchZero() throws Exception {
        try (Fixture f = new Fixture()) {
            CpaClient c = f.client(new Gate(), "", new CpaClient.Limits(500, 500, 500, 1000));
            assertEquals(CpaClient.Reason.EMPTY_KEY, c.verify(null).reason);
            CpaClient valid = f.client(new Gate());
            for (String etag : Arrays.asList(null, "", "*", "W/" + ETAG, "CPA_SYNTHETIC_TAG"))
                assertEquals(CpaClient.Reason.BAD_INPUT, valid.replaceClientKeys(Collections.singletonList(CLIENT), etag, null).reason);
            assertEquals(0, f.requests.get());
        }
    }
    @Test public void stale412KeepsActualEtagAndDoesNotReplay() throws Exception {
        try (Fixture f = new Fixture()) {
            f.handler = r -> isConfig(r) ? resp(200, CONFIG, ETAG) : resp(412, "{\"error\":\"precondition_failed\",\"details\":\"CPA_SYNTHETIC_SECRET\"}", NEXT);
            CpaClient c = f.client(new Gate()); assertTrue(c.explicitRetry());
            CpaClient.Reply r = c.replaceClientKeys(Collections.singletonList(CLIENT), ETAG, null);
            assertEquals(412, r.status); assertEquals(CpaClient.Reason.PRECONDITION_FAILED, r.reason); assertEquals(NEXT, r.etag);
            assertFalse(r.persisted); assertEquals(1, f.puts.get()); assertFalse(r.toString().contains("CPA_SYNTHETIC"));
        }
    }
    @Test public void sixWrongFirstCallsAcrossInstancesSendOneAndLatchAll() throws Exception {
        try (Fixture f = new Fixture()) {
            CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
            f.handler = r -> { entered.countDown(); assertTrue(release.await(2, TimeUnit.SECONDS)); return resp(401, "{\"error\":\"CPA_SYNTHETIC_BAD_KEY\"}", null); };
            ExecutorService pool = Executors.newFixedThreadPool(6);
            try {
                List<Gate> gates = new ArrayList<>(); List<CpaClient> clients = new ArrayList<>(); List<Future<CpaClient.Reply>> replies = new ArrayList<>();
                for (int i = 0; i < 6; i++) { Gate gate = new Gate(); gates.add(gate); clients.add(f.client(gate)); }
                assertTrue(clients.get(0).explicitRetry());
                replies.add(pool.submit(() -> clients.get(0).readClientKeys(null))); assertTrue(entered.await(1, TimeUnit.SECONDS));
                for (int i = 1; i < 6; i++) { final int n = i; replies.add(pool.submit(() -> clients.get(n).readClientKeys(null))); }
                for (int i = 1; i < 6; i++) assertTrue(gates.get(i).checkedTwice.await(1, TimeUnit.SECONDS));
                release.countDown();
                for (Future<CpaClient.Reply> r : replies) assertEquals(CpaClient.Reason.REJECTED, r.get(2, TimeUnit.SECONDS).reason);
                assertEquals(1, f.requests.get()); assertEquals(0, f.lists.get());
                for (Gate gate : gates) assertTrue(gate.rejected.get());
                assertEquals(CpaClient.Reason.REJECTED, f.client(gates.get(0)).verify(null).reason);
                assertEquals(1, f.requests.get()); assertFalse(clients.get(0).explicitRetry());
                gates.get(0).rejected.set(false); assertTrue(clients.get(0).explicitRetry());
                assertEquals(CpaClient.Reason.REJECTED, clients.get(0).verify(null).reason); assertEquals(2, f.requests.get());
            } finally { release.countDown(); pool.shutdownNow(); }
        }
    }
    @Test public void distinctTargetRemainsUsableAnd403StaysRejected() throws Exception {
        try (Fixture bad = new Fixture(); Fixture good = new Fixture()) {
            bad.handler = r -> resp(403, "{\"error\":\"CPA_SYNTHETIC_BANNED\"}", null);
            Gate gate = new Gate(); CpaClient b = bad.client(gate); assertTrue(b.explicitRetry());
            assertEquals(CpaClient.Reason.REJECTED, b.verify(null).reason); assertTrue(gate.rejected.get());
            CpaClient g = good.client(new Gate()); assertTrue(g.explicitRetry()); assertTrue(g.readClientKeys(null).ok());
            assertEquals(1, bad.requests.get()); assertEquals(2, good.requests.get());
        }
    }
    @Test public void identityMismatchCannotAdoptPreAuthMetadata() throws Exception {
        try (Fixture f = new Fixture()) {
            f.handler = r -> resp(200, CONFIG.replace(ID, GEN), ETAG); // pre-auth version header present, body identity wrong
            CpaClient c = f.client(new Gate()); assertTrue(c.explicitRetry());
            CpaClient.Reply r = c.readClientKeys(null); assertEquals(CpaClient.Reason.WRONG_IDENTITY, r.reason);
            assertNull(r.metadata); assertEquals(1, f.requests.get()); assertEquals(0, f.lists.get());
        }
    }
    @Test public void redirectsNeverForwardAuthToSink() throws Exception {
        try (Fixture source = new Fixture(); Fixture sink = new Fixture()) {
            source.handler = r -> resp(307, "{}", null).setHeader("Location", "http://127.0.0.1:" + sink.port() + "/CPA_SYNTHETIC_SINK");
            CpaClient c = source.client(new Gate()); assertTrue(c.explicitRetry());
            assertEquals(CpaClient.Reason.REDIRECT, c.readClientKeys(null).reason);
            assertEquals(1, source.requests.get()); assertEquals(0, sink.requests.get());
        }
    }
    @Test public void malformedStrictJsonMissingEtagAndOversizeAreTyped() throws Exception {
        try (Fixture f = new Fixture()) {
            CpaClient c = f.client(new Gate(), KEY, new CpaClient.Limits(500, 500, 500, 1024)); assertTrue(c.explicitRetry());
            for (String data : Arrays.asList("CPA_SYNTHETIC_NOT_JSON", "{'server':{}}", "{\"server\":{},}", "[true,]", "{} {}")) {
                f.handler = r -> resp(200, data, ETAG);
                assertEquals(CpaClient.Reason.MALFORMED, c.verify(null).reason);
            }
            f.handler = r -> resp(200, CONFIG, null); assertEquals(CpaClient.Reason.MALFORMED, c.verify(null).reason);
            f.handler = r -> resp(200, String.join("", Collections.nCopies(2048, "x")), ETAG);
            assertEquals(CpaClient.Reason.TOO_LARGE, c.verify(null).reason);
            String deep = String.join("", Collections.nCopies(80, "[")) + "0" + String.join("", Collections.nCopies(80, "]"));
            f.handler = r -> resp(200, deep, ETAG); assertEquals(CpaClient.Reason.MALFORMED, c.verify(null).reason);
        }
    }
    @Test public void commitThenDropIsAmbiguousReadbackNeverReplaysMutation() throws Exception {
        try (Fixture f = new Fixture()) {
            AtomicReference<String> saved = new AtomicReference<>("[]");
            f.handler = r -> {
                if (isConfig(r)) return resp(200, CONFIG, ETAG);
                if ("PUT".equals(r.getMethod())) { saved.set(body(r)); return drop(); }
                return resp(200, saved.get(), NEXT);
            };
            CpaClient c = f.client(new Gate()); assertTrue(c.explicitRetry());
            CpaClient.Reply write = c.replaceClientKeys(Collections.singletonList(CLIENT), ETAG, null);
            assertTrue(write.ambiguous); assertFalse(write.persisted); assertTrue(write.runtimeUnverified); assertEquals(1, f.puts.get());
            assertEquals(CpaClient.Reason.REJECTED, c.readClientKeys(null).reason); // unknown auth outcome stays pending
            assertTrue(c.explicitRetry());
            CpaClient.Reply readback = c.readClientKeys(null); assertTrue(readback.ok()); assertEquals(Collections.singletonList(CLIENT), readback.keys);
            assertEquals(1, f.puts.get());
        }
    }
    @Test public void timeoutAndExplicitCancelAreBoundedAndSafe() throws Exception {
        try (Fixture f = new Fixture()) {
            CountDownLatch entered = new CountDownLatch(1), finish = new CountDownLatch(1);
            f.handler = r -> { entered.countDown(); finish.await(2, TimeUnit.SECONDS); return drop(); };
            CpaClient c = f.client(new Gate(), KEY, new CpaClient.Limits(100, 100, 100, 1024)); assertTrue(c.explicitRetry());
            assertEquals(CpaClient.Reason.TIMEOUT, c.verify(null).reason);
            assertTrue(c.explicitRetry()); // lost-status timeout required explicit repair
            ExecutorService pool = Executors.newSingleThreadExecutor(); CpaClient.Cancel cancel = new CpaClient.Cancel();
            try {
                Future<CpaClient.Reply> future = pool.submit(() -> c.verify(cancel)); assertTrue(entered.await(1, TimeUnit.SECONDS));
                cancel.cancel(); assertEquals(CpaClient.Reason.CANCELLED, future.get(1, TimeUnit.SECONDS).reason);
            } finally { finish.countDown(); pool.shutdownNow(); }
        }
    }
    @Test public void queuedCancelDeletedGenerationAndLateResponseAreDiscarded() throws Exception {
        try (Fixture f = new Fixture()) {
            CountDownLatch entered = new CountDownLatch(1), finish = new CountDownLatch(1);
            f.handler = r -> { entered.countDown(); assertTrue(finish.await(2, TimeUnit.SECONDS)); return resp(200, CONFIG, ETAG); };
            Gate first = new Gate(), deleted = new Gate(); CpaClient active = f.client(first), stale = f.client(deleted);
            assertTrue(active.explicitRetry()); ExecutorService pool = Executors.newFixedThreadPool(3);
            try {
                Future<CpaClient.Reply> a = pool.submit(() -> active.verify(null)); assertTrue(entered.await(1, TimeUnit.SECONDS));
                Future<CpaClient.Reply> b = pool.submit(() -> stale.readClientKeys(null)); assertTrue(deleted.checkedTwice.await(1, TimeUnit.SECONDS));
                Gate cancelledGate = new Gate(); CpaClient.Cancel cancel = new CpaClient.Cancel(); CpaClient queued = f.client(cancelledGate);
                Future<CpaClient.Reply> d = pool.submit(() -> queued.readClientKeys(cancel)); assertTrue(cancelledGate.checkedTwice.await(1, TimeUnit.SECONDS));
                cancel.cancel(); assertEquals(CpaClient.Reason.CANCELLED, d.get(1, TimeUnit.SECONDS).reason);
                deleted.current.set(false); first.current.set(false); finish.countDown();
                assertEquals(CpaClient.Reason.STALE, a.get(1, TimeUnit.SECONDS).reason);
                assertEquals(CpaClient.Reason.STALE, b.get(1, TimeUnit.SECONDS).reason); assertEquals(1, f.requests.get());
            } finally { finish.countDown(); pool.shutdownNow(); }
        }
    }
    @Test public void queueTimeoutAndCapacityAreBoundedAcrossInstances() throws Exception {
        try (Fixture f = new Fixture()) {
            CountDownLatch entered = new CountDownLatch(1), finish = new CountDownLatch(1);
            f.handler = r -> { entered.countDown(); assertTrue(finish.await(2, TimeUnit.SECONDS)); return resp(200, CONFIG, ETAG); };
            Gate first = new Gate(); CpaClient active = f.client(first, KEY, new CpaClient.Limits(1000, 8000, 3000, 1024));
            assertTrue(active.explicitRetry()); ExecutorService pool = Executors.newFixedThreadPool(17);
            try {
                Future<CpaClient.Reply> a = pool.submit(() -> active.verify(null)); assertTrue(entered.await(1, TimeUnit.SECONDS));
                CpaClient shortWait = f.client(new Gate(), KEY, new CpaClient.Limits(1000, 1000, 30, 1024));
                assertEquals(CpaClient.Reason.QUEUE_TIMEOUT, shortWait.readClientKeys(null).reason);
                List<Future<CpaClient.Reply>> waiting = new ArrayList<>(); List<CpaClient.Cancel> cancels = new ArrayList<>();
                for (int i = 0; i < 15; i++) {
                    Gate gate = new Gate(); CpaClient queued = f.client(gate, KEY, new CpaClient.Limits(1000, 1000, 3000, 1024));
                    CpaClient.Cancel cancel = new CpaClient.Cancel(); cancels.add(cancel);
                    waiting.add(pool.submit(() -> queued.readClientKeys(cancel))); assertTrue(gate.checkedTwice.await(1, TimeUnit.SECONDS));
                }
                assertEquals(CpaClient.Reason.QUEUE_FULL, f.client(new Gate()).verify(null).reason);
                for (CpaClient.Cancel cancel : cancels) cancel.cancel();
                for (Future<CpaClient.Reply> r : waiting) assertEquals(CpaClient.Reason.CANCELLED, r.get(1, TimeUnit.SECONDS).reason);
                finish.countDown(); assertTrue(a.get(1, TimeUnit.SECONDS).ok()); assertEquals(1, f.requests.get());
            } finally { finish.countDown(); pool.shutdownNow(); }
        }
    }
    @Test public void successfulCallsSerializeAcrossInstancesAndDifferentKeysReverify() throws Exception {
        try (Fixture f = new Fixture()) {
            CountDownLatch firstList = new CountDownLatch(1), releaseList = new CountDownLatch(1), anotherList = new CountDownLatch(1);
            f.handler = r -> {
                if (!isConfig(r)) {
                    if (f.lists.get() == 1) { firstList.countDown(); assertTrue(releaseList.await(2, TimeUnit.SECONDS)); }
                    else anotherList.countDown();
                }
                return resp(200, isConfig(r) ? CONFIG : "[\"" + CLIENT + "\"]", ETAG);
            };
            Gate gate = new Gate(); CpaClient a = f.client(gate), b = f.client(gate); assertTrue(a.explicitRetry());
            ExecutorService pool = Executors.newFixedThreadPool(6);
            try {
                CountDownLatch start = new CountDownLatch(1); List<Future<CpaClient.Reply>> results = new ArrayList<>();
                for (int i = 0; i < 6; i++) {
                    CpaClient c = i % 2 == 0 ? a : b;
                    results.add(pool.submit(() -> { start.await(); return c.readClientKeys(null); }));
                }
                start.countDown(); assertTrue(firstList.await(1, TimeUnit.SECONDS));
                assertFalse(anotherList.await(50, TimeUnit.MILLISECONDS)); releaseList.countDown();
                for (Future<CpaClient.Reply> r : results) assertTrue(r.get(2, TimeUnit.SECONDS).ok());
                assertEquals(1, f.config.get()); assertEquals(6, f.lists.get());
                CpaClient different = f.client(new Gate(), "CPA_SYNTHETIC_OTHER_MANAGEMENT", new CpaClient.Limits(1000, 1000, 1000, 1024));
                assertTrue(different.readClientKeys(null).ok()); assertEquals(2, f.config.get());
                assertTrue(a.readClientKeys(null).ok()); assertEquals(3, f.config.get());
            } finally { pool.shutdownNow(); }
        }
    }
    @Test public void committedDropCancelAndStaleBothRemainAmbiguous() throws Exception {
        for (boolean delete : new boolean[]{false, true}) try (Fixture f = new Fixture()) {
            Gate gate = new Gate(); CpaClient c = f.client(gate); assertTrue(c.explicitRetry()); assertTrue(c.verify(null).ok());
            AtomicReference<String> saved = new AtomicReference<>("[]"); CpaClient.Cancel cancel = new CpaClient.Cancel();
            f.handler = r -> {
                if (isConfig(r)) return resp(200, CONFIG, ETAG);
                if ("PUT".equals(r.getMethod())) {
                    saved.set(body(r)); // committed, then caller cancellation/deletion races the dropped reply
                    if (delete) gate.current.set(false); else cancel.cancel();
                    return drop();
                }
                return resp(200, saved.get(), NEXT);
            };
            CpaClient.Reply reply = c.replaceClientKeys(Collections.singletonList(CLIENT), ETAG, cancel);
            assertEquals(CpaClient.Reason.AMBIGUOUS_WRITE, reply.reason); assertTrue(reply.ambiguous); assertFalse(reply.persisted);
            assertEquals(1, f.puts.get());
            gate.current.set(true);
            assertEquals(CpaClient.Reason.REJECTED, c.readClientKeys(new CpaClient.Cancel()).reason);
            assertTrue(c.explicitRetry());
            assertEquals(Collections.singletonList(CLIENT), c.readClientKeys(new CpaClient.Cancel()).keys);
            assertEquals(1, f.puts.get());
        }
    }
    @Test public void sentPutUnverifiable200AndRedirectStayAmbiguous() throws Exception {
        for (String mode : Arrays.asList("missing", "foreign", "redirect")) try (Fixture f = new Fixture()) {
            Gate gate = new Gate(); CpaClient c = f.client(gate); assertTrue(c.explicitRetry()); assertTrue(c.verify(null).ok());
            f.handler = r -> {
                body(r); // fixture committed the synthetic list before replying
                // missing/redirect: no X-CPA-SERVER-ID at all; foreign: wrong UUID
                MockResponse m = new MockResponse().setResponseCode("redirect".equals(mode) ? 307 : 200).setBody(ACK).setHeader("ETag", NEXT);
                if ("foreign".equals(mode)) m.setHeader("X-CPA-SERVER-ID", GEN);
                if ("redirect".equals(mode)) m.setHeader("Location", "http://127.0.0.1:" + f.port() + "/CPA_SYNTHETIC_SINK");
                return m;
            };
            CpaClient.Reply reply = c.replaceClientKeys(Collections.singletonList(CLIENT), ETAG, null);
            assertEquals(CpaClient.Reason.AMBIGUOUS_WRITE, reply.reason); assertFalse(reply.persisted); assertEquals(1, f.puts.get());
        }
    }
    @Test public void configAndAckRequireActualSupportedIntegerVersion() throws Exception {
        for (String version : Arrays.asList("\"8\"", "8.0", "8.5", "9", "true", "null", "MISSING")) {
            try (Fixture f = new Fixture()) {
                String badConfig = "MISSING".equals(version) ? CONFIG.replace("\"config-version\":8,", "") : CONFIG.replace("\"config-version\":8", "\"config-version\":" + version);
                f.handler = r -> resp(200, badConfig, ETAG);
                CpaClient c = f.client(new Gate()); assertTrue(c.explicitRetry());
                assertEquals(CpaClient.Reason.MALFORMED, c.readClientKeys(null).reason); assertEquals(0, f.lists.get());
            }
            try (Fixture f = new Fixture()) {
                String badAck = "MISSING".equals(version) ? ACK.replace("\"config-version\":8,", "") : ACK.replace("\"config-version\":8", "\"config-version\":" + version);
                f.handler = r -> resp(200, isConfig(r) ? CONFIG : badAck, ETAG);
                CpaClient c = f.client(new Gate()); assertTrue(c.explicitRetry());
                CpaClient.Reply reply = c.replaceClientKeys(Collections.singletonList(CLIENT), ETAG, null);
                assertTrue(reply.ambiguous); assertFalse(reply.persisted); assertEquals(1, f.puts.get());
            }
        }
    }
    private static void evictCoordinator(Fixture fixture) { evictCoordinator(fixture.targetDir, fixture.port()); }
    private static void evictCoordinator(java.nio.file.Path targetDir) { evictCoordinator(targetDir, -1); }
    private static void evictCoordinator(java.nio.file.Path targetDir, int keep) {
        for (int i = 0; i < 40; i++) {
            int port = 32000 + i; if (port == keep) continue;
            Gate gate = new Gate(); gate.targetDir = targetDir;
            CpaClient unrelated = new CpaClient(port, GEN, ID, KEY, gate);
            assertTrue(unrelated.explicitRetry()); // no network: only unrelated target permission/state
        }
    }
    @Test public void dormantTargetRejectionSurvivesNewClientAndCoordinatorEviction() throws Exception {
        try (Fixture f = new Fixture()) {
            Gate active = new Gate(), dormant = new Gate(); CpaClient first = f.client(active), asleep = f.client(dormant);
            assertTrue(first.explicitRetry()); f.handler = r -> resp(401, "{}", null);
            assertEquals(CpaClient.Reason.REJECTED, first.verify(null).reason); assertFalse(dormant.rejected.get());
            assertEquals(CpaClient.Reason.REJECTED, asleep.verify(null).reason); assertEquals(1, f.requests.get());
            evictCoordinator(f);
            Gate restored = new Gate(); CpaClient reopened = f.client(restored);
            assertEquals(CpaClient.Reason.REJECTED, reopened.verify(null).reason); assertEquals(1, f.requests.get());
            restored.rejected.set(false); assertTrue(reopened.explicitRetry());
            f.handler = r -> resp(200, CONFIG, ETAG); assertTrue(reopened.verify(null).ok()); assertEquals(2, f.requests.get());
        }
    }
    @Test public void rejectedStateWriteFailureLeavesDurablePendingFailClosed() throws Exception {
        try (Fixture f = new Fixture()) {
            Gate active = new Gate(); active.failRejectedWrite = true;
            CpaClient first = f.client(active); assertTrue(first.explicitRetry()); f.handler = r -> resp(403, "{}", null);
            assertEquals(CpaClient.Reason.REJECTED, first.verify(null).reason); assertEquals(1, f.requests.get());
            evictCoordinator(f); Gate restored = new Gate(); CpaClient reopened = f.client(restored);
            assertTrue(restored.targetRejected(f.port(), ID));
            assertEquals(CpaClient.Reason.REJECTED, reopened.verify(null).reason); assertEquals(1, f.requests.get());
        }
    }
    @Test public void observedAuthRejectionLatchesBeforeCancelOrDeletionDiscard() throws Exception {
        for (int status : new int[]{401, 403}) for (boolean delete : new boolean[]{false, true}) try (Fixture f = new Fixture()) {
            CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
            f.handler = r -> {
                entered.countDown(); assertTrue(release.await(2, TimeUnit.SECONDS));
                return resp(status, "{}", null); // client may cancel mid-write; MockWebServer absorbs the broken pipe
            };
            Gate firstGate = new Gate(), queuedGate = new Gate(); f.client(firstGate); CpaClient queued = f.client(queuedGate);
            CpaClient.Cancel cancel = new CpaClient.Cancel();
            CpaClient first = new CpaClient(f.port(), GEN, ID, KEY, firstGate, new CpaClient.Limits(1000, 1000, 1000, 1024), observed -> {
                assertEquals(status, observed); if (delete) firstGate.current.set(false); else cancel.cancel();
            });
            assertTrue(first.explicitRetry()); ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<CpaClient.Reply> a = pool.submit(() -> first.verify(cancel)); assertTrue(entered.await(1, TimeUnit.SECONDS));
                Future<CpaClient.Reply> b = pool.submit(() -> queued.readClientKeys(null)); assertTrue(queuedGate.checkedTwice.await(1, TimeUnit.SECONDS));
                release.countDown(); assertEquals(CpaClient.Reason.REJECTED, a.get(2, TimeUnit.SECONDS).reason);
                assertEquals(CpaClient.Reason.REJECTED, b.get(2, TimeUnit.SECONDS).reason);
                assertTrue(queuedGate.rejected.get()); assertTrue(queuedGate.targetRejected(f.port(), ID)); assertEquals(1, f.requests.get());
            } finally { release.countDown(); pool.shutdownNow(); }
        }
    }
    @Test public void dropBeforeStatusKeepsDurablePendingAndQueuedProbeUnsent() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        try (RawFixture f = new RawFixture((socket, index, headers) -> {
            entered.countDown(); assertTrue(release.await(2, TimeUnit.SECONDS)); // close: no status/identity
        })) {
            Gate firstGate = new Gate(), queuedGate = new Gate();
            CpaClient first = f.client(firstGate, new CpaClient.Limits(1000, 2000, 2000, 1024, 2000));
            CpaClient queued = f.client(queuedGate, new CpaClient.Limits(1000, 2000, 2000, 1024, 2000));
            assertTrue(first.explicitRetry()); ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<CpaClient.Reply> a = pool.submit(() -> first.verify(null)); assertTrue(entered.await(1, TimeUnit.SECONDS));
                Future<CpaClient.Reply> b = pool.submit(() -> queued.verify(null)); assertTrue(queuedGate.checkedTwice.await(1, TimeUnit.SECONDS));
                release.countDown(); assertEquals(CpaClient.Reason.IO, a.get(2, TimeUnit.SECONDS).reason);
                assertEquals(CpaClient.Reason.REJECTED, b.get(2, TimeUnit.SECONDS).reason); assertEquals(1, f.requests.get());
                assertTrue(queuedGate.targetRejected(f.port(), ID)); assertFalse(queuedGate.rejected.get());
                evictCoordinator(f.targetDir, f.port());
                Gate restored = new Gate(); CpaClient reopened = f.client(restored, new CpaClient.Limits(1000, 1000, 1000, 1024, 1000));
                assertEquals(CpaClient.Reason.REJECTED, reopened.verify(null).reason); assertEquals(1, f.requests.get());
            } finally { release.countDown(); pool.shutdownNow(); }
        }
    }
    @Test public void legacyUnwiredTargetControlFailsClosedWithoutDispatch() throws Exception {
        try (Fixture f = new Fixture()) {
            CpaClient.Control legacy = new CpaClient.Control() {
                public boolean current() { return true; } public boolean rejected() { return false; } public void reject() {}
            };
            CpaClient c = new CpaClient(f.port(), GEN, ID, KEY, legacy);
            assertFalse(c.explicitRetry()); assertEquals(CpaClient.Reason.REJECTED, c.verify(null).reason); assertEquals(0, f.requests.get());
        }
    }
    @Test public void totalDeadlineInterruptsSlowHeadersDespiteContinuingBytes() throws Exception {
        try (RawFixture f = new RawFixture((socket, index, headers) -> {
            byte[] data = CONFIG.getBytes(StandardCharsets.UTF_8);
            for (byte b : rawHeaders(data.length)) { socket.getOutputStream().write(b); socket.getOutputStream().flush(); Thread.sleep(20); }
            socket.getOutputStream().write(data);
        })) {
            CpaClient c = f.client(new Gate(), new CpaClient.Limits(1000, 2000, 1000, 1048576, 150)); assertTrue(c.explicitRetry());
            ExecutorService pool = Executors.newSingleThreadExecutor(); CpaClient.Cancel cancel = new CpaClient.Cancel();
            try {
                long started = System.nanoTime(); Future<CpaClient.Reply> result = pool.submit(() -> c.verify(cancel));
                assertEquals(CpaClient.Reason.TIMEOUT, result.get(1200, TimeUnit.MILLISECONDS).reason);
                assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 1200); assertEquals(1, f.requests.get());
            } finally { cancel.cancel(); pool.shutdownNow(); }
        }
    }
    @Test public void totalDeadlineInterruptsBodyDripBelowInactivityTimeout() throws Exception {
        try (RawFixture f = new RawFixture((socket, index, headers) -> {
            byte[] data = CONFIG.getBytes(StandardCharsets.UTF_8); socket.getOutputStream().write(rawHeaders(data.length)); socket.getOutputStream().flush();
            for (byte b : data) { socket.getOutputStream().write(b); socket.getOutputStream().flush(); Thread.sleep(20); }
        })) {
            CpaClient c = f.client(new Gate(), new CpaClient.Limits(1000, 2000, 1000, 1048576, 150)); assertTrue(c.explicitRetry());
            ExecutorService pool = Executors.newSingleThreadExecutor(); CpaClient.Cancel cancel = new CpaClient.Cancel();
            try {
                Future<CpaClient.Reply> result = pool.submit(() -> c.verify(cancel));
                assertEquals(CpaClient.Reason.TIMEOUT, result.get(1200, TimeUnit.MILLISECONDS).reason); assertEquals(1, f.requests.get());
            } finally { cancel.cancel(); pool.shutdownNow(); }
        }
    }
    private static List<String> largeSyntheticList() {
        String prefix = "CPA_SYNTHETIC_WRITE_STALL_";
        String value = prefix + String.join("", Collections.nCopies(4096 - prefix.length(), "x"));
        return Collections.nCopies(256, value);
    }
    @Test public void totalDeadlineBoundsBlockedPutAndPreservesAmbiguity() throws Exception {
        CountDownLatch putHeaders = new CountDownLatch(1), release = new CountDownLatch(1);
        try (RawFixture f = new RawFixture((socket, index, headers) -> {
            if (index == 1) rawConfig(socket);
            else { assertTrue(headers.startsWith("PUT /v8/management/config/access/api-keys ")); putHeaders.countDown(); release.await(3, TimeUnit.SECONDS); }
        })) {
            CpaClient c = f.client(new Gate(), new CpaClient.Limits(1000, 2000, 1000, 1048576, 200)); assertTrue(c.explicitRetry()); assertTrue(c.verify(null).ok());
            ExecutorService pool = Executors.newSingleThreadExecutor(); CpaClient.Cancel cancel = new CpaClient.Cancel();
            try {
                Future<CpaClient.Reply> result = pool.submit(() -> c.replaceClientKeys(largeSyntheticList(), ETAG, cancel));
                assertTrue(putHeaders.await(1, TimeUnit.SECONDS));
                assertEquals(CpaClient.Reason.AMBIGUOUS_WRITE, result.get(1200, TimeUnit.MILLISECONDS).reason); assertEquals(2, f.requests.get());
            } finally { release.countDown(); cancel.cancel(); pool.shutdownNow(); }
        }
    }
    @Test public void explicitCancelInterruptsBlockedWriteWithoutDisconnectMonitor() throws Exception {
        CountDownLatch putHeaders = new CountDownLatch(1), release = new CountDownLatch(1);
        try (RawFixture f = new RawFixture((socket, index, headers) -> {
            if (index == 1) rawConfig(socket);
            else { putHeaders.countDown(); release.await(3, TimeUnit.SECONDS); }
        })) {
            CpaClient c = f.client(new Gate(), new CpaClient.Limits(1000, 2000, 1000, 1048576, 2000)); assertTrue(c.explicitRetry()); assertTrue(c.verify(null).ok());
            ExecutorService pool = Executors.newSingleThreadExecutor(); CpaClient.Cancel cancel = new CpaClient.Cancel();
            try {
                Future<CpaClient.Reply> result = pool.submit(() -> c.replaceClientKeys(largeSyntheticList(), ETAG, cancel));
                assertTrue(putHeaders.await(1, TimeUnit.SECONDS)); long started = System.nanoTime(); cancel.cancel();
                assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 500);
                assertEquals(CpaClient.Reason.AMBIGUOUS_WRITE, result.get(1, TimeUnit.SECONDS).reason); assertEquals(2, f.requests.get());
            } finally { release.countDown(); cancel.cancel(); pool.shutdownNow(); }
        }
    }
    @Test public void statusRetryAfterZeroCannotReplayPut() throws Exception {
        try (Fixture f = new Fixture()) {
            f.handler = r -> {
                if (isConfig(r)) return resp(200, CONFIG, ETAG);
                body(r); return resp(503, "{\"error\":\"CPA_SYNTHETIC_UNAVAILABLE\"}", NEXT).setHeader("Retry-After", "0");
            };
            CpaClient c = f.client(new Gate()); assertTrue(c.explicitRetry());
            CpaClient.Reply reply = c.replaceClientKeys(Collections.singletonList(CLIENT), ETAG, null);
            assertTrue(reply.ambiguous); assertFalse(reply.persisted); assertEquals(1, f.puts.get());
        }
    }
    private static String providerConfig() throws Exception {
        org.json.JSONObject codex = new org.json.JSONObject().put("name", "CPA_SYNTHETIC_PROVIDER_NAME")
                .put("base-url", "https://synthetic.invalid/private")
                .put("keys", new JSONArray().put(new org.json.JSONObject().put("api-key", "CPA_SYNTHETIC_UPSTREAM_KEY")));
        org.json.JSONObject openai = new org.json.JSONObject().put("disabled", true).put("keys", new JSONArray()
                .put(new org.json.JSONObject().put("api-key", "CPA_SYNTHETIC_COMPAT_KEY_A"))
                .put(new org.json.JSONObject().put("api-key", "CPA_SYNTHETIC_COMPAT_KEY_B")));
        return new org.json.JSONObject(CONFIG).put("api-keys", new org.json.JSONObject()
                .put("codex", new JSONArray().put(codex)).put("openai-compatibility", new JSONArray().put(openai))).toString();
    }
    @Test public void providerOverviewUsesOneGuardedConfigGetAndReturnsCountsOnly() throws Exception {
        try (Fixture f = new Fixture()) {
            String config = providerConfig();
            f.handler = request -> {
                assertEquals("GET", request.getMethod()); assertEquals("/v8/management/config", request.getPath());
                assertEquals("Bearer " + KEY, request.getHeader("Authorization")); assertNull(request.getHeader("X-Management-Key"));
                return resp(200, config, ETAG);
            };
            CpaClient client = f.client(new Gate()); assertTrue(client.explicitRetry());
            CpaClient.Reply reply = client.readProviderOverview(null);
            assertTrue(reply.ok()); assertNotNull(reply.providers); assertEquals(ETAG, reply.etag); assertEquals(ID, reply.metadata.serverId);
            assertTrue(reply.keys.isEmpty()); assertEquals(8, reply.providers.families.size());
            assertEquals(2, reply.providers.totalGroups); assertEquals(3, reply.providers.totalKeyEntries);
            assertEquals(1, f.requests.get()); assertEquals(1, f.config.get()); assertEquals(0, f.lists.get()); assertEquals(0, f.puts.get());
            assertEquals(3, client.readProviderOverview(null).providers.totalKeyEntries);
            assertEquals(2, f.requests.get()); // one explicit refresh, not implicit verification + second fetch
            f.handler = request -> resp(200, CONFIG, ETAG); // client access keys alone are NOT provider entries
            CpaClient.Reply empty = client.readProviderOverview(null);
            assertTrue(empty.ok()); assertEquals(0, empty.providers.totalGroups); assertEquals(0, empty.providers.totalKeyEntries);
            assertEquals(8, empty.providers.families.size()); assertEquals(3, f.requests.get()); assertEquals(0, f.lists.get());
            String rendered = reply + " " + reply.providers + " " + reply.providers.families;
            for (String value : Arrays.asList("CPA_SYNTHETIC", "synthetic.invalid", "secret-key", CLIENT)) assertFalse(rendered.contains(value));
            assertNull(new CpaClient.Reply(0, CpaClient.Reason.IO, null, null, null).providers); // old constructor compatible
        }
    }
    @Test public void providerOverviewRejectsIdentityVersionMissingEtagAndMalformedWithoutCounts() throws Exception {
        for (String kind : Arrays.asList("header-id", "body-id", "version", "string-version", "etag", "json", "provider-shape")) {
            try (Fixture f = new Fixture()) {
                String config = providerConfig();
                if (kind.equals("body-id")) config = config.replace(ID, GEN);
                if (kind.equals("version")) config = config.replace("\"config-version\":8", "\"config-version\":9");
                if (kind.equals("string-version")) config = config.replace("\"config-version\":8", "\"config-version\":\"8\"");
                if (kind.equals("json")) config = "{\"CPA_SYNTHETIC_BROKEN\":";
                if (kind.equals("provider-shape")) config = new org.json.JSONObject(CONFIG).put("api-keys", "CPA_SYNTHETIC_BAD_SHAPE").toString();
                final String body = config;
                f.handler = request -> {
                    MockResponse response = resp(200, body, kind.equals("etag") ? null : ETAG);
                    if (kind.equals("header-id")) response.setHeader("X-CPA-SERVER-ID", GEN);
                    return response;
                };
                CpaClient client = f.client(new Gate()); assertTrue(client.explicitRetry());
                CpaClient.Reply reply = client.readProviderOverview(null);
                assertEquals(kind.equals("header-id") || kind.equals("body-id") ? CpaClient.Reason.WRONG_IDENTITY : CpaClient.Reason.MALFORMED, reply.reason);
                assertNull(reply.providers); assertNull(reply.metadata); assertTrue(reply.keys.isEmpty());
                assertEquals(1, f.requests.get()); assertEquals(0, f.lists.get()); assertEquals(0, f.puts.get());
            }
        }
    }
    @Test public void providerOverviewBoundsResponseAndKeepsOldImmutableSnapshotOnBadRefresh() throws Exception {
        try (Fixture f = new Fixture()) {
            String config = providerConfig(); f.handler = request -> resp(200, config, ETAG);
            CpaClient client = f.client(new Gate()); assertTrue(client.explicitRetry());
            CpaProviderOverview old = client.readProviderOverview(null).providers;
            assertNotNull(old);
            f.handler = request -> resp(200, new org.json.JSONObject(CONFIG).put("api-keys", new org.json.JSONObject()
                    .put("codex", new JSONArray().put(new org.json.JSONObject().put("keys", new JSONArray().put("CPA_SYNTHETIC_BAD_ENTRY"))))).toString(), ETAG);
            CpaClient.Reply bad = client.readProviderOverview(null);
            assertEquals(CpaClient.Reason.MALFORMED, bad.reason); assertNull(bad.providers);
            assertEquals(2, old.totalGroups); assertEquals(3, old.totalKeyEntries); assertEquals(2, f.requests.get());
            JSONArray tooMany = new JSONArray();
            for (int i = 0; i <= CpaProviderOverview.MAX_GROUPS; i++) tooMany.put(new org.json.JSONObject().put("keys", new JSONArray()));
            String capped = new org.json.JSONObject(CONFIG).put("api-keys", new org.json.JSONObject().put("codex", tooMany)).toString();
            f.handler = request -> resp(200, capped, ETAG);
            CpaClient.Reply cappedReply = client.readProviderOverview(null);
            assertEquals(CpaClient.Reason.TOO_LARGE, cappedReply.reason); assertNull(cappedReply.providers);
            assertEquals(3, old.totalKeyEntries); assertEquals(3, f.requests.get());
        }
        try (Fixture f = new Fixture()) {
            f.handler = request -> resp(200, providerConfig(), ETAG);
            CpaClient client = f.client(new Gate(), KEY, new CpaClient.Limits(500, 500, 500, 128)); assertTrue(client.explicitRetry());
            CpaClient.Reply large = client.readProviderOverview(null);
            assertEquals(CpaClient.Reason.TOO_LARGE, large.reason); assertNull(large.providers); assertEquals(1, f.requests.get());
        }
    }
    @Test public void providerOverviewBlankCancelledStaleAndRejectedDispatchRulesRemain() throws Exception {
        try (Fixture f = new Fixture()) {
            Gate gate = new Gate(); CpaClient client = f.client(gate); assertTrue(client.explicitRetry());
            CpaClient.Cancel cancel = new CpaClient.Cancel(); cancel.cancel();
            assertEquals(CpaClient.Reason.CANCELLED, client.readProviderOverview(cancel).reason);
            gate.current.set(false); assertEquals(CpaClient.Reason.STALE, client.readProviderOverview(null).reason);
            CpaClient blank = f.client(new Gate(), "", new CpaClient.Limits(500, 500, 500, 1024));
            assertEquals(CpaClient.Reason.EMPTY_KEY, blank.readProviderOverview(null).reason); assertEquals(0, f.requests.get());
        }
        for (int status : new int[]{401, 403}) try (Fixture f = new Fixture()) {
            f.handler = request -> resp(status, "{}", null);
            Gate gate = new Gate(); CpaClient client = f.client(gate); assertTrue(client.explicitRetry());
            CpaClient.Reply rejected = client.readProviderOverview(null);
            assertEquals(CpaClient.Reason.REJECTED, rejected.reason); assertNull(rejected.providers);
            assertTrue(gate.rejected.get()); assertTrue(gate.targetRejected(f.port(), ID));
            assertEquals(CpaClient.Reason.REJECTED, client.readProviderOverview(null).reason); assertEquals(1, f.requests.get());
        }
    }
    @Test public void providerOverviewDiscardsInFlightCancelOrDeletedGeneration() throws Exception {
        for (boolean delete : new boolean[]{false, true}) try (Fixture f = new Fixture()) {
            CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
            String config = providerConfig();
            f.handler = request -> { entered.countDown(); assertTrue(release.await(2, TimeUnit.SECONDS)); return resp(200, config, ETAG); };
            Gate gate = new Gate(); CpaClient client = f.client(gate); assertTrue(client.explicitRetry());
            ExecutorService pool = Executors.newSingleThreadExecutor(); CpaClient.Cancel cancel = new CpaClient.Cancel();
            try {
                Future<CpaClient.Reply> result = pool.submit(() -> client.readProviderOverview(cancel)); assertTrue(entered.await(1, TimeUnit.SECONDS));
                if (delete) gate.current.set(false); else cancel.cancel(); release.countDown();
                CpaClient.Reply reply = result.get(2, TimeUnit.SECONDS);
                assertEquals(delete ? CpaClient.Reason.STALE : CpaClient.Reason.CANCELLED, reply.reason); assertNull(reply.providers);
                assertEquals(1, f.requests.get()); assertEquals(0, f.lists.get());
            } finally { release.countDown(); pool.shutdownNow(); }
        }
    }
    @Test public void providerOverviewRedirectNeverForwardsAuthOrPublishesCounts() throws Exception {
        try (Fixture source = new Fixture(); Fixture sink = new Fixture()) {
            source.handler = request -> resp(307, "{}", null).setHeader("Location", "http://127.0.0.1:" + sink.port() + "/CPA_SYNTHETIC_SINK");
            CpaClient client = source.client(new Gate()); assertTrue(client.explicitRetry());
            CpaClient.Reply reply = client.readProviderOverview(null);
            assertEquals(CpaClient.Reason.REDIRECT, reply.reason); assertNull(reply.providers);
            assertEquals(1, source.requests.get()); assertEquals(0, sink.requests.get());
        }
    }
    @Test public void providerOverviewTimeoutDoesNotImplicitlyRetryAndLeavesTargetPending() throws Exception {
        try (Fixture f = new Fixture()) {
            CountDownLatch release = new CountDownLatch(1);
            f.handler = request -> { release.await(2, TimeUnit.SECONDS); return drop(); };
            CpaClient client = f.client(new Gate(), KEY, new CpaClient.Limits(100, 100, 100, 1024, 100)); assertTrue(client.explicitRetry());
            try {
                CpaClient.Reply reply = client.readProviderOverview(null);
                assertEquals(CpaClient.Reason.TIMEOUT, reply.reason); assertNull(reply.providers);
                assertEquals(CpaClient.Reason.REJECTED, client.readProviderOverview(null).reason); assertEquals(1, f.requests.get());
            } finally { release.countDown(); }
        }
    }
    @Test public void badTargetAndHeaderInjectionAreRejectedBeforeNetwork() {
        for (int port : new int[]{-1, 0, 65536}) {
            try { new CpaClient(port, GEN, ID, KEY, new Gate()); fail(); }
            catch (IllegalArgumentException e) { assertEquals("CPA_BAD_TARGET", e.getMessage()); }
        }
        try { new CpaClient(18318, GEN, ID, "CPA_SYNTHETIC\r\nInjected", new Gate()); fail(); }
        catch (IllegalArgumentException e) { assertEquals("CPA_BAD_KEY", e.getMessage()); }
    }

    private static boolean isCodexPut(RecordedRequest r) { return "/v8/management/config/api-keys/codex".equals(r.getPath()); }
    @Test public void providerGroupsReadEditAndExactEtagFamilyPutRoundTrip() throws Exception {
        try (Fixture f = new Fixture()) {
            String config = providerConfig();
            AtomicReference<String> submitted = new AtomicReference<>();
            f.handler = r -> {
                assertEquals("Bearer " + KEY, r.getHeader("Authorization"));
                if (isConfig(r)) { assertEquals("GET", r.getMethod()); return resp(200, config, ETAG); }
                assertEquals("PUT", r.getMethod()); assertTrue(isCodexPut(r));
                assertEquals(ETAG, r.getHeader("If-Match")); assertTrue(r.getHeader("Content-Type").startsWith("application/json"));
                submitted.set(body(r)); return resp(200, ACK, NEXT);
            };
            CpaClient c = f.client(new Gate()); assertTrue(c.explicitRetry());
            CpaClient.Reply read = c.readProviderGroups(CpaProviderRules.Family.CODEX, null);
            assertTrue(read.ok()); assertEquals(ETAG, read.etag); assertNotNull(read.groups); assertNull(read.providers);
            assertEquals(CpaProviderRules.Family.CODEX, read.groups.family); assertEquals(1, read.groups.groups); assertEquals(1, read.groups.keyEntries);
            assertEquals(1, f.requests.get()); assertEquals(0, f.puts.get());
            JSONArray draft = read.groups.export();
            draft.getJSONObject(0).getJSONArray("keys").put(new org.json.JSONObject().put("api-key", "CPA_SYNTHETIC_ADDED_KEY"));
            assertEquals(1, read.groups.export().getJSONObject(0).getJSONArray("keys").length()); // export is an independent copy
            CpaProviderGroups edited = CpaProviderGroups.fromDraft(CpaProviderRules.Family.CODEX, draft);
            draft.put(new org.json.JSONObject().put("keys", new JSONArray())); // later caller edits cannot leak into the snapshot
            assertEquals(1, edited.groups); assertEquals(2, edited.keyEntries);
            CpaClient.Reply write = c.replaceProviderGroups(edited, read.etag, null);
            assertEquals(CpaClient.Reason.PERSISTED_RUNTIME_UNVERIFIED, write.reason); assertTrue(write.persisted); assertFalse(write.ambiguous);
            assertEquals(NEXT, write.etag); assertNull(write.groups);
            JSONArray sent = new JSONArray(submitted.get());
            assertEquals(1, sent.length()); assertEquals(2, sent.getJSONObject(0).getJSONArray("keys").length());
            assertEquals("CPA_SYNTHETIC_PROVIDER_NAME", sent.getJSONObject(0).getString("name")); // unknown/other fields preserved
            assertEquals(1, f.puts.get()); assertEquals(1, f.config.get());
            String rendered = read + " " + read.groups + " " + edited + " " + write;
            for (String value : Arrays.asList("CPA_SYNTHETIC", "synthetic.invalid", "api-key")) assertFalse(rendered.contains(value));
        }
    }
    @Test public void providerGroupsMissingOrUnsafeEtagAndNullInputsDispatchZero() throws Exception {
        try (Fixture f = new Fixture()) {
            CpaClient c = f.client(new Gate());
            CpaProviderGroups empty = CpaProviderGroups.fromDraft(CpaProviderRules.Family.CLAUDE, new JSONArray());
            for (String etag : Arrays.asList(null, "", " ", "*", "W/" + ETAG, "CPA_SYNTHETIC_TAG", ETAG + ", " + NEXT))
                assertEquals(CpaClient.Reason.BAD_INPUT, c.replaceProviderGroups(empty, etag, null).reason);
            assertEquals(CpaClient.Reason.BAD_INPUT, c.replaceProviderGroups(null, ETAG, null).reason);
            assertEquals(CpaClient.Reason.BAD_INPUT, c.readProviderGroups(null, null).reason);
            assertEquals(0, f.requests.get());
        }
    }
    @Test public void providerGroupsStale412KeepsCurrentEtagAndNeverReplays() throws Exception {
        try (Fixture f = new Fixture()) {
            f.handler = r -> isConfig(r) ? resp(200, providerConfig(), ETAG)
                    : resp(412, "{\"error\":\"precondition_failed\",\"details\":\"CPA_SYNTHETIC_SECRET\"}", NEXT);
            CpaClient c = f.client(new Gate()); assertTrue(c.explicitRetry());
            CpaClient.Reply read = c.readProviderGroups(CpaProviderRules.Family.CODEX, null);
            CpaClient.Reply r = c.replaceProviderGroups(read.groups, read.etag, null);
            assertEquals(412, r.status); assertEquals(CpaClient.Reason.PRECONDITION_FAILED, r.reason); assertEquals(NEXT, r.etag);
            assertFalse(r.persisted); assertFalse(r.ambiguous); assertEquals(1, f.puts.get()); assertFalse(r.toString().contains("CPA_SYNTHETIC"));
        }
    }
    @Test public void providerGroupsValidationErrorsAreTypedAndNotAmbiguous() throws Exception {
        String[][] cases = {{"400", "invalid_config", "INVALID_CONFIG"}, {"400", "read_only_field", "READ_ONLY_FIELD"},
                {"422", "invalid_config", "INVALID_CONFIG"}, {"409", "config_changed", "CONFIG_CHANGED"}};
        for (String[] k : cases) try (Fixture f = new Fixture()) {
            f.handler = r -> isConfig(r) ? resp(200, providerConfig(), ETAG)
                    : resp(Integer.parseInt(k[0]), "{\"error\":\"" + k[1] + "\",\"message\":\"CPA_SYNTHETIC_DETAIL\"}", NEXT);
            CpaClient c = f.client(new Gate()); assertTrue(c.explicitRetry());
            CpaClient.Reply read = c.readProviderGroups(CpaProviderRules.Family.CODEX, null);
            CpaClient.Reply r = c.replaceProviderGroups(read.groups, read.etag, null);
            assertEquals(CpaClient.Reason.valueOf(k[2]), r.reason); assertFalse(r.persisted); assertFalse(r.ambiguous);
            assertEquals(1, f.puts.get());
        }
    }
    @Test public void providerGroupsDroppedOrUnverifiableWriteIsAmbiguousAndNotReplayed() throws Exception {
        for (String kind : Arrays.asList("drop", "bad-ack", "no-etag", "redirect")) try (Fixture f = new Fixture()) {
            f.handler = r -> {
                if (isConfig(r)) return resp(200, providerConfig(), ETAG);
                body(r);
                if (kind.equals("drop")) return drop();
                if (kind.equals("bad-ack")) return resp(200, "{\"status\":\"ok\",\"config-version\":7}", NEXT);
                if (kind.equals("no-etag")) return resp(200, ACK, null);
                return resp(307, "{}", null).setHeader("Location", "http://127.0.0.1:1/CPA_SYNTHETIC_SINK");
            };
            CpaClient c = f.client(new Gate()); assertTrue(c.explicitRetry());
            CpaClient.Reply read = c.readProviderGroups(CpaProviderRules.Family.CODEX, null);
            CpaClient.Reply r = c.replaceProviderGroups(read.groups, read.etag, null);
            assertEquals(kind, CpaClient.Reason.AMBIGUOUS_WRITE, r.reason); assertTrue(r.ambiguous); assertFalse(r.persisted);
            assertEquals(1, f.puts.get());
        }
    }
    @Test public void providerGroupsReadRejectsMalformedFamilyAndTreatsAbsentAsEmpty() throws Exception {
        try (Fixture f = new Fixture()) {
            f.handler = r -> resp(200, providerConfig(), ETAG);
            CpaClient c = f.client(new Gate()); assertTrue(c.explicitRetry());
            CpaClient.Reply absent = c.readProviderGroups(CpaProviderRules.Family.VERTEX, null);
            assertTrue(absent.ok()); assertEquals(0, absent.groups.groups); assertEquals(0, absent.groups.export().length());
            f.handler = r -> resp(200, new org.json.JSONObject(CONFIG).put("api-keys", new org.json.JSONObject()
                    .put("codex", new JSONArray().put(new org.json.JSONObject().put("keys", "CPA_SYNTHETIC_BAD")))).toString(), ETAG);
            CpaClient.Reply bad = c.readProviderGroups(CpaProviderRules.Family.CODEX, null);
            assertEquals(CpaClient.Reason.MALFORMED, bad.reason); assertNull(bad.groups); assertNull(bad.etag);
            f.handler = r -> resp(200, new org.json.JSONObject(CONFIG).put("api-keys", new org.json.JSONObject()
                    .put("CPA_SYNTHETIC_UNKNOWN", new JSONArray())).toString(), ETAG);
            assertEquals(CpaClient.Reason.MALFORMED, c.readProviderGroups(CpaProviderRules.Family.CODEX, null).reason);
            assertEquals(0, f.puts.get());
        }
    }
    @Test public void providerGroupsDraftValidationRejectsBadShapesWithoutLeakingValues() throws Exception {
        Object[] bad = {new JSONArray().put("CPA_SYNTHETIC_STRING_GROUP"),
                new JSONArray().put(new org.json.JSONObject().put("name", "CPA_SYNTHETIC_NO_KEYS")),
                new JSONArray().put(new org.json.JSONObject().put("keys", new JSONArray().put("CPA_SYNTHETIC_RAW_KEY")))};
        for (Object value : bad) {
            try { CpaProviderGroups.fromDraft(CpaProviderRules.Family.CODEX, (JSONArray) value); fail(); }
            catch (CpaProviderOverview.Failure e) {
                assertEquals(CpaProviderOverview.Reason.MALFORMED, e.reason); assertFalse(e.toString().contains("CPA_SYNTHETIC"));
            }
        }
        try { CpaProviderGroups.fromDraft(null, new JSONArray()); fail(); }
        catch (CpaProviderOverview.Failure e) { assertEquals(CpaProviderOverview.Reason.MALFORMED, e.reason); }
        JSONArray tooMany = new JSONArray();
        for (int i = 0; i <= CpaProviderOverview.MAX_GROUPS; i++) tooMany.put(new org.json.JSONObject().put("keys", new JSONArray()));
        try { CpaProviderGroups.fromDraft(CpaProviderRules.Family.CODEX, tooMany); fail(); }
        catch (CpaProviderOverview.Failure e) { assertEquals(CpaProviderOverview.Reason.TOO_LARGE, e.reason); }
        for (CpaProviderRules.Family family : CpaProviderRules.Family.values())
            assertFalse(CpaProviderOverview.configSection(family).isEmpty());
        assertEquals("openai-compatibility", CpaProviderOverview.configSection(CpaProviderRules.Family.OPENAI));
    }

    @Test public void settingsReadAndExactEtagScalarPutRoundTrip() throws Exception {
        try (Fixture f = new Fixture()) {
            String config = new org.json.JSONObject(CONFIG).put("routing", new org.json.JSONObject()
                    .put("retry", new org.json.JSONObject().put("request-retry", 2))).toString();
            AtomicReference<String> path = new AtomicReference<>(), sent = new AtomicReference<>(), ifMatch = new AtomicReference<>();
            f.handler = r -> {
                if (isConfig(r)) return resp(200, config, ETAG);
                assertEquals("PUT", r.getMethod());
                ifMatch.set(r.getHeader("If-Match")); path.set(r.getPath()); sent.set(body(r)); return resp(200, ACK, NEXT);
            };
            CpaClient c = f.client(new Gate()); assertTrue(c.explicitRetry());
            CpaClient.Reply read = c.readSettings(null);
            assertTrue(read.ok()); assertEquals(ETAG, read.etag); assertNotNull(read.settings);
            assertEquals(2L, read.settings.value(CpaSettings.Setting.REQUEST_RETRY));
            assertNull(read.groups); assertNull(read.providers);
            CpaClient.Reply write = c.replaceSetting(CpaSettings.integer(CpaSettings.Setting.REQUEST_RETRY, "5"), read.etag, null);
            assertEquals(CpaClient.Reason.PERSISTED_RUNTIME_UNVERIFIED, write.reason); assertEquals(NEXT, write.etag);
            assertEquals("/v8/management/config/routing/retry/request-retry", path.get()); assertEquals("5", sent.get());
            assertEquals(ETAG, ifMatch.get()); // exactly the read's ETag
            CpaClient.Reply second = c.replaceSetting(CpaSettings.bool(CpaSettings.Setting.DEBUG, true), NEXT, null);
            assertEquals("second write reason=" + second.reason + " status=" + second.status, CpaClient.Reason.PERSISTED_RUNTIME_UNVERIFIED, second.reason);
            assertEquals("/v8/management/config/observability/logs/debug", path.get()); assertEquals("true", sent.get());
            assertEquals(NEXT, ifMatch.get()); // exactly the caller-supplied newer ETag, never the stale one
            assertEquals(2, f.puts.get());
            assertFalse((read + " " + read.settings + " " + write).contains("CPA_SYNTHETIC"));
        }
    }
    @Test public void settingsUnsafeEtagDispatchesZeroAndStale412IsNotReplayed() throws Exception {
        try (Fixture f = new Fixture()) {
            CpaClient c = f.client(new Gate());
            CpaSettings.Change change = CpaSettings.bool(CpaSettings.Setting.DEBUG, true);
            for (String etag : Arrays.asList(null, "", "*", "W/" + ETAG, ETAG + ", " + NEXT))
                assertEquals(CpaClient.Reason.BAD_INPUT, c.replaceSetting(change, etag, null).reason);
            assertEquals(CpaClient.Reason.BAD_INPUT, c.replaceSetting(null, ETAG, null).reason);
            assertEquals(0, f.requests.get());
            f.handler = r -> isConfig(r) ? resp(200, CONFIG, ETAG) : resp(412, "{\"error\":\"precondition_failed\"}", NEXT);
            assertTrue(c.explicitRetry());
            CpaClient.Reply stale = c.replaceSetting(change, ETAG, null);
            assertEquals(CpaClient.Reason.PRECONDITION_FAILED, stale.reason); assertEquals(NEXT, stale.etag);
            assertFalse(stale.persisted); assertFalse(stale.ambiguous); assertEquals(1, f.puts.get());
        }
    }
}
