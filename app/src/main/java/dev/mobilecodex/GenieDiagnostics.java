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
    static final int MAX_APP_LOG_LINES = 600;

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
        Process process = new ProcessBuilder("logcat", "-d", "-v", "time", "--pid=" + android.os.Process.myPid(), "-t", String.valueOf(keep))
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
        return new JSONObject().put("ok", true).put("lines", new JSONArray(tail));
    }
}
