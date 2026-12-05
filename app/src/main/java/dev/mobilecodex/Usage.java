package dev.mobilecodex;

import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Reads account limits without spending a model turn: talks JSON-RPC (one JSON object per line)
 * to `codex app-server` over stdio inside proot — initialize, account/read, account/rateLimits/read.
 */
final class Usage {
    static final class Window {
        int usedPercent;
        long windowMins = -1;
        long resetsAt = -1; // unix seconds
    }

    static final class Result {
        Window primary, secondary;
        String plan, email, credits;
        String error;
        long fetchedAt;
    }

    private Usage() {}

    /** Runs `codex app-server` as the profile's own Linux user, so it reads that account's CODEX_HOME. */
    static Result fetch(Context c, Profile profile) {
        Result r = new Result();
        r.fetchedAt = System.currentTimeMillis();
        Process p = null;
        try {
            ProcessBuilder pb = Linux.codexProcess(c, profile, "app-server");
            pb.redirectErrorStream(false); // keep stderr out of the JSON-RPC stream
            p = pb.start();
            final java.io.InputStream stderr = p.getErrorStream();
            Thread drain = new Thread(() -> {
                byte[] b = new byte[4096];
                try { while (stderr.read(b) > 0) { /* discard */ } } catch (Exception ignored) {}
            });
            drain.setDaemon(true);
            drain.start();
            OutputStream out = p.getOutputStream();
            send(out, "{\"id\":1,\"method\":\"initialize\",\"params\":{\"clientInfo\":{\"name\":\"mobile_codex\",\"title\":\"Mobile Codex\",\"version\":\"1\"}}}");
            final Process proc = p;
            Thread killer = new Thread(() -> { // hard cap so a stuck server never hangs the home screen
                try { Thread.sleep(25000); } catch (InterruptedException ignored) {}
                proc.destroy(); // no-op if it already exited (Process.waitFor(timeout) needs API 26)
            });
            killer.setDaemon(true);
            killer.start();
            BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            boolean gotAccount = false, gotLimits = false;
            String line;
            while ((line = in.readLine()) != null) {
                line = line.trim();
                if (!line.startsWith("{")) continue;
                JSONObject msg;
                try { msg = new JSONObject(line); } catch (Exception e) { continue; }
                if (!msg.has("id") || msg.has("method")) continue; // notifications / server requests
                int id = msg.optInt("id", -1);
                JSONObject err = msg.optJSONObject("error");
                if (id == 1) {
                    if (err != null) { r.error = err.optString("message", "initialize failed"); break; }
                    send(out, "{\"method\":\"initialized\"}");
                    send(out, "{\"id\":2,\"method\":\"account/read\",\"params\":{}}");
                    send(out, "{\"id\":3,\"method\":\"account/rateLimits/read\",\"params\":{\"excludeResetCreditDetails\":true}}");
                } else if (id == 2) {
                    gotAccount = true;
                    JSONObject acct = msg.optJSONObject("result") == null ? null : msg.optJSONObject("result").optJSONObject("account");
                    if (acct != null) {
                        if (!acct.isNull("email")) r.email = acct.optString("email", null);
                        if (!acct.isNull("planType")) r.plan = acct.optString("planType", null);
                    }
                } else if (id == 3) {
                    gotLimits = true;
                    if (err != null) r.error = err.optString("message", "rate limits unavailable");
                    JSONObject res = msg.optJSONObject("result");
                    JSONObject snap = res == null ? null : res.optJSONObject("rateLimits");
                    if (snap != null) {
                        r.primary = window(snap.optJSONObject("primary"));
                        r.secondary = window(snap.optJSONObject("secondary"));
                        if (r.plan == null && !snap.isNull("planType")) r.plan = snap.optString("planType", null);
                        JSONObject cr = snap.optJSONObject("credits");
                        if (cr != null) {
                            if (cr.optBoolean("unlimited")) r.credits = "unlimited";
                            else if (!cr.isNull("balance")) r.credits = cr.optString("balance");
                        }
                    }
                }
                if (gotAccount && gotLimits) break;
            }
            if (!gotLimits && r.error == null) r.error = "No answer from Codex";
        } catch (Exception e) {
            r.error = e.getClass().getSimpleName();
        } finally {
            if (p != null) p.destroy();
        }
        return r;
    }

    /** One-line text summary, e.g. "5h 12% (resets in 3 h 2 m) · weekly 40%". */
    static String describe(Result r) {
        if (r.primary == null && r.secondary == null) return r.error != null ? "unavailable (" + r.error + ")" : "none reported";
        StringBuilder sb = new StringBuilder();
        for (Window w : new Window[]{r.primary, r.secondary}) {
            if (w == null) continue;
            if (sb.length() > 0) sb.append(" · ");
            sb.append(w.windowMins == 300 ? "5h" : w.windowMins == 10080 ? "weekly" : w.windowMins + "min").append(' ').append(w.usedPercent).append('%');
            if (w.resetsAt > 0) {
                long m = Math.max(0, (w.resetsAt * 1000 - System.currentTimeMillis()) / 60000);
                sb.append(" (resets in ").append(m >= 1440 ? (m / 1440) + " d " + ((m % 1440) / 60) + " h" : (m / 60) + " h " + (m % 60) + " m").append(')');
            }
        }
        if (r.plan != null) sb.append(" · ").append(r.plan);
        return sb.toString();
    }

    private static void send(OutputStream out, String json) throws java.io.IOException {
        out.write((json + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static Window window(JSONObject o) {
        if (o == null) return null;
        Window w = new Window();
        w.usedPercent = o.optInt("usedPercent", 0);
        if (!o.isNull("windowDurationMins")) w.windowMins = o.optLong("windowDurationMins", -1);
        if (!o.isNull("resetsAt")) w.resetsAt = o.optLong("resetsAt", -1);
        return w;
    }
}
