package dev.mobilecodex;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Read-only diagnostics the Genie Link serves. Nothing here starts, stops or changes anything, and no
 * key, config or credential is read: status uses the cached runtime snapshot only, logs are redacted.
 */
final class GenieDiagnostics {
    private GenieDiagnostics() {}
    static final int MAX_APP_LOG_LINES = 3000, MAX_APP_LOG_BYTES = 700_000;

    /** Per-account local CPA state from the in-memory/receipt snapshot (no custody read, no network). */
    static JSONObject status(Context c) throws Exception {
        JSONArray accounts = new JSONArray();
        for (Profile p : Profile.load(c)) {
            JSONObject a = new JSONObject().put("account", p.n);
            try {
                CpaRuntime.Snapshot s = CpaRuntime.status(c, p);
                a.put("state", s.state.name()).put("reason", s.reason).put("port", s.port);
                if (!s.diagnostic.isEmpty()) a.put("diagnostic", s.diagnostic);
            } catch (Exception e) { a.put("error", e.getClass().getSimpleName()); }
            a.put("install_log_tail", CpaInstallLog.render(c, p.n, 8));
            accounts.put(a);
        }
        return new JSONObject().put("ok", true).put("accounts", accounts);
    }

    static JSONObject installLog(Context c, int account, int lines) throws Exception {
        if (account < 1) return new JSONObject().put("error", "bad account");
        List<String> all = CpaInstallLog.read(c, account);
        int keep = Math.max(1, Math.min(lines, CpaInstallLog.MAX_LINES));
        JSONArray out = new JSONArray();
        for (int i = Math.max(0, all.size() - keep); i < all.size(); i++) out.put(all.get(i));
        return new JSONObject().put("ok", true).put("account", account).put("lines", out).put("total", all.size());
    }

    /**
     * This app's own recent logcat (an app may always read its own process's log), redacted line by line.
     * Bounded in lines and time; never another app's log.
     */
    static JSONObject appLog(int lines) throws Exception {
        int keep = Math.max(1, Math.min(lines, MAX_APP_LOG_LINES));
        // Tami AC7E6733: everything the app logged, across its restarts and its proot children. Android
        // only lets an app read its OWN uid's entries, so no pid filter is needed (or safe to rely on).
        Process process = new ProcessBuilder("logcat", "-d", "-v", "time", "-t", String.valueOf(keep))
                .redirectErrorStream(true).start();
        ArrayDeque<String> tail = new ArrayDeque<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.length() > 500) line = line.substring(0, 500) + "…";
                tail.addLast(Diagnostics.redact(line));
                if (tail.size() > keep) tail.removeFirst();
            }
        } finally {
            if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroy();
        }
        int bytes = 0; ArrayDeque<String> sent = new ArrayDeque<>();
        while (!tail.isEmpty()) { String l = tail.removeLast(); bytes += l.length() + 1; if (bytes > MAX_APP_LOG_BYTES) break; sent.addFirst(l); }
        return new JSONObject().put("ok", true).put("lines", new JSONArray(sent));
    }

    /** MIND 72b3cb16: a second redaction pass in the reply, independent of the one before writing. */
    static java.util.List<String> redactAgain(java.util.List<String> lines) {
        CpaOutputTail pass = new CpaOutputTail(null, null);
        java.util.List<String> out = new java.util.ArrayList<>(lines.size());
        for (String line : lines) out.add(Diagnostics.redact(pass.redact(line)));
        return out;
    }

    /** One run's complete redacted core output (0 = newest), read-only. */
    static JSONObject coreLog(Context c, int account, int run, int lines, boolean head) throws Exception {
        if (account < 1) return new JSONObject().put("error", "bad account");
        List<java.io.File> runs = CpaCoreLog.runs(c, account);
        JSONArray names = new JSONArray();
        for (java.io.File f : runs) names.put(f.getName() + " " + f.length());
        if (run < 0 || run >= runs.size()) return new JSONObject().put("ok", true).put("runs", names).put("lines", new JSONArray());
        java.io.File f = runs.get(run);
        return new JSONObject().put("ok", true).put("runs", names).put("file", f.getName()).put("size", f.length())
                .put("lines", new JSONArray(redactAgain(CpaCoreLog.read(f, lines, head))));
    }
}
