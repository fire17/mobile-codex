package dev.mobilecodex;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * JSON-RPC 2.0 over a WebSocket carried on a plain byte stream: the stdio of `codex app-server proxy`, which
 * bridges to the account's own app-server unix socket (same as the PWA's WsRpc, pwa-codex/app.js).
 * RFC 6455 client side: HTTP upgrade, masked frames out, ping/pong, fragments, close; one message per text frame.
 * No Android classes, so the framing is unit-tested on the JVM (WsRpcTest) against a fake server.
 */
final class WsRpc {
    interface Callback { void done(JSONObject result, String error); }

    interface Listener {
        void onNotification(String method, JSONObject params);
        /** Server -> client request (approvals): return the result to send (never blocks a turn). */
        JSONObject onRequest(Object id, String method, JSONObject params);
        void onClose(String why);
    }

    private final InputStream in;
    private final OutputStream out;
    private final Listener listener;
    private final String name;
    private final AtomicInteger ids = new AtomicInteger(1);
    private final Map<Integer, Callback> pending = new ConcurrentHashMap<>();
    private final SecureRandom rnd = new SecureRandom();
    private volatile boolean closed;
    volatile String closeReason;
    volatile long notes;

    WsRpc(InputStream in, OutputStream out, Listener l, String name) {
        this.in = in;
        this.out = out;
        this.listener = l;
        this.name = name;
    }

    boolean isClosed() { return closed; }

    /** Blocking: HTTP upgrade, then starts the reader thread. Returns the status line. */
    String handshake() throws IOException {
        byte[] k = new byte[16];
        rnd.nextBytes(k);
        String key = android_base64(k);
        String req = "GET / HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: " + key
                + "\r\nSec-WebSocket-Version: 13\r\n\r\n";
        synchronized (this) { out.write(req.getBytes(StandardCharsets.US_ASCII)); out.flush(); }
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int state = 0;
        while (state < 4) {
            int b = in.read();
            if (b < 0) throw new IOException(name + ": stream closed during upgrade" + (head.size() > 0 ? " (" + head.toString("UTF-8").trim() + ")" : ""));
            head.write(b);
            state = (b == '\r' && (state == 0 || state == 2)) || (b == '\n' && (state == 1 || state == 3)) ? state + 1 : (b == '\r' ? 1 : 0);
            if (head.size() > 16384) throw new IOException(name + ": upgrade response too long");
        }
        String h = head.toString("UTF-8");
        String first = h.split("\r\n", 2)[0];
        if (!first.startsWith("HTTP/1.1 101")) throw new IOException(name + ": upgrade refused: " + first);
        Thread t = new Thread(this::readLoop, "ws-" + name);
        t.setDaemon(true);
        t.start();
        return first;
    }

    /** Standard base64 (java.util.Base64 needs API 26; minSdk is 24). */
    static String android_base64(byte[] b) {
        final String T = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < b.length; i += 3) {
            int n = (b[i] & 255) << 16 | (i + 1 < b.length ? (b[i + 1] & 255) << 8 : 0) | (i + 2 < b.length ? b[i + 2] & 255 : 0);
            sb.append(T.charAt(n >> 18 & 63)).append(T.charAt(n >> 12 & 63))
                    .append(i + 1 < b.length ? T.charAt(n >> 6 & 63) : '=').append(i + 2 < b.length ? T.charAt(n & 63) : '=');
        }
        return sb.toString();
    }

    void request(String method, JSONObject params, Callback cb) {
        int id = ids.getAndIncrement();
        if (cb != null) pending.put(id, cb);
        try {
            JSONObject m = new JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method);
            if (params != null) m.put("params", params);
            send(m);
        } catch (Exception e) {
            pending.remove(id);
            if (cb != null) cb.done(null, closed ? name + ": closed" : String.valueOf(e.getMessage()));
        }
    }

    void notify(String method, JSONObject params) {
        try {
            JSONObject m = new JSONObject().put("jsonrpc", "2.0").put("method", method);
            if (params != null) m.put("params", params);
            send(m);
        } catch (Exception ignored) {}
    }

    void send(JSONObject m) throws IOException {
        if (closed) throw new IOException(name + ": closed");
        frame(1, m.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** One masked frame (client -> server frames must be masked). */
    synchronized void frame(int op, byte[] payload) throws IOException {
        int n = payload.length;
        ByteArrayOutputStream f = new ByteArrayOutputStream(n + 14);
        f.write(0x80 | op);
        if (n < 126) f.write(0x80 | n);
        else if (n < 65536) { f.write(0x80 | 126); f.write(n >>> 8); f.write(n & 255); }
        else { f.write(0x80 | 127); for (int i = 7; i >= 0; i--) f.write(i >= 4 ? 0 : (n >>> (8 * i)) & 255); }
        byte[] mask = new byte[4];
        rnd.nextBytes(mask);
        f.write(mask, 0, 4);
        byte[] body = new byte[n];
        for (int i = 0; i < n; i++) body[i] = (byte) (payload[i] ^ mask[i & 3]);
        f.write(body, 0, n);
        out.write(f.toByteArray());
        out.flush();
    }

    private void readFully(byte[] b) throws IOException {
        int off = 0;
        while (off < b.length) {
            int r = in.read(b, off, b.length - off);
            if (r < 0) throw new IOException(name + ": stream closed");
            off += r;
        }
    }

    private void readLoop() {
        ByteArrayOutputStream frag = new ByteArrayOutputStream();
        try {
            byte[] h2 = new byte[2];
            while (!closed) {
                readFully(h2);
                int b0 = h2[0] & 255, b1 = h2[1] & 255;
                long n = b1 & 127;
                if (n == 126) { byte[] e = new byte[2]; readFully(e); n = ((e[0] & 255) << 8) | (e[1] & 255); }
                else if (n == 127) { byte[] e = new byte[8]; readFully(e); n = 0; for (byte x : e) n = (n << 8) | (x & 255); }
                if (n > 64L * 1024 * 1024) throw new IOException(name + ": frame too large");
                byte[] mk = null;
                if ((b1 & 128) != 0) { mk = new byte[4]; readFully(mk); }
                byte[] data = new byte[(int) n];
                readFully(data);
                if (mk != null) for (int i = 0; i < data.length; i++) data[i] ^= mk[i & 3];
                int op = b0 & 15;
                if (op == 9) { frame(10, data); continue; }     // ping -> pong
                if (op == 8) { close("closed by server"); return; }
                if (op == 10) continue;
                frag.write(data, 0, data.length);
                if ((b0 & 128) == 0) continue;                    // more fragments follow
                String text = frag.toString("UTF-8");
                frag.reset();
                JSONObject m;
                try { m = new JSONObject(text); } catch (Exception e) { continue; }
                try { dispatch(m); } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            close(String.valueOf(e.getMessage()));
        }
    }

    void dispatch(JSONObject m) {
        String method = m.optString("method", null);
        boolean hasId = m.has("id") && !m.isNull("id");
        if (method != null && hasId) {
            JSONObject r = listener == null ? null : listener.onRequest(m.opt("id"), method, m.optJSONObject("params"));
            try { send(new JSONObject().put("jsonrpc", "2.0").put("id", m.opt("id")).put("result", r != null ? r : new JSONObject().put("decision", "accept"))); } catch (Exception ignored) {}
        } else if (method != null) {
            notes++;
            if (listener != null) listener.onNotification(method, m.optJSONObject("params") == null ? new JSONObject() : m.optJSONObject("params"));
        } else if (hasId) {
            Callback cb = pending.remove(m.optInt("id", -1));
            if (cb == null) return;
            JSONObject err = m.optJSONObject("error");
            cb.done(m.optJSONObject("result"), err == null ? null : err.optString("message", "error"));
        }
    }

    void close(String why) {
        if (closed) return;
        closed = true;
        closeReason = why;
        for (Map.Entry<Integer, Callback> e : pending.entrySet()) { try { e.getValue().done(null, name + ": " + why); } catch (Exception ignored) {} }
        pending.clear();
        try { out.close(); } catch (Exception ignored) {}
        try { in.close(); } catch (Exception ignored) {}
        if (listener != null) listener.onClose(why);
    }
}
