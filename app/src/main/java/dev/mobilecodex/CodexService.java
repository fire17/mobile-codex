package dev.mobilecodex;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Foreground service owning one long-lived `codex app-server`. Holds the in-memory model of every
 * open conversation (threads, items, streaming text) so it survives the activity going away.
 * All model mutations and listener calls happen on the main thread.
 */
public class CodexService extends Service implements AppServer.Handler {

    // ------------------------------------------------------------ model

    /** One rendered entry in a conversation (user/assistant message or a harness item). */
    static final class Item {
        final String id;
        String type;          // userMessage, agentMessage, reasoning, commandExecution, fileChange, mcpToolCall, webSearch, plan, error, info, ...
        final StringBuilder text = new StringBuilder();   // message text / reasoning summary / command output
        String title = "";    // command line, tool name, file list ...
        String status = "";   // inProgress, completed, failed ...
        Integer exitCode;
        boolean done;
        Item(String id, String type) { this.id = id; this.type = type; }
    }

    static final class Approval {
        final Object rpcId;
        final String method, threadId, summary;
        Approval(Object rpcId, String method, String threadId, String summary) {
            this.rpcId = rpcId; this.method = method; this.threadId = threadId; this.summary = summary;
        }
    }

    static final class Conv {
        final String id;
        String title = "New chat";
        String model, effort;           // effective (from server)
        String nextModel, nextEffort;   // user override for the NEXT turn
        String nextApproval;            // approval policy override for the NEXT turn (null = never/default)
        String sessionId;               // Exec engine: codex session id for `exec resume`
        String preview = "";            // Simple (tmux) engine: last lines of the TUI
        final long created = System.currentTimeMillis();
        int profileN = Linux.current == null ? 0 : Linux.current.n; // the account this conversation runs as
        String engine = "simple";       // simple | full | exec | appserver, fixed for the conversation's life
        String state = "idle";          // running, idle, approval, error, notLoaded
        String turnId;
        String lastError;
        long lastActivity = System.currentTimeMillis();
        long tokensTotal, contextWindow;
        boolean loaded, expanded;
        final List<Item> items = new ArrayList<>();
        final Map<String, Item> byId = new LinkedHashMap<>();
        Conv(String id) { this.id = id; }

        Item item(String id, String type) {
            Item it = byId.get(id);
            if (it == null) {
                it = new Item(id, type);
                byId.put(id, it);
                items.add(it);
            } else if (type != null && !"unknown".equals(type)) {
                it.type = type;
            }
            return it;
        }

        Item info(String type, String text) {
            Item it = item("local-" + System.nanoTime(), type);
            it.text.append(text);
            it.done = true;
            return it;
        }
    }

    interface Listener {
        /** Something changed; threadId null = list-level change. */
        void onChanged(String threadId);
    }

    // ------------------------------------------------------------ static access

    private static volatile CodexService instance;
    static final List<Listener> listeners = new CopyOnWriteArrayList<>();

    static CodexService get() { return instance; }

    static void ensureStarted(Context c) {
        Intent i = new Intent(c, CodexService.class);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    }

    // ------------------------------------------------------------ state

    final Map<String, Conv> convs = new LinkedHashMap<>();   // open conversations, insertion = recency
    final List<JSONObject> past = new ArrayList<>();          // thread/list result (Thread objects)
    final List<JSONObject> models = new ArrayList<>();        // model/list result (Model objects)
    final List<Approval> approvals = new ArrayList<>();
    String serverError;
    static final String[] ENGINES = {"simple", "full", "exec", "appserver"};

    static String engineTag(String e) {
        switch (e == null ? "" : e) {
            case "full": return "Full";
            case "exec": return "Exec";
            case "appserver": return "AppSrv";
            default: return "Simple";
        }
    }

    /** Tmux engines (Simple = bare codex --no-daemon, Full = complete package): one per account and flavor. */
    private final Map<String, TmuxEngine> tmuxes = new java.util.HashMap<>();
    /** Account the app-server process belongs to. */
    private int serverProfile = -1;

    TmuxEngine tmuxFor(int n, boolean full) {
        String key = n + (full ? "f" : "s");
        TmuxEngine t = tmuxes.get(key);
        if (t == null) {
            Profile p = n == 0 ? null : Profile.find(this, n);
            t = new TmuxEngine(this, p, full);
            tmuxes.put(key, t);
        }
        return t;
    }

    TmuxEngine tmuxOf(Conv c) { return tmuxFor(c.profileN, "full".equals(c.engine)); }

    static boolean isTui(String e) { return "simple".equals(e) || "full".equals(e); }

    static int curN() { return Linux.current == null ? 0 : Linux.current.n; }

    /** Conversations of the account currently shown (the list screen). */
    List<Conv> visibleConvs() {
        List<Conv> out = new ArrayList<>();
        int n = curN();
        for (Conv c : convs.values()) if (c.profileN == n) out.add(c);
        return out;
    }

    /** The account was switched in the UI: App Server follows it, past lists reload. */
    void onProfileChanged() {
        past.clear();
        refreshPast();
        refreshForeground();
        changed(null);
    }

    /** App-server conversations need the app-server of THEIR account; restart it if another account owns it. */
    private void ensureServerFor(int n) {
        if (server != null && server.isAlive() && serverProfile == n) return;
        if (server != null) {
            AppServer old = server; server = null; restarts = 99; old.stop();
            for (Conv c : convs.values()) if ("appserver".equals(c.engine) && c.profileN != n) { c.loaded = false; if ("running".equals(c.state)) c.state = "idle"; }
        }
        restarts = 0;
        startServer(n);
    }
    boolean fellBack;   // app-server failed to start -> using Simple
    private ExecEngine exec;
    private final Handler main = new Handler(Looper.getMainLooper());
    private AppServer server;
    private PowerManager.WakeLock wake;
    private final List<Runnable> whenReady = new ArrayList<>();
    private int restarts;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mobilecodex:turn");
        wake.setReferenceCounted(false);
        startForeground(3, notification());
        Linux.loadStrict(this);
        exec = new ExecEngine(this);
        exec.refreshPast();
        // stage 2/3 state lives in Stages (process-wide); resume background preparation from the service too
        if (Linux.codexBin(this).exists()) Stages.startBackground(this);
    }

    /** Engine of a conversation (null-safe). */
    private static String eng(Conv c) { return c == null ? "simple" : c.engine; }

    boolean app(Conv c) { return "appserver".equals(eng(c)); }
    boolean tui(Conv c) { return isTui(eng(c)); }
    boolean tui(String threadId) { return tui(convs.get(threadId)); }
    boolean app(String threadId) { return app(convs.get(threadId)); }

    /**
     * Strict isolation changes which uid every process runs as, so running TUI sessions and the app-server are
     * stopped first (in the old mode) and conversations restart on next use. Logins/homes are untouched.
     */
    void setIsolation(boolean on) {
        if (on == Linux.strict) return;
        for (TmuxEngine t : tmuxes.values()) t.stop();
        tmuxes.clear();
        if (server != null) { AppServer old = server; server = null; restarts = 99; old.stop(); }
        exec.stopAll();
        for (Conv c : new ArrayList<>(convs.values())) if (!"exec".equals(c.engine)) convs.remove(c.id);
        Prefs.setStrictIsolation(this, on);
        Linux.strict = on;
        if (on) new Thread(() -> { for (Profile p : Profile.load(this)) Profile.own(this, p, true); }, "restamp").start();
        refreshForeground();
        changed(null);
    }

    void changedAll() { changed(null); }
    void changedConv(String id) { changed(id); }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(3, notification());
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        instance = null;
        if (server != null) server.stop();
        exec.stopAll();
        for (TmuxEngine t : tmuxes.values()) t.stop();
        if (wake.isHeld()) wake.release();
        super.onDestroy();
    }

    private Notification notification() {
        LoginService.ensureChannel(this);
        int active = 0;
        for (Conv c : convs.values()) if ("running".equals(c.state) || "approval".equals(c.state)) active++;
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 1, open,
                PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, "login") : new Notification.Builder(this);
        return b.setContentTitle("Codex running")
                .setContentText(active == 0 ? "Idle · " + convs.size() + " open" : active + " active · " + convs.size() + " open")
                .setSmallIcon(R.drawable.ic_stat_codex)
                .setOngoing(true)
                .setContentIntent(pi)
                .build();
    }

    void refreshForeground() {
        boolean busy = false;
        for (Conv c : convs.values()) if ("running".equals(c.state)) busy = true;
        if (busy && !wake.isHeld()) wake.acquire(60 * 60 * 1000L);
        if (!busy && wake.isHeld()) wake.release();
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(3, notification());
    }

    private void changed(String threadId) {
        for (Listener l : listeners) l.onChanged(threadId);
    }

    // ------------------------------------------------------------ server lifecycle

    private void startServer(int n) {
        serverProfile = n;
        Profile keep = Linux.current;
        Linux.current = n == 0 ? null : Profile.find(this, n); // AppServer launches via Linux.codexProcess -> this account
        server = new AppServer(this, this);
        server.start((r, err) -> main.post(() -> {
            if (err != null) {
                serverError = err;
                // App Server unavailable: its empty conversations fall back to Exec
                fellBack = true;
                whenReady.clear();
                for (Conv c : convs.values()) if ("appserver".equals(c.engine) && c.items.isEmpty()) c.engine = "exec";
                changed(null);
                return;
            }
            fellBack = false;
            restarts = 0;
            List<Runnable> q = new ArrayList<>(whenReady);
            whenReady.clear();
            for (Runnable run : q) run.run();
            loadModels();
            refreshPast();
            // re-attach conversations after a restart
            for (Conv c : convs.values()) if (c.loaded && "appserver".equals(c.engine) && c.profileN == n) { c.loaded = false; resume(c.id, "appserver", null); }
        }));
        Linux.current = keep;
        serverError = null;
    }

    @Override
    public void onExit() {
        main.post(() -> {
            if (server != null && server.isAlive()) return; // an old server exited after a switch/restart
            for (Conv c : convs.values()) {
                if ("running".equals(c.state)) { c.state = "error"; c.info("error", "Codex stopped; restarting…"); }
            }
            refreshForeground();
            changed(null);
            boolean any = false;
            for (Conv c : convs.values()) if ("appserver".equals(c.engine)) any = true;
            int n = serverProfile;
            if (instance == this && any && restarts++ < 5) main.postDelayed(() -> startServer(n), 1500L * restarts);
        });
    }

    boolean ready() { return server != null && server.isReady(); }

    /** Runs {@code r} on the main thread once the app-server is initialized. */
    void whenReady(Runnable r) {
        if (ready()) r.run(); else whenReady.add(r);
    }

    private void call(String method, JSONObject params, AppServer.Callback cb) {
        whenReady(() -> server.request(method, params, (res, err) -> main.post(() -> { if (cb != null) cb.done(res, err); })));
    }

    // ------------------------------------------------------------ public API (main thread)

    void loadModels() {
        if (!ready()) { loadModelsOnce(); return; }
        call("model/list", new JSONObject(), (r, err) -> {
            if (r == null) return;
            models.clear();
            JSONArray a = r.optJSONArray("data");
            for (int i = 0; a != null && i < a.length(); i++) if (!a.optJSONObject(i).optBoolean("hidden")) models.add(a.optJSONObject(i));
            changed(null);
        });
    }

    private boolean modelsLoading;

    /** Simple engine: read model/list once through a short-lived app-server (no model turn). */
    private void loadModelsOnce() {
        if (modelsLoading || !models.isEmpty()) return;
        modelsLoading = true;
        AppServer tmp = new AppServer(this, new AppServer.Handler() {
            @Override public void onNotification(String m, JSONObject p) {}
            @Override public void onServerRequest(Object id, String m, JSONObject p) {}
            @Override public void onExit() { main.post(() -> modelsLoading = false); }
        });
        tmp.start((r, err) -> {
            if (err != null) { tmp.stop(); return; }
            tmp.request("model/list", new JSONObject(), (res, e2) -> main.post(() -> {
                if (res != null) {
                    models.clear();
                    JSONArray a = res.optJSONArray("data");
                    for (int i = 0; a != null && i < a.length(); i++) if (!a.optJSONObject(i).optBoolean("hidden")) models.add(a.optJSONObject(i));
                    changed(null);
                }
                tmp.stop();
            }));
        });
    }

    /** Past sessions come from the account's rollout files (every engine writes them). */
    void refreshPast() {
        exec.refreshPast();
    }

    private void refreshPastFromServer() {
        JSONObject p = new JSONObject();
        try { p.put("limit", 30); } catch (Exception ignored) {}
        call("thread/list", p, (r, err) -> {
            if (r == null) return;
            past.clear();
            JSONArray a = r.optJSONArray("data");
            for (int i = 0; a != null && i < a.length(); i++) past.add(a.optJSONObject(i));
            changed(null);
        });
    }

    interface IdCallback { void done(String threadId, String error); }

    /** New conversation on the given engine for the account shown. Remembers it as the default. */
    void newThread(String engine, IdCallback cb) {
        Prefs.setEngine(this, engine);
        if (!Stages.readyFor(this, engine)) {
            Stages.request(this, engine);
            if (cb != null) cb.done(null, engineTag(engine) + " is still preparing: " + Stages.label(engine));
            return;
        }
        int n = curN();
        if (isTui(engine)) { tmuxFor(n, "full".equals(engine)).newThread(cb); return; }
        if ("exec".equals(engine)) { exec.newThread(cb); return; }
        ensureServerFor(n);
        JSONObject p = new JSONObject();
        try {
            p.put("cwd", Linux.workDir()).put("approvalPolicy", "never").put("sandbox", "danger-full-access");
        } catch (Exception ignored) {}
        call("thread/start", p, (r, err) -> {
            if (r == null) { if (cb != null) cb.done(null, err); return; }
            Conv c = adopt(r);
            changed(null);
            if (cb != null) cb.done(c.id, null);
        });
    }

    void newThread(IdCallback cb) { newThread(Prefs.engine(this), cb); }

    void resume(String threadId, IdCallback cb) { resume(threadId, Prefs.engine(this), cb); }

    /** Resume a past session on the given engine (it then keeps that engine). */
    void resume(String threadId, String engine, IdCallback cb) {
        if (!Stages.readyFor(this, engine)) {
            Stages.request(this, engine);
            if (cb != null) cb.done(null, engineTag(engine) + " is still preparing: " + Stages.label(engine));
            return;
        }
        Conv open = convs.get(threadId);
        if (open == null) for (Conv c : convs.values()) if (threadId.equals(c.sessionId)) open = c;
        if (open != null && open.loaded && !"appserver".equals(engine)) { if (cb != null) cb.done(open.id, null); return; }
        int n = curN();
        if (isTui(engine)) { tmuxFor(n, "full".equals(engine)).resume(threadId, cb); return; }
        if ("exec".equals(engine)) { exec.resume(threadId, cb); return; }
        ensureServerFor(open != null ? open.profileN : n);
        Conv existing = convs.get(threadId);
        if (existing != null && existing.loaded) { if (cb != null) cb.done(threadId, null); return; }
        JSONObject p = new JSONObject();
        try {
            p.put("threadId", threadId).put("cwd", Linux.workDir()).put("approvalPolicy", "never").put("sandbox", "danger-full-access");
        } catch (Exception ignored) {}
        call("thread/resume", p, (r, err) -> {
            if (r == null) { if (cb != null) cb.done(null, err); return; }
            Conv c = adopt(r);
            JSONObject t = r.optJSONObject("thread");
            JSONArray turns = t == null ? null : t.optJSONArray("turns");
            if (turns != null && c.items.isEmpty()) {
                for (int i = 0; i < turns.length(); i++) {
                    JSONArray items = turns.optJSONObject(i).optJSONArray("items");
                    for (int j = 0; items != null && j < items.length(); j++) applyItem(c, items.optJSONObject(j), true);
                }
            }
            changed(c.id);
            changed(null);
            if (cb != null) cb.done(c.id, null);
        });
    }

    private Conv adopt(JSONObject r) {
        JSONObject t = r.optJSONObject("thread");
        String id = t.optString("id");
        Conv c = convs.get(id);
        if (c == null) { c = new Conv(id); c.engine = "appserver"; c.profileN = serverProfile; convs.put(id, c); }
        Prefs.rememberSessionEngine(this, id, "appserver");
        c.loaded = true;
        c.model = r.optString("model", c.model);
        if (!r.isNull("reasoningEffort")) c.effort = r.optString("reasoningEffort", c.effort);
        String preview = t.optString("preview", "");
        if (!preview.isEmpty()) c.title = oneLine(preview);
        applyStatus(c, t.optJSONObject("status"));
        refreshForeground();
        return c;
    }

    void send(String threadId, String text) {
        Conv c = convs.get(threadId);
        if (c == null) return;
        if (c.items.isEmpty() || "New chat".equals(c.title)) c.title = oneLine(text);
        if (tui(c)) { tmuxOf(c).send(c, text); return; }
        if (!app(c)) { exec.send(c, text); return; }
        if (serverProfile != c.profileN) ensureServerFor(c.profileN);
        JSONObject p = new JSONObject();
        try {
            p.put("threadId", threadId)
                    .put("input", new JSONArray().put(new JSONObject().put("type", "text").put("text", text)));
            if (c.nextModel != null) p.put("model", c.nextModel);
            if (c.nextEffort != null) p.put("effort", c.nextEffort);
            if (c.nextApproval != null) p.put("approvalPolicy", c.nextApproval);
        } catch (Exception ignored) {}
        c.state = "running";
        c.lastError = null;
        c.lastActivity = System.currentTimeMillis();
        refreshForeground();
        changed(threadId);
        call("turn/start", p, (r, err) -> {
            if (err != null) {
                c.state = "error";
                c.lastError = err;
                c.info("error", err);
            } else {
                JSONObject turn = r.optJSONObject("turn");
                if (turn != null) c.turnId = turn.optString("id", c.turnId);
                if (c.nextModel != null) c.model = c.nextModel;
                if (c.nextEffort != null) c.effort = c.nextEffort;
            }
            refreshForeground();
            changed(threadId);
        });
    }

    void interrupt(String threadId) {
        Conv c = convs.get(threadId);
        if (c != null && tui(c)) { tmuxOf(c).interrupt(c); return; }
        if (c != null && !app(c)) { exec.interrupt(c); return; }
        if (c == null || c.turnId == null) return;
        JSONObject p = new JSONObject();
        try { p.put("threadId", threadId).put("turnId", c.turnId); } catch (Exception ignored) {}
        call("turn/interrupt", p, null);
    }

    /** Close = interrupt if running, then unload it from this app-server (history stays on disk). */
    void close(String threadId) {
        Conv c = convs.get(threadId);
        if (c == null) return;
        if (tui(c)) { tmuxOf(c).close(c); refreshForeground(); changed(null); refreshPast(); return; }
        if (!app(c)) { exec.close(c); refreshForeground(); changed(null); refreshPast(); return; }
        if ("running".equals(c.state)) interrupt(threadId);
        JSONObject p = new JSONObject();
        try { p.put("threadId", threadId); } catch (Exception ignored) {}
        call("thread/unsubscribe", p, null);
        convs.remove(threadId);
        refreshForeground();
        changed(null);
        refreshPast();
    }

    void fork(String threadId, IdCallback cb) {
        if (!app(threadId)) { if (cb != null) cb.done(null, "Fork needs the App Server engine"); return; }
        JSONObject p = new JSONObject();
        try { p.put("threadId", threadId); } catch (Exception ignored) {}
        call("thread/fork", p, (r, err) -> {
            if (r == null) { if (cb != null) cb.done(null, err); return; }
            Conv c = adopt(r);
            Conv src = convs.get(threadId);
            if (src != null) c.title = "Fork of " + src.title;
            changed(null);
            if (cb != null) cb.done(c.id, null);
        });
    }

    void archive(String threadId) {
        if (!app(threadId)) { close(threadId); return; }
        JSONObject p = new JSONObject();
        try { p.put("threadId", threadId); } catch (Exception ignored) {}
        if (convs.containsKey(threadId)) close(threadId);
        call("thread/archive", p, (r, err) -> refreshPast());
    }

    void compact(String threadId) {
        Conv c = convs.get(threadId);
        if (tui(c)) { if (c != null) { c.info("info", "Compacting conversation…"); tmuxOf(c).typeCommand(c, "/compact"); changed(threadId); } return; }
        if (!app(c)) {
            if (c != null) { exec.send(c, "Summarize our conversation so far in a compact form I can keep working from."); }
            return;
        }
        JSONObject p = new JSONObject();
        try { p.put("threadId", threadId); } catch (Exception ignored) {}
        if (c != null) { c.info("info", "Compacting conversation…"); changed(threadId); }
        call("thread/compact/start", p, (r, err) -> {
            if (c != null && err != null) { c.info("error", "Compact failed: " + err); changed(threadId); }
        });
    }

    void review(String threadId, String instructions) {
        Conv c = convs.get(threadId);
        if (tui(c)) {
            if (c == null) return;
            if (instructions == null || instructions.isEmpty()) { c.info("info", "Opening Codex review (choose the target in the debug terminal if asked)…"); tmuxOf(c).typeCommand(c, "/review"); }
            else tmuxOf(c).send(c, "Review the current code changes. " + instructions);
            changed(threadId);
            return;
        }
        if (!app(c)) { if (c != null) exec.review(c, instructions); return; }
        JSONObject p = new JSONObject();
        try {
            JSONObject target = instructions == null || instructions.isEmpty()
                    ? new JSONObject().put("type", "uncommittedChanges")
                    : new JSONObject().put("type", "custom").put("instructions", instructions);
            p.put("threadId", threadId).put("target", target);
        } catch (Exception ignored) {}
        if (c != null) { c.state = "running"; c.info("info", "Starting review…"); refreshForeground(); changed(threadId); }
        call("review/start", p, (r, err) -> {
            if (c == null) return;
            if (err != null) { c.state = "error"; c.info("error", "Review failed: " + err); }
            else if (r.optJSONObject("turn") != null) c.turnId = r.optJSONObject("turn").optString("id");
            refreshForeground();
            changed(threadId);
        });
    }

    /** Runs a shell command in the thread's environment; output arrives as a commandExecution item. */
    void shell(String threadId, String command) {
        JSONObject p = new JSONObject();
        try { p.put("threadId", threadId).put("command", command); } catch (Exception ignored) {}
        Conv c = convs.get(threadId);
        call("thread/shellCommand", p, (r, err) -> {
            if (c != null && err != null) { c.info("error", "Shell failed: " + err); changed(threadId); }
        });
    }

    void rename(String threadId, String name) {
        Conv c = convs.get(threadId);
        if (c != null) { c.title = name; changed(threadId); changed(null); }
        if (!app(c)) return; // TUI engines: ChatActivity also types /rename into Codex
        JSONObject p = new JSONObject();
        try { p.put("threadId", threadId).put("name", name); } catch (Exception ignored) {}
        call("thread/name/set", p, null);
    }

    /** Simple engine: type one of Codex's own slash commands into the TUI. */
    void tuiCommand(String threadId, String cmd) {
        Conv c = convs.get(threadId);
        if (c != null && tui(c)) tmuxOf(c).typeCommand(c, cmd);
    }

    void rpc(String method, JSONObject params, AppServer.Callback cb) { call(method, params, cb); }

    void answerApproval(Approval a, boolean approve) {
        approvals.remove(a);
        try { server.respond(a.rpcId, new JSONObject().put("decision", approve ? "accept" : "decline")); } catch (Exception ignored) {}
        Conv c = convs.get(a.threadId);
        if (c != null) {
            c.info("info", (approve ? "Approved: " : "Denied: ") + a.summary);
            if ("approval".equals(c.state)) c.state = "running";
        }
        refreshForeground();
        changed(a.threadId);
    }

    // ------------------------------------------------------------ server events (reader thread -> main)

    @Override
    public void onServerRequest(Object id, String method, JSONObject params) {
        main.post(() -> {
            String tid = params == null ? null : params.optString("threadId", null);
            String summary;
            if (method.contains("commandExecution")) {
                String cmd = params == null ? "" : params.optString("command", "");
                summary = "Run command" + (cmd.isEmpty() ? "" : ": " + cmd);
            } else if (method.contains("fileChange")) {
                summary = "Apply file changes";
            } else if (method.contains("permissions")) {
                summary = "Grant extra permissions";
            } else {
                // unsupported request kinds: answer with an error so the server never hangs
                try {
                    server.respond(id, new JSONObject().put("decision", "decline"));
                } catch (Exception ignored) {}
                return;
            }
            String reason = params == null ? "" : params.optString("reason", "");
            if (!reason.isEmpty() && !"null".equals(reason)) summary += " (" + reason + ")";
            Approval a = new Approval(id, method, tid, summary);
            approvals.add(a);
            Conv c = tid == null ? null : convs.get(tid);
            if (c != null) c.state = "approval";
            refreshForeground();
            changed(tid);
            changed(null);
        });
    }

    @Override
    public void onNotification(String method, JSONObject p) {
        main.post(() -> handle(method, p));
    }

    private void handle(String method, JSONObject p) {
        String tid = p.optString("threadId", null);
        Conv c = tid == null ? null : convs.get(tid);
        switch (method) {
            case "thread/started": {
                JSONObject t = p.optJSONObject("thread");
                if (t != null && convs.containsKey(t.optString("id"))) applyStatus(convs.get(t.optString("id")), t.optJSONObject("status"));
                return;
            }
            case "thread/status/changed":
                if (c != null) { applyStatus(c, p.optJSONObject("status")); refreshForeground(); changed(tid); changed(null); }
                return;
            case "thread/name/updated":
                if (c != null && !p.isNull("name")) { c.title = p.optString("name", c.title); changed(null); }
                return;
            case "turn/started": {
                if (c == null) return;
                JSONObject turn = p.optJSONObject("turn");
                if (turn != null) c.turnId = turn.optString("id", c.turnId);
                c.state = "running";
                refreshForeground();
                changed(tid);
                changed(null);
                return;
            }
            case "turn/completed": {
                if (c == null) return;
                JSONObject turn = p.optJSONObject("turn");
                String st = turn == null ? "completed" : turn.optString("status", "completed");
                if ("failed".equals(st)) {
                    JSONObject e = turn.optJSONObject("error");
                    c.lastError = e == null ? "Turn failed" : e.optString("message", "Turn failed");
                    c.info("error", c.lastError);
                    c.state = "error";
                } else {
                    if ("interrupted".equals(st)) c.info("info", "Stopped.");
                    c.state = "idle";
                }
                c.lastActivity = System.currentTimeMillis();
                refreshForeground();
                changed(tid);
                changed(null);
                return;
            }
            case "item/started":
            case "item/completed":
                if (c == null) return;
                applyItem(c, p.optJSONObject("item"), "item/completed".equals(method));
                c.lastActivity = System.currentTimeMillis();
                changed(tid);
                return;
            case "item/agentMessage/delta":
                if (c == null) return;
                c.item(p.optString("itemId"), "agentMessage").text.append(p.optString("delta"));
                changed(tid);
                return;
            case "item/reasoning/summaryTextDelta":
            case "item/reasoning/textDelta":
                if (c == null) return;
                c.item(p.optString("itemId"), "reasoning").text.append(p.optString("delta"));
                changed(tid);
                return;
            case "item/reasoning/summaryPartAdded":
                if (c == null) return;
                Item r = c.item(p.optString("itemId"), "reasoning");
                if (r.text.length() > 0) r.text.append("\n\n");
                changed(tid);
                return;
            case "item/commandExecution/outputDelta":
            case "item/fileChange/outputDelta":
                if (c == null) return;
                Item it = c.item(p.optString("itemId"), method.contains("command") ? "commandExecution" : "fileChange");
                it.text.append(p.optString("delta"));
                if (it.text.length() > 20000) it.text.delete(0, it.text.length() - 16000);
                changed(tid);
                return;
            case "item/plan/delta":
                if (c == null) return;
                c.item(p.optString("itemId"), "plan").text.append(p.optString("delta"));
                changed(tid);
                return;
            case "thread/tokenUsage/updated": {
                if (c == null) return;
                JSONObject u = p.optJSONObject("tokenUsage");
                if (u != null) {
                    JSONObject total = u.optJSONObject("total");
                    if (total != null) c.tokensTotal = total.optLong("totalTokens", c.tokensTotal);
                    if (!u.isNull("modelContextWindow")) c.contextWindow = u.optLong("modelContextWindow", c.contextWindow);
                }
                changed(tid);
                return;
            }
            case "thread/compacted":
                if (c != null) { c.info("info", "Conversation compacted."); changed(tid); }
                return;
            case "error": {
                if (c == null) return;
                JSONObject e = p.optJSONObject("error");
                String msg = e != null ? e.optString("message", "Error") : p.optString("message", "Error");
                c.info("error", msg);
                changed(tid);
                return;
            }
            case "model/rerouted":
                if (c != null) { c.info("info", "Model rerouted to " + p.optString("toModel", p.optString("model", "?"))); changed(tid); }
                return;
            default:
        }
    }

    private void applyStatus(Conv c, JSONObject st) {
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

    /** Maps a ThreadItem JSON (tagged by "type") into our Item. */
    private void applyItem(Conv c, JSONObject j, boolean completed) {
        if (j == null) return;
        String type = j.optString("type", "unknown");
        Item it = c.item(j.optString("id", "x-" + System.nanoTime()), type);
        it.done = completed;
        switch (type) {
            case "userMessage": {
                JSONArray content = j.optJSONArray("content");
                StringBuilder sb = new StringBuilder();
                for (int i = 0; content != null && i < content.length(); i++) {
                    JSONObject in = content.optJSONObject(i);
                    if (in != null && "text".equals(in.optString("type"))) sb.append(in.optString("text"));
                }
                it.text.setLength(0);
                it.text.append(sb);
                if ("New chat".equals(c.title) && sb.length() > 0) c.title = oneLine(sb.toString());
                break;
            }
            case "agentMessage":
                if (completed || it.text.length() == 0) { it.text.setLength(0); it.text.append(j.optString("text")); }
                break;
            case "reasoning": {
                JSONArray sum = j.optJSONArray("summary");
                if (completed && sum != null && sum.length() > 0) {
                    it.text.setLength(0);
                    for (int i = 0; i < sum.length(); i++) { if (i > 0) it.text.append("\n\n"); it.text.append(sum.optString(i)); }
                }
                break;
            }
            case "commandExecution":
                it.title = j.optString("command", it.title);
                it.status = j.optString("status", it.status);
                if (!j.isNull("exitCode") && j.has("exitCode")) it.exitCode = j.optInt("exitCode");
                if (completed && !j.isNull("aggregatedOutput") && j.has("aggregatedOutput")) {
                    it.text.setLength(0);
                    String o = j.optString("aggregatedOutput");
                    it.text.append(o.length() > 16000 ? o.substring(o.length() - 16000) : o);
                }
                break;
            case "fileChange": {
                it.status = j.optString("status", it.status);
                JSONArray ch = j.optJSONArray("changes");
                StringBuilder t = new StringBuilder();
                StringBuilder diff = new StringBuilder();
                for (int i = 0; ch != null && i < ch.length(); i++) {
                    JSONObject f = ch.optJSONObject(i);
                    JSONObject kind = f.optJSONObject("kind");
                    String k = kind == null ? f.optString("kind") : kind.optString("type");
                    String d = f.optString("diff");
                    int add = 0, del = 0;
                    for (String line : d.split("\n")) {
                        if (line.startsWith("+") && !line.startsWith("+++")) add++;
                        else if (line.startsWith("-") && !line.startsWith("---")) del++;
                    }
                    if (t.length() > 0) t.append('\n');
                    t.append(k).append(' ').append(f.optString("path")).append("  +").append(add).append(" −").append(del);
                    diff.append(d.length() > 4000 ? d.substring(0, 4000) + "\n…" : d).append('\n');
                }
                it.title = t.toString();
                if (completed) { it.text.setLength(0); it.text.append(diff); }
                break;
            }
            case "mcpToolCall":
                it.title = j.optString("server") + " · " + j.optString("tool");
                it.status = j.optString("status", it.status);
                if (completed) {
                    it.text.setLength(0);
                    Object err = j.opt("error");
                    Object res = j.opt("result");
                    it.text.append(err != null && err != JSONObject.NULL ? "error: " + err : res == null || res == JSONObject.NULL ? "" : res.toString());
                    if (it.text.length() > 4000) it.text.setLength(4000);
                }
                break;
            case "dynamicToolCall":
                it.title = j.optString("tool");
                it.status = j.optString("status", it.status);
                break;
            case "webSearch":
                it.title = j.optString("query", "web search");
                break;
            case "plan":
                if (completed) { it.text.setLength(0); it.text.append(j.optString("text")); }
                break;
            case "enteredReviewMode":
            case "exitedReviewMode":
                it.text.setLength(0);
                it.text.append(j.optString("review"));
                break;
            case "contextCompaction":
                it.title = "Context compacted";
                break;
            default:
                if (it.title.isEmpty()) it.title = type;
        }
    }

    static String oneLine(String s) {
        s = s.replace('\n', ' ').trim();
        return s.length() > 60 ? s.substring(0, 60) + "…" : s;
    }
}
