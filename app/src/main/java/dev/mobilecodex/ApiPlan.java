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

    /** The dashboard (APIPlan's own static page) with the key in the #fragment, which never reaches a server log. */
    static String dashboardUrl(Context c, Profile p) {
        String k = key(c, p);
        return url(p) + "/dashboard" + (k.isEmpty() ? "" : "#key=" + k);
    }

    /**
     * One user-tapped test call: POST /v1/chat/completions on the account's own server with the given key.
     * Returns "HTTP <code> · <ms> ms\n<reply text or error body>". Real inference on the account's plan, one per tap.
     */
    static String test(Profile p, String key, String model, String prompt) {
        HttpURLConnection h = null;
        long a = System.currentTimeMillis();
        try {
            org.json.JSONObject body = new org.json.JSONObject()
                    .put("model", model)
                    .put("max_tokens", 200)
                    .put("messages", new org.json.JSONArray().put(new org.json.JSONObject().put("role", "user").put("content", prompt)));
            h = (HttpURLConnection) new URL(url(p) + "/v1/chat/completions").openConnection();
            h.setConnectTimeout(3000);
            h.setReadTimeout(120000);
            h.setDoOutput(true);
            h.setRequestMethod("POST");
            h.setRequestProperty("Content-Type", "application/json");
            if (key != null && !key.isEmpty()) h.setRequestProperty("Authorization", "Bearer " + key);
            try (java.io.OutputStream o = h.getOutputStream()) { o.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
            int code = h.getResponseCode();
            InputStream in = code < 400 ? h.getInputStream() : h.getErrorStream();
            String raw = in == null ? "" : readAll(in, 20000);
            String text = raw;
            try {
                org.json.JSONObject o = new org.json.JSONObject(raw);
                if (o.has("choices")) text = o.getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content", raw);
                String served = o.optString("model", "");
                if (!served.isEmpty()) text = "model: " + served + "\n\n" + text;
            } catch (Exception ignored) {
            }
            return "HTTP " + code + " · " + (System.currentTimeMillis() - a) + " ms\n" + text.trim();
        } catch (Exception e) {
            return "No answer: " + e.getMessage() + " (is the server started?)";
        } finally {
            if (h != null) h.disconnect();
        }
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
                "keys list", "keys list --json", "doctor", "doctor --json", "sync --dry-run", "help", "--help", "-h", "path"};
        for (String s : ok) if (a.equals(s)) return a;
        // models <provider>: one plain word only (the args go through /bin/sh, so nothing else gets past this)
        if (a.matches("models [a-z][a-z0-9-]{0,31}")) return a;
        // read-only management views (APIPlan owner): no confirm needed
        if (a.equals("keys usage") || a.equals("keys usage --json") || a.equals("people") || a.equals("people list")
                || a.equals("people list --json")) return a;
        if (a.matches("people children " + ID + " --json")) return a;
        if (a.equals("people list --unmapped") || a.matches("people agent-key " + ID)) return a; // reads (prints an id)
        // GREEN (APIPlan owner, tree 59caaa9d): local reads, no network, no spend, no token printed
        String J = "( --json)?";
        String SINCE = "( --since [0-9]{1,4}[mhd])?";
        if (a.matches("roster( omp| promos)?")) return a;                       // never --apply (rewrites a file)
        if (a.matches("live-models" + J)) return a;
        if (a.matches("pool" + J + "( --archived)?")) return a;
        if (a.matches("policy (check|show)" + J)) return a;
        if (a.matches("fallback (show" + J + "|pending)")) return a;
        if (a.matches("subpools audit" + SINCE + J) || a.matches("subpools blast " + ID + J)) return a;
        if (a.matches("view list" + J) || a.matches("minters list" + J)) return a;
        if (a.matches("keys list" + J) || a.matches("keys usage" + SINCE + "( --by (model|day|key))?" + J)) return a;
        if (a.matches("usage --by-person( --children)?" + SINCE + J)) return a;
        if (a.matches("usage --app " + ID + "( --by-key)?" + SINCE + J)) return a;
        if (a.matches("kimi status" + J)) return a;
        if (a.equals("--version") || a.equals("-V")) return a;
        // YELLOW: one read-only network call, no spend. openai only (bare usage can spend on Anthropic)
        if (a.matches("voices")) return a;
        if (a.matches("usage --account --provider openai( --warn [0-9]{1,3})?" + J)) return a;
        if (a.equals("media")) return a;
        return null;
    }

    /** Ids, labels, persons: plain tokens only, so nothing can reach /bin/sh as syntax. */
    static final String ID = "[A-Za-z0-9][A-Za-z0-9._-]{0,47}";

    /**
     * Management writes, allowed ONLY after the user confirmed a dialog (APIPlan owner, 20988ca6): keys new / revoke /
     * freeze / unfreeze / rename, and per-person policy (exposure, pin, agent-key, children on/off). The owner
     * --key-file key keeps working after `keys new` (it is matched first, as LEGACY). Never: people propose/classify
     * --write, pool, policy, fallback. Returns the normalized args, or null.
     */
    static String allowedWrite(String args) {
        String a = args.trim().replaceAll("\\s+", " ");
        if (a.equals("sync")) return a;                                       // rebuilds this account's command shims
        if (a.matches("keys new " + ID)) return a;
        if (a.matches("keys (revoke|freeze|unfreeze|enable|disable) " + ID)) return a;
        if (a.matches("keys (rename|label) " + ID + " " + ID)) return a;
        if (a.matches("people exposure " + ID + " (none|view|alerts)")) return a;
        if (a.matches("people pin " + ID + " (anthropic|openai) " + ID)) return a;
        if (a.matches("people children " + ID + " --(enable|disable)")) return a;
        // Tami ✅ AC339784 (gap1:confirm2, 2026-12-07): the CONFIRM group. Links/secrets are printed once, never
        // written to a file path from the app (no --out, no --base).
        String TTL = "( --ttl [0-9]{1,4}[mhdw])?";
        if (a.matches("view mint " + ID + TTL + " --print")) return a;
        if (a.matches("view mint --owner --label " + ID + TTL + " --print")) return a;
        if (a.matches("view revoke " + ID) || a.matches("minters revoke " + ID)) return a;
        if (a.matches("fallback mode (off|approval|remember|auto)( --person " + ID + ")?")) return a;
        if (a.matches("fallback model " + ID)) return a;
        if (a.matches("fallback approve " + ID + "( --remember)?") || a.matches("fallback revoke " + ID)) return a;
        if (a.matches("fallback exempt " + ID + "( --remove)?")) return a;
        // live-check: ONE real voice synthesis on the plan (spends a little). Words only, no file output.
        if (a.matches("live-check( --live-model " + ID + ")?( --voice [a-z]{1,20})?")) return a;
        return null;
    }

    /** policy.json the app may create (APIPlan owner's tested minimum, tree 59caaa9d): mode off = nothing enforced,
     *  the owner is the holder of the --key-file key ("legacy"). Written only when absent, never over a file. */
    static final String MIN_POLICY = "{ \"v\": 1, \"mode\": \"off\", \"enforce\": {}, \"default_subpool\": \"shared\",\n"
            + "  \"subpools\": { \"openai\": { \"shared\": { \"kind\": \"shared\" } } },\n"
            + "  \"people\": { \"owner\": { \"kind\": \"owner\", \"keys\": [{ \"id\": \"legacy\" }] } } }\n";

    /** Shell that creates $APIPLAN_HOME/private/policy.json (dir 0700, file 0600) only if it does not exist. */
    static String createPolicyShell() {
        String b64 = android.util.Base64.encodeToString(MIN_POLICY.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                android.util.Base64.NO_WRAP);
        return PRE + "d=\"$APIPLAN_HOME/private\"; f=\"$d/policy.json\"; "
                + "if [ -e \"$f\" ]; then echo \"policy.json already exists: left as it is\"; exit 3; fi; "
                + "umask 077; mkdir -p \"$d\" && chmod 700 \"$d\" && "
                + "printf '%s' '" + b64 + "' | base64 -d > \"$f.tmp\" && chmod 600 \"$f.tmp\" && "
                + "mv -n \"$f.tmp\" \"$f\" && [ ! -e \"$f.tmp\" ] && echo created \"$f\" && apiplan policy check";
    }

    static String createPolicy(Context c, Profile p) {
        StringBuffer out = new StringBuffer();
        try {
            Process pr = Linux.shAs(c, p, createPolicyShell() + " </dev/null", ENV).start();
            pr.getOutputStream().close();
            Thread t = new Thread(() -> drain(pr, out), "apiplan-policy");
            t.setDaemon(true);
            t.start();
            t.join(60000L);
            if (alive(pr)) { pr.destroy(); out.append("\n(stopped after 60 s)"); }
        } catch (Exception e) {
            out.append(e.getMessage());
        }
        return Linux.stripAnsi(out.toString()).trim();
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
    private static final String PRE = "export APIPLAN_HOME=\"$HOME/.apiplan\" APIPLAN_BIN=\"$HOME/.local/bin\" APIPLAN_CODEX_AUTH=\"${CODEX_HOME:-$HOME/.codex}/auth.json\"; unset APIPLAN_OLLAMA APIPLAN_KIMI_HOME KIMI_CODE_HOME APIPLAN_KIMI_AUTH APIPLAN_KIMI_POOL_DIR APIPLAN_ALERT_CMD APIPLAN_PRIVATE_DIR APIPLAN_PUBLIC_URL; ";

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
