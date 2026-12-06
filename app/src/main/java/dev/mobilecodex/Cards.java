package dev.mobilecodex;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Item -> activity card: one compact header line (icon + short summary), a full body for tap-to-expand, and a
 * running/done/error state. Plain Java + org.json (no Android), unit-tested on the JVM (CardsTest).
 * Mirrors the PWA's event->card mapping (pwa-codex/app.js liveItem / humanError).
 */
final class Cards {
    private Cards() {}

    static final int RUNNING = 0, DONE = 1, ERROR = 2;

    /** Header + body + state of one card. */
    static final class Card {
        final String icon, head, body;
        final int state;
        Card(String icon, String head, String body, int state) { this.icon = icon; this.head = head; this.body = body; this.state = state; }
        String header() { return icon + " " + head; }
    }

    /** True for items rendered as chat bubbles, not cards. */
    static boolean isBubble(String type) { return "userMessage".equals(type) || "agentMessage".equals(type) || "info".equals(type); }

    static Card of(CodexService.Item it) {
        String body = it.text.toString();
        String st = it.status == null ? "" : it.status;
        boolean failed = "failed".equals(st) || "declined".equals(st) || "error".equals(st);
        int state = failed ? ERROR : it.done || isFinal(st) ? DONE : RUNNING;
        switch (it.type == null ? "" : it.type) {
            case "reasoning": {
                String first = firstLine(stripMd(body));
                return new Card("💭", state == RUNNING ? "thinking…" + (first.isEmpty() ? "" : " " + clip(first, 60))
                        : first.isEmpty() ? "thought" : clip(first, 70), body, state);
            }
            case "commandExecution": {
                Integer ec = it.exitCode;
                if (ec != null && ec != 0) state = ERROR;
                else if (ec != null) state = DONE;
                String tag = ec != null ? "  [exit " + ec + "]" : state == RUNNING ? "" : st.isEmpty() || "completed".equals(st) ? "" : "  [" + st + "]";
                String cmd = it.title.isEmpty() ? "command" : oneLine(it.title);
                String full = "$ " + it.title + (it.args.isEmpty() ? "" : "\n" + it.args) + (body.isEmpty() ? "" : "\n\n" + body)
                        + (ec != null ? "\n\n[exit " + ec + "]" : state == RUNNING ? "\n\n…running" : "");
                return new Card("$", clip(cmd, 80) + tag, full, state);
            }
            case "fileChange": {
                String files = it.title.isEmpty() ? "file changes" : it.title;
                String[] lines = files.split("\n");
                String h = lines.length > 1 ? clip(lines[0], 60) + "  +" + (lines.length - 1) + " more" : clip(lines[0], 80);
                StringBuilder fb = new StringBuilder(files);
                if (!it.args.isEmpty()) fb.append("\n\n").append(it.args);
                if (!body.isEmpty()) fb.append("\n\n").append(body);
                return new Card("✎", h + (state == ERROR ? "  [failed]" : ""), fb.toString(), state);
            }
            case "mcpToolCall":
            case "dynamicToolCall": {
                StringBuilder tb = new StringBuilder();
                if (!it.args.isEmpty()) tb.append("arguments:\n").append(it.args);
                if (!body.isEmpty()) { if (tb.length() > 0) tb.append("\n\n"); tb.append(body.startsWith("error:") ? body : "result:\n" + body); }
                else if (state == RUNNING) { if (tb.length() > 0) tb.append("\n\n"); tb.append("…waiting for the result"); }
                return new Card("⚙", "tool: " + (it.title.isEmpty() ? "call" : clip(oneLine(it.title), 70)) + (state == ERROR ? "  [failed]" : ""), tb.toString(), state);
            }
            case "webSearch":
                return new Card("🔎", "search: " + clip(oneLine(it.title.isEmpty() ? "web search" : it.title), 70), body.isEmpty() ? it.title : body, state);
            case "plan": {
                int total = 0, doneN = 0;
                for (String l : body.split("\n")) {
                    if (l.startsWith("☑") || l.startsWith("☐") || l.startsWith("▶")) { total++; if (l.startsWith("☑")) doneN++; }
                }
                return new Card("☰", "plan" + (total > 0 ? "  " + doneN + "/" + total : ""), body, state == RUNNING && it.done ? DONE : state);
            }
            case "tokens":
                return new Card("Σ", it.title.isEmpty() ? "token usage" : it.title, body, DONE);
            case "error": {
                String[] h = humanError(body);
                return new Card("⚠", h[0], h[1].isEmpty() ? body : h[1], ERROR);
            }
            case "interrupt":
                return new Card("■", it.title.isEmpty() ? "interrupted" : it.title, body, DONE);
            case "enteredReviewMode": return new Card("🔍", "review started", body, DONE);
            case "exitedReviewMode": return new Card("🔍", "review finished", body, DONE);
            case "contextCompaction": return new Card("⇣", "context compacted", body, DONE);
            case "imageView": return new Card("🖼", "view image " + clip(it.title, 70), body, DONE);
            case "imageGeneration": return new Card("🎨", "image generated", body, state);
            default:
                return new Card("•", it.type + (it.title.isEmpty() || it.title.equals(it.type) ? "" : " " + clip(oneLine(it.title), 60)), body, state);
        }
    }

    private static boolean isFinal(String st) { return "completed".equals(st) || "success".equals(st); }

    // ------------------------------------------------------------ errors: one human line, details behind a tap

    /** {short, details}: same rules as the PWA's humanError (app.js). */
    static String[] humanError(String raw) {
        String s = raw == null ? "" : raw.trim();
        String msg = null;
        int a = s.indexOf('{'), b = s.lastIndexOf('}');
        if (a >= 0 && b > a) {
            try {
                JSONObject j = new JSONObject(s.substring(a, b + 1));
                Object e = j.has("error") ? j.opt("error") : j;
                if (e instanceof String) msg = (String) e;
                else if (e instanceof JSONObject) {
                    JSONObject eo = (JSONObject) e;
                    msg = eo.optString("message", null);
                    if (msg == null) msg = eo.optString("detail", null);
                    if (msg == null) msg = j.optString("detail", null);
                }
            } catch (Exception ignored) {}
        }
        java.util.regex.Matcher sm = java.util.regex.Pattern.compile("\\b([45]\\d\\d)\\b[ :]*(Unauthorized|Forbidden|Bad Request|Too Many Requests|Internal Server Error|Service Unavailable|Not Found)?", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(s);
        String status = sm.find() ? sm.group().trim() : null;
        String shortMsg;
        if (msg != null && !msg.isEmpty()) shortMsg = "Request failed: " + msg.replaceFirst("(?i)^mock:\\s*", "").trim();
        else if (s.matches("(?is).*(401|Unauthorized|Missing bearer|invalid_api_key|Incorrect API key).*")) shortMsg = "Not signed in or the sign-in expired (401 Unauthorized).";
        else if (s.matches("(?is).*(429|Too Many Requests|rate limit|usage limit).*")) shortMsg = "Usage limit reached — try again later.";
        else {
            shortMsg = "Something went wrong";
            for (String l : s.split("\n")) { l = l.trim(); if (!l.isEmpty() && !l.startsWith("WARNING") && !l.startsWith("warning:")) { shortMsg = l.replaceAll("\\s+", " "); break; } }
        }
        if (status != null && msg != null && !shortMsg.contains(status)) shortMsg += " (" + status + ")";
        if (shortMsg.length() > 160) shortMsg = shortMsg.substring(0, 159) + "…";
        String details = !s.isEmpty() && !s.equals(shortMsg) ? (s.length() > 6000 ? s.substring(s.length() - 6000) : s) : "";
        return new String[]{shortMsg, details};
    }

    // ------------------------------------------------------------ shared formatting

    /** Plan steps [{step, status}] -> one line per step with ☑ / ▶ / ☐. */
    static String planText(JSONArray steps, String explanation) {
        StringBuilder sb = new StringBuilder();
        if (explanation != null && !explanation.isEmpty() && !"null".equals(explanation)) sb.append(explanation).append("\n\n");
        for (int i = 0; steps != null && i < steps.length(); i++) {
            JSONObject s = steps.optJSONObject(i);
            if (s == null) continue;
            String st = s.optString("status");
            sb.append("completed".equals(st) ? "☑ " : "in_progress".equals(st) || "inProgress".equals(st) ? "▶ " : "☐ ").append(s.optString("step")).append('\n');
        }
        return sb.toString().trim();
    }

    /** FileChange map/array -> {header lines "kind path  +a −d", diff body}. */
    static String[] fileChanges(Object changes) {
        StringBuilder head = new StringBuilder(), diff = new StringBuilder();
        if (changes instanceof JSONArray) {           // app-server v2: [{path, kind:{type}, diff}]
            JSONArray a = (JSONArray) changes;
            for (int i = 0; i < a.length(); i++) {
                JSONObject f = a.optJSONObject(i);
                if (f == null) continue;
                Object k = f.opt("kind");
                String kind = k instanceof JSONObject ? ((JSONObject) k).optString("type") : String.valueOf(k == null ? "edit" : k);
                addChange(head, diff, kind, f.optString("path"), f.optString("diff"));
            }
        } else if (changes instanceof JSONObject) {    // protocol FileChangeItem: {path: {type: add|delete|update, content|unified_diff}}
            JSONObject m = (JSONObject) changes;
            java.util.Iterator<String> keys = m.keys();
            java.util.List<String> sorted = new java.util.ArrayList<>();
            while (keys.hasNext()) sorted.add(keys.next());
            java.util.Collections.sort(sorted);
            for (String path : sorted) {
                JSONObject f = m.optJSONObject(path);
                if (f == null) continue;
                String kind = f.optString("type", "update");
                String d = f.has("unified_diff") ? f.optString("unified_diff") : prefixLines(f.optString("content"), "add".equals(kind) ? "+" : "-");
                addChange(head, diff, kind, path, d);
            }
        }
        return new String[]{head.toString(), diff.toString().trim()};
    }

    private static void addChange(StringBuilder head, StringBuilder diff, String kind, String path, String d) {
        int add = 0, del = 0;
        for (String line : d.split("\n")) {
            if (line.startsWith("+") && !line.startsWith("+++")) add++;
            else if (line.startsWith("-") && !line.startsWith("---")) del++;
        }
        if (head.length() > 0) head.append('\n');
        head.append(verb(kind)).append(' ').append(path).append("  +").append(add).append(" −").append(del);
        diff.append("── ").append(path).append('\n').append(d.length() > 8000 ? d.substring(0, 8000) + "\n…" : d).append("\n\n");
    }

    static String verb(String kind) {
        switch (kind == null ? "" : kind) {
            case "add": return "add";
            case "delete": return "delete";
            default: return "edit";
        }
    }

    private static String prefixLines(String s, String p) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String l : s.split("\n", -1)) sb.append(p).append(l).append('\n');
        return sb.toString();
    }

    /** MCP/dynamic tool body: arguments, then result or error. */
    static String toolBody(Object args, Object result, Object error) {
        StringBuilder sb = new StringBuilder();
        if (args != null && args != JSONObject.NULL && !"{}".equals(args.toString())) sb.append("arguments:\n").append(pretty(args));
        if (error != null && error != JSONObject.NULL) {
            if (sb.length() > 0) sb.append("\n\n");
            sb.append("error:\n").append(error instanceof JSONObject ? ((JSONObject) error).optString("message", error.toString()) : error.toString());
        } else if (result != null && result != JSONObject.NULL) {
            if (sb.length() > 0) sb.append("\n\n");
            sb.append("result:\n").append(resultText(result));
        }
        String s = sb.toString();
        return s.length() > 12000 ? s.substring(0, 12000) + "\n…" : s;
    }

    /** CallToolResult {content:[{type:text,text}...]} -> its text; anything else pretty-printed. */
    static String resultText(Object r) {
        if (r instanceof JSONObject) {
            JSONArray c = ((JSONObject) r).optJSONArray("content");
            if (c != null) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < c.length(); i++) {
                    JSONObject p = c.optJSONObject(i);
                    if (p == null) continue;
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(p.has("text") ? p.optString("text") : "[" + p.optString("type") + "]");
                }
                return sb.toString();
            }
        }
        if (r instanceof JSONArray) {
            JSONArray a = (JSONArray) r;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < a.length(); i++) {
                JSONObject p = a.optJSONObject(i);
                if (p != null && p.has("text")) { if (sb.length() > 0) sb.append('\n'); sb.append(p.optString("text")); }
            }
            if (sb.length() > 0) return sb.toString();
        }
        return pretty(r);
    }

    static String pretty(Object o) {
        try {
            if (o instanceof JSONObject) return ((JSONObject) o).toString(2);
            if (o instanceof JSONArray) return ((JSONArray) o).toString(2);
            String s = String.valueOf(o);
            if (s.startsWith("{")) return new JSONObject(s).toString(2);
            if (s.startsWith("[")) return new JSONArray(s).toString(2);
            return s;
        } catch (Exception e) {
            return String.valueOf(o);
        }
    }

    /** Tokens the latest turn occupies in the context window: its total (input incl. cached + output), else in+out. */
    static long contextUsed(long lastTotal, long lastIn, long lastOut) {
        return lastTotal > 0 ? lastTotal : Math.max(0, lastIn) + Math.max(0, lastOut);
    }

    /** Context fill in whole percent, clamped to 0..100 (cumulative totals can exceed the window; context can't). */
    static int ctxPercent(long used, long window) {
        if (window <= 0 || used <= 0) return 0;
        return (int) Math.max(0, Math.min(100, 100 * used / window));
    }

    /** "999" / "12.3K" / "1.0M" */
    static String shortCount(long n) {
        if (n < 1000) return String.valueOf(n);
        if (n < 1_000_000) return String.format(java.util.Locale.US, "%.1fK", n / 1000.0);
        return String.format(java.util.Locale.US, "%.1fM", n / 1_000_000.0);
    }

    /** Chat status line tail: "45,000 ctx · 17% · 1.0M total" (ctx = latest turn; total = whole conversation). */
    static String statusTokens(long total, long ctxUsed, long window) {
        if (total <= 0 && ctxUsed <= 0) return "";
        if (window > 0 && ctxUsed > 0)
            return String.format(java.util.Locale.US, "%,d ctx · %d%%", ctxUsed, ctxPercent(ctxUsed, window))
                    + (total > ctxUsed ? " · " + shortCount(total) + " total" : "");
        return String.format(java.util.Locale.US, "%,d tokens", total);
    }

    /** Token usage line: "12,345 tokens · 5% ctx (in 12,000 · out 345)". ctx% = the latest turn's context use / window. */
    static String tokensLine(long total, long input, long output, long ctx, long ctxUsed) {
        StringBuilder sb = new StringBuilder(String.format(java.util.Locale.US, "%,d tokens", total));
        if (ctx > 0) sb.append(" · ").append(ctxPercent(ctxUsed > 0 ? ctxUsed : input + output, ctx)).append("% ctx");
        if (input > 0 || output > 0) sb.append(String.format(java.util.Locale.US, " (in %,d · out %,d)", input, output));
        return sb.toString();
    }

    /** Card timer: "2.3s" / "1m05s" (running items count up; instant ones show nothing). */
    static String duration(CodexService.Item it, int state, long now) {
        if (Cards.isBubble(it.type) || "tokens".equals(it.type) || "error".equals(it.type) || "interrupt".equals(it.type) || "plan".equals(it.type)) return "";
        long end = it.ended > 0 ? it.ended : state == Cards.RUNNING ? now : 0;
        if (end == 0) return "";
        long ms = Math.max(0, end - it.started);
        if (ms < 1000 && state != Cards.RUNNING) return "";
        return ms < 60000 ? String.format(java.util.Locale.US, "%.1fs", ms / 1000.0) : (ms / 60000) + "m" + (ms / 1000 % 60) + "s";
    }

    static String oneLine(String s) { return s == null ? "" : s.replace('\n', ' ').replaceAll("\\s+", " ").trim(); }

    static String clip(String s, int n) { s = s == null ? "" : s; return s.length() > n ? s.substring(0, n - 1) + "…" : s; }

    private static String firstLine(String s) {
        for (String l : s.split("\n")) { l = l.trim(); if (!l.isEmpty()) return l; }
        return "";
    }

    /** Reasoning summaries start with a **bold title**: show it without the asterisks. */
    private static String stripMd(String s) { return s.replace("**", ""); }
}
