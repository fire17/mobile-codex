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
        final RolloutParser parser = new RolloutParser(); // rollout line -> chat items (JVM unit-tested)
        long since;                 // claim rollouts modified after this (ms)
        boolean ready;              // TUI composer visible
        int restarts;
        String appliedModel, appliedEffort;
        final List<String> pendingSends = new ArrayList<>();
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
        boolean remote;             // the pane runs `codex resume <id> --remote unix://` (a client of the live server)
        boolean locked;             // Codex shows "This conversation is open in another app" (LockScreen): sends wait
        int lockAttempts;           // recovery steps taken for the current lock
        long lockAt;                // when the last step was taken
        boolean lockGaveUp;         // the give-up note was shown for this lock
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
        if (sessionId != null && svc.liveAllowed(c)) { ensure(() -> goLiveOnResume(c)); return; }
        ensure(() -> launch(c, sessionId, null, null));
    }

    /**
     * (Re)starts Codex for this conversation in its tmux session. ONE OWNER PER THREAD: a live-capable conversation
     * (Simple engine, live on, thread known) first (re)binds the thread on the account's live server and the TUI joins
     * that server as a --remote client; an in-process `codex resume` (its own writer of the thread) is started only
     * when the live server is unreachable. Before this, a restart after the app came back from the background (live
     * link dropped -> c.live false) started `codex resume <id> --no-daemon` while the server still held the thread's
     * writer lock -> Codex's "This conversation is open in another app" screen and every send pasted into it was lost.
     */
    private void launch(CodexService.Conv c, String resumeArg, String model, String effort) {
        if (c.sessionId != null && svc.liveAllowed(c) && svc.liveFor(c) != null) {
            bindLive(c, tail(c.id), err -> { if (svc.convs.containsKey(c.id)) launchNow(c, resumeArg, model, effort); });
            return;
        }
        launchNow(c, resumeArg, model, effort);
    }

    private void launchNow(CodexService.Conv c, String resumeArg, String model, String effort) {
        Tail t = tail(c.id);
        t.ready = false;
        t.appliedModel = model;
        t.appliedEffort = effort;
        // live: the TUI joins the thread on the account's shared app-server (never a 2nd writer of the same thread)
        LiveLink link = c.sessionId != null && svc.liveAllowed(c) ? svc.liveFor(c) : null;
        t.remote = link != null && link.up() && c.live;
        String cmd = Linux.quote(t.remote ? link.tuiCommand(full ? PKG_DIR + "/bin/codex" : Linux.CODEX, c.sessionId) : codexCmd(model, effort, resumeArg));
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
        if (c.live && c.sessionId != null) {
            LiveLink link = svc.liveFor(c);
            if (link != null) {
                link.threads.remove(c.sessionId);
                try { link.call("thread/unsubscribe", new JSONObject().put("threadId", c.sessionId), null); } catch (Exception ignored) {}
            }
        }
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
        if (svc.liveAllowed(c) && !(text.startsWith("/") && !text.contains("\n"))) {
            c.mapper.pendingEcho.add(text.trim());
            c.state = "running";
            c.lastActivity = System.currentTimeMillis();
            c.activity = c.live ? null : "connecting the live stream…";
            svc.refreshForeground();
            svc.changedConv(c.id);
            svc.changedAll();
            liveSend(c, t, text);
            return;
        }
        sendTui(c, t, text);
    }

    /** Old path: paste into the TUI, the chat follows the rollout. */
    private void sendTui(CodexService.Conv c, Tail t, String text) {
        t.parser.pendingEcho.add(text.trim());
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
        } else if (!t.ready || t.locked) { // never paste into the lock screen: the text would be lost
            t.pendingSends.add(text);
        } else {
            paste(c, text);
        }
        svc.refreshForeground();
        svc.changedConv(c.id);
        svc.changedAll();
    }

    // ------------------------------------------------------------ live stream (shared app-server)

    /**
     * Binds the conversation to its thread on the account's live server (thread/start for a new chat, thread/resume
     * otherwise), starts the turn there, then (re)starts the tmux TUI as a --remote client of the same thread.
     * Any failure falls back to the paste + rollout path, once noted in the chat.
     */
    private void liveSend(CodexService.Conv c, Tail t, String text) {
        bindLive(c, t, err -> {
            if (err != null) {
                c.mapper.pendingEcho.remove(text.trim());
                c.activity = null;
                LiveLink link = svc.liveFor(c);
                if (link != null && !link.unavailableNoted) {
                    link.unavailableNoted = true;
                    c.info("info", "Live stream unavailable (" + Cards.clip(Cards.oneLine(err), 160) + "); following the session file instead.");
                }
                sendTui(c, t, text);
                return;
            }
            JSONObject p = new JSONObject();
            try {
                p.put("threadId", c.sessionId).put("input", new JSONArray().put(new JSONObject().put("type", "text").put("text", text)));
                if (c.nextModel != null) p.put("model", c.nextModel);
                if (c.nextEffort != null) p.put("effort", c.nextEffort);
            } catch (Exception ignored) {}
            c.activity = null;
            svc.liveFor(c).call("turn/start", p, (r, e2) -> {
                if (e2 != null) {
                    c.state = "error";
                    c.lastError = e2;
                    c.info("error", e2);
                } else {
                    JSONObject turn = r == null ? null : r.optJSONObject("turn");
                    if (turn != null) c.turnId = turn.optString("id", c.turnId);
                    if (c.nextModel != null) c.model = c.nextModel;
                    if (c.nextEffort != null) c.effort = c.nextEffort;
                    // the Terminal's TUI joins the same thread (after the turn started: the thread now has a rollout)
                    if (!t.remote) main.postDelayed(() -> { if (c.live && svc.convs.containsKey(c.id)) launchNow(c, c.sessionId, null, null); }, 1200);
                }
                svc.refreshForeground();
                svc.changedConv(c.id);
                svc.changedAll();
            });
        });
    }

    /** Subscribes this conversation to its thread on the live server (main thread). cb(null) = bound. */
    private void bindLive(CodexService.Conv c, Tail t, LiveLink.Ready cb) {
        LiveLink link = svc.liveFor(c);
        if (link == null) { cb.done("not available for this account"); return; }
        link.ensure(err -> {
            if (err != null) { cb.done(err); return; }
            if (c.live && c.sessionId != null && link.threads.get(c.sessionId) == c) { cb.done(null); return; }
            // one writer per thread: a TUI that owns the thread in its own process must be GONE (its flock released)
            // before the server loads the thread. This used to run concurrently with thread/resume, so the resume
            // could race the dying TUI and fail with "already has an active writer". Release first, then reacquire.
            if (!t.remote) {
                String name = sessionName(c.id);
                new Thread(() -> {
                    capture(TMUX + " respawn-pane -k -t " + name + " 'exec sleep 86400' 2>/dev/null; sleep 1");
                    main.post(() -> resumeOnServer(c, link, cb));
                }, "tmux-release").start();
                return;
            }
            resumeOnServer(c, link, cb);
        });
    }

    /** thread/resume (or thread/start) on the live server; the pane no longer owns the thread. Main thread. */
    private void resumeOnServer(CodexService.Conv c, LiveLink link, LiveLink.Ready cb) {
        {
            JSONObject p = new JSONObject();
            try {
                p.put("cwd", prof == null ? "/root/work" : prof.workDir()).put("approvalPolicy", "never").put("sandbox", "danger-full-access");
                if (c.sessionId != null) p.put("threadId", c.sessionId);
                if (c.nextModel != null) p.put("model", c.nextModel);
            } catch (Exception ignored) {}
            boolean resume = c.sessionId != null;
            link.call(resume ? "thread/resume" : "thread/start", p, (r, e2) -> {
                if (e2 != null && e2.contains("already has an active writer")) {
                    // another codex process owns the thread: the TUI will show the lock screen and lockGuard recovers it
                    c.info("info", "Another Codex process holds this conversation; taking it back…");
                    svc.changedConv(c.id);
                }
                if (e2 != null || r == null || r.optJSONObject("thread") == null) { cb.done(e2 == null ? "no thread" : e2); return; }
                String id = r.optJSONObject("thread").optString("id");
                if (!resume) { c.sessionId = id; Prefs.rememberSessionEngine(svc, id, c.engine); }
                if (!r.isNull("model") && !r.optString("model").isEmpty()) c.model = r.optString("model");
                if (resume && c.items.isEmpty()) LiveLink.history(c, r);
                link.threads.put(c.sessionId, c);
                c.live = true;
                if ("starting".equals(c.state)) c.state = "idle";
                svc.changedConv(c.id);
                svc.changedAll();
                cb.done(null);
            });
        }
    }

    /**
     * A resumed conversation goes live right away (the Terminal's turns stream into the chat from the start): the
     * server loads the thread, then the TUI joins it as a --remote client. Without the live server: the plain TUI.
     */
    private void goLiveOnResume(CodexService.Conv c) {
        Tail t = tail(c.id);
        bindLive(c, t, err -> {
            if (err != null) {
                LiveLink link = svc.liveFor(c);
                if (link != null && !link.unavailableNoted) {
                    link.unavailableNoted = true;
                    c.info("info", "Live stream unavailable (" + Cards.clip(Cards.oneLine(err), 160) + "); following the session file instead.");
                }
            }
            launchNow(c, c.sessionId, null, null);
        });
    }

    /** Types a Codex slash command (e.g. "/compact") into the TUI. */
    void typeCommand(CodexService.Conv c, String cmd) {
        Tail t = tail(c.id);
        if (!t.ready || t.locked) { t.pendingSends.add(cmd); return; }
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
        LiveLink link = c.live ? svc.liveFor(c) : null;
        if (link != null && link.up() && c.turnId != null) {
            try { link.call("turn/interrupt", new JSONObject().put("threadId", c.sessionId).put("turnId", c.turnId), null); } catch (Exception ignored) {}
            t.pendingSends.clear();
            return;   // turn/completed {status: interrupted} sets the state and adds the ■ card
        }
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
            if (lockGuard(c, t, now)) { svc.changedConv(id); listChanged = true; }
            if (t.locked) { if (readRollout(c, t)) svc.changedConv(id); continue; }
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
     * Safety net for Codex's "🔒 This conversation is open in another app — press R" screen (see {@link LockScreen}):
     * another codex process holds the thread's writer flock, so the TUI is read-only and pasted text is lost. Sends
     * are held; the conflicting holder is released (literal PIDs only) and `r` is sent; an in-process TUI first rejoins
     * the live server instead. Never `f` (fork = a new conversation). Every step is visible in the chat + a toast.
     * Returns true when the conversation changed.
     */
    private boolean lockGuard(CodexService.Conv c, Tail t, long now) {
        boolean locked = LockScreen.shows(t.paneTail);
        if (!locked) {
            if (!t.locked) return false;
            t.locked = false;
            t.lockAttempts = 0;
            t.lockGaveUp = false;
            c.info("info", "Codex is unlocked again; your messages go through.");
            toast("Codex unlocked");
            if (t.ready && !t.pendingSends.isEmpty()) {
                List<String> q = new ArrayList<>(t.pendingSends);
                t.pendingSends.clear();
                for (String s : q) paste(c, s);
            }
            return true;
        }
        boolean changed = false;
        if (!t.locked) {
            t.locked = true;
            t.lockAttempts = 0;
            t.lockAt = 0;
            t.lockGaveUp = false;
            c.info("info", "Codex says this conversation is open in another app. Taking it back…");
            toast("Conversation locked by another Codex — recovering");
            changed = true;
        }
        boolean liveOk = svc.liveAllowed(c) && c.sessionId != null;
        int d = LockScreen.decide(true, t.remote, liveOk, t.lockAttempts, now - t.lockAt);
        if (d == LockScreen.NONE || d == LockScreen.WAIT) return changed;
        if (d == LockScreen.GIVE_UP) {
            if (t.lockGaveUp) return changed;
            t.lockGaveUp = true;
            c.state = "error";
            c.lastError = "Locked by another Codex";
            c.info("error", "Codex still says this conversation is open in another app after " + LockScreen.MAX_ATTEMPTS
                    + " tries. Your unsent messages are kept. Close other Codex windows on this account, then long-press the "
                    + "title for the terminal and press r.");
            toast("Codex is still locked — see the chat");
            svc.refreshForeground();
            return true;
        }
        t.lockAttempts++;
        t.lockAt = now;
        if (d == LockScreen.RELAUNCH_REMOTE) {
            c.info("info", "Rejoining the live Codex server that holds this conversation…");
            goLiveOnResume(c);
            return true;
        }
        // RETRY: release whatever else holds the thread's writer lock, then press r (Codex re-resumes the thread)
        String tid = c.sessionId;
        // spare the account's app-server only while rejoining it is still the plan (first retry of an in-process pane);
        // after that it is an unreachable second owner and is released too
        boolean includeServers = t.remote || t.lockAttempts > 2;
        String name = sessionName(c.id);
        new Thread(() -> {
            String released = "";
            if (tid != null) {
                String panePid = capture(TMUX + " display -p -t " + name + " '#{pane_pid}' 2>/dev/null").trim();
                String holders = capture("set -- " + Linux.quote(tid) + " " + Linux.quote(panePid) + "; " + LockScreen.HOLDERS);
                List<String> kill = LockScreen.toRelease(holders, includeServers);
                if (!kill.isEmpty()) {
                    // a duplicate chat of the same thread in this app would restart its TUI and re-take the lock: close it
                    main.post(() -> closeDuplicates(c));
                    capture(LockScreen.releaseScript(kill));
                    released = String.join(", ", kill);
                }
            }
            capture(TMUX + " send-keys -t " + name + " " + LockScreen.RETRY_KEY);
            String r2 = released;
            main.post(() -> {
                c.info("info", (r2.isEmpty() ? "" : "Released the other Codex holding it (pid " + r2 + "). ") + "Pressed r to retry.");
                svc.changedConv(c.id);
            });
        }, "tmux-unlock").start();
        return true;
    }

    /** Closes every OTHER conversation of this engine bound to the same thread (one owner per thread). */
    void closeDuplicates(CodexService.Conv keep) {
        if (keep.sessionId == null) return;
        for (CodexService.Conv o : new ArrayList<>(svc.convs.values())) {
            if (o == keep || !mine(o) || !keep.sessionId.equals(o.sessionId)) continue;
            // not close(): that unsubscribes the thread id, which the kept conversation still uses
            LiveLink link = svc.liveFor(o);
            if (link != null && link.threads.get(o.sessionId) == o) link.threads.put(o.sessionId, keep);
            svc.convs.remove(o.id);
            stopTail(tails.remove(o.id));
            String nm = sessionName(o.id);
            new Thread(() -> capture(TMUX + " kill-session -t " + nm + " 2>/dev/null")).start();
        }
        svc.changedAll();
    }

    private void toast(String s) {
        main.post(() -> { try { android.widget.Toast.makeText(svc, s, android.widget.Toast.LENGTH_SHORT).show(); } catch (Exception ignored) {} });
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
        if (t.diagShown || t.firstSendAt == 0 || c.live) return false;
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
            t.lines.clear(); // unapplied lines are re-read from parser.offset
            long skip = t.parser.offset;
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

    /** Applies queued rollout lines (main thread). parser.offset counts applied lines. */
    private boolean readRollout(CodexService.Conv c, Tail t) {
        boolean changed = false;
        String line;
        if (c.live) { // events come from the live server; the rollout is only counted (fallback resumes after it)
            while ((line = t.lines.poll()) != null) t.parser.offset++;
            return false;
        }
        String sid = c.sessionId;
        while ((line = t.lines.poll()) != null) {
            t.parser.offset++;
            line = line.trim();
            if (!line.startsWith("{")) continue;
            try { if (t.parser.apply(c, new JSONObject(line))) changed = true; } catch (Exception ignored) {}
        }
        if (t.parser.turnEnded) { t.parser.turnEnded = false; t.stopAt = 0; }
        if (c.sessionId != null && !c.sessionId.equals(sid)) Prefs.rememberSessionEngine(svc, c.sessionId, c.engine);
        if (changed) c.lastActivity = System.currentTimeMillis();
        return changed;
    }

    private void stopTail(Tail t) {
        Process p = t == null ? null : t.tailProc;
        if (p != null) p.destroy();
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
