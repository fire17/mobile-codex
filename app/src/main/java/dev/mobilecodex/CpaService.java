package dev.mobilecodex;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.os.*;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;

/** Explicit identity-bound foreground owner; no sticky restart or credential-bearing Intent. */
public final class CpaService extends Service {
    private static final String CHANNEL = "cpa-local-core";
    private static final int NOTIFICATION = 18317;
    private static final String START = "dev.mobilecodex.CPA_START", STOP = "dev.mobilecodex.CPA_STOP", INSTALL = "dev.mobilecodex.CPA_INSTALL";
    private static final class Owner {
        final Profile profile; final String generation, key;
        Owner(Profile p, String generation) { profile = p; this.generation = generation; key = identityKey(p.n, p.createdAt, generation); }
    }
    private final Map<Integer, CpaRuntime.Snapshot> states = new ConcurrentHashMap<>();
    private final Map<Integer, Owner> owners = new ConcurrentHashMap<>();
    private final Set<String> pending = ConcurrentHashMap.newKeySet(), stopRequested = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8), r -> new Thread(r, "cpa-service-owner"), new ThreadPoolExecutor.AbortPolicy());
    private final Handler main = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wake;
    private volatile boolean destroyed;
    private int lastStartId;

    /** All request methods run OFF UI. Install alone may provision after explicit confirmation. */
    static void requestInstall(Context c, Profile p) {
        CpaRuntime.requireWorker();
        CpaStore.Record record = CpaStore.provision(c, p);
        if (!CpaStore.isCurrent(c, p, record)) throw new IllegalStateException("CPA_STALE_REQUEST");
        request(c, new Owner(p, record.generation), INSTALL);
    }
    static void requestStart(Context c, Profile p) {
        CpaRuntime.requireWorker();
        CpaStore.Record record = CpaStore.peek(c, p);
        if (record == null || !CpaStore.isCurrent(c, p, record)) throw new IllegalStateException("CPA_NOT_INITIALIZED");
        request(c, new Owner(p, record.generation), START);
    }
    static void requestStop(Context c, Profile p) {
        CpaRuntime.requireWorker();
        String generation = CpaRuntime.ownedGeneration(p);
        if (generation == null) {
            CpaStore.Record record = CpaStore.peek(c, p);
            if (record == null) return;
            generation = record.generation;
        }
        // An unreadable custody record does not prevent stopping this exact cached owned entry.
        request(c, new Owner(p, generation), STOP);
    }
    static String identityKey(int n, long createdAt, String generation) {
        if (n < 1 || n > 65535 - 18317 || createdAt < 0 || generation == null)
            throw new IllegalArgumentException("CPA_STALE_REQUEST");
        try { if (!UUID.fromString(generation).toString().equals(generation)) throw new IllegalArgumentException(); }
        catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("CPA_STALE_REQUEST"); }
        return n + ":" + createdAt + ":" + generation;
    }
    private static void request(Context c, Owner owner, String action) {
        CpaRuntime.port(owner.profile);
        synchronized (Profile.class) {
            Profile now = Profile.find(c, owner.profile.n);
            if (now == null || now.createdAt != owner.profile.createdAt || CpaRuntime.deleting(now.n))
                throw new IllegalStateException("CPA_STALE_REQUEST");
        }
        Intent intent = new Intent(c, CpaService.class).setAction(action).putExtra("profile", owner.profile.n)
                .putExtra("created", owner.profile.createdAt).putExtra("generation", owner.generation);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(intent); else c.startService(intent);
    }
    private boolean valid(Owner owner, boolean stop) {
        Profile now = Profile.find(this, owner.profile.n);
        if (now == null || now.createdAt != owner.profile.createdAt || CpaRuntime.deleting(now.n)) return false;
        if (stop && owner.generation.equals(CpaRuntime.ownedGeneration(owner.profile))) return true;
        try {
            CpaStore.Record current = CpaStore.peek(this, owner.profile);
            return current != null && current.generation.equals(owner.generation) && CpaStore.isCurrent(this, owner.profile, current);
        } catch (RuntimeException unavailable) { return false; }
    }
    @Override public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= 26) ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Local CPA core", NotificationManager.IMPORTANCE_LOW));
        startForeground(NOTIFICATION, notification("Preparing requested local core", null));
        PowerManager manager = (PowerManager) getSystemService(POWER_SERVICE);
        if (manager != null) { wake = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mobilecodex:cpa-local"); wake.setReferenceCounted(false); }
        CpaRuntime.setListener((n, snapshot) -> main.post(() -> {
            if (destroyed) return;
            states.put(n, snapshot);
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(NOTIFICATION,
                    notification("Account " + n + " · " + snapshot.state.name(), owners.get(n)));
            finishIfIdle();
        }));
    }
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        lastStartId = startId;
        if (intent == null || !(START.equals(intent.getAction()) || STOP.equals(intent.getAction()) || INSTALL.equals(intent.getAction()))) {
            finishIfIdle(); return START_NOT_STICKY;
        }
        final int n = intent.getIntExtra("profile", -1);
        final long created = intent.getLongExtra("created", -1);
        final String generation = intent.getStringExtra("generation"), action = intent.getAction(), key;
        try { key = identityKey(n, created, generation); }
        catch (IllegalArgumentException stale) { CpaInstallLog.step(this, n, "service.skip", "invalid request identity"); finishIfIdle(); return START_NOT_STICKY; }
        // Before ANY stop side-effect, require the SAME cached/pending identity, not merely n.
        if (STOP.equals(action)) {
            Owner owner = owners.get(n);
            if (owner != null && owner.key.equals(key)) {
                stopRequested.add(key);
                CpaRuntime.cancel(this, owner.profile, generation);
            } else if (pending.contains(key)) stopRequested.add(key);
        }
        if (!pending.add(key)) { CpaInstallLog.step(this, n, "service.skip", "same request already pending"); return START_NOT_STICKY; }
        try {
            worker.execute(() -> {
                Owner owner = null;
                try {
                    Profile profile = Profile.find(this, n);
                    if (profile == null || profile.createdAt != created || destroyed) {
                        CpaInstallLog.step(this, n, "service.skip", action.substring(action.lastIndexOf('.') + 1) + ": account changed or service stopping");
                        return;
                    }
                    owner = new Owner(profile, generation);
                    if (!valid(owner, STOP.equals(action))) {
                        CpaInstallLog.step(this, n, "service.skip", action.substring(action.lastIndexOf('.') + 1) + ": setup record missing, unreadable or a different generation");
                        return;
                    }
                    CpaInstallLog.step(this, n, "service.run", action.substring(action.lastIndexOf('.') + 1));
                    owners.put(n, owner);
                    if (wake != null) wake.acquire(INSTALL.equals(action) ? 150000 : 25000);
                    CpaRuntime.Snapshot state;
                    if (stopRequested.remove(key) || STOP.equals(action)) state = CpaRuntime.stop(this, profile, generation);
                    else if (INSTALL.equals(action)) state = CpaRuntime.install(this, profile, null,
                            () -> stopRequested.contains(key) || destroyed, generation);
                    else state = CpaRuntime.start(this, profile, () -> stopRequested.contains(key) || destroyed, generation);
                    if (stopRequested.remove(key)) state = CpaRuntime.stop(this, profile, generation);
                    CpaInstallLog.step(this, n, "service.result", state.state.name() + " · " + state.reason);
                    // Tami AC53104B: the start diagnostic (exit code + redacted core tail) must reach the
                    // Genie install log too; the on-screen copy alone is invisible to the agent.
                    CpaInstallLog.diagnostic(this, n, state.diagnostic);
                    synchronized (Profile.class) {
                        if (valid(owner, STOP.equals(action))) CpaRuntime.recordServiceResult(profile, generation, state);
                        else CpaInstallLog.step(this, n, "service.result", "not recorded: setup changed during the operation");
                    }
                } catch (RuntimeException failure) {
                    CpaInstallLog.step(this, n, "service.fail", CpaRuntime.failureCode(failure));
                    synchronized (Profile.class) {
                        if (owner != null && valid(owner, STOP.equals(action))) CpaRuntime.recordServiceResult(owner.profile, generation,
                                new CpaRuntime.Snapshot(CpaRuntime.State.FAILED, CpaRuntime.Reason.SERVICE_DENIED, 18317 + n));
                    }
                } finally {
                    pending.remove(key); stopRequested.remove(key);
                    if (wake != null && wake.isHeld()) wake.release();
                    main.post(this::finishIfIdle);
                }
            });
        } catch (RejectedExecutionException full) {
            CpaInstallLog.step(this, n, "service.skip", "request queue full");
            pending.remove(key); stopRequested.remove(key); finishIfIdle();
        }
        return START_NOT_STICKY;
    }
    private Notification notification(String text, Owner owner) {
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        builder.setSmallIcon(android.R.drawable.stat_notify_sync).setContentTitle("Mobile Codex · local CPA")
                .setContentText(text).setOngoing(true).setOnlyAlertOnce(true);
        if (owner != null) {
            Intent stop = new Intent(this, CpaService.class).setAction(STOP)
                    .setData(android.net.Uri.parse("mobilecodex-cpa://stop/" + owner.key)).putExtra("profile", owner.profile.n)
                    .putExtra("created", owner.profile.createdAt).putExtra("generation", owner.generation);
            PendingIntent action = PendingIntent.getService(this, owner.key.hashCode(), stop,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            builder.addAction(android.R.drawable.ic_media_pause, "Stop this core", action);
        }
        return builder.build();
    }
    private void finishIfIdle() {
        boolean running = false;
        for (CpaRuntime.Snapshot state : states.values()) if (state.state == CpaRuntime.State.RUNNING || state.state == CpaRuntime.State.STARTING) running = true;
        if (!running && pending.isEmpty()) { stopForeground(true); stopSelfResult(lastStartId); }
    }
    @Override public void onDestroy() {
        destroyed = true; CpaRuntime.setListener(null); worker.shutdownNow();
        for (Owner owner : owners.values()) CpaRuntime.cancel(this, owner.profile, owner.generation);
        Thread cleanup = new Thread(() -> {
            for (Owner owner : owners.values()) CpaRuntime.stop(getApplicationContext(), owner.profile, owner.generation);
        }, "cpa-service-stop"); cleanup.start();
        if (wake != null && wake.isHeld()) wake.release();
        stopForeground(true); super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }
}
