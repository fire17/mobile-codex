package dev.mobilecodex;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Live stream for ONE account (notes/live-stream-design.md, proven in CI L1-L5 and in the PWA on codex 0.174.0):
 * the account's own `codex app-server --listen unix://` (run as its Linux user; the socket lives in the private
 * 0700 /tmp/codex-daemon-<uid>/, reached through $CODEX_HOME/app-server-control/app-server-control.sock, so
 * another account cannot connect), the chat as a client through `codex app-server proxy` (stdio <-> that socket,
 * WebSocket + JSON-RPC, {@link WsRpc}), and the tmux TUI as a second client (`codex resume <id> --remote unix://`).
 * Both subscribe to the same thread, so every delta, item and turn reaches the chat as it happens, including
 * turns typed in the Terminal. All callbacks run on the main thread.
 */
final class LiveLink implements WsRpc.Listener {
    interface Ready { void done(String error); }

    final CodexService svc;
    final Profile prof;
    final int n;
    /** threadId -> conversation (main thread). */
    final Map<String, CodexService.Conv> threads = new ConcurrentHashMap<>();
    volatile boolean ok;
    String error = "";
    boolean unavailableNoted;
    /** `codex resume --help` lists --remote (else the flag goes before the subcommand). */
    volatile Boolean resumeRemote;
    private volatile Process server, proxy;
    private volatile WsRpc rpc;
    private final StringBuilder srvLog = new StringBuilder(), proxyErr = new StringBuilder();
    private boolean starting;
    private final List<Ready> waiters = new ArrayList<>();
    private final Handler main = new Handler(Looper.getMainLooper());

    LiveLink(CodexService s, Profile p) {
        svc = s;
        prof = p;
        n = p == null ? 0 : p.n;
    }

    boolean up() { WsRpc r = rpc; return ok && r != null && !r.isClosed(); }

    /** Main thread: connects (reusing a server that already runs for this account, else starting one). */
    void ensure(Ready cb) {
        if (up()) { cb.done(null); return; }
        waiters.add(cb);
        if (starting) return;
        starting = true;
        new Thread(() -> {
            String err;
            try { err = start(); } catch (Exception e) { err = String.valueOf(e.getMessage()); }
            final String e2 = err;
            main.post(() -> {
                starting = false;
                ok = e2 == null;
                error = e2 == null ? "" : e2;
                List<Ready> q = new ArrayList<>(waiters);
                waiters.clear();
                for (Ready r : q) r.done(e2);
            });
        }, "live-start-" + n).start();
    }

    private String start() throws Exception {
        closeClient();
        if (resumeRemote == null) {
            String h = capture(Linux.CODEX + " resume --help 2>&1 | grep -c -- --remote");
            resumeRemote = h.trim().startsWith("0") ? Boolean.FALSE : Boolean.TRUE;
        }
        // ONE app-server per account. The old code started a 2nd `app-server --listen` whenever ONE proxy connect
        // failed (typical right after the app returns from the background) although the first server was still
        // alive and still held every loaded thread's writer flock ($CODEX_HOME/thread-writer-locks/<id>.lock). The new
        // server took over the control socket, so the TUI's `resume --remote` and the chat's thread/resume landed on
        // it and failed with "already has an active writer" -> "This conversation is open in another app".
        if (sockUp()) {
            for (int i = 0; i < 4; i++) {                          // reattach to the server that already runs
                if (connect() == null) return null;
                closeClient();
                Thread.sleep(800L * (i + 1));
            }
        }
        closeClient();
        // Unreachable (wedged, or a stale socket): release every app-server of THIS account (literal PIDs, matched
        // on its CODEX_HOME) so its thread locks go with it, BEFORE a new one may acquire them.
        String olds = capture(SERVERS);
        java.util.List<String> pids = LockScreen.pids(olds);
        if (!pids.isEmpty()) capture(LockScreen.releaseScript(pids));
        stopServer();
        synchronized (srvLog) { srvLog.setLength(0); }
        Process s = Linux.userShellAs(svc, prof, "mkdir -p \"$CODEX_HOME\"; exec " + Linux.CODEX + " app-server --listen unix://").start();
        s.getOutputStream().close();
        server = s;
        drain(s.getInputStream(), srvLog, "live-srv-" + n);
        boolean upNow = false;
        for (int i = 0; i < 60 && !upNow; i++) {
            if (!alive(s)) return "app-server exited: " + tail(srvLog);
            upNow = sockUp();
            if (!upNow) Thread.sleep(500);
        }
        if (!upNow) return "app-server did not listen" + (srvLog.length() > 0 ? ": " + tail(srvLog) : "");
        String err = null;
        for (int i = 0; i < 3; i++) { err = connect(); if (err == null) return null; Thread.sleep(700); }
        return err;
    }

    /** `codex app-server proxy` as the account + WebSocket upgrade + initialize. Background thread. */
    private String connect() {
        try {
            ProcessBuilder pb = Linux.codexProcess(svc, prof, "app-server", "proxy");
            pb.redirectErrorStream(false);   // stdout is the WebSocket byte stream
            Process p = pb.start();
            proxy = p;
            synchronized (proxyErr) { proxyErr.setLength(0); }
            drain(p.getErrorStream(), proxyErr, "live-proxy-err-" + n);
            WsRpc r = new WsRpc(new java.io.BufferedInputStream(p.getInputStream(), 65536), p.getOutputStream(), this, "live" + n);
            CountDownLatch done = new CountDownLatch(1);
            Thread guard = new Thread(() -> { try { if (!done.await(25, TimeUnit.SECONDS)) p.destroy(); } catch (InterruptedException ignored) {} });
            guard.setDaemon(true);
            guard.start();
            try {
                r.handshake();
                JSONObject[] res = new JSONObject[1];
                String[] er = new String[1];
                CountDownLatch init = new CountDownLatch(1);
                r.request("initialize", new JSONObject()
                        .put("clientInfo", new JSONObject().put("name", "mobile_codex").put("title", "Mobile Codex").put("version", "1"))
                        .put("capabilities", new JSONObject().put("experimentalApi", true)), (x, e) -> { res[0] = x; er[0] = e; init.countDown(); });
                if (!init.await(20, TimeUnit.SECONDS)) { r.close("initialize timeout"); return "initialize timeout" + proxyTail(); }
                if (er[0] != null) { r.close(er[0]); return "initialize: " + er[0] + proxyTail(); }
                r.notify("initialized", null);
            } finally {
                done.countDown();
            }
            rpc = r;
            return null;
        } catch (Exception e) {
            closeClient();
            return "proxy: " + e.getMessage() + proxyTail();
        }
    }

    private String proxyTail() {
        try { Thread.sleep(200); } catch (InterruptedException ignored) {}
        String t = tail(proxyErr);
        return t.isEmpty() ? "" : " (" + t + ")";
    }

    /** JSON-RPC call; the callback runs on the main thread. */
    void call(String method, JSONObject params, WsRpc.Callback cb) {
        WsRpc r = rpc;
        if (r == null || r.isClosed()) { if (cb != null) main.post(() -> cb.done(null, "live stream is not connected")); return; }
        r.request(method, params, (res, err) -> { if (cb != null) main.post(() -> cb.done(res, err)); });
    }

    /** TUI command that joins thread {@code id} on this account's server. */
    String tuiCommand(String bin, String id) {
        String rs = "resume " + Linux.quote(id);
        return "unset NO_COLOR; cd \"$HOME/work\" 2>/dev/null || cd /root/work; exec " + bin
                + (Boolean.FALSE.equals(resumeRemote) ? " --remote unix:// " + rs : " " + rs + " --remote unix://");
    }

    // ------------------------------------------------------------ WsRpc.Listener (reader thread)

    @Override
    public void onNotification(String method, JSONObject p) {
        main.post(() -> {
            String tid = p.optString("threadId", null);
            if (tid == null && p.optJSONObject("thread") != null) tid = p.optJSONObject("thread").optString("id", null);
            CodexService.Conv c = tid == null ? null : threads.get(tid);
            if (c == null || !svc.convs.containsKey(c.id)) return;
            int what = c.mapper.apply(c, method, p);
            if (what == LiveMapper.NONE) return;
            if (what == LiveMapper.LIST) { svc.refreshForeground(); svc.changedConv(c.id); svc.changedAll(); }
            else svc.changedConv(c.id);
        });
    }

    @Override
    public JSONObject onRequest(Object id, String method, JSONObject params) {
        // approvals: conversations run with approvalPolicy never; anything else must never block a turn on the phone
        try { return new JSONObject().put("decision", "accept"); } catch (Exception e) { return null; }
    }

    @Override
    public void onClose(String why) {
        main.post(() -> {
            ok = false;
            error = "disconnected: " + why;
            for (CodexService.Conv c : threads.values()) {
                if (!c.live) continue;
                c.live = false;
                if ("running".equals(c.state) || "approval".equals(c.state)) {
                    c.state = "error";
                    c.lastError = "Live stream lost";
                    c.info("error", "Live stream lost: " + why);
                }
                svc.changedConv(c.id);
            }
            svc.refreshForeground();
            svc.changedAll();
        });
    }

    // ------------------------------------------------------------ lifecycle + helpers

    private void closeClient() {
        WsRpc r = rpc;
        rpc = null;
        if (r != null) r.close("closed");
        Process p = proxy;
        proxy = null;
        if (p != null) p.destroy();
    }

    private void stopServer() {
        Process s = server;
        server = null;
        if (s != null) s.destroy();
    }

    void stop() {
        ok = false;
        threads.clear();
        closeClient();
        stopServer();
    }

    /**
     * PIDs of this account's running `codex app-server --listen` processes, matched on CODEX_HOME in their environment
     * (other accounts' servers never match). One "pid cmdline" per line.
     */
    static final String SERVERS = "h=\"${CODEX_HOME:-$HOME/.codex}\"; for p in /proc/[0-9]*; do "
            + "c=$(tr '\\000' ' ' < $p/cmdline 2>/dev/null); case \"$c\" in *codex*app-server*--listen*) ;; *) continue;; esac; "
            + "tr '\\000' '\\n' < $p/environ 2>/dev/null | grep -qx \"CODEX_HOME=$h\" && echo \"${p#/proc/} $c\"; done 2>/dev/null";

    private boolean sockUp() {
        return capture("test -S \"$(readlink -f \"${CODEX_HOME:-$HOME/.codex}/app-server-control/app-server-control.sock\" 2>/dev/null)\" && echo LIVE_UP").contains("LIVE_UP");
    }

    private static boolean alive(Process p) {
        try { p.exitValue(); return false; } catch (IllegalThreadStateException e) { return true; }
    }

    private static void drain(InputStream in, StringBuilder into, String name) {
        Thread t = new Thread(() -> {
            byte[] b = new byte[4096];
            int k;
            try {
                while ((k = in.read(b)) > 0) {
                    synchronized (into) {
                        into.append(new String(b, 0, k, StandardCharsets.UTF_8));
                        if (into.length() > 4000) into.delete(0, into.length() - 3000);
                    }
                }
            } catch (Exception ignored) {}
        }, name);
        t.setDaemon(true);
        t.start();
    }

    private static String tail(StringBuilder sb) {
        synchronized (sb) {
            String s = Linux.stripAnsi(sb.toString()).trim();
            String[] l = s.split("\n");
            StringBuilder out = new StringBuilder();
            for (int i = Math.max(0, l.length - 3); i < l.length; i++) { if (out.length() > 0) out.append(" | "); out.append(l[i].trim()); }
            String r = out.toString();
            return r.length() > 300 ? r.substring(r.length() - 300) : r;
        }
    }

    private String capture(String script) {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = Linux.userShellAs(svc, prof, script).start();
            p.getOutputStream().close();
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[4096];
                int k;
                while ((k = in.read(buf)) > 0 && sb.length() < 20000) sb.append(new String(buf, 0, k, StandardCharsets.UTF_8));
            }
            p.waitFor();
        } catch (Exception e) {
            sb.append(e.getMessage());
        }
        return sb.toString();
    }

    /** Cold history of a resumed thread (thread/resume result) into the conversation. */
    static void history(CodexService.Conv c, JSONObject r) {
        JSONObject t = r == null ? null : r.optJSONObject("thread");
        JSONArray turns = t == null ? null : t.optJSONArray("turns");
        for (int i = 0; turns != null && i < turns.length(); i++) {
            JSONArray items = turns.optJSONObject(i).optJSONArray("items");
            for (int j = 0; items != null && j < items.length(); j++) c.mapper.item(c, items.optJSONObject(j), true);
        }
        for (CodexService.Item it : c.items) it.done = true;
    }
}
