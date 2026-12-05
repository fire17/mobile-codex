package dev.mobilecodex;

import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One long-lived `codex app-server` (JSON-RPC 2.0, one JSON object per line on stdio) inside proot.
 * Requests get callbacks; server notifications and server->client requests go to {@link Handler}.
 */
final class AppServer {
    interface Callback { void done(JSONObject result, String error); }

    interface Handler {
        void onNotification(String method, JSONObject params);
        /** Server asks the client something (approvals). Reply with {@link #respond}. */
        void onServerRequest(Object id, String method, JSONObject params);
        void onExit();
    }

    private final Context ctx;
    private final Handler handler;
    private final AtomicInteger nextId = new AtomicInteger(10);
    private final Map<Integer, Callback> pending = new ConcurrentHashMap<>();
    private volatile Process proc;
    private volatile OutputStream out;
    private volatile boolean ready;

    AppServer(Context c, Handler h) {
        ctx = c.getApplicationContext();
        handler = h;
    }

    boolean isAlive() { return proc != null; }
    boolean isReady() { return ready; }

    /** Starts the process and runs initialize; {@code onReady} gets null on success or an error. */
    synchronized void start(Callback onReady) {
        if (proc != null) { if (onReady != null) onReady.done(null, ready ? null : "starting"); return; }
        try {
            ProcessBuilder pb = Linux.codexProcess(ctx, Linux.current, "app-server"); // as the account's Linux user
            pb.redirectErrorStream(false); // keep stderr out of the JSON-RPC stream
            Process p = pb.start();
            final java.io.InputStream errStream = p.getErrorStream();
            Thread drainErr = new Thread(() -> {
                byte[] b = new byte[4096];
                try { while (errStream.read(b) > 0) { /* discard */ } } catch (Exception ignored) {}
            });
            drainErr.setDaemon(true);
            drainErr.start();
            proc = p;
            out = p.getOutputStream();
            Thread reader = new Thread(() -> readLoop(p), "app-server-reader");
            reader.setDaemon(true);
            reader.start();
            request("initialize", new JSONObject()
                    .put("clientInfo", new JSONObject().put("name", "mobile_codex").put("title", "Mobile Codex").put("version", "1"))
                    .put("capabilities", new JSONObject().put("experimentalApi", true)), (r, err) -> {
                if (err == null) {
                    ready = true;
                    notify("initialized", null);
                }
                if (onReady != null) onReady.done(r, err);
            });
        } catch (Exception e) {
            proc = null;
            if (onReady != null) onReady.done(null, e.getMessage());
        }
    }

    void stop() {
        Process p = proc;
        if (p != null) p.destroy();
    }

    void request(String method, JSONObject params, Callback cb) {
        int id = nextId.getAndIncrement();
        if (cb != null) pending.put(id, cb);
        try {
            JSONObject m = new JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method);
            if (params != null) m.put("params", params);
            write(m);
        } catch (Exception e) {
            pending.remove(id);
            if (cb != null) cb.done(null, "not running");
        }
    }

    void notify(String method, JSONObject params) {
        try {
            JSONObject m = new JSONObject().put("jsonrpc", "2.0").put("method", method);
            if (params != null) m.put("params", params);
            write(m);
        } catch (Exception ignored) {}
    }

    void respond(Object id, JSONObject result) {
        try { write(new JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)); } catch (Exception ignored) {}
    }

    private synchronized void write(JSONObject m) throws Exception {
        OutputStream o = out;
        if (o == null) throw new IllegalStateException("not running");
        o.write((m.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        o.flush();
    }

    private void readLoop(Process p) {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                line = line.trim();
                if (!line.startsWith("{")) continue; // stderr/log noise
                JSONObject m;
                try { m = new JSONObject(line); } catch (Exception e) { continue; }
                try { dispatch(m); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {
        }
        synchronized (this) {
            if (proc == p) { proc = null; out = null; ready = false; }
        }
        for (Map.Entry<Integer, Callback> e : pending.entrySet()) {
            try { e.getValue().done(null, "Codex stopped"); } catch (Exception ignored) {}
        }
        pending.clear();
        handler.onExit();
    }

    private void dispatch(JSONObject m) {
        String method = m.optString("method", null);
        boolean hasId = m.has("id") && !m.isNull("id");
        if (method != null && hasId) {
            handler.onServerRequest(m.opt("id"), method, m.optJSONObject("params"));
        } else if (method != null) {
            handler.onNotification(method, m.optJSONObject("params") == null ? new JSONObject() : m.optJSONObject("params"));
        } else if (hasId) {
            Callback cb = pending.remove(m.optInt("id", -1));
            if (cb == null) return;
            JSONObject err = m.optJSONObject("error");
            cb.done(m.optJSONObject("result"), err == null ? null : err.optString("message", "error"));
        }
    }
}
