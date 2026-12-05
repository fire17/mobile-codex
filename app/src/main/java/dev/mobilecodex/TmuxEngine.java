package dev.mobilecodex;

import android.os.Handler;
import android.os.Looper;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * "Simple" engine (default): the real interactive Codex TUI running in tmux in the background.
 * Each conversation is a tmux session `mc-<id>` on one socket. The tmux server runs in the
 * foreground (`-D`) inside a long-lived proot process held by CodexService, so proot's
 * --kill-on-exit never takes it down when a short-lived client proot exits.
 */
final class TmuxEngine {
    static final String SOCK = "/tmp/mc-tmux.sock";
    static final String CONF = "/etc/mc-tmux.conf";
    static final String TMUX = "tmux -S " + SOCK;

    private final CodexService svc;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile Process holder;
    private volatile boolean installing, polling;
    String setupError;

    TmuxEngine(CodexService s) { svc = s; }

    // ------------------------------------------------------------ server

    /** Installs tmux if needed and starts the held server. Runs {@code then} on main when ready. */
    void ensure(Runnable then) {
        new Thread(() -> {
            String err = null;
            try {
                if (!new java.io.File(Linux.rootfs(svc), "usr/bin/tmux").exists()) {
                    installing = true;
                    main.post(svc::changedAll);
                    String out = capture("apk add --no-cache tmux 2>&1 | tail -3");
                    installing = false;
                    if (!new java.io.File(Linux.rootfs(svc), "usr/bin/tmux").exists()) err = "Couldn't install tmux: " + out.trim();
                }
                if (err == null) {
                    Linux.writeRootFile(svc, "etc/mc-tmux.conf",
                            "set -g exit-empty off\nset -g status off\nset -g history-limit 20000\n"
                                    + "set -g default-terminal xterm-256color\nset -g mouse on\nset -g escape-time 10\n"
                                    + "set -g remain-on-exit off\nset -g window-size latest\n");
                    startHolder();
                    for (int i = 0; i < 40 && !alive(); i++) Thread.sleep(150);
                    if (!alive()) err = "tmux server didn't start";
                }
            } catch (Exception e) {
                err = e.getMessage();
            }
            final String e2 = err;
            main.post(() -> {
                setupError = e2;
                svc.changedAll();
                if (e2 == null && then != null) then.run();
                if (e2 == null) startPolling();
            });
        }, "tmux-ensure").start();
    }

    boolean installing() { return installing; }

    private synchronized void startHolder() throws Exception {
        if (holder != null && isRunning(holder)) return;
        if (alive()) return; // a server from an earlier app process is still up
        capture("rm -f " + SOCK);
        // -D: server in the foreground of this long-lived proot (never daemonized away from it)
        holder = Linux.userShell(svc, "unset NO_COLOR; exec tmux -S " + SOCK + " -f " + CONF + " -D", "TERM=xterm-256color").start();
        holder.getOutputStream().close();
        Process h = holder;
        Thread drain = new Thread(() -> {
            try (InputStream in = h.getInputStream()) { byte[] b = new byte[4096]; while (in.read(b) > 0) { } } catch (Exception ignored) {}
        });
        drain.setDaemon(true);
        drain.start();
    }

    private static boolean isRunning(Process p) {
        try { p.exitValue(); return false; } catch (IllegalThreadStateException e) { return true; }
    }

    private boolean alive() {
        return capture(TMUX + " list-sessions >/dev/null 2>&1 && echo up").contains("up");
    }

    void stop() {
        polling = false;
        // keep the tmux server alive across engine switches only while the service lives
        Process h = holder;
        if (h != null) h.destroy();
    }

    // ------------------------------------------------------------ conversations

    static String sessionName(String id) { return "mc-" + id; }

    /** Codex command line for a new/resumed session. */
    private static String codexCmd(String model, String effort, String resumeArg) {
        StringBuilder sb = new StringBuilder("unset NO_COLOR; cd " + Linux.WORK_DIR + " && exec /usr/local/bin/codex");
        if (resumeArg != null) sb.append(" resume ").append(resumeArg);
        if (model != null) sb.append(" -m ").append(Linux.quote(model));
        if (effort != null) sb.append(" -c ").append(Linux.quote("model_reasoning_effort=\"" + effort + "\""));
        sb.append(" -s danger-full-access -a never");
        return sb.toString();
    }

    void newThread(CodexService.IdCallback cb) { start(null, null, cb); }

    /** resumeArg: a session UUID, or "--last". */
    void resume(String sessionId, CodexService.IdCallback cb) { start(sessionId, sessionId == null ? "--last" : sessionId, cb); }

    private void start(String sessionId, String resumeArg, CodexService.IdCallback cb) {
        String id = Long.toString(System.currentTimeMillis(), 36);
        CodexService.Conv c = new CodexService.Conv(id);
        c.loaded = true;
        c.state = "running";
        c.sessionId = sessionId;
        if (sessionId != null) for (org.json.JSONObject p : svc.past) if (sessionId.equals(p.optString("id"))) c.title = CodexService.oneLine(p.optString("preview", c.title));
        if (resumeArg != null && sessionId == null) c.title = "Resumed (last)";
        if (sessionId == null && resumeArg == null) c.title = "Codex " + android.text.format.DateFormat.format("HH:mm", new java.util.Date());
        String model = c.nextModel, effort = c.nextEffort;
        Runnable go = () -> new Thread(() -> {
            String out = capture(TMUX + " new-session -d -s " + sessionName(id) + " -x 120 -y 40 "
                    + Linux.quote(codexCmd(model, effort, resumeArg)) + " 2>&1; echo rc=$?");
            main.post(() -> {
                if (!out.contains("rc=0")) {
                    svc.convs.remove(id);
                    if (cb != null) cb.done(null, out.replace("rc=", "exit ").trim());
                    svc.changedAll();
                    return;
                }
                poll();
                if (cb != null) cb.done(id, null);
            });
        }, "tmux-new").start();
        svc.convs.put(id, c);
        svc.changedAll();
        if (setupError != null || !polling) ensure(go); else go.run();
    }

    void close(CodexService.Conv c) {
        svc.convs.remove(c.id);
        new Thread(() -> capture(TMUX + " kill-session -t " + sessionName(c.id) + " 2>/dev/null")).start();
    }

    /** Sends literal text + Enter to the TUI (used for chips/slash from the native UI). */
    void sendKeys(CodexService.Conv c, String text, boolean enter) {
        new Thread(() -> capture(TMUX + " send-keys -t " + sessionName(c.id) + " -l " + Linux.quote(text)
                + (enter ? " && " + TMUX + " send-keys -t " + sessionName(c.id) + " Enter" : ""))).start();
    }

    void interrupt(CodexService.Conv c) {
        new Thread(() -> capture(TMUX + " send-keys -t " + sessionName(c.id) + " Escape")).start();
    }

    /** Command for the attached terminal (TerminalSession) that shows this conversation live. */
    static String attachScript(String id) {
        return "exec " + TMUX + " attach -t " + sessionName(id);
    }

    // ------------------------------------------------------------ status polling

    private void startPolling() {
        if (polling) return;
        polling = true;
        main.post(new Runnable() {
            @Override public void run() {
                if (!polling) return;
                poll();
                main.postDelayed(this, CodexService.listeners.isEmpty() ? 20000 : 3000);
            }
        });
    }

    /** tmux ls + capture-pane tail -> state ("Working (… esc to interrupt)" = running), preview, title. */
    void poll() {
        new Thread(() -> {
            String ls = capture(TMUX + " list-sessions -F '#{session_name}|#{session_activity}|#{pane_dead}' 2>/dev/null");
            Map<String, String[]> found = new HashMap<>();
            for (String line : ls.split("\n")) {
                String[] f = line.trim().split("\\|");
                if (f.length < 3 || !f[0].startsWith("mc-")) continue;
                String id = f[0].substring(3);
                String pane = capture(TMUX + " capture-pane -p -t " + f[0] + " -S -40 2>/dev/null");
                found.put(id, new String[]{f[1], f[2], pane});
            }
            main.post(() -> {
                boolean changed = false;
                for (Map.Entry<String, String[]> e : found.entrySet()) {
                    CodexService.Conv c = svc.convs.get(e.getKey());
                    if (c == null) { // session from an earlier app process: adopt it
                        c = new CodexService.Conv(e.getKey());
                        c.loaded = true;
                        c.title = "Codex session";
                        svc.convs.put(c.id, c);
                        changed = true;
                    }
                    String pane = Linux.stripAnsi(e.getValue()[2]);
                    String st = "1".equals(e.getValue()[1]) ? "error"
                            : pane.contains("esc to interrupt") || pane.contains("Working (") ? "running" : "idle";
                    long act = 0;
                    try { act = Long.parseLong(e.getValue()[0].trim()) * 1000; } catch (Exception ignored) {}
                    String preview = lastLines(pane, 3);
                    if (!st.equals(c.state) || !preview.equals(c.preview) || (act > 0 && act != c.lastActivity)) changed = true;
                    c.state = st;
                    c.preview = preview;
                    if (act > 0) c.lastActivity = act;
                    if (("Codex session".equals(c.title) || c.title.startsWith("Codex ")) ) {
                        String first = firstPrompt(pane);
                        if (first != null) c.title = CodexService.oneLine(first);
                    }
                }
                // sessions that ended (Codex exited) disappear from tmux; skip ones still being created
                List<String> gone = new ArrayList<>();
                long now = System.currentTimeMillis();
                for (CodexService.Conv c : svc.convs.values())
                    if (!found.containsKey(c.id) && now - c.created > 15000) gone.add(c.id);
                for (String g : gone) { svc.convs.remove(g); changed = true; }
                if (changed) { svc.refreshForeground(); svc.changedAll(); }
            });
        }, "tmux-poll").start();
    }

    private static String lastLines(String pane, int n) {
        List<String> keep = new ArrayList<>();
        String[] lines = pane.split("\n");
        for (int i = lines.length - 1; i >= 0 && keep.size() < n; i--) {
            String l = lines[i].trim();
            if (l.isEmpty() || l.matches("[─━═\\-_\\s╭╮╰╯│]+")) continue;
            keep.add(0, l.length() > 80 ? l.substring(0, 80) + "…" : l);
        }
        return String.join("\n", keep);
    }

    /** The TUI echoes user prompts as lines starting with "› " (or "> "). */
    private static String firstPrompt(String pane) {
        for (String l : pane.split("\n")) {
            String t = l.trim();
            if ((t.startsWith("› ") || t.startsWith("▌ ")) && t.length() > 3) return t.substring(2).trim();
        }
        return null;
    }

    // ------------------------------------------------------------ helpers

    String capture(String script) {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = Linux.userShell(svc, script, "TERM=xterm-256color").start();
            p.getOutputStream().close();
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0 && sb.length() < 60000) sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
            }
            p.waitFor();
        } catch (Exception e) {
            sb.append(e.getMessage());
        }
        return sb.toString();
    }
}
