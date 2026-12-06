package dev.mobilecodex;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * "Simple" engine: every turn is its own `codex exec --json` process (the 0.4-0.7 path), so several
 * conversations run as parallel processes. Emits the same Conv/Item model as the app-server engine.
 * exec --json only reports agent messages and reasoning once they are complete, so streaming here is
 * step-level (each command / file change / message appears as it finishes).
 */
final class ExecEngine {
    private final CodexService svc;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Process> procs = new ConcurrentHashMap<>();
    private int counter, turnCounter;

    ExecEngine(CodexService s) { svc = s; }

    void stopAll() {
        for (Process p : procs.values()) p.destroy();
        procs.clear();
    }

    void newThread(CodexService.IdCallback cb) {
        CodexService.Conv c = new CodexService.Conv("exec-" + System.currentTimeMillis() + "-" + (++counter));
        c.engine = "exec";
        c.loaded = true;
        svc.convs.put(c.id, c);
        svc.changedAll();
        if (cb != null) cb.done(c.id, null);
    }

    /** Resume a past session: later turns run `codex exec resume <id>`. Earlier messages are not replayed. */
    void resume(String sessionId, CodexService.IdCallback cb) {
        CodexService.Conv c = svc.convs.get(sessionId);
        if (c == null) {
            c = new CodexService.Conv(sessionId);
            c.engine = "exec";
            c.sessionId = sessionId;
            c.loaded = true;
            for (JSONObject p : svc.past) if (sessionId.equals(p.optString("id"))) c.title = CodexService.oneLine(p.optString("preview", c.title));
            c.info("info", "Resumed session. Earlier messages aren't shown in Simple mode; Codex still remembers them.");
            svc.convs.put(sessionId, c);
        }
        svc.changedAll();
        if (cb != null) cb.done(sessionId, null);
    }

    void send(CodexService.Conv c, String text) {
        if (procs.containsKey(c.id)) { c.info("error", "Still working on the previous message."); svc.changedConv(c.id); return; }
        CodexService.Item u = c.item("u-" + System.nanoTime(), "userMessage");
        u.text.append(text);
        u.done = true;
        List<String> args = baseArgs(c);
        if (c.sessionId != null) { args.add("resume"); args.add(c.sessionId); }
        if (text.startsWith("-")) args.add("--");
        args.add(text);
        run(c, args);
    }

    void review(CodexService.Conv c, String instructions) {
        if (procs.containsKey(c.id)) return;
        c.info("info", "Starting review…");
        List<String> args = baseArgs(c);
        args.add("review");
        if (instructions == null || instructions.isEmpty()) args.add("--uncommitted"); else args.add(instructions);
        run(c, args);
    }

    private List<String> baseArgs(CodexService.Conv c) {
        List<String> a = new ArrayList<>();
        a.add("exec");
        a.add("--json");
        a.add("--skip-git-repo-check");
        a.add("-s");
        a.add("danger-full-access");
        a.add("-c");
        a.add("approval_policy=\"never\""); // exec rejects approval requests anyway; never ask
        String model = c.nextModel != null ? c.nextModel : null;
        String effort = c.nextEffort != null ? c.nextEffort : null;
        if (model != null) { a.add("-m"); a.add(model); }
        if (effort != null) { a.add("-c"); a.add("model_reasoning_effort=\"" + effort + "\""); }
        return a;
    }

    void interrupt(CodexService.Conv c) {
        Process p = procs.get(c.id);
        if (p != null) p.destroy();
    }

    void close(CodexService.Conv c) {
        interrupt(c);
        svc.convs.remove(c.id);
    }

    private void run(CodexService.Conv c, List<String> args) {
        final int turn = ++turnCounter;
        c.state = "running";
        c.lastError = null;
        c.lastActivity = System.currentTimeMillis();
        if (c.nextModel != null) c.model = c.nextModel;
        if (c.nextEffort != null) c.effort = c.nextEffort;
        svc.refreshForeground();
        svc.changedConv(c.id);
        svc.changedAll();
        new Thread(() -> {
            int code = -1;
            StringBuilder tail = new StringBuilder();
            try {
                Profile who = c.profileN == 0 ? null : Profile.find(svc, c.profileN);
                String rep = Profile.repair(svc, who, false);
                if (rep != null) main.post(() -> { c.info("error", rep); svc.changedConv(c.id); });
                Process p = Linux.codexProcess(svc, who, args.toArray(new String[0])).start(); // as the conversation's account
                procs.put(c.id, p);
                p.getOutputStream().close();
                try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = in.readLine()) != null) {
                        String t = line.trim();
                        if (!t.startsWith("{")) {
                            tail.append(Linux.stripAnsi(line)).append('\n');
                            if (tail.length() > 2000) tail.delete(0, tail.length() - 1500);
                            continue;
                        }
                        try {
                            JSONObject ev = new JSONObject(t);
                            main.post(() -> handle(c, turn, ev));
                        } catch (Exception ignored) {}
                    }
                }
                code = p.waitFor();
            } catch (Exception e) {
                tail.append(e.getMessage());
            }
            final int exit = code;
            main.post(() -> {
                procs.remove(c.id);
                if ("running".equals(c.state)) {
                    if (exit == 0) c.state = "idle";
                    else {
                        c.state = exit == 143 || exit == 137 || exit == -1 ? "idle" : "error";
                        if ("error".equals(c.state)) {
                            String last = lastLine(tail.toString());
                            c.lastError = last.isEmpty() ? "exit " + exit : last;
                            c.info("error", c.lastError);
                        } else {
                            c.info("info", "Stopped.");
                        }
                    }
                }
                c.lastActivity = System.currentTimeMillis();
                svc.refreshForeground();
                svc.changedConv(c.id);
                svc.changedAll();
            });
        }, "exec-turn").start();
    }

    private static String lastLine(String s) {
        String[] lines = s.trim().split("\n");
        return lines.length == 0 ? "" : lines[lines.length - 1].trim();
    }

    /** Maps exec JSONL events (exec_events.rs) onto the shared model. Main thread. */
    private void handle(CodexService.Conv c, int turn, JSONObject ev) {
        String type = ev.optString("type");
        switch (type) {
            case "thread.started":
                if (c.sessionId == null) c.sessionId = ev.optString("thread_id", null);
                Prefs.rememberSessionEngine(svc, c.sessionId, "exec");
                break;
            case "turn.completed": {
                JSONObject u = ev.optJSONObject("usage");
                if (u != null) c.tokensTotal += u.optLong("input_tokens") + u.optLong("output_tokens");
                c.state = "idle";
                break;
            }
            case "turn.failed": {
                JSONObject e = ev.optJSONObject("error");
                c.lastError = e == null ? "Turn failed" : e.optString("message", "Turn failed");
                c.info("error", c.lastError);
                c.state = "error";
                break;
            }
            case "error":
                if (!expectedNoise(ev.optString("message"))) c.info("error", ev.optString("message", "Error"));
                break;
            case "item.started":
            case "item.updated":
            case "item.completed":
                applyItem(c, turn, ev.optJSONObject("item"), "item.completed".equals(type));
                break;
            default:
                return;
        }
        c.lastActivity = System.currentTimeMillis();
        svc.refreshForeground();
        svc.changedConv(c.id);
        if (type.startsWith("turn.") || type.equals("thread.started")) svc.changedAll();
    }

    private void applyItem(CodexService.Conv c, int turn, JSONObject j, boolean done) {
        if (j == null) return;
        String t = j.optString("type");
        String id = "t" + turn + "-" + j.optString("id", String.valueOf(System.nanoTime()));
        CodexService.Item it;
        switch (t) {
            case "agent_message":
                it = c.item(id, "agentMessage");
                it.text.setLength(0);
                it.text.append(j.optString("text"));
                break;
            case "reasoning":
                it = c.item(id, "reasoning");
                it.text.setLength(0);
                it.text.append(j.optString("text"));
                break;
            case "command_execution": {
                it = c.item(id, "commandExecution");
                it.title = j.optString("command");
                it.status = j.optString("status");
                if (j.has("exit_code") && !j.isNull("exit_code")) it.exitCode = j.optInt("exit_code");
                String o = j.optString("aggregated_output");
                it.text.setLength(0);
                it.text.append(o.length() > 16000 ? o.substring(o.length() - 16000) : o);
                break;
            }
            case "file_change": {
                it = c.item(id, "fileChange");
                it.status = j.optString("status");
                JSONArray ch = j.optJSONArray("changes");
                StringBuilder sb = new StringBuilder();
                for (int i = 0; ch != null && i < ch.length(); i++) {
                    JSONObject f = ch.optJSONObject(i);
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(Cards.verb(f.optString("kind"))).append(' ').append(f.optString("path"));
                }
                it.title = sb.toString();
                break;
            }
            case "mcp_tool_call":
                it = c.item(id, "mcpToolCall");
                it.title = j.optString("server") + " · " + j.optString("tool");
                it.status = j.optString("status");
                it.args = LiveMapper.argsText(j.opt("arguments"));
                if (done) {
                    it.text.setLength(0);
                    Object e = j.opt("error"), r = j.opt("result");
                    it.text.append(e != null && e != JSONObject.NULL ? "error: " + e : r == null || r == JSONObject.NULL ? "" : r.toString());
                    if (it.text.length() > 4000) it.text.setLength(4000);
                }
                break;
            case "web_search":
                it = c.item(id, "webSearch");
                it.title = j.optString("query", "web search");
                break;
            case "todo_list": {
                it = c.item(id, "plan");
                JSONArray items = j.optJSONArray("items");
                it.text.setLength(0);
                for (int i = 0; items != null && i < items.length(); i++) {
                    JSONObject o = items.optJSONObject(i);
                    it.text.append(o.optBoolean("completed") ? "☑ " : "☐ ").append(o.optString("text")).append('\n');
                }
                break;
            }
            case "error":
                if (expectedNoise(j.optString("message"))) return;
                it = c.item(id, "error");
                it.text.setLength(0);
                it.text.append(j.optString("message"));
                break;
            default:
                it = c.item(id, t);
                if (it.title.isEmpty()) it.title = t;
        }
        if (done) it.finish(); else it.done = false;
        if ("userMessage".equals(it.type) || "agentMessage".equals(it.type)) it.done = true;
    }

    /** Warnings that are expected from our config (code_mode_host = false) and only confuse the chat. */
    static boolean expectedNoise(String m) {
        return m != null && m.contains("Code Mode is unavailable");
    }

    /** Past sessions from the rollout files Codex writes under $CODEX_HOME/sessions. */
    void refreshPast() {
        new Thread(() -> {
            // the account shown (its own CODEX_HOME via the per-user shell)
            String out = capture("d=\"${CODEX_HOME:-$HOME/.codex}/sessions\"; [ -d \"$d\" ] && find \"$d\" -name 'rollout-*.jsonl' 2>/dev/null | sed 's|.*/||' | sort -r | head -30");
            List<JSONObject> list = new ArrayList<>();
            for (String path : out.split("\n")) {
                path = path.trim();
                if (!path.endsWith(".jsonl")) continue;
                String name = path.substring(path.lastIndexOf('/') + 1, path.length() - 6); // rollout-YYYY-MM-DDThh-mm-ss-<uuid>
                if (name.length() < 36 + 8) continue;
                String uuid = name.substring(name.length() - 36);
                String stamp = name.substring(8, Math.max(8, name.length() - 37)).replace('T', ' ');
                if (stamp.length() >= 16) stamp = stamp.substring(0, 10) + " " + stamp.substring(11, 16).replace('-', ':');
                try {
                    list.add(new JSONObject().put("id", uuid).put("preview", "Session " + stamp).put("updatedAt", 0));
                } catch (Exception ignored) {}
            }
            main.post(() -> {
                svc.past.clear();
                svc.past.addAll(list);
                svc.changedAll();
            });
        }, "exec-past").start();
    }

    private String capture(String script) {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = Linux.userShell(svc, script).start();
            p.getOutputStream().close();
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0 && sb.length() < 30000) sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
            }
            p.waitFor();
        } catch (Exception ignored) {}
        return sb.toString();
    }
}
