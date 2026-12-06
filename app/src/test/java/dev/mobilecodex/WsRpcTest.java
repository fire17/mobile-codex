package dev.mobilecodex;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * WsRpc (the chat's client for `codex app-server proxy`) against a fake RFC 6455 server over pipes:
 * upgrade, masked client frames, unmasked server frames incl. 16-bit lengths and fragments, ping/pong,
 * request/response matching, notifications, server->client requests answered, close.
 */
public class WsRpcTest {

    /**
     * In-memory byte pipe. java.io.Piped* streams break ("Pipe broken") once the thread that last wrote dies, which
     * short-lived test threads do; this one only ends when closed.
     */
    static final class Pipe {
        private final java.util.ArrayDeque<Integer> q = new java.util.ArrayDeque<>();
        private boolean closed;
        final InputStream in = new InputStream() {
            @Override public int read() throws IOException {
                synchronized (q) {
                    while (q.isEmpty() && !closed) { try { q.wait(); } catch (InterruptedException e) { throw new IOException(e); } }
                    return q.isEmpty() ? -1 : q.poll();
                }
            }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (len == 0) return 0;
                int first = read();
                if (first < 0) return -1;
                b[off] = (byte) first;
                int n = 1;
                synchronized (q) { while (n < len && !q.isEmpty()) b[off + n++] = (byte) (int) q.poll(); }
                return n;
            }
            @Override public void close() { synchronized (q) { closed = true; q.notifyAll(); } }
        };
        final OutputStream out = new OutputStream() {
            @Override public void write(int b) { synchronized (q) { q.add(b & 255); q.notifyAll(); } }
            @Override public void write(byte[] b, int off, int len) { synchronized (q) { for (int i = 0; i < len; i++) q.add(b[off + i] & 255); q.notifyAll(); } }
            @Override public void close() { synchronized (q) { closed = true; q.notifyAll(); } }
        };
    }

    /** Minimal server side: reads the upgrade, answers 101, then decodes masked frames. */
    static final class FakeServer {
        private final Pipe c2s = new Pipe(), s2c = new Pipe();
        final InputStream fromClient = c2s.in;
        final OutputStream toClient = s2c.out;
        final OutputStream clientOut = c2s.out;
        final InputStream clientIn = s2c.in;

        String readUpgrade() throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            while (!b.toString("UTF-8").endsWith("\r\n\r\n")) b.write(fromClient.read());
            return b.toString("UTF-8");
        }

        void accept() throws IOException {
            toClient.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: x\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            toClient.flush();
        }

        /** Server frames are unmasked. fin=false sends a fragment. */
        void frame(int op, byte[] p, boolean fin) throws IOException {
            ByteArrayOutputStream f = new ByteArrayOutputStream();
            f.write((fin ? 0x80 : 0) | op);
            if (p.length < 126) f.write(p.length);
            else { f.write(126); f.write(p.length >>> 8); f.write(p.length & 255); }
            f.write(p, 0, p.length);
            toClient.write(f.toByteArray());
            toClient.flush();
        }

        void text(String s) throws IOException { frame(1, s.getBytes(StandardCharsets.UTF_8), true); }

        /** Reads one client frame: asserts it is masked, returns {op, payload}. */
        Object[] read() throws IOException {
            int b0 = fromClient.read(), b1 = fromClient.read();
            assertTrue("client frames must be masked", (b1 & 128) != 0);
            int n = b1 & 127;
            if (n == 126) n = (fromClient.read() << 8) | fromClient.read();
            else if (n == 127) { n = 0; for (int i = 0; i < 8; i++) n = (n << 8) | fromClient.read(); }
            byte[] mk = new byte[4];
            for (int i = 0; i < 4; i++) mk[i] = (byte) fromClient.read();
            byte[] d = new byte[n];
            for (int i = 0; i < n; i++) d[i] = (byte) (fromClient.read() ^ mk[i & 3]);
            return new Object[]{b0 & 15, d};
        }

        JSONObject readJson() throws Exception {
            Object[] f = read();
            assertEquals(1, f[0]);
            return new JSONObject(new String((byte[]) f[1], StandardCharsets.UTF_8));
        }
    }

    @Test public void fullExchange() throws Exception {
        FakeServer srv = new FakeServer();
        List<String> notes = new CopyOnWriteArrayList<>();
        CountDownLatch gotNotes = new CountDownLatch(2);
        CountDownLatch closed = new CountDownLatch(1);
        WsRpc rpc = new WsRpc(srv.clientIn, srv.clientOut, new WsRpc.Listener() {
            @Override public void onNotification(String method, JSONObject params) { notes.add(method + ":" + params.optString("delta")); gotNotes.countDown(); }
            @Override public JSONObject onRequest(Object id, String method, JSONObject params) {
                try { return new JSONObject().put("decision", "decline"); } catch (Exception e) { return null; }
            }
            @Override public void onClose(String why) { closed.countDown(); }
        }, "test");

        Thread server = new Thread(() -> {
            try { srv.readUpgrade(); srv.accept(); } catch (IOException ignored) {}
        });
        server.start();
        assertEquals("HTTP/1.1 101 Switching Protocols", rpc.handshake());
        server.join();

        // request -> response matched by id
        JSONObject[] res = new JSONObject[1];
        String[] err = new String[1];
        CountDownLatch done = new CountDownLatch(1);
        rpc.request("initialize", new JSONObject().put("clientInfo", new JSONObject().put("name", "mobile_codex")), (r, e) -> { res[0] = r; err[0] = e; done.countDown(); });
        JSONObject req = srv.readJson();
        assertEquals("initialize", req.getString("method"));
        assertEquals("2.0", req.getString("jsonrpc"));
        srv.text("{\"jsonrpc\":\"2.0\",\"id\":" + req.getInt("id") + ",\"result\":{\"userAgent\":\"codex/0.174.0\"}}");
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertNull(err[0]);
        assertEquals("codex/0.174.0", res[0].getString("userAgent"));

        // a long (16-bit length) notification, then a fragmented one
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 300; i++) big.append("x");
        srv.text("{\"jsonrpc\":\"2.0\",\"method\":\"item/agentMessage/delta\",\"params\":{\"delta\":\"" + big + "\"}}");
        byte[] whole = "{\"jsonrpc\":\"2.0\",\"method\":\"item/agentMessage/delta\",\"params\":{\"delta\":\"Hel\"}}".getBytes(StandardCharsets.UTF_8);
        byte[] a = java.util.Arrays.copyOfRange(whole, 0, 20), b = java.util.Arrays.copyOfRange(whole, 20, whole.length);
        srv.frame(1, a, false);
        srv.frame(0, b, true);
        assertTrue(gotNotes.await(5, TimeUnit.SECONDS));
        assertEquals("item/agentMessage/delta:" + big, notes.get(0));
        assertEquals("item/agentMessage/delta:Hel", notes.get(1));

        // ping -> pong with the same payload
        srv.frame(9, "hb".getBytes(StandardCharsets.UTF_8), true);
        Object[] pong = srv.read();
        assertEquals(10, pong[0]);
        assertEquals("hb", new String((byte[]) pong[1], StandardCharsets.UTF_8));

        // server -> client request: answered with the listener's result
        srv.text("{\"jsonrpc\":\"2.0\",\"id\":77,\"method\":\"item/commandExecution/requestApproval\",\"params\":{\"threadId\":\"t\"}}");
        JSONObject ans = srv.readJson();
        assertEquals(77, ans.getInt("id"));
        assertEquals("decline", ans.getJSONObject("result").getString("decision"));

        // error response
        CountDownLatch d2 = new CountDownLatch(1);
        rpc.request("thread/resume", new JSONObject(), (r, e) -> { err[0] = e; d2.countDown(); });
        JSONObject req2 = srv.readJson();
        srv.text("{\"jsonrpc\":\"2.0\",\"id\":" + req2.getInt("id") + ",\"error\":{\"code\":-32600,\"message\":\"no rollout found\"}}");
        assertTrue(d2.await(5, TimeUnit.SECONDS));
        assertEquals("no rollout found", err[0]);

        // close frame -> listener + pending requests fail
        CountDownLatch d3 = new CountDownLatch(1);
        rpc.request("turn/start", new JSONObject(), (r, e) -> { err[0] = e; d3.countDown(); });
        srv.readJson();
        srv.frame(8, new byte[0], true);
        assertTrue(closed.await(5, TimeUnit.SECONDS));
        assertTrue(d3.await(5, TimeUnit.SECONDS));
        assertNotNull(err[0]);
        assertTrue(rpc.isClosed());
    }

    @Test public void refusedUpgrade() throws Exception {
        FakeServer srv = new FakeServer();
        WsRpc rpc = new WsRpc(srv.clientIn, srv.clientOut, null, "t");
        Thread server = new Thread(() -> {
            try {
                srv.readUpgrade();
                srv.toClient.write("HTTP/1.1 404 Not Found\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                srv.toClient.flush();
            } catch (IOException ignored) {}
        });
        server.start();
        try {
            rpc.handshake();
            throw new AssertionError("expected refusal");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("upgrade refused: HTTP/1.1 404"));
        }
    }

    /** Large client frames use the 16-bit / 64-bit length forms correctly. */
    @Test public void largeClientFrame() throws Exception {
        FakeServer srv = new FakeServer();
        WsRpc rpc = new WsRpc(srv.clientIn, srv.clientOut, null, "t");
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < 70000; i++) s.append('a');
        Thread w = new Thread(() -> { try { rpc.send(new JSONObject().put("text", s.toString())); } catch (Exception ignored) {} });
        w.start();
        Object[] f = srv.read();
        assertEquals(s.toString(), new JSONObject(new String((byte[]) f[1], StandardCharsets.UTF_8)).getString("text"));
        w.join();
    }
}
