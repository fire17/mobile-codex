package dev.mobilecodex;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * "Simple" engine (default): the real interactive Codex TUI runs in tmux in the background and the
 * app drives it. Input goes in with tmux (bracketed paste + Enter); output comes from tailing the
 * Codex rollout JSONL that the TUI writes for the session ($CODEX_HOME/sessions/YYYY/MM/DD/rollout-*.jsonl).
 * The user never has to see the terminal (it remains as a hidden debug screen).
 */
final class TmuxEngine {
    static final String CONF = "/etc/mc-tmux.conf";
    private static final int MAX_RESTARTS = 3;

    /** One tmux server per account, run as that account's Linux user, on its own socket. */
    final Profile prof;
    final int n;
    /** Full Package flavor: the complete Codex package (daemon allowed) instead of the bare binary + --no-daemon. */
    final boolean full;
    final String SOCK, TMUX;

    static String sockFor(int n, boolean full) { return "/tmp/mc-tmux-" + n + (full ? "f" : "") + ".sock"; }
    static String sockFor(int n) { return sockFor(n, false); }

    /** Where the complete package lives (bin/codex next to codex-package.json, codex-resources/, codex-path/). */
    static final String PKG_DIR = "/usr/local/lib/codex-pkg";

    private final CodexService svc;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile Process holder;
    private volatile boolean installing, polling, serverReady, ensuring;
    private final List<Runnable> afterEnsure = new ArrayList<>();
    String setupError;

    /** Per-conversation tmux/rollout state (main thread). */
    private static final class Tail {
        String rolloutPath;         // GUEST path (as the account sees it), read through proot as that user
        volatile Process tailProc;  // long-lived `tail -n +1 -F` as the account's user
        final java.util.concurrent.ConcurrentLinkedQueue<String> lines = new java.util.concurrent.ConcurrentLinkedQueue<>();
        long lastDiscovery;
        String discoveryNote = "";
        volatile long offset;       // rollout lines applied so far (a restarted tail resumes after them)
        long since;                 // claim rollouts modified after this (ms)
        boolean ready;              // TUI composer visible
        int restarts;
        String appliedModel, appliedEffort;
        final List<String> pendingSends = new ArrayList<>();
        final List<String> pendingEcho = new ArrayList<>(); // local user bubbles not yet seen in the rollout
        final Map<String, String> callItem = new HashMap<>(); // call_id -> item id
        boolean deadReported;
        long firstSendAt;           // watchdog: no rollout claimed within 20 s of the first send
        long lastSendAt;            // watchdog: pane unchanged after a send
        String paneAtSend;
        boolean diagShown;
        String lastExitText;        // restart-loop guard: identical failures in a row
        int sameExitCount;
        long stopAt;                // Stop: respawn if no turn end within 5 s
        String paneTail = "";       // last captured screen (diagnostics + prompt detection)
        String paneDeadStatus = "";
    }

    private final Map<String, Tail> tails = new java.util.concurrent.ConcurrentHashMap<>();

    TmuxEngine(CodexService s, Profile p, boolean full) {
        svc = s;
        prof = p;
        this.full = full;
        n = p == null ? 0 : p.n;
        SOCK = sockFor(n, full);
        TMUX = "tmux -S " + SOCK;
    }

    private String engineName() { return full ? "full" : "simple"; }

    /** Conversations served by this engine (its account and flavor only). */
    private boolean mine(CodexService.Conv c) { return c.profileN == n && engineName().equals(c.engine); }

    private Tail tail(String id) {
        Tail t = tails.get(id);
        if (t == null) { t = new Tail(); t.since = System.currentTimeMillis(); tails.put(id, t); }
        return t;
    }

    // ------------------------------------------------------------ server (single flight)

    boolean installing() { return Stages.tmux.state == Stages.State.RUNNING; }

    /** Installs tmux if needed and starts the held server once; queued callbacks run on main when ready. */
    void ensure(Runnable then) {
        if (serverReady && holder != null && isRunning(holder)) { if (then != null) then.run(); return; }
        if (then != null) afterEnsure.add(then);
        if (ensuring) return;
        ensuring = true;
        new Thread(() -> {
            String err = null;
            try {
                // tmux (stage 2) and the package (stage 3) are installed by Stages, never here
                if (full && !Stages.pkgInstalled(svc)) err = "Full Package isn't downloaded yet";
                if (err == null) err = Profile.repair(svc, prof, false); // account must own its CODEX_HOME
                if (err == null && !Stages.tmuxInstalled(svc)) err = "tmux isn't prepared yet";
                if (err == null) {
                    if (!alive()) {
                        startHolder();
                        for (int i = 0; i < 60 && !alive(); i++) Thread.sleep(150);
                    }
                    if (!alive()) err = "tmux server didn't start";
                    else capture(TMUX + " source-file " + CONF + " 2>/dev/null");
                }
            } catch (Exception e) {
                err = e.getMessage();
            }
            final String e2 = err;
            main.post(() -> {
                ensuring = false;
                setupError = e2;
                serverReady = e2 == null;
                List<Runnable> q = new ArrayList<>(afterEnsure);
                afterEnsure.clear();
                svc.changedAll();
                if (e2 == null) {
                    startPolling();
                    for (Runnable r : q) r.run();
                } else {
                    for (CodexService.Conv c : svc.convs.values()) if (mine(c) && "starting".equals(c.state)) {
                        c.state = "error";
                        c.info("error", e2);
                        svc.changedConv(c.id);
                    }
                }
            });
        }, "tmux-ensure").start();
    }

    private synchronized void startHolder() throws Exception {
        if (holder != null && isRunning(holder)) return;
        capture("rm -f " + SOCK); // only reached when no server answers on the socket
        // -D: server stays in the foreground of this long-lived proot, so --kill-on-exit of
        // short-lived client prootts never takes it down.
        holder = Linux.userShellAs(svc, prof, "unset NO_COLOR; exec tmux -S " + SOCK + " -f " + CONF + " -D", "TERM=xterm-256color").start();
        holder.getOutputStream().close();
        Process h = holder;
        Thread drain = new Thread(() -> {
            try (InputStream in = h.getInputStream()) { byte[] b = new byte[4096]; while (in.read(b) > 0) { } } catch (Exception ignored) {}
            serverReady = false;
        });
        drain.setDaemon(true);
        drain.start();
    }

    private static boolean isRunning(Process p) {
        try { p.exitValue(); return false; } catch (IllegalThreadStateException e) { return true; }
    }

    private boolean alive() {
        // `display -p` only answers when a server is already listening on the socket (it never starts one)
        return capture(TMUX + " display -p ok 2>/dev/null || " + TMUX + " list-sessions >/dev/null 2>&1 && echo ok").contains("ok");
    }

    void stop() {
        polling = false;
        serverReady = false;
        Process h = holder;
        if (h != null) h.destroy();
        holder = null;
        for (Tail t : tails.values()) { stopTail(t); t.tailProc = null; }
    }

    // ------------------------------------------------------------ conversations

    static String sessionName(String id) { return "mc-" + id; }

    private String codexCmd(String model, String effort, String resumeArg) {
        String bin = full ? PKG_DIR + "/bin/codex" : "/usr/local/bin/codex";
        StringBuilder sb = new StringBuilder("unset NO_COLOR; cd \"$HOME/work\" 2>/dev/null || cd /root/work; exec " + bin);
        if (resumeArg != null) sb.append(" resume ").append(Linux.quote(resumeArg));
        // Simple: the bare binary's TUI would otherwise start the shared app-server daemon, which needs the complete
        // package ("this CLI has no complete local package"). Full Package runs from the package, so the daemon is allowed.
        if (!full || Linux.strict) sb.append(" --no-daemon");
        if (model != null) sb.append(" -m ").append(Linux.quote(model));
        if (effort != null) sb.append(" -c ").append(Linux.quote("model_reasoning_effort=\"" + effort + "\""));
        sb.append(" -s danger-full-access -a never");
        return sb.toString();
    }

    void newThread(CodexService.IdCallback cb) { start(null, cb); }

    void resume(String sessionId, CodexService.IdCallback cb) { start(sessionId, cb); }

    private void start(String sessionId, CodexService.IdCallback cb) {
        String id = Long.toString(System.currentTimeMillis(), 36);
        CodexService.Conv c = new CodexService.Conv(id);
        c.profileN = n;
        c.engine = engineName();
        c.loaded = true;
        c.state = "starting";
        c.sessionId = sessionId;
        c.title = "New chat";
        Tail t = tail(id);
        if (sessionId != null) {
            for (JSONObject p : svc.past) if (sessionId.equals(p.optString("id"))) c.title = CodexService.oneLine(p.optString("preview", c.title));
            t.discoveryNote = "resume " + sessionId; // discovery by id happens on the poll thread
            c.state = "starting";
        }
        svc.convs.put(id, c);
        svc.changedAll();
        if (cb != null) cb.done(id, null); // open the native screen right away; it shows "Starting Codex…"
        ensure(() -> launch(c, sessionId, null, null));
    }

    /** (Re)starts Codex for this conversation in its tmux session. */
    private void launch(CodexService.Conv c, String resumeArg, String model, String effort) {
        Tail t = tail(c.id);
        t.ready = false;
        t.appliedModel = model;
        t.appliedEffort = effort;
        String cmd = Linux.quote(codexCmd(model, effort, resumeArg));
        String name = sessionName(c.id);
        new Thread(() -> {
            String out = capture(TMUX + " has-session -t " + name + " 2>/dev/null"
                    + " && " + TMUX + " respawn-pane -k -t " + name + " " + cmd
                    + " || " + TMUX + " new-session -d -s " + name + " -x 100 -y 40 " + cmd
                    + "; echo rc=$?");
            main.post(() -> {
                if (!out.contains("rc=0")) {
                    c.state = "error";
                    c.lastError = "Couldn't start Codex";
                    c.info("error", "Couldn't start Codex: " + out.replace("rc=", "exit ").trim());
                } else if ("starting".equals(c.state) || "error".equals(c.state)) {
                    c.state = "starting";
                }
                svc.changedConv(c.id);
                svc.changedAll();
                poll();
            });
        }, "tmux-launch").start();
    }

    void close(CodexService.Conv c) {
        svc.convs.remove(c.id);
        stopTail(tails.remove(c.id));
        new Thread(() -> capture(TMUX + " kill-session -t " + sessionName(c.id) + " 2>/dev/null")).start();
    }

    /** Sends a user message: restart with new model/effort if the chips changed, then paste + Enter. */
    void send(CodexService.Conv c, String text) {
        Tail t = tail(c.id);
        CodexService.Item u = c.item("local-u-" + System.nanoTime(), "userMessage");
        u.text.append(text);
        u.done = true;
        t.pendingEcho.add(text.trim());
        c.state = "running";
        c.lastActivity = System.currentTimeMillis();
        if (t.firstSendAt == 0) t.firstSendAt = c.lastActivity;
        t.lastSendAt = c.lastActivity;
        t.paneAtSend = t.paneTail;
        t.diagShown = false;
        if (!eq(c.nextModel, t.appliedModel) && c.nextModel != null || !eq(c.nextEffort, t.appliedEffort) && c.nextEffort != null) {
            // Codex's /model is an interactive picker; restarting with -m/-c (resume keeps the conversation) is reliable.
            c.info("info", "Switching to " + (c.nextModel != null ? c.nextModel : "default model")
                    + (c.nextEffort != null ? " · " + c.nextEffort : "") + "…");
            if (c.nextModel != null) c.model = c.nextModel;
            if (c.nextEffort != null) c.effort = c.nextEffort;
            t.pendingSends.add(text);
            launch(c, c.sessionId, c.nextModel, c.nextEffort);
        } else if (!t.ready) {
            t.pendingSends.add(text);
        } else {
            paste(c, text);
        }
        svc.refreshForeground();
        svc.changedConv(c.id);
        svc.changedAll();
    }

    /** Types a Codex slash command (e.g. "/compact") into the TUI. */
    void typeCommand(CodexService.Conv c, String cmd) {
        Tail t = tail(c.id);
        if (!t.ready) { t.pendingSends.add(cmd); return; }
        new Thread(() -> capture(TMUX + " send-keys -t " + sessionName(c.id) + " -l " + Linux.quote(cmd)
                + " && sleep 0.3 && " + TMUX + " send-keys -t " + sessionName(c.id) + " Enter")).start();
    }

    private void paste(CodexService.Conv c, String text) {
        if (text.startsWith("/") && !text.contains("\n")) { typeCommand(c, text); return; }
        String name = sessionName(c.id);
        new Thread(() -> {
            try {
                // bracketed paste keeps newlines inside the message; the text goes in on stdin (no quoting, no temp file)
                captureWithInput(TMUX + " load-buffer -b in" + c.id + " -"
                        + " && " + TMUX + " paste-buffer -p -d -b in" + c.id + " -t " + name
                        + " && sleep 0.4 && " + TMUX + " send-keys -t " + name + " Enter", text);
            } catch (Exception e) {
                main.post(() -> { c.info("error", "Couldn't send: " + e.getMessage()); svc.changedConv(c.id); });
            }
        }, "tmux-send").start();
    }

    /**
     * Stop ALWAYS works: Escape (Codex's interrupt); if no turn end shows up within 5 s, the pane is respawned
     * (resuming the session when its id is known), and the UI is set idle right away so Stop never sticks.
     */
    void interrupt(CodexService.Conv c) {
        Tail t = tail(c.id);
        boolean wasRunning = "running".equals(c.state) || "starting".equals(c.state);
        t.stopAt = wasRunning ? System.currentTimeMillis() : 0; // only a running turn needs the respawn fallback
        t.pendingSends.clear();
        new Thread(() -> capture(TMUX + " send-keys -t " + sessionName(c.id) + " Escape")).start();
        main.postDelayed(() -> {
            if (t.stopAt == 0 || !svc.convs.containsKey(c.id)) return;
            t.stopAt = 0;
            c.info("info", "Codex didn't stop; restarting it.");
            c.state = "starting";
            launch(c, c.sessionId, t.appliedModel, t.appliedEffort);
            svc.changedConv(c.id);
            svc.changedAll();
        }, 5000);
        c.state = "idle";
        svc.refreshForeground();
        svc.changedConv(c.id);
        svc.changedAll();
    }

    // ------------------------------------------------------------ polling: pane health + rollout tail

    private void startPolling() {
        if (polling) return;
        polling = true;
        main.post(new Runnable() {
            @Override public void run() {
                if (!polling) return;
                poll();
                main.postDelayed(this, CodexService.listeners.isEmpty() ? 15000 : 800);
            }
        });
    }

    private volatile boolean pollBusy;

    void poll() {
        if (pollBusy) return;
        pollBusy = true;
        new Thread(() -> {
            try {
                String ls = capture(TMUX + " list-panes -a -F '#{session_name}|#{pane_dead}|#{pane_dead_status}|#{session_created}' 2>/dev/null");
                Map<String, String[]> found = new HashMap<>();
                for (String line : ls.split("\n")) {
                    String[] f = line.trim().split("\\|", -1);
                    if (f.length < 4 || !f[0].startsWith("mc-")) continue;
                    String id = f[0].substring(3);
                    // the pane tail is needed only to see readiness or why Codex died
                    String pane = capture(TMUX + " capture-pane -p -t " + f[0] + " -S -25 2>/dev/null");
                    found.put(id, new String[]{f[1], f[2], f[3], pane});
                    CodexService.Conv cc = svc.convs.get(id);
                    Tail tt = tails.get(id);
                    if (cc != null && tt != null) {
                        tt.paneTail = Linux.stripAnsi(pane);
                        discover(cc, tt);
                        ensureTail(cc, tt);
                    }
                }
                main.post(() -> apply(found));
            } finally {
                pollBusy = false;
            }
        }, "tmux-poll").start();
    }

    private void apply(Map<String, String[]> found) {
        boolean listChanged = false;
        long now = System.currentTimeMillis();
        for (Map.Entry<String, String[]> e : found.entrySet()) {
            String id = e.getKey();
            CodexService.Conv c = svc.convs.get(id);
            if (c == null) { // tmux session from an earlier app process: adopt it
                c = new CodexService.Conv(id);
                c.profileN = n;
                c.engine = engineName();
                c.loaded = true;
                c.title = "Codex session";
                c.state = "idle";
                svc.convs.put(id, c);
                Tail t = tail(id);
                try { t.since = Long.parseLong(e.getValue()[2].trim()) * 1000; } catch (Exception ignored) {}
                t.ready = true;
                listChanged = true;
            }
            Tail t = tail(id);
            String[] v = e.getValue();
            t.paneTail = Linux.stripAnsi(v[3]);
            t.paneDeadStatus = v[1];
            if ("1".equals(v[0])) { // Codex exited: show why once, then restart it (resume keeps the conversation)
                String why = lastLines(t.paneTail, 6);
                String key = v[1] + "|" + why;
                t.sameExitCount = key.equals(t.lastExitText) ? t.sameExitCount + 1 : 1;
                t.lastExitText = key;
                if (!t.deadReported) {
                    t.deadReported = true;
                    c.info("error", "Codex exited (status " + v[1] + ")" + (why.isEmpty() ? "" : ":\n" + why));
                }
                if (t.sameExitCount >= 2) { // deterministic failure: don't loop
                    if (!"error".equals(c.state)) {
                        c.state = "error";
                        c.lastError = "Codex exits the same way every time";
                        c.info("error", "Stopped restarting: Codex failed twice the same way. Long-press the title for the terminal, "
                                + "send a message to retry, or start a new conversation with another engine (e.g. Exec).");
                        svc.refreshForeground();
                    }
                    svc.changedConv(id);
                    listChanged = true;
                    continue;
                }
                if (t.restarts < MAX_RESTARTS) {
                    t.restarts++;
                    t.deadReported = false;
                    c.info("info", "Restarting Codex…");
                    c.state = "starting";
                    launch(c, c.sessionId, t.appliedModel, t.appliedEffort);
                } else {
                    c.state = "error";
                    c.lastError = "Codex keeps exiting";
                }
                svc.changedConv(id);
                listChanged = true;
                continue;
            }
            if (autoAnswer(c, t, t.paneTail)) { svc.changedConv(id); continue; }
            if (t.stopAt != 0 && !"running".equals(c.state)) { /* turn ended or never ran */ }
            if (!t.ready) {
                String pane = t.paneTail;
                if (pane.contains("Ask Codex") || pane.contains("for shortcuts") || pane.contains("› ") || now - t.since > 45000) {
                    t.ready = true;
                    if ("starting".equals(c.state)) c.state = t.pendingSends.isEmpty() ? "idle" : "running";
                    List<String> q = new ArrayList<>(t.pendingSends);
                    t.pendingSends.clear();
                    for (String s : q) paste(c, s);
                    svc.changedConv(id);
                    listChanged = true;
                }
            }
            if (readRollout(c, t)) { svc.changedConv(id); listChanged = true; }
            if (watchdog(c, t, v, now)) { svc.changedConv(id); listChanged = true; }
        }
        // conversations whose tmux session is gone (killed outside the app)
        List<String> gone = new ArrayList<>();
        for (CodexService.Conv c : svc.convs.values()) {
            if (!mine(c)) continue;
            Tail t = tails.get(c.id);
            if (!found.containsKey(c.id) && !"starting".equals(c.state) && (t == null || now - t.since > 20000)) gone.add(c.id);
        }
        for (String g : gone) { svc.convs.remove(g); stopTail(tails.remove(g)); listChanged = true; }
        if (listChanged) { svc.refreshForeground(); svc.changedAll(); }
    }

    /**
     * Codex's first-run / interstitial screens swallow pasted text. Answer the known ones:
     * "Trust this folder?" (tui/src/onboarding/trust_directory.rs: Enter confirms the highlighted Trust choice),
     * and update/notice prompts that are dismissed with Enter.
     */
    private boolean autoAnswer(CodexService.Conv c, Tail t, String pane) {
        if (pane == null || pane.isEmpty()) return false;
        String low = pane.toLowerCase();
        String key = null;
        String what = null;
        if (low.contains("trust this folder") || low.contains("do you trust")) { key = "Enter"; what = "Trusted the work folder"; }
        else if (low.contains("update available") && low.contains("skip")) { key = "Escape"; what = "Skipped the update notice"; }
        else if (low.contains("press enter to continue")) { key = "Enter"; what = "Continued past a notice"; }
        if (key == null) return false;
        String k = key;
        new Thread(() -> capture(TMUX + " send-keys -t " + sessionName(c.id) + " " + k)).start();
        c.info("info", what + " for you.");
        return true;
    }

    /** One diagnostic bubble when a send produces nothing (no rollout within 20 s, or the screen never changed). */
    private boolean watchdog(CodexService.Conv c, Tail t, String[] v, long now) {
        if (t.diagShown || t.firstSendAt == 0) return false;
        boolean noRollout = t.rolloutPath == null && now - t.firstSendAt > 20000;
        boolean frozen = t.lastSendAt > 0 && now - t.lastSendAt > 20000 && t.paneAtSend != null && t.paneAtSend.equals(t.paneTail)
                && "running".equals(c.state);
        if (!noRollout && !frozen) return false;
        t.diagShown = true;
        String listing = capture("d=\"${CODEX_HOME:-$HOME/.codex}/sessions\"; echo \"$d\"; "
                + "find \"$d\" -name 'rollout-*.jsonl' 2>/dev/null | wc -l; ls -ld \"$d\" 2>&1 | head -1");
        String low = t.paneTail.toLowerCase();
        String suspect = low.contains("trust") ? "(a) a first-run prompt is on screen"
                : low.contains("sign in") || low.contains("login") ? "(a) Codex is asking to sign in"
                : noRollout && !t.paneTail.isEmpty() && (low.contains("working") || low.contains("esc to interrupt")) ? "(b) Codex is working but no session file was found where the app looks"
                : noRollout ? "(b) no session file appeared (Codex may not have received the message)"
                : "(c) the message did not reach Codex's input (paste/Enter)";
        StringBuilder sb = new StringBuilder("Diagnostics — likely " + suspect + "\n");
        sb.append("tmux: ").append(SOCK).append(" · session ").append(sessionName(c.id))
                .append(" · pane dead=").append(v[0]).append(" status=").append(v[1].isEmpty() ? "-" : v[1]).append('\n');
        sb.append("rollouts (as ").append(prof == null ? "root" : prof.user()).append("): ").append(listing.trim().replace('\n', ' ')).append('\n');
        sb.append("ls -t sessions (as ").append(prof == null ? "root" : prof.user()).append("):\n").append(sessionsListing()).append('\n');
        sb.append("claimed: ").append(t.rolloutPath == null ? "none" : t.rolloutPath.substring(t.rolloutPath.lastIndexOf('/') + 1))
                .append(" (").append(t.discoveryNote).append(")").append('\n');
        sb.append("screen:\n").append(lastLines(t.paneTail, 15));
        c.info("error", sb.toString());
        return true;
    }

    // ------------------------------------------------------------ rollout files

    /** The account's CODEX_HOME/sessions as a guest path (read through proot, never with host file IO). */
    private String guestSessions() { return (prof == null ? "/root/.codex" : prof.codexHome()) + "/sessions"; }

    /**
     * Rollout files of this account as "mtimeSeconds path" rows, newest first (guest paths), listed by the
     * account's own user through proot in ONE command. Shared with CI: scripts/repro-userland.sh runs the
     * same pipeline as codex1 (keep {@link #DISCOVER} and the CI copy identical).
     */
    static final String DISCOVER = "find \"$1\" -name \"rollout-*$2*.jsonl\" -exec stat -c '%Y %n' {} + 2>/dev/null | sort -rn | head -40";

    private List<String[]> listGuestRollouts(String nameFilter) {
        String out = capture("set -- " + Linux.quote(guestSessions()) + " " + Linux.quote(nameFilter == null ? "" : nameFilter) + "; " + DISCOVER);
        List<String[]> l = new ArrayList<>();
        for (String x : out.split("\n")) {
            x = x.trim();
            int sp = x.indexOf(' ');
            if (sp > 0 && x.endsWith(".jsonl")) l.add(new String[]{x.substring(0, sp), x.substring(sp + 1)});
        }
        return l;
    }

    /** Last lines of `ls -t` of the account's sessions tree (for the stall bubble). */
    String sessionsListing() {
        return capture("ls -t " + guestSessions() + "/*/*/*/ 2>&1 | head -8; ls -ld " + guestSessions() + " 2>&1").trim();
    }

    /** The TUI's own session id from the screen ("session: <uuid>" / "Session ID: <uuid>"), if it shows one. */
    private static String sessionIdFromPane(String pane) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?i)session(?: id)?:?\\s+([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})").matcher(pane);
        return m.find() ? m.group(1) : null;
    }

    /**
     * Picks this conversation's rollout deterministically: by session id (resume, or printed by the TUI);
     * otherwise the newest unclaimed rollout created after this conversation started, confirmed by reading its
     * session_meta cwd/timestamp through proot. Runs on the poll thread (it executes proot commands).
     */
    private void discover(CodexService.Conv c, Tail t) {
        if (t.rolloutPath != null) return;
        long now = System.currentTimeMillis();
        if (now - t.lastDiscovery < 2000) return;
        t.lastDiscovery = now;
        String sid = c.sessionId != null ? c.sessionId : sessionIdFromPane(t.paneTail);
        if (sid != null) {
            List<String[]> byId = listGuestRollouts(sid);
            if (!byId.isEmpty()) { t.rolloutPath = byId.get(0)[1]; t.discoveryNote = "by session id"; return; }
            if (c.sessionId != null) { t.discoveryNote = "session " + sid + " has no file yet"; return; } // resume: wait for it
        }
        Set<String> claimed = new HashSet<>();
        for (Tail o : tails.values()) if (o != t && o.rolloutPath != null) claimed.add(o.rolloutPath);
        long sinceSec = (t.since - 5000) / 1000;
        List<String[]> all = listGuestRollouts(null);
        for (String[] f : all) {
            long mt;
            try { mt = Long.parseLong(f[0]); } catch (Exception e) { continue; }
            if (mt < sinceSec) break; // newest first: everything below is older than this conversation
            if (claimed.contains(f[1])) continue;
            t.rolloutPath = f[1];
            t.discoveryNote = "newest unclaimed after start";
            return;
        }
        t.discoveryNote = "no new rollout yet (" + all.size() + " files as " + (prof == null ? "root" : prof.user()) + ")";
    }

    /** Starts (once) a long-lived `tail -F` of the claimed rollout as the account's user; lines are queued. */
    private void ensureTail(CodexService.Conv c, Tail t) {
        if (t.rolloutPath == null) return;
        Process p = t.tailProc;
        if (p != null) { try { p.exitValue(); } catch (IllegalThreadStateException alive) { return; } }
        String name = t.rolloutPath.substring(t.rolloutPath.lastIndexOf('/') + 1);
        String uuid = name.length() > 42 ? name.substring(name.length() - 42, name.length() - 6) : null;
        if (uuid != null && c.sessionId == null) { c.sessionId = uuid; Prefs.rememberSessionEngine(svc, uuid, c.engine); }
        try {
            // resume from where we were: skip the lines already applied
            t.lines.clear(); // unapplied lines are re-read from t.offset
            long skip = t.offset;
            Process tp = Linux.userShellAs(svc, prof, "exec tail -n +" + (skip + 1) + " -F " + Linux.quote(t.rolloutPath) + " 2>/dev/null").start();
            tp.getOutputStream().close();
            t.tailProc = tp;
            Thread r = new Thread(() -> {
                try (java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(tp.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = in.readLine()) != null && t.tailProc == tp) t.lines.add(line);
                } catch (Exception ignored) {}
            }, "rollout-tail");
            r.setDaemon(true);
            r.start();
        } catch (Exception ignored) {}
    }

    /** Applies queued rollout lines (main thread). t.offset counts applied lines. */
    private boolean readRollout(CodexService.Conv c, Tail t) {
        boolean changed = false;
        String line;
        while ((line = t.lines.poll()) != null) {
            t.offset++;
            line = line.trim();
            if (!line.startsWith("{")) continue;
            try { if (applyLine(c, t, new JSONObject(line))) changed = true; } catch (Exception ignored) {}
        }
        if (changed) c.lastActivity = System.currentTimeMillis();
        return changed;
    }

    private void stopTail(Tail t) {
        Process p = t == null ? null : t.tailProc;
        if (p != null) p.destroy();
    }

    /** Maps one rollout line ({timestamp, type, payload}) onto the shared conversation model. */
    private boolean applyLine(CodexService.Conv c, Tail t, JSONObject line) {
        String type = line.optString("type");
        JSONObject p = line.optJSONObject("payload");
        if (p == null) return false;
        switch (type) {
            case "session_meta": {
                JSONObject meta = p.optJSONObject("meta") != null ? p.optJSONObject("meta") : p;
                String sid = meta.optString("id", null);
                if (sid != null && !sid.isEmpty()) { c.sessionId = sid; Prefs.rememberSessionEngine(svc, sid, c.engine); }
                return false;
            }
            case "turn_context": {
                String m = p.optString("model", null);
                if (m != null && !m.isEmpty()) c.model = m;
                String eff = p.optString("effort", null);
                if (eff != null && !eff.isEmpty() && !"null".equals(eff)) c.effort = eff;
                return true;
            }
            case "compacted":
                c.info("info", "Conversation compacted.");
                return true;
            case "event_msg":
                return applyEvent(c, t, p);
            case "response_item":
                return applyResponseItem(c, t, p);
            default:
                return false;
        }
    }

    private boolean applyEvent(CodexService.Conv c, Tail t, JSONObject p) {
        String et = p.optString("type");
        switch (et) {
            case "task_started":
            case "turn_started":
                c.state = "running";
                if (!p.isNull("model_context_window")) c.contextWindow = p.optLong("model_context_window", c.contextWindow);
                return true;
            case "task_complete":
            case "turn_complete":
                c.state = "idle";
                t.stopAt = 0;
                return true;
            case "turn_aborted":
                c.state = "idle";
                t.stopAt = 0;
                c.info("info", "Stopped.");
                return true;
            case "user_message": {
                String msg = p.optString("message").trim();
                if (!t.pendingEcho.isEmpty() && t.pendingEcho.get(0).equals(msg)) { t.pendingEcho.remove(0); return false; }
                if (msg.isEmpty()) return false;
                CodexService.Item it = c.item("r-u-" + t.offset + "-" + c.items.size(), "userMessage");
                it.text.append(msg);
                it.done = true;
                if ("New chat".equals(c.title)) c.title = CodexService.oneLine(msg);
                return true;
            }
            case "agent_message": {
                CodexService.Item it = c.item("r-a-" + t.offset + "-" + c.items.size(), "agentMessage");
                it.text.append(p.optString("message"));
                it.done = true;
                c.preview = CodexService.oneLine(p.optString("message"));
                return true;
            }
            case "agent_reasoning": {
                CodexService.Item it = c.item("r-r-" + t.offset + "-" + c.items.size(), "reasoning");
                it.text.append(p.optString("text"));
                it.done = true;
                return true;
            }
            case "token_count": {
                JSONObject info = p.optJSONObject("info");
                if (info != null) {
                    JSONObject tot = info.optJSONObject("total_token_usage");
                    if (tot != null) c.tokensTotal = tot.optLong("total_tokens", c.tokensTotal);
                    if (!info.isNull("model_context_window")) c.contextWindow = info.optLong("model_context_window", c.contextWindow);
                }
                return true;
            }
            case "patch_apply_end": {
                String callId = p.optString("call_id");
                String itemId = t.callItem.get(callId);
                CodexService.Item it = c.item(itemId != null ? itemId : "r-p-" + callId, "fileChange");
                it.status = p.optBoolean("success", true) ? "completed" : "failed";
                it.done = true;
                return true;
            }
            case "entered_review_mode":
            case "exited_review_mode": {
                CodexService.Item it = c.item("r-" + et + "-" + c.items.size(), et.startsWith("entered") ? "enteredReviewMode" : "exitedReviewMode");
                Object rv = p.opt("review_output");
                it.text.append(rv == null || rv == JSONObject.NULL ? "" : rv.toString());
                it.done = true;
                return true;
            }
            case "context_compacted":
                c.info("info", "Conversation compacted.");
                return true;
            case "item_completed": {
                JSONObject item = p.optJSONObject("item");
                if (item != null && "Plan".equalsIgnoreCase(item.optString("type"))) {
                    CodexService.Item it = c.item("r-plan-" + c.items.size(), "plan");
                    it.text.append(item.optString("text"));
                    it.done = true;
                    return true;
                }
                return false;
            }
            default:
                return false;
        }
    }

    private boolean applyResponseItem(CodexService.Conv c, Tail t, JSONObject p) {
        String rt = p.optString("type");
        switch (rt) {
            case "function_call":
            case "local_shell_call": {
                String callId = p.optString("call_id", p.optString("id"));
                String cmd = commandText(p);
                CodexService.Item it = c.item("r-c-" + callId, "commandExecution");
                it.title = cmd;
                it.status = "inProgress";
                t.callItem.put(callId, it.id);
                return true;
            }
            case "custom_tool_call": {
                String callId = p.optString("call_id");
                String name = p.optString("name");
                String input = p.optString("input");
                if ("apply_patch".equals(name)) {
                    CodexService.Item it = c.item("r-c-" + callId, "fileChange");
                    StringBuilder files = new StringBuilder();
                    int add = 0, del = 0;
                    for (String l : input.split("\n")) {
                        if (l.startsWith("*** Add File: ") || l.startsWith("*** Update File: ") || l.startsWith("*** Delete File: ")) {
                            if (files.length() > 0) files.append('\n');
                            files.append(l.substring(4).replace(" File:", ""));
                        } else if (l.startsWith("+")) add++;
                        else if (l.startsWith("-")) del++;
                    }
                    it.title = files + "  +" + add + " −" + del;
                    it.text.setLength(0);
                    it.text.append(input.length() > 6000 ? input.substring(0, 6000) + "\n…" : input);
                    t.callItem.put(callId, it.id);
                } else {
                    CodexService.Item it = c.item("r-c-" + callId, "dynamicToolCall");
                    it.title = name;
                    t.callItem.put(callId, it.id);
                }
                return true;
            }
            case "function_call_output":
            case "custom_tool_call_output": {
                String callId = p.optString("call_id");
                String itemId = t.callItem.get(callId);
                if (itemId == null) return false;
                CodexService.Item it = c.item(itemId, null);
                String out = outputText(p.opt("output"));
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:Exit code|exit_code\"?)\\D{0,3}(-?\\d+)").matcher(out);
                if (m.find()) { try { it.exitCode = Integer.parseInt(m.group(1)); } catch (Exception ignored) {} }
                if ("commandExecution".equals(it.type) || "dynamicToolCall".equals(it.type)) {
                    it.text.setLength(0);
                    it.text.append(out.length() > 16000 ? out.substring(out.length() - 16000) : out);
                }
                it.status = "completed";
                it.done = true;
                return true;
            }
            case "web_search_call": {
                JSONObject action = p.optJSONObject("action");
                CodexService.Item it = c.item("r-w-" + p.optString("id", String.valueOf(c.items.size())), "webSearch");
                it.title = action == null ? "web search" : action.optString("query", action.optString("url", "web search"));
                it.done = true;
                return true;
            }
            default:
                return false; // messages and reasoning come from event_msg (legacy rollouts carry both)
        }
    }

    private static String commandText(JSONObject p) {
        JSONObject action = p.optJSONObject("action");
        JSONArray cmd = action != null ? action.optJSONArray("command") : null;
        if (cmd == null) {
            try {
                JSONObject args = new JSONObject(p.optString("arguments", "{}"));
                cmd = args.optJSONArray("command");
                if (cmd == null && args.has("cmd")) return args.optString("cmd");
                if (cmd == null) return p.optString("name") + " " + args;
            } catch (Exception e) {
                return p.optString("name") + " " + p.optString("arguments");
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cmd.length(); i++) { if (i > 0) sb.append(' '); sb.append(cmd.optString(i)); }
        String s = sb.toString();
        // ["bash","-lc","real command"] -> real command
        if (cmd.length() == 3 && cmd.optString(1).startsWith("-") && cmd.optString(0).matches(".*(sh|bash|zsh)$")) s = cmd.optString(2);
        return s;
    }

    private static String outputText(Object o) {
        if (o == null || o == JSONObject.NULL) return "";
        if (o instanceof JSONObject) {
            JSONObject j = (JSONObject) o;
            if (j.has("content")) return outputText(j.opt("content"));
            if (j.has("output")) return outputText(j.opt("output"));
            return j.toString();
        }
        if (o instanceof JSONArray) {
            JSONArray a = (JSONArray) o;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < a.length(); i++) {
                JSONObject part = a.optJSONObject(i);
                if (part != null) sb.append(part.optString("text"));
            }
            return sb.toString();
        }
        String s = o.toString();
        if (s.startsWith("{")) { try { return outputText(new JSONObject(s)); } catch (Exception ignored) {} }
        return s;
    }

    // ------------------------------------------------------------ helpers

    String attachScript(String id) { return "exec " + TMUX + " attach -t " + sessionName(id); }

    private static boolean eq(String a, String b) { return a == null ? b == null : a.equals(b); }

    private static String lastLines(String pane, int n) {
        List<String> keep = new ArrayList<>();
        String[] lines = pane.split("\n");
        for (int i = lines.length - 1; i >= 0 && keep.size() < n; i--) {
            String l = lines[i].trim();
            if (l.isEmpty() || l.startsWith("Pane is dead")) continue;
            keep.add(0, l.length() > 120 ? l.substring(0, 120) + "…" : l);
        }
        return String.join("\n", keep);
    }

    String capture(String script) { return run(Linux.userShellAs(svc, prof, script, "TERM=xterm-256color"), null); }

    private String captureRoot(String script) { return run(Linux.sh(svc, script), null); }

    /** Runs as this account's user, feeding {@code stdin} (e.g. a message for tmux load-buffer -). */
    private String captureWithInput(String script, String stdin) {
        return run(Linux.userShellAs(svc, prof, script, "TERM=xterm-256color"), stdin);
    }

    private String run(ProcessBuilder pb, String stdin) {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = pb.start();
            if (stdin != null) p.getOutputStream().write(stdin.getBytes(StandardCharsets.UTF_8));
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
