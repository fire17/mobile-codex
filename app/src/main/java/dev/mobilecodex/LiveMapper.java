package dev.mobilecodex;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * App-server v2 notifications (JSON-RPC methods from `codex app-server`, also when reached through the shared
 * unix socket) -> the conversation model. Plain Java + org.json, unit-tested on the JVM (LiveMapperTest).
 * Mirrors the PWA's onLiveNote / liveItem (pwa-codex/app.js), which runs against the same Codex 0.174.0.
 *
 * Every event becomes visible: assistant text and reasoning grow delta by delta, plan updates, each command
 * (live output + exit code), each file change (+ diff), MCP / dynamic tool calls (arguments + result),
 * web search, token usage, errors and interrupts.
 */
final class LiveMapper {
    static final int NONE = 0, CONV = 1, LIST = 2;   // what changed: nothing / this conversation / its state (list too)

    /** Local user bubbles not yet echoed by the server (a TUI-typed turn has no local bubble and is shown). */
    final List<String> pendingEcho = new ArrayList<>();
    private final Set<String> skipUser = new HashSet<>();

    int apply(CodexService.Conv c, String method, JSONObject p) {
        if (c == null || p == null) return NONE;
        switch (method) {
            case "thread/started": {
                JSONObject t = p.optJSONObject("thread");
                if (t != null) status(c, t.optJSONObject("status"));
                return LIST;
            }
            case "thread/status/changed":
                status(c, p.optJSONObject("status"));
                return LIST;
            case "thread/name/updated":
                if (!p.isNull("name") && !p.optString("name").isEmpty()) c.title = Cards.clip(Cards.oneLine(p.optString("name")), 60);
                return LIST;
            case "turn/started": {
                JSONObject turn = p.optJSONObject("turn");
                if (turn != null) c.turnId = turn.optString("id", c.turnId);
                c.state = "running";
                c.lastError = null;
                c.activity = null;
                return LIST;
            }
            case "turn/completed": {
                JSONObject turn = p.optJSONObject("turn");
                String st = turn == null ? "completed" : turn.optString("status", "completed");
                closeOpen(c);
                c.activity = null;
                if ("failed".equals(st)) {
                    JSONObject e = turn.optJSONObject("error");
                    String m = e == null ? "Turn failed" : e.optString("message", "Turn failed");
                    c.lastError = Cards.humanError(m)[0];
                    if (!c.errorShown) c.info("error", m);
                    c.state = "error";
                } else {
                    if ("interrupted".equals(st)) interrupt(c, "interrupted", "Stopped by you (or from the Terminal).");
                    c.state = "idle";
                }
                c.errorShown = false;
                c.lastActivity = System.currentTimeMillis();
                return LIST;
            }
            case "item/started":
            case "item/completed":
                item(c, p.optJSONObject("item"), "item/completed".equals(method));
                c.lastActivity = System.currentTimeMillis();
                return CONV;
            case "item/agentMessage/delta": {
                CodexService.Item it = c.item(p.optString("itemId"), "agentMessage");
                it.text.append(p.optString("delta"));
                c.preview = Cards.clip(Cards.oneLine(it.text.toString()), 90);
                return CONV;
            }
            case "item/reasoning/summaryTextDelta":
            case "item/reasoning/textDelta":
                c.item(p.optString("itemId"), "reasoning").text.append(p.optString("delta"));
                return CONV;
            case "item/reasoning/summaryPartAdded": {
                CodexService.Item r = c.item(p.optString("itemId"), "reasoning");
                if (r.text.length() > 0) r.text.append("\n\n");
                return CONV;
            }
            case "item/commandExecution/outputDelta":
            case "item/fileChange/outputDelta": {
                CodexService.Item it = c.item(p.optString("itemId"), method.contains("command") ? "commandExecution" : "fileChange");
                it.text.append(p.optString("delta"));
                if (it.text.length() > 24000) it.text.delete(0, it.text.length() - 20000);
                return CONV;
            }
            case "item/commandExecution/terminalInteraction": {
                CodexService.Item it = c.item(p.optString("itemId"), "commandExecution");
                String in = p.optString("stdin");
                if (!in.isEmpty()) it.text.append("\n⌨ ").append(in);
                return CONV;
            }
            case "item/mcpToolCall/progress": {
                CodexService.Item it = c.item(p.optString("itemId"), "mcpToolCall");
                String m = p.optString("message");
                if (!m.isEmpty()) it.text.append(m).append('\n');
                return CONV;
            }
            case "item/plan/delta":
                c.item(p.optString("itemId"), "plan").text.append(p.optString("delta"));
                return CONV;
            case "turn/plan/updated": {   // {turnId, explanation, plan: [{step, status: pending|inProgress|completed}]}
                String tid = p.optString("turnId", c.turnId == null ? "t" : c.turnId);
                CodexService.Item it = c.item("plan-" + tid, "plan");
                it.text.setLength(0);
                it.text.append(Cards.planText(p.optJSONArray("plan"), p.isNull("explanation") ? null : p.optString("explanation", null)));
                it.done = true;
                return CONV;
            }
            case "thread/tokenUsage/updated": {
                JSONObject u = p.optJSONObject("tokenUsage");
                if (u == null) return NONE;
                JSONObject total = u.optJSONObject("total"), last = u.optJSONObject("last");
                if (total != null) c.tokensTotal = total.optLong("totalTokens", c.tokensTotal);
                if (u.has("modelContextWindow") && !u.isNull("modelContextWindow")) c.contextWindow = u.optLong("modelContextWindow", c.contextWindow);
                tokens(c, p.optString("turnId", c.turnId == null ? "t" : c.turnId), total, last, "totalTokens", "inputTokens", "outputTokens", "cachedInputTokens", "reasoningOutputTokens");
                return CONV;
            }
            case "thread/compacted":
                c.info("info", "Conversation compacted.");
                return CONV;
            case "model/rerouted":
                c.info("info", "Model rerouted to " + p.optString("toModel", p.optString("model", "?")));
                return CONV;
            case "error": {
                JSONObject e = p.optJSONObject("error");
                String m = e != null ? e.optString("message", "Error") : p.optString("message", "Error");
                if (p.optBoolean("willRetry")) { c.activity = "retrying: " + Cards.clip(Cards.oneLine(m), 40); return CONV; }
                c.lastError = Cards.humanError(m)[0];
                c.errorShown = true;
                c.info("error", m);
                return CONV;
            }
            default:
                return NONE;
        }
    }

    private void status(CodexService.Conv c, JSONObject st) {
        if (st == null) return;
        String type = st.optString("type");
        if ("active".equals(type)) {
            JSONArray flags = st.optJSONArray("activeFlags");
            boolean waiting = false;
            for (int i = 0; flags != null && i < flags.length(); i++) if (flags.optString(i).startsWith("waiting")) waiting = true;
            c.state = waiting ? "approval" : "running";
        } else if ("systemError".equals(type)) {
            c.state = "error";
        } else if ("notLoaded".equals(type)) {
            c.state = "notLoaded";
        } else if ("idle".equals(type) && !"error".equals(c.state)) {
            c.state = "idle";
        }
    }

    /** Interrupt card (■). */
    static void interrupt(CodexService.Conv c, String what, String detail) {
        CodexService.Item it = c.item("int-" + System.nanoTime(), "interrupt");
        it.title = what;
        it.text.append(detail);
        it.finish();
    }

    /** One Σ token card per turn, updated in place. Keys name the fields of {total,last} (camelCase or snake_case). */
    static void tokens(CodexService.Conv c, String turn, JSONObject total, JSONObject last, String kTot, String kIn, String kOut, String kCached, String kReason) {
        if (total == null && last == null) return;
        JSONObject l = last != null ? last : total;
        if (last != null) c.contextTokens = Cards.contextUsed(last.optLong(kTot), last.optLong(kIn), last.optLong(kOut));
        CodexService.Item it = c.item("tok-" + turn, "tokens");
        long tot = c.tokensTotal > 0 ? c.tokensTotal : total == null ? l.optLong(kTot) : total.optLong(kTot);
        it.title = Cards.tokensLine(tot, l.optLong(kIn), l.optLong(kOut), c.contextWindow, c.contextTokens);
        it.text.setLength(0);
        it.text.append(String.format(java.util.Locale.US, "this turn: %,d in (%,d cached) · %,d out (%,d reasoning) · %,d total",
                l.optLong(kIn), l.optLong(kCached), l.optLong(kOut), l.optLong(kReason), l.optLong(kTot)));
        if (total != null) it.text.append(String.format(java.util.Locale.US, "\nconversation: %,d tokens", total.optLong(kTot)));
        if (c.contextWindow > 0) it.text.append(String.format(java.util.Locale.US, "\ncontext window: %,d", c.contextWindow));
        it.finish();
    }

    /** Items still running when the turn ends are closed (no spinner forever). */
    static void closeOpen(CodexService.Conv c) {
        for (CodexService.Item it : c.items) if (!it.done && !Cards.isBubble(it.type)) it.finish();
        for (CodexService.Item it : c.items) if ("agentMessage".equals(it.type)) it.done = true;
    }

    /** A ThreadItem (v2, tagged by "type") into the conversation. */
    void item(CodexService.Conv c, JSONObject j, boolean completed) {
        if (j == null) return;
        String type = j.optString("type", "unknown");
        String id = j.optString("id", "x-" + System.nanoTime());
        if ("userMessage".equals(type)) { user(c, j, id); return; }
        CodexService.Item it = c.item(id, type);
        if (completed) it.finish();
        if (j.has("durationMs") && !j.isNull("durationMs") && it.ended > 0) it.ended = it.started + j.optLong("durationMs");
        switch (type) {
            case "agentMessage":
                if (completed || it.text.length() == 0) { String t = j.optString("text"); if (!t.isEmpty() || completed) { it.text.setLength(0); it.text.append(t); } }
                if (completed) c.preview = Cards.clip(Cards.oneLine(it.text.toString()), 90);
                break;
            case "reasoning": {
                String s = joinStrings(j.optJSONArray("summary"));
                if (s.isEmpty() && completed) s = joinStrings(j.optJSONArray("content"));
                if (completed && !s.isEmpty()) { it.text.setLength(0); it.text.append(s); }
                break;
            }
            case "commandExecution": {
                it.title = command(j.opt("command"), it.title);
                it.status = j.optString("status", it.status);
                if (j.has("exitCode") && !j.isNull("exitCode")) it.exitCode = j.optInt("exitCode");
                if (j.has("aggregatedOutput") && !j.isNull("aggregatedOutput")) {
                    String o = j.optString("aggregatedOutput");
                    if (completed || o.length() >= it.text.length()) { it.text.setLength(0); it.text.append(o.length() > 20000 ? o.substring(o.length() - 20000) : o); }
                }
                if (j.has("cwd") && !j.isNull("cwd") && it.args.isEmpty()) it.args = "cwd: " + j.optString("cwd");
                break;
            }
            case "fileChange": {
                it.status = j.optString("status", it.status);
                String[] fc = Cards.fileChanges(j.opt("changes"));
                if (!fc[0].isEmpty()) it.title = fc[0];
                if (!fc[1].isEmpty()) it.args = fc[1];      // the diff (live output deltas stay in text)
                break;
            }
            case "mcpToolCall": {
                it.title = j.optString("server") + " · " + j.optString("tool");
                it.status = j.optString("status", it.status);
                it.args = argsText(j.opt("arguments"));
                if (completed || j.has("result") || j.has("error")) {
                    Object err = j.opt("error"), res = j.opt("result");
                    if (err != null && err != JSONObject.NULL) { it.status = "failed"; it.text.setLength(0); it.text.append("error: ").append(err instanceof JSONObject ? ((JSONObject) err).optString("message", err.toString()) : err.toString()); }
                    else if (res != null && res != JSONObject.NULL) { it.text.setLength(0); it.text.append(Cards.resultText(res)); }
                }
                break;
            }
            case "dynamicToolCall": {
                String ns = j.isNull("namespace") ? "" : j.optString("namespace");
                it.title = (ns.isEmpty() ? "" : ns + " · ") + j.optString("tool");
                it.status = j.optString("status", it.status);
                if (j.has("success") && !j.isNull("success") && !j.optBoolean("success")) it.status = "failed";
                it.args = argsText(j.opt("arguments"));
                if (j.has("contentItems") && !j.isNull("contentItems")) { it.text.setLength(0); it.text.append(Cards.resultText(j.opt("contentItems"))); }
                if (j.has("error") && !j.isNull("error")) { it.text.setLength(0); it.text.append("error: ").append(j.optString("error")); }
                break;
            }
            case "webSearch": {
                it.title = j.optString("query", "web search");
                JSONObject a = j.optJSONObject("action");
                if (a != null) { it.text.setLength(0); it.text.append(webAction(a)); }
                break;
            }
            case "plan":
                if (completed || it.text.length() == 0) { String t = j.optString("text"); if (!t.isEmpty()) { it.text.setLength(0); it.text.append(t); } }
                break;
            case "enteredReviewMode":
            case "exitedReviewMode":
                it.text.setLength(0);
                it.text.append(j.optString("review"));
                break;
            case "imageView":
                it.title = j.optString("path");
                break;
            case "contextCompaction":
                it.title = "Context compacted";
                break;
            default:
                if (it.title.isEmpty()) it.title = type;
                if (completed && it.text.length() == 0) it.text.append(Cards.pretty(j));
        }
    }

    private void user(CodexService.Conv c, JSONObject j, String id) {
        if (skipUser.contains(id) || c.byId.containsKey(id)) return;
        String s = joinText(j.optJSONArray("content")).trim();
        if (s.isEmpty()) return;
        if (!pendingEcho.isEmpty() && pendingEcho.get(0).equals(s)) { pendingEcho.remove(0); skipUser.add(id); return; } // shown locally already
        CodexService.Item it = c.item(id, "userMessage");
        it.text.append(s);
        it.done = true;
        if ("New chat".equals(c.title)) c.title = Cards.clip(Cards.oneLine(s), 60);
    }

    // ------------------------------------------------------------ helpers (shared with RolloutParser)

    /** command: string or argv; ["bash","-lc","x"] / "bash -lc x" -> x */
    static String command(Object cmd, String fallback) {
        if (cmd == null || cmd == JSONObject.NULL) return fallback;
        String s;
        if (cmd instanceof JSONArray) {
            JSONArray a = (JSONArray) cmd;
            if (a.length() == 3 && a.optString(1).startsWith("-") && a.optString(0).matches(".*(sh|bash|zsh)$")) return a.optString(2);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < a.length(); i++) { if (i > 0) sb.append(' '); sb.append(a.optString(i)); }
            s = sb.toString();
        } else s = cmd.toString();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(?:/bin/|/usr/bin/)?(?:ba|z)?sh -l?c (.*)$", java.util.regex.Pattern.DOTALL).matcher(s);
        if (m.find()) {
            String x = m.group(1).trim();
            if (x.length() >= 2 && (x.startsWith("'") && x.endsWith("'") || x.startsWith("\"") && x.endsWith("\""))) x = x.substring(1, x.length() - 1);
            return x;
        }
        return s;
    }

    static String argsText(Object a) {
        if (a == null || a == JSONObject.NULL) return "";
        String s = Cards.pretty(a);
        return "{}".equals(s.replaceAll("\\s", "")) ? "" : s;
    }

    static String webAction(JSONObject a) {
        String t = a.optString("type");
        switch (t) {
            case "search": {
                StringBuilder sb = new StringBuilder("search: " + a.optString("query", ""));
                JSONArray qs = a.optJSONArray("queries");
                for (int i = 0; qs != null && i < qs.length(); i++) sb.append("\n  · ").append(qs.optString(i));
                return sb.toString();
            }
            case "openPage": case "open_page": return "open: " + a.optString("url");
            case "findInPage": case "find_in_page": return "find \"" + a.optString("pattern") + "\" in " + a.optString("url");
            default: return a.toString();
        }
    }

    static String joinStrings(JSONArray a) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; a != null && i < a.length(); i++) {
            Object o = a.opt(i);
            String s = o instanceof JSONObject ? ((JSONObject) o).optString("text") : String.valueOf(o);
            if (s.isEmpty()) continue;
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(s);
        }
        return sb.toString();
    }

    static String joinText(JSONArray content) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; content != null && i < content.length(); i++) {
            JSONObject in = content.optJSONObject(i);
            if (in == null || !in.has("text")) continue;
            String ty = in.optString("type").toLowerCase();
            if (ty.contains("image") || ty.contains("audio")) continue;
            sb.append(in.optString("text"));
        }
        return sb.toString();
    }
}
