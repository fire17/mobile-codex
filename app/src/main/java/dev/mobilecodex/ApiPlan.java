package dev.mobilecodex;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * APIPlan for one account: its install state, its own `apiplan serve` (started from the app, as that account's
 * Linux user), and one-shot `apiplan …` commands. Every account gets its own port and its own random key
 * (~/.apiplan/serve.key, private to the account), so another account on the same loopback cannot use its login.
 */
final class ApiPlan {
    private ApiPlan() {}

    private static final Map<Integer, Process> servers = new ConcurrentHashMap<>();
    private static final Map<Integer, StringBuffer> logs = new ConcurrentHashMap<>();

    /** codex1 -> 8787 (APIPlan's own default), codex2 -> 8788, ... */
    static int port(Profile p) { return 8786 + p.n; }

    static String url(Profile p) { return "http://127.0.0.1:" + port(p); }

    static boolean installed(Context c, Profile p) {
        return new File(p.hostHome(c), ".apiplan/.mc-source-sha").exists();
    }

    /** The account's serve key, or "" before the first start. Read on the host side; never logged. */
    static String key(Context c, Profile p) {
        return readSmall(new File(p.hostHome(c), ".apiplan/serve.key")).trim();
    }

    static boolean alive(Process pr) {
        if (pr == null) return false;
        try { pr.exitValue(); return false; } catch (IllegalThreadStateException e) { return true; }
    }

    /** A server this app started for p is still running. */
    static boolean owned(Profile p) { return alive(servers.get(p.n)); }

    static String log(Profile p) {
        StringBuffer b = logs.get(p.n);
        return b == null ? "" : b.toString();
    }

    /** Starts `apiplan serve` for p (key created on first use). Returns null, or a one-line reason. */
    static synchronized String start(Context c, Profile p) {
        if (owned(p)) return null;
        if (!installed(c, p)) return "APIPlan is not installed for " + p.user() + " yet";
        String script = PRE + "mkdir -p \"$HOME/.apiplan\"; K=\"$HOME/.apiplan/serve.key\"; "
                + "[ -s \"$K\" ] || head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \\n' > \"$K\"; chmod 600 \"$K\"; "
                + "exec apiplan serve --port " + port(p) + " --key-file \"$K\"";
        try {
            Process pr = Linux.shAs(c, p, script, ENV).start();
            pr.getOutputStream().close();
            StringBuffer buf = new StringBuffer();
            logs.put(p.n, buf);
            servers.put(p.n, pr);
            Thread t = new Thread(() -> drain(pr, buf), "apiplan-serve-" + p.n);
            t.setDaemon(true);
            t.start();
            return null;
        } catch (Exception e) {
            return "Could not start: " + e.getMessage();
        }
    }

    static void stop(Profile p) {
        Process pr = servers.remove(p.n);
        if (pr != null) pr.destroy();
    }

    /** Server answers on its port at all (GET /health is public liveness: it does not check the key). */
    static boolean up(Profile p) { return httpCode(p, "/health", null) == 200; }

    /** The account's key is accepted (GET /v1/models with Bearer = an authenticated, read-only call). */
    static boolean keyWorks(Context c, Profile p) {
        String k = key(c, p);
        return !k.isEmpty() && httpCode(p, "/v1/models", k) == 200;
    }

    /** HTTP status for a loopback GET, or -1 when nothing answers. Off the UI thread. */
    private static int httpCode(Profile p, String path, String bearer) {
        HttpURLConnection h = null;
        try {
            h = (HttpURLConnection) new URL(url(p) + path).openConnection();
            h.setConnectTimeout(1500);
            h.setReadTimeout(4000);
            if (bearer != null) h.setRequestProperty("Authorization", "Bearer " + bearer);
            return h.getResponseCode();
        } catch (Exception e) {
            return -1;
        } finally {
            if (h != null) h.disconnect();
        }
    }

    /**
     * Read-only apiplan commands the app may run (APIPlan owner, against tar 20988ca6). Anything that mutates or
     * spends is refused: update/install/prune/add/rename/rm, keys new|revoke|freeze (a keys-store key would make
     * serve demand per-key tokens from every caller), pool/policy/fallback writes, daemon, hotswap, talk, kimi,
     * serve. Bare `usage` is excluded too: it can send a real 1-token Anthropic request.
     */
    static final String REFRESH_OPENAI = "models --refresh --provider openai";

    static String allowed(String args) {
        String a = args.trim().replaceAll("\\s+", " ");
        // the ONE refresh allowed (APIPlan owner): openai only, <= 2 read-only GETs to the Codex models endpoint, writes
        // only $APIPLAN_HOME/models.openai*.json. Bare `models --refresh` walks every provider (Kimi can refresh a token).
        if (a.equals(REFRESH_OPENAI)) return a;
        if (a.contains("--refresh")) return null;
        String[] ok = {"status", "models", "commands", "usage --provider openai --json", "usage --provider openai",
                "keys list", "keys list --json", "doctor", "doctor --json", "sync", "help", "--help", "-h", "path"};
        for (String s : ok) if (a.equals(s)) return a;
        // models <provider>: one plain word only (the args go through /bin/sh, so nothing else gets past this)
        if (a.matches("models [a-z][a-z0-9-]{0,31}")) return a;
        return null;
    }

    /** `apiplan <args>` as p, plain text (no colors), at most ~64 KB, killed after timeoutSec. Off the UI thread. */
    static String run(Context c, Profile p, String args, int timeoutSec) {
        StringBuffer out = new StringBuffer();
        try {
            Process pr = Linux.shAs(c, p, PRE + "apiplan " + args + " </dev/null", ENV).start();
            pr.getOutputStream().close();
            Thread t = new Thread(() -> drain(pr, out), "apiplan-run");
            t.setDaemon(true);
            t.start();
            t.join(timeoutSec * 1000L);
            if (alive(pr)) { pr.destroy(); out.append("\n(stopped after ").append(timeoutSec).append(" s)"); }
        } catch (Exception e) {
            out.append(e.getMessage());
        }
        return Linux.stripAnsi(out.toString()).trim();
    }

    private static void drain(Process pr, StringBuffer buf) {
        try (InputStream in = pr.getInputStream()) {
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) {
                buf.append(new String(b, 0, n, StandardCharsets.UTF_8));
                if (buf.length() > 65536) buf.delete(0, buf.length() - 65536);
            }
        } catch (Exception ignored) {
        }
    }

    /** Same per-account state dirs as migrate.sh step 12, explicit on every run. */
    private static final String PRE = "export APIPLAN_HOME=\"$HOME/.apiplan\" APIPLAN_BIN=\"$HOME/.local/bin\" APIPLAN_CODEX_AUTH=\"${CODEX_HOME:-$HOME/.codex}/auth.json\"; unset APIPLAN_OLLAMA APIPLAN_KIMI_HOME KIMI_CODE_HOME APIPLAN_KIMI_AUTH APIPLAN_KIMI_POOL_DIR; ";

    static final String[] ENV = {"NO_COLOR=1", "APIPLAN_NO_BUN=1", "BUN_RUNTIME_TRANSPILER_CACHE_PATH=0"};

    private static String readSmall(File f) {
        try (InputStream in = new FileInputStream(f)) {
            return readAll(in, 512);
        } catch (Exception e) {
            return "";
        }
    }

    private static String readAll(InputStream in, int max) throws java.io.IOException {
        StringBuilder sb = new StringBuilder();
        byte[] b = new byte[2048];
        int n;
        while ((n = in.read(b)) > 0 && sb.length() < max) sb.append(new String(b, 0, n, StandardCharsets.UTF_8));
        return sb.toString();
    }
}
