package dev.mobilecodex;

import android.content.Context;
import android.os.Looper;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.AtomicFile;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Explicit generation-bound install/ownership. Never adopts a PID or an unrelated listener. */
final class CpaRuntime {
    static final String GUEST = "/run/mobilecodex-cpa";
    enum State { NOT_INSTALLED, INSTALLING, INSTALLED, STARTING, RUNNING, STOPPED,
        FOREIGN_LISTENER, CANCELLED, FAILED, RECOVERY_REQUIRED }
    enum Reason { NONE, BUSY, INVALID_PROFILE, ISOLATION_REQUIRED, NOT_INSTALLED,
        PORT_COLLISION, FOREIGN_LISTENER, PROFILE_CHANGED, CANCELLED, STORAGE,
        INSTALL_SAFETY_UNRESOLVED, IDENTITY_UNVERIFIED, START_FAILED, STOP_FAILED,
        BACKGROUND_REQUIRED, EXISTING_STATE, AUTH_REJECTED, INTEGRITY, UNSUPPORTED_ABI,
        INSUFFICIENT_STORAGE, NETWORK, SERVICE_DENIED, TIMEOUT, PROCESS_EXITED }
    static final class Snapshot {
        final State state; final String reason; final int port;
        /** Redacted, bounded tail of the core's own output for a failed start; "" otherwise. Never secrets. */
        final String diagnostic;
        Snapshot(State state, Reason reason, int port) { this(state, reason, port, ""); }
        Snapshot(State state, Reason reason, int port, String diagnostic) {
            this.state = state; this.reason = reason.name(); this.port = port; this.diagnostic = diagnostic == null ? "" : diagnostic;
        }
        @Override public String toString() { return "CpaState[" + state.name() + "]"; }
    }
    interface Progress extends CpaInstall.Progress {}
    interface Listener { void changed(int n, Snapshot snapshot); }
    private static volatile Listener listener;
    static void setListener(Listener value) { listener = value; }
    private static final Set<Integer> deleting = ConcurrentHashMap.newKeySet();
    private static final Map<Integer, RemovalGuard> removals = new ConcurrentHashMap<>();
    static boolean deleting(int n) { return deleting.contains(n); }
    static final class RemovalGuard implements AutoCloseable {
        final int n; final long createdAt; final Thread owner = Thread.currentThread();
        final Profile profile; String generation; boolean prepared; volatile boolean closed;
        RemovalGuard(int n, long createdAt, Profile profile) { this.n = n; this.createdAt = createdAt; this.profile = profile; }
        @Override public void close() {
            synchronized (Profile.class) {
                if (closed) return;
                if (owner != Thread.currentThread() || removals.get(n) != this) throw new IllegalStateException("CPA_REMOVAL_OWNER");
                closed = true; removals.remove(n, this); deleting.remove(n);
            }
        }
    }
    static RemovalGuard activeRemoval(int n) {
        RemovalGuard guard = removals.get(n);
        return guard != null && !guard.closed && guard.owner == Thread.currentThread() ? guard : null;
    }
    static void checkRemoval(Context c, RemovalGuard guard) {
        synchronized (Profile.class) {
            Profile now = Profile.find(c, guard.n);
            if (guard.closed || removals.get(guard.n) != guard || guard.owner != Thread.currentThread()
                    || (guard.createdAt == -1 ? now != null : now != null && now.createdAt != guard.createdAt))
                throw new IllegalStateException("CPA_STALE_REMOVAL");
        }
    }
    static boolean hasCpaState(Context c, int n) {
        Slot slot = slots.get(n);
        return CpaStore.hasArtifacts(c, n) || (slot != null && (slot.job != null || alive(slot.process)))
                || new File(c.getNoBackupFilesDir(), "cpa-runtime/profile-" + n).exists();
    }
    static boolean removalIdentityMatches(Profile current, int n, long expectedCreatedAt) {
        if (n <= 0 || expectedCreatedAt < -1) return false;
        return expectedCreatedAt == -1 ? current == null
                : current != null && current.n == n && current.createdAt == expectedCreatedAt;
    }
    static RemovalGuard beginProfileRemoval(Context c, int n, long expectedCreatedAt) {
        requireWorker();
        if (n <= 0 || expectedCreatedAt < -1) throw new IllegalStateException("CPA_STALE_REMOVAL");
        RemovalGuard guard;
        synchronized (Profile.class) {
            Profile now = Profile.find(c, n);
            if (!removalIdentityMatches(now, n, expectedCreatedAt)) throw new IllegalStateException("CPA_STALE_REMOVAL");
            if (removals.containsKey(n)) throw new IllegalStateException("CPA_REMOVAL_BUSY");
            guard = new RemovalGuard(n, expectedCreatedAt, now);
            removals.put(n, guard); deleting.add(n); // linearizes against Store.provision under this same lock
        }
        try {
            if (hasCpaState(c, n)) {
                if (guard.profile == null) throw new IllegalStateException("CPA_STATE_WITHOUT_PROFILE");
                cleanupRemoval(c, guard);
            }
            guard.prepared = true;
            return guard; // no-CPA case did ONLY reads + this in-memory lifecycle fence
        } catch (RuntimeException failure) { guard.close(); throw failure; }
    }
    private static final class Slot {
        final AtomicLong epoch = new AtomicLong();
        volatile CpaInstall.Job job;
        volatile CpaClient.Cancel verify;
        volatile CountDownLatch done = new CountDownLatch(0);
        volatile Process process;
        volatile String generation;
        volatile long profileCreatedAt;
        volatile Snapshot snapshot;
    }
    private static final Map<Integer, Slot> slots = new ConcurrentHashMap<>();
    private static final class Receipt {
        final String generation, digest, serverId; final long createdAt;
        Receipt(String generation, String digest, String serverId, long createdAt) {
            this.generation = generation; this.digest = digest; this.serverId = serverId; this.createdAt = createdAt;
        }
    }
    private CpaRuntime() {}

    static int port(Profile p) {
        if (p == null || p.n <= 0 || p.n > 65535 - 18317) throw new IllegalArgumentException("CPA_INVALID_PROFILE");
        int result = 18317 + p.n;
        if (result == 1455 || result == 8786 + p.n) throw new IllegalArgumentException("CPA_PORT_COLLISION");
        return result;
    }
    private static File parent(Context c, Profile p, boolean create) throws IOException {
        File base = new File(c.getNoBackupFilesDir(), "cpa-runtime");
        if (create) CpaInstall.privateDirectory(base);
        File account = new File(base, "profile-" + p.n);
        if (create) CpaInstall.privateDirectory(account);
        if (base.exists()) directory(base);
        if (account.exists()) directory(account);
        return account;
    }
    private static File directory(File file) throws IOException {
        try {
            StructStat stat = Os.lstat(file.getPath());
            if (!OsConstants.S_ISDIR(stat.st_mode) || stat.st_uid != android.os.Process.myUid()
                    || !file.getCanonicalFile().equals(file.getAbsoluteFile())) throw new IOException("private_path");
            return file;
        } catch (Exception failure) { throw new IOException("private_path"); }
    }
    private static void regular(File file) throws IOException {
        try {
            StructStat stat = Os.lstat(file.getPath());
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_uid != android.os.Process.myUid()) throw new IOException("private_file");
        } catch (Exception failure) { throw new IOException("private_file"); }
    }
    private static File generation(Context c, Profile p, String generation) throws IOException {
        if (!uuid(generation)) throw new IOException("invalid_generation");
        return new File(parent(c, p, false), generation);
    }
    private static boolean uuid(String value) {
        try { return value != null && UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException failure) { return false; }
    }
    private static Receipt receipt(Context c, Profile p) throws IOException {
        File file = new File(parent(c, p, false), "active");
        if (!file.exists()) {
            if (new File(file + ".bak").exists() || new File(file + ".new").exists()) throw new IOException("receipt_interrupted");
            return null;
        }
        regular(file);
        if (file.length() > 1024) throw new IOException("receipt_size");
        try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
            if (in.readInt() != 0x43504131 || !CpaInstall.VERSION.equals(in.readUTF())) throw new IOException("receipt_version");
            Receipt r = new Receipt(in.readUTF(), in.readUTF(), in.readUTF(), in.readLong());
            if (!uuid(r.generation) || !uuid(r.serverId) || !r.digest.matches("[0-9a-f]{64}")
                    || r.createdAt != p.createdAt || in.read() != -1) throw new IOException("receipt_identity");
            directory(generation(c, p, r.generation));
            return r;
        }
    }
    private static void receipt(Context c, Profile p, CpaStore.Record record, String digest) throws IOException {
        AtomicFile atomic = new AtomicFile(new File(parent(c, p, false), "active")); FileOutputStream stream = null;
        try {
            stream = atomic.startWrite(); Os.fchmod(stream.getFD(), 0600);
            DataOutputStream out = new DataOutputStream(stream);
            out.writeInt(0x43504131); out.writeUTF(CpaInstall.VERSION); out.writeUTF(record.generation);
            out.writeUTF(digest); out.writeUTF(record.serverId); out.writeLong(p.createdAt); out.flush();
            atomic.finishWrite(stream); stream = null;
        } catch (Exception failure) {
            if (stream != null) atomic.failWrite(stream);
            throw new IOException("receipt_write");
        }
    }
    static boolean installed(Context c, Profile p) {
        port(p);
        try {
            Receipt receipt = receipt(c, p);
            if (receipt == null) return false;
            File root = generation(c, p, receipt.generation);
            regular(new File(root, "code/cli-proxy-api")); regular(new File(root, "state/config.json"));
            return true;
        } catch (IOException failure) { return false; }
    }
    /** Local metadata/cache only: never provision, HTTP probe, binary rehash or launch on rendering. */
    static Snapshot status(Context c, Profile p) { return status(c, p, null); }
    static Snapshot status(Context c, Profile p, String expectedGeneration) {
        int port = port(p); Slot slot = slots.get(p.n);
        if (expectedGeneration != null && slot != null && slot.generation != null && !expectedGeneration.equals(slot.generation))
            return new Snapshot(State.RECOVERY_REQUIRED, Reason.PROFILE_CHANGED, port);
        if (deleting(p.n)) return new Snapshot(State.CANCELLED, Reason.PROFILE_CHANGED, port);
        if (slot != null && slot.snapshot != null) return slot.profileCreatedAt == p.createdAt
                ? slot.snapshot : new Snapshot(State.RECOVERY_REQUIRED, Reason.PROFILE_CHANGED, port);
        try {
            Receipt saved = receipt(c, p);
            if (saved != null && expectedGeneration != null && !expectedGeneration.equals(saved.generation))
                return new Snapshot(State.RECOVERY_REQUIRED, Reason.PROFILE_CHANGED, port);
            return new Snapshot(saved == null ? State.NOT_INSTALLED : State.INSTALLED, Reason.NONE, port);
        }
        catch (IOException failure) { return new Snapshot(State.RECOVERY_REQUIRED, Reason.EXISTING_STATE, port); }
    }
    private static long begin(Slot slot, CpaInstall.Job job, long createdAt) {
        synchronized (slot) {
            if (slot.job != null || alive(slot.process)) return -1;
            slot.profileCreatedAt = createdAt;
            slot.job = job; slot.done = new CountDownLatch(1); return slot.epoch.incrementAndGet();
        }
    }
    private static void finish(Slot slot, CpaInstall.Job job) {
        synchronized (slot) { if (slot.job == job) { slot.job = null; slot.verify = null; slot.done.countDown(); } }
    }
    private static boolean current(Context c, Profile p, CpaStore.Record r, Slot slot, long epoch, CpaInstall.Job job) {
        return !deleting(p.n) && !job.cancelled() && slot.epoch.get() == epoch && CpaStore.isCurrent(c, p, r);
    }
    private static void check(Context c, Profile p, CpaStore.Record r, Slot slot, long epoch, CpaInstall.Job job) throws IOException {
        if (!current(c, p, r, slot, epoch, job)) throw new IOException("cancelled");
    }
    private static Snapshot publish(int n, Slot slot, State state, Reason reason, int port) { return publish(n, slot, state, reason, port, ""); }
    private static Snapshot publish(int n, Slot slot, State state, Reason reason, int port, String diagnostic) {
        synchronized (slot) {
            if (slots.get(n) != slot) return new Snapshot(State.CANCELLED, Reason.PROFILE_CHANGED, port);
            if (deleting(n)) { state = State.CANCELLED; reason = Reason.PROFILE_CHANGED; }
            if (slot.job != null && slot.job.cancelled() && (state == State.INSTALLED || state == State.RUNNING
                    || state == State.STARTING || state == State.INSTALLING)) { state = State.CANCELLED; reason = Reason.CANCELLED; }
            Snapshot snapshot = new Snapshot(state, reason, port, diagnostic); slot.snapshot = snapshot;
            Listener target = listener;
            if (target != null) try { target.changed(n, snapshot); } catch (RuntimeException ignored) { /* observer cannot own process */ }
            return snapshot;
        }
    }
    private static Snapshot publishCurrent(Context c, Profile p, CpaStore.Record record, Slot slot, State state, Reason reason, int port) {
        return publishCurrent(c, p, record, slot, state, reason, port, "");
    }
    private static Snapshot publishCurrent(Context c, Profile p, CpaStore.Record record, Slot slot, State state, Reason reason, int port, String diagnostic) {
        synchronized (Profile.class) {
            if (record == null || !CpaStore.isCurrent(c, p, record)) return new Snapshot(State.CANCELLED, Reason.PROFILE_CHANGED, port);
            return publish(p.n, slot, state, reason, port, diagnostic);
        }
    }
    static Snapshot recordServiceResult(Profile p, Snapshot result) { return recordServiceResult(p, null, result); }
    static Snapshot recordServiceResult(Profile p, String expectedGeneration, Snapshot result) {
        Slot slot = slots.computeIfAbsent(p.n, unused -> new Slot());
        synchronized (slot) {
            if (deleting(p.n) || (slot.profileCreatedAt != 0 && slot.profileCreatedAt != p.createdAt)
                    || (expectedGeneration != null && slot.generation != null && !expectedGeneration.equals(slot.generation)))
                return new Snapshot(State.CANCELLED, Reason.PROFILE_CHANGED, port(p));
            slot.profileCreatedAt = p.createdAt;
            if (expectedGeneration != null) slot.generation = expectedGeneration;
            if (result.state == State.RUNNING && !alive(slot.process))
                return publish(p.n, slot, State.STOPPED, Reason.START_FAILED, port(p));
            return publish(p.n, slot, result.state, Reason.valueOf(result.reason), port(p), result.diagnostic);
        }
    }
    static Snapshot install(Context context, Profile p, Progress progress) {
        return install(context, p, progress, CpaArchive.NEVER);
    }
    static Snapshot install(Context context, Profile p, Progress progress, CpaArchive.Cancellation external) {
        return install(context, p, progress, external, null);
    }
    static Snapshot install(Context context, Profile p, Progress progress, CpaArchive.Cancellation external, String expectedGeneration) {
        requireWorker(); Context c = context.getApplicationContext(); int port = port(p);
        CpaInstallLog.step(c, p.n, "install.begin", "abi=" + String.join(",", android.os.Build.SUPPORTED_ABIS) + " sdk=" + android.os.Build.VERSION.SDK_INT);
        Linux.chooseProot(c);
        if (!Linux.enforcing()) { CpaInstallLog.step(c, p.n, "install.fail", "ISOLATION_REQUIRED (strict Linux-user isolation unavailable)"); return new Snapshot(State.FAILED, Reason.ISOLATION_REQUIRED, port); }
        if (deleting(p.n) || Profile.find(c, p.n) == null) { CpaInstallLog.step(c, p.n, "install.fail", "INVALID_PROFILE"); return new Snapshot(State.CANCELLED, Reason.INVALID_PROFILE, port); }
        Slot slot = slots.computeIfAbsent(p.n, unused -> new Slot()); CpaInstall.Job job = new CpaInstall.Job();
        job.external = external;
        long epoch = begin(slot, job, p.createdAt); if (epoch < 0) { CpaInstallLog.step(c, p.n, "install.fail", "BUSY (another install/start is running)"); return new Snapshot(State.FAILED, Reason.BUSY, port); }
        File fresh = null; boolean committed = false; CpaStore.Record capturedRecord = null;
        try {
            CpaStore.Record r = expectedGeneration == null ? CpaStore.provision(c, p) : CpaStore.peek(c, p);
            if (r == null || (expectedGeneration != null && !expectedGeneration.equals(r.generation))) {
                CpaInstallLog.step(c, p.n, "install.fail", r == null ? "PROFILE_CHANGED (no private setup record)" : "PROFILE_CHANGED (setup generation changed)");
                return new Snapshot(State.CANCELLED, Reason.PROFILE_CHANGED, port);
            }
            capturedRecord = r; slot.generation = r.generation;
            check(c, p, r, slot, epoch, job);
            Receipt existing = receipt(c, p);
            CpaInstallLog.step(c, p.n, "install.receipt", existing == null ? "none (fresh install)" : "present (integrity check only)");
            if (existing != null) {
                if (!existing.generation.equals(r.generation) || !existing.serverId.equals(r.serverId)) throw new IOException("existing_state");
                File root = generation(c, p, r.generation);
                if (!CpaInstall.binaryDigest(new File(root, "code/cli-proxy-api"), job).equals(existing.digest)) throw new IOException("integrity");
                return publishCurrent(c, p, capturedRecord, slot, State.INSTALLED, Reason.NONE, port);
            }
            publishCurrent(c, p, capturedRecord, slot, State.INSTALLING, Reason.NONE, port);
            CpaInstallLog.step(c, p.n, "download.start", "pinned archive, sha256 verified after download");
            try (CpaInstall.Stage stage = CpaInstall.prepare(c, job, (bytes, expected) -> {
                if (progress != null && current(c, p, r, slot, epoch, job)) progress.onProgress(bytes, expected);
            })) {
                CpaInstallLog.step(c, p.n, "download.ok", "archive verified and binary extracted");
                check(c, p, r, slot, epoch, job);
                parent(c, p, true);
                File candidate = generation(c, p, r.generation);
                // An old/interrupted generation is NEVER silently overwritten or cleaned as ours.
                if (candidate.exists()) throw new IOException("existing_state");
                Os.mkdir(candidate.getPath(), 0700);
                fresh = candidate;
                for (String child : new String[]{"code", "state", "state/home", "state/codex-home", "state/claude-home",
                        "state/oauth", "state/tmp", "state/work", "state/xdg"})
                    Os.mkdir(new File(fresh, child).getPath(), 0700);
                File binary = new File(fresh, "code/cli-proxy-api");
                Os.rename(stage.binary.getPath(), binary.getPath()); Os.chmod(binary.getPath(), 0555);
                byte[] config = initialConfig(p, r);
                try (FileOutputStream out = CpaInstall.exclusive(new File(fresh, "state/config.json"), 0600)) {
                    out.write(config); out.getFD().sync();
                } finally { Arrays.fill(config, (byte) 0); }
                check(c, p, r, slot, epoch, job);
                CpaInstallLog.step(c, p.n, "deploy.ok", "binary and private config placed");
                String root = GUEST;
                String setup = "set -eu; " + boundIdentity(fresh) + "D=" + Linux.quote(root) + "; chown 0:0 \"$D\" \"$D/code\" \"$D/code/cli-proxy-api\"; "
                        + "chmod 755 \"$D\"; chmod 555 \"$D/code\" \"$D/code/cli-proxy-api\"; "
                        + "chown -R " + p.uid() + ":" + p.uid() + " \"$D/state\"; "
                        + "find \"$D/state\" -type d -exec chmod 700 {} +; chmod 600 \"$D/state/config.json\"";
                CpaInstallLog.step(c, p.n, "setup.start", "proot ownership setup (uid " + p.uid() + ")");
                runSetup(c, p, fresh, setup, job, r);
                CpaInstallLog.step(c, p.n, "setup.ok", null);
                check(c, p, r, slot, epoch, job);
                // Generation check + nonsecret commit share the profile lifecycle lock.
                synchronized (Profile.class) { check(c, p, r, slot, epoch, job); receipt(c, p, r, stage.binaryDigest); committed = true; }
                CpaInstallLog.step(c, p.n, "install.ok", "receipt committed");
                return publishCurrent(c, p, capturedRecord, slot, State.INSTALLED, Reason.NONE, port);
            }
        } catch (Exception failure) {
            // Fixed internal code only (e.g. download_http, elf_*, ownership_setup), never a raw exception message with paths or data.
            CpaInstallLog.step(c, p.n, "install.fail", failureCode(failure) + (job.timedOut ? " (timeout)" : job.cancelled() ? " (cancelled)" : ""));
            if (alive(job.process)) {
                slot.process = job.process;
                return publishCurrent(c, p, capturedRecord, slot, State.RECOVERY_REQUIRED, Reason.STOP_FAILED, port);
            }
            if (fresh != null && !committed) try { detachAndErase(fresh); } catch (IOException ignored) { /* recovery state below, never success */ }
            return publishCurrent(c, p, capturedRecord, slot, job.cancelled() ? State.CANCELLED : State.RECOVERY_REQUIRED,
                    job.timedOut ? Reason.TIMEOUT : job.cancelled() ? Reason.CANCELLED : safeReason(failure), port);
        } finally { finish(slot, job); }
    }
    /** A fixed lowercase code from our own IOException("code") throws; anything else is reduced to its class name. */
    static String failureCode(Exception failure) {
        String message = failure.getMessage();
        if (message != null && message.matches("[a-z0-9_]{1,40}")) return message;
        if (message != null && message.matches("CPA_[A-Z0-9_]{1,40}")) return message;
        return failure.getClass().getSimpleName();
    }
    private static Reason safeReason(Exception failure) {
        String reason = failure.getMessage();
        if ("unsupported_abi".equals(reason)) return Reason.UNSUPPORTED_ABI;
        if ("insufficient_storage".equals(reason)) return Reason.INSUFFICIENT_STORAGE;
        if (failure instanceof java.net.SocketTimeoutException) return Reason.TIMEOUT;
        if ("start_failed".equals(reason)) return Reason.START_FAILED;
        if (reason != null && (reason.startsWith("archive_") || reason.startsWith("tar_") || reason.startsWith("gzip_")
                || reason.startsWith("elf_") || reason.startsWith("binary_") || reason.equals("integrity"))) return Reason.INTEGRITY;
        if (reason != null && reason.startsWith("download_")) return Reason.NETWORK;
        if ("existing_state".equals(reason)) return Reason.EXISTING_STATE;
        if ("cancelled".equals(reason)) return Reason.CANCELLED;
        return Reason.STORAGE; // no raw underlying error/cause is exposed
    }
    static Snapshot start(Context context, Profile p) { return start(context, p, CpaArchive.NEVER); }
    static Snapshot start(Context context, Profile p, CpaArchive.Cancellation external) { return start(context, p, external, null); }
    static Snapshot start(Context context, Profile p, CpaArchive.Cancellation external, String expectedGeneration) {
        requireWorker(); Context c = context.getApplicationContext(); int port = port(p);
        Linux.chooseProot(c);
        if (!Linux.enforcing()) return new Snapshot(State.FAILED, Reason.ISOLATION_REQUIRED, port);
        if (deleting(p.n) || Profile.find(c, p.n) == null) return new Snapshot(State.CANCELLED, Reason.INVALID_PROFILE, port);
        for (Profile other : Profile.load(c)) if (8786L + other.n == port) return new Snapshot(State.FAILED, Reason.PORT_COLLISION, port);
        Slot slot = slots.computeIfAbsent(p.n, unused -> new Slot());
        synchronized (slot) {
            if (alive(slot.process)) return slot.profileCreatedAt == p.createdAt && slot.snapshot != null
                    && (expectedGeneration == null || expectedGeneration.equals(slot.generation))
                    ? slot.snapshot : new Snapshot(State.FOREIGN_LISTENER, Reason.PROFILE_CHANGED, port);
        }
        CpaInstall.Job job = new CpaInstall.Job(); job.external = external; long epoch = begin(slot, job, p.createdAt);
        if (epoch < 0) return new Snapshot(State.FAILED, Reason.BUSY, port);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        java.util.concurrent.ScheduledExecutorService startTimeout = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        startTimeout.schedule(job::timeout, 15, TimeUnit.SECONDS);
        Process process = null; CpaStore.Record capturedRecord = null;
        try {
            CpaStore.Record r = CpaStore.peek(c, p);
            if (r != null && expectedGeneration != null && !expectedGeneration.equals(r.generation)) return new Snapshot(State.CANCELLED, Reason.PROFILE_CHANGED, port);
            capturedRecord = r;
            if (!available(port)) return publishCurrent(c, p, capturedRecord, slot, State.FOREIGN_LISTENER, Reason.FOREIGN_LISTENER, port);
            Receipt receipt = receipt(c, p);
            if (r == null || receipt == null) return publishCurrent(c, p, capturedRecord, slot, State.NOT_INSTALLED, Reason.NOT_INSTALLED, port);
            if (expectedGeneration != null && !expectedGeneration.equals(r.generation)) return new Snapshot(State.CANCELLED, Reason.PROFILE_CHANGED, port);
            check(c, p, r, slot, epoch, job);
            if (!receipt.generation.equals(r.generation) || !receipt.serverId.equals(r.serverId)) throw new IOException("existing_state");
            File root = directory(generation(c, p, r.generation));
            if (!CpaInstall.binaryDigest(new File(root, "code/cli-proxy-api"), job).equals(receipt.digest)) throw new IOException("integrity");
            try {
                if (repairConfig(new File(root, "state/config.json")))
                    CpaInstallLog.step(c, p.n, "config.repair", "rewrote escaped slashes the core's YAML parser rejects");
            } catch (IOException failure) {
                // Never blocks the start: the core's own output (core.out) then names what it rejects.
                CpaInstallLog.step(c, p.n, "config.repair_fail", safeStep(failure));
            }
            if (CpaStore.rejected(c, r)) return publishCurrent(c, p, capturedRecord, slot, State.RECOVERY_REQUIRED, Reason.AUTH_REJECTED, port);
            publishCurrent(c, p, capturedRecord, slot, State.STARTING, Reason.NONE, port);
            String script = "set -eu; " + boundIdentity(root) + "cd " + Linux.quote(GUEST + "/state/work") + "; exec "
                    + Linux.quote(GUEST + "/code/cli-proxy-api") + " -config " + Linux.quote(GUEST + "/state/config.json") + " -local-model";
            check(c, p, r, slot, epoch, job);
            process = bound(c, p, root, script, false).start(); job.process = process;
            synchronized (slot) { slot.process = process; slot.generation = r.generation; }
            process.getOutputStream().close();
            final CpaOutputTail tail = new CpaOutputTail(new String[]{r.managementKey, r.clientKey}, c.getApplicationInfo().dataDir)
                    .sink(CpaCoreLog.open(c, p.n, "start"));
            final Thread drain = tail.capture(process.getInputStream(), "cpa-output-tail");
            final Process owned = process;
            final long verifyDeadline = deadline;
            // Unauthenticated readiness FIRST: no key, no management auth, no PENDING target mark.
            CpaClient.Reply reply = awaitReadyThenVerify(timeoutMs -> healthz(port, timeoutMs),
                    () -> alive(owned) && current(c, p, r, slot, epoch, job), deadline, () -> {
                CpaClient.Cancel cancel = new CpaClient.Cancel(); slot.verify = cancel;
                java.util.concurrent.ScheduledExecutorService timeout = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
                timeout.schedule(cancel::cancel, Math.max(1, verifyDeadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                try {
                    CpaClient.Control base = CpaStore.control(c, p, r, port); // the actual runtime port only
                    CpaClient client = new CpaClient(port, r.generation, r.serverId, r.managementKey, new CpaClient.Control() {
                        public boolean current() { return CpaRuntime.current(c, p, r, slot, epoch, job) && base.current(); }
                        public boolean rejected() { return base.rejected(); }
                        public void reject() { base.reject(); }
                        public boolean targetRejected(int target, String id) { return base.targetRejected(target, id); }
                        public void beginTargetRequest(int target, String id) { base.beginTargetRequest(target, id); }
                        public void finishTargetRequest(int target, String id, boolean authRejected) { base.finishTargetRequest(target, id, authRejected); }
                        // Startup has no user repair consent: never auto-clear a durable target rejection.
                        public void clearTargetRejection(int target, String id) { throw new IllegalStateException("CPA_EXPLICIT_REPAIR_REQUIRED"); }
                    });
                    return client.verify(cancel); // exactly once; never retried here
                } finally { timeout.shutdownNow(); }
            });
            if (reply == null) {
                // Never ready: user cancel/deletion stays CANCELLED; otherwise no authenticated request was sent.
                if (!job.timedOut) check(c, p, r, slot, epoch, job);
                // Tami AC121394: tell an early exit (with its code + the core's last lines) from never-ready.
                boolean exited = !alive(owned);
                if (!stopExact(owned)) return publishCurrent(c, p, capturedRecord, slot, State.RECOVERY_REQUIRED, Reason.STOP_FAILED, port);
                drain.join(1000);
                String why = startDiagnostic(exited, exited ? owned.exitValue() : 0, tail.renderWithHead());
                return publishCurrent(c, p, capturedRecord, slot, State.FAILED, exited ? Reason.PROCESS_EXITED : Reason.START_FAILED, port, why);
            }
            check(c, p, r, slot, epoch, job);
            if (!alive(owned) || !reply.ok() || reply.metadata == null || !r.serverId.equals(reply.metadata.serverId)) {
                CpaInstallLog.step(c, p.n, "start.verify_fail", "alive=" + alive(owned) + " http=" + reply.status + " reason=" + reply.reason
                        + " metadata=" + (reply.metadata != null) + " serverIdMatch=" + (reply.metadata != null && r.serverId.equals(reply.metadata.serverId)));
                CpaInstallLog.tail(c, p.n, "core.out", tail.renderWithHead());
                if (!stopExact(owned)) return publishCurrent(c, p, capturedRecord, slot, State.RECOVERY_REQUIRED, Reason.STOP_FAILED, port);
                return publishCurrent(c, p, capturedRecord, slot, State.RECOVERY_REQUIRED,
                        reply.status == 401 || reply.status == 403 ? Reason.AUTH_REJECTED : Reason.IDENTITY_UNVERIFIED, port);
            }
            Snapshot ready = publishCurrent(c, p, capturedRecord, slot, State.RUNNING, Reason.NONE, port);
            if (ready.state != State.RUNNING) { stopExact(owned); return ready; }
            watch(p.n, port, slot, owned, tail, drain);
            return slot.snapshot;
        } catch (Exception failure) {
            if (process != null && !stopExact(process)) return publishCurrent(c, p, capturedRecord, slot, State.RECOVERY_REQUIRED, Reason.STOP_FAILED, port);
            return publishCurrent(c, p, capturedRecord, slot, job.cancelled() ? State.CANCELLED : State.RECOVERY_REQUIRED,
                    job.timedOut ? Reason.TIMEOUT : job.cancelled() ? Reason.CANCELLED : safeReason(failure), port,
                    "Start step failed: " + safeStep(failure));
        } finally { startTimeout.shutdownNow(); job.process = null; finish(slot, job); }
    }
    /** User-facing start failure text: exit code when it exited, then the core's redacted last lines. */
    static String startDiagnostic(boolean exited, int exitCode, String tail) {
        StringBuilder out = new StringBuilder(exited
                ? "The core exited during startup (exit code " + exitCode + ")."
                : "The core did not answer its health check within 15 seconds.");
        out.append(tail == null || tail.isEmpty() ? "\nThe core printed no output." : "\nLast core output:\n" + tail);
        return out.toString();
    }
    /** Only our own fixed internal step codes (IOException messages we throw); never a raw cause. */
    static String safeStep(Exception failure) {
        String m = failure == null ? null : failure.getMessage();
        return m != null && m.matches("[a-z_]{1,40}") ? m : failure == null ? "unknown" : failure.getClass().getSimpleName();
    }
    interface ReadinessProbe { int status(int timeoutMs); }
    /**
     * Polls the probe until HTTP 200, then calls verify EXACTLY once. Returns null (verify never
     * called) when live turns false or the deadline passes first. Pure: no Android, no network.
     */
    static <T> T awaitReadyThenVerify(ReadinessProbe probe, java.util.function.BooleanSupplier live,
                                      long deadlineNanos, java.util.concurrent.Callable<T> verify) throws Exception {
        while (live.getAsBoolean()) {
            long left = deadlineNanos - System.nanoTime();
            if (left <= 0) return null;
            int timeoutMs = (int) Math.max(1, Math.min(500, TimeUnit.NANOSECONDS.toMillis(left)));
            if (probe.status(timeoutMs) == 200) {
                if (!live.getAsBoolean() || System.nanoTime() >= deadlineNanos) return null;
                return verify.call();
            }
            long pause = Math.min(100, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            if (pause > 0) Thread.sleep(pause);
        }
        return null;
    }
    /** Unauthenticated loopback GET /healthz: no Authorization, no proxy, no redirects; -1 when unreachable. */
    static int healthz(int port, int timeoutMs) {
        java.net.HttpURLConnection h = null;
        try {
            h = (java.net.HttpURLConnection) new java.net.URL("http://127.0.0.1:" + port + "/healthz")
                    .openConnection(java.net.Proxy.NO_PROXY);
            h.setInstanceFollowRedirects(false); h.setUseCaches(false);
            h.setConnectTimeout(timeoutMs); h.setReadTimeout(timeoutMs);
            h.setRequestProperty("Connection", "close");
            int status = h.getResponseCode();
            InputStream body = status >= 400 ? h.getErrorStream() : h.getInputStream();
            if (body != null) try (InputStream in = body) {
                byte[] buffer = new byte[1024]; int total = 0, n; // bounded drain, content discarded
                while (total < 4096 && (n = in.read(buffer)) != -1) total += n;
            }
            return status;
        } catch (IOException | RuntimeException unreachable) {
            return -1;
        } finally { if (h != null) h.disconnect(); }
    }
    private static void watch(int n, int port, Slot slot, Process owned, CpaOutputTail tail, Thread drain) {
        Thread watcher = new Thread(() -> {
            try { owned.waitFor(); drain.join(1000); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            synchronized (slot) {
                if (slot.process != owned) return;
                slot.process = null;
                String out = tail.render();
                publish(n, slot, State.STOPPED, Reason.PROCESS_EXITED, port, "The core exited (exit code " + owned.exitValue() + ")."
                        + (out.isEmpty() ? "" : "\nLast core output:\n" + out));
            }
        }, "cpa-owned-exit"); watcher.setDaemon(true); watcher.start();
    }
    static String ownedGeneration(Profile p) {
        Slot slot = slots.get(p.n);
        return slot != null && slot.profileCreatedAt == p.createdAt && (slot.job != null || alive(slot.process))
                ? slot.generation : null;
    }
    static Snapshot stop(Context c, Profile p) { return stop(c, p, null); }
    static Snapshot stop(Context c, Profile p, String expectedGeneration) {
        requireWorker(); int port = port(p); Slot slot = slots.get(p.n);
        if (slot == null) {
            boolean free = available(port);
            return new Snapshot(free ? State.STOPPED : State.FOREIGN_LISTENER, free ? Reason.NONE : Reason.FOREIGN_LISTENER, port);
        }
        Process owned; CpaInstall.Job job; String generation;
        synchronized (slot) {
            if (slot.profileCreatedAt != p.createdAt || (expectedGeneration != null && !expectedGeneration.equals(slot.generation)))
                return new Snapshot(State.CANCELLED, Reason.PROFILE_CHANGED, port);
            owned = slot.process; job = slot.job; generation = slot.generation;
            cancel(c, p, expectedGeneration);
        }
        Process helper = job == null ? null : job.process;
        if (!stopExact(owned) || (helper != owned && !stopExact(helper)))
            return publish(p.n, slot, State.RECOVERY_REQUIRED, Reason.STOP_FAILED, port);
        try {
            if (!slot.done.await(3, TimeUnit.SECONDS)) return publish(p.n, slot, State.RECOVERY_REQUIRED, Reason.STOP_FAILED, port);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); return publish(p.n, slot, State.RECOVERY_REQUIRED, Reason.STOP_FAILED, port);
        }
        synchronized (slot) {
            if (slot.profileCreatedAt != p.createdAt || !Objects.equals(generation, slot.generation)
                    || (slot.job != null && slot.job != job) || (slot.process != owned && alive(slot.process)))
                return new Snapshot(State.CANCELLED, Reason.PROFILE_CHANGED, port);
            if (slot.process == owned) slot.process = null;
            if (!available(port)) return publish(p.n, slot, State.FOREIGN_LISTENER, Reason.FOREIGN_LISTENER, port);
            // Tami AC74987F: a stop with nothing to stop (e.g. service teardown right after a failed
            // start) must not overwrite the failure and its diagnostic with a blank STOPPED.
            if (owned == null && job == null && keepsFailure(slot.snapshot)) return slot.snapshot;
            return publish(p.n, slot, State.STOPPED, Reason.NONE, port);
        }
    }
    /** A failed start's result (with its diagnostic) survives a no-op stop. */
    static boolean keepsFailure(Snapshot s) {
        return s != null && !s.diagnostic.isEmpty() && (s.state == State.FAILED || s.state == State.STOPPED);
    }
    static void cancel(Context c, Profile p) { cancel(c, p, null); }
    static void cancel(Context c, Profile p, String expectedGeneration) {
        port(p); Slot slot = slots.get(p.n); if (slot == null) return;
        synchronized (slot) {
            if (slot.profileCreatedAt != p.createdAt || (expectedGeneration != null && !expectedGeneration.equals(slot.generation))) return;
            slot.epoch.incrementAndGet();
            CpaClient.Cancel verify = slot.verify; if (verify != null) verify.cancel();
            CpaInstall.Job job = slot.job;
            if (job != null) { job.cancel(); publish(p.n, slot, State.CANCELLED, Reason.CANCELLED, port(p)); }
        }
    }
    /** Compatibility only inside an identity-bound RemovalGuard; n alone is never authority. */
    static void forget(Context c, int n) {
        RemovalGuard guard = activeRemoval(n);
        if (guard == null) throw new IllegalStateException("CPA_REMOVAL_GUARD_REQUIRED");
        checkRemoval(c, guard);
        if (!guard.prepared) throw new IllegalStateException("CPA_REMOVAL_BUSY");
    }
    private static void cleanupRemoval(Context c, RemovalGuard guard) {
        Profile p = guard.profile; int n = guard.n;
        CpaStore.Record record = CpaStore.peek(c, p); // actual CPA state only; no-CPA never calls this
        Receipt saved;
        try { saved = receipt(c, p); } catch (IOException failure) { throw new IllegalStateException("CPA_DELETE_METADATA_FAILED"); }
        Slot slot = slots.get(n);
        String generation = record != null ? record.generation : saved != null ? saved.generation : null;
        if (slot != null && (slot.job != null || alive(slot.process)) && (slot.profileCreatedAt != guard.createdAt
                || (slot.generation != null && !Objects.equals(generation, slot.generation))
                || (alive(slot.process) && slot.generation == null))) throw new IllegalStateException("CPA_STALE_REMOVAL");
        if (record != null && saved != null && !record.generation.equals(saved.generation)) throw new IllegalStateException("CPA_STALE_REMOVAL");
        guard.generation = generation;
        if (saved != null && (slot == null || !alive(slot.process)) && !available(port(p))) throw new IllegalStateException("CPA_UNOWNED_CORE");
        cancel(c, p);
        if (slot != null) {
            publish(n, slot, State.CANCELLED, Reason.PROFILE_CHANGED, port(p));
            Process owned = slot.process;
            CpaInstall.Job job = slot.job; Process helper = job == null ? null : job.process;
            if (!stopExact(owned) || (helper != owned && !stopExact(helper))) throw new IllegalStateException("CPA_STOP_FAILED");
            try { if (!slot.done.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("CPA_CANCEL_PENDING"); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException("CPA_CANCEL_PENDING"); }
        }
        synchronized (Profile.class) {
            checkRemoval(c, guard);
            Profile now = Profile.find(c, n);
            if (now == null || now.createdAt != guard.createdAt) throw new IllegalStateException("CPA_STALE_REMOVAL");
            CpaStore.Record current = CpaStore.peek(c, p);
            if (record == null ? current != null : current == null || !record.generation.equals(current.generation))
                throw new IllegalStateException("CPA_STALE_REMOVAL");
            if (record != null) CpaStore.clear(c, n); // same captured UUID only; NEVER clear absent/no-CPA custody
        }
        try {
            if (generation != null) {
                File root = generation(c, p, generation);
                if (root.exists()) detachAndErase(root);
                File metadata = new File(root.getParentFile(), Profile.META + root.getName());
                if (metadata.exists() && !metadata.delete()) throw new IOException("cleanup_metadata");
            }
            File active = new File(parent(c, p, false), "active");
            new AtomicFile(active).delete();
            if (active.exists() || new File(active + ".bak").exists() || new File(active + ".new").exists()) throw new IOException("cleanup_receipt");
            File account = parent(c, p, false); File[] remaining = account.listFiles();
            if (remaining != null && remaining.length != 0) throw new IOException("cleanup_interrupted_generation");
            if (account.exists() && !account.delete()) throw new IOException("cleanup_account");
            slots.remove(n);
        } catch (IOException failure) { throw new IllegalStateException("CPA_DELETE_FAILED"); }
    }

    private static String boundIdentity(File root) throws IOException {
        try {
            StructStat source = Os.lstat(directory(root).getPath());
            // Detect a skipped/misdirected bind BEFORE setup-only root changes ownership. This is
            // an inode/device observation, not a claim that canonical prechecks prove race safety.
            return "test ! -L " + Linux.quote(GUEST) + "; test \"$(stat -c '%i:%d' " + Linux.quote(GUEST)
                    + ")\" = " + Linux.quote(source.st_ino + ":" + source.st_dev) + "; ";
        } catch (Exception failure) { throw new IOException("bind_identity"); }
    }
    /** Approved ADR: ONLY this profile-generation host source is bound, never custody/no-backup parent. */
    static ProcessBuilder bound(Context c, Profile p, File root, String script, boolean setupOnly) throws IOException {
        if (!Linux.enforcing()) throw new IOException("isolation_required");
        directory(root);
        if (!root.getParentFile().equals(parent(c, p, false)) || !uuid(root.getName())) throw new IOException("bind_source");
        ProcessBuilder builder = Linux.shAs(c, setupOnly ? null : p, script);
        List<String> command = new ArrayList<>(builder.command());
        bindArguments(command, root.getCanonicalPath(), p.uid(), setupOnly);
        builder.command(command);
        builder.environment().clear();
        for (String variable : Linux.hostEnv(c)) {
            int at = variable.indexOf('='); builder.environment().put(variable.substring(0, at), variable.substring(at + 1));
        }
        if (!Linux.enforcing()) throw new IOException("isolation_required");
        return builder;
    }
    static void bindArguments(List<String> args, String canonicalSource, int uid, boolean setupOnly) throws IOException {
        if (uid < 10001 || canonicalSource == null || !canonicalSource.startsWith("/")
                || canonicalSource.indexOf(':') >= 0 || canonicalSource.indexOf('\n') >= 0) throw new IOException("bind_input");
        int env = args.indexOf("/usr/bin/env");
        if (env < 1 || env != args.lastIndexOf("/usr/bin/env") || env + 1 >= args.size() || !"-i".equals(args.get(env + 1)))
            throw new IOException("unexpected_proot_args");
        List<String> before = args.subList(0, env);
        int rootAt = before.indexOf("-r");
        if (!args.get(0).endsWith("/libproot.so") || rootAt < 1 || rootAt != before.lastIndexOf("-r")
                || rootAt + 1 >= env || !args.get(rootAt + 1).startsWith("/")) throw new IOException("unexpected_rootfs");
        if (setupOnly) { if (!before.contains("-0") || before.contains("-i")) throw new IOException("unexpected_identity"); }
        else {
            int identity = before.indexOf("-i");
            if (before.contains("-0") || identity < 0 || identity != before.lastIndexOf("-i") || identity + 1 >= env
                    || !(uid + ":" + uid).equals(args.get(identity + 1))) throw new IOException("unexpected_identity");
        }
        for (int i = 0; i < env; i++) if ("-b".equals(args.get(i)) && i + 1 < env && args.get(i + 1).contains(GUEST))
            throw new IOException("duplicate_bind");
        int working = before.indexOf("-w");
        if (working < 0 || working + 1 >= env) throw new IOException("unexpected_workdir");
        args.set(working + 1, GUEST + "/state/work");
        int shell = args.indexOf("/bin/sh");
        if (shell < env + 2 || shell + 2 >= args.size() || shell != args.lastIndexOf("/bin/sh")
                || !"-c".equals(args.get(shell + 1))) throw new IOException("unexpected_shell");
        Set<String> allowedEnv = new HashSet<>(Arrays.asList("HOME", "USER", "LOGNAME", "CODEX_HOME", "TMPDIR",
                "TERM", "LANG", "PATH", "BROWSER", "NO_COLOR", "SSL_CERT_FILE", "SSL_CERT_DIR"));
        Set<String> seenEnv = new HashSet<>();
        for (int i = env + 2; i < shell; i++) {
            String value = args.get(i);
            int equal = value.indexOf('=');
            if (equal < 1 || !allowedEnv.contains(value.substring(0, equal)) || !seenEnv.add(value.substring(0, equal)))
                throw new IOException("unexpected_environment");
            if (value.startsWith("HOME=")) args.set(i, "HOME=" + GUEST + "/state/home");
            else if (value.startsWith("CODEX_HOME=")) args.set(i, "CODEX_HOME=" + GUEST + "/state/codex-home");
            else if (value.startsWith("TMPDIR=")) args.set(i, "TMPDIR=" + GUEST + "/state/tmp");
            else if (value.startsWith("BROWSER=")) args.set(i, "BROWSER=/bin/false");
        }
        if (!seenEnv.containsAll(Arrays.asList("HOME", "USER", "LOGNAME")) || (!setupOnly && !seenEnv.contains("CODEX_HOME")))
            throw new IOException("missing_private_environment");
        args.addAll(shell, Arrays.asList("CLAUDE_CONFIG_DIR=" + GUEST + "/state/claude-home",
                "XDG_CONFIG_HOME=" + GUEST + "/state/xdg", "WRITABLE_PATH=" + GUEST + "/state/work"));
        // setup root has no original CODEX_HOME; add the same empty private path explicitly.
        if (setupOnly) args.add(shell, "CODEX_HOME=" + GUEST + "/state/codex-home");
        args.add(env, "-b"); args.add(env + 1, canonicalSource + ":" + GUEST);
    }
    private static void runSetup(Context c, Profile p, File root, String script, CpaInstall.Job job, CpaStore.Record r) throws Exception {
        Process process = bound(c, p, root, script, true).start(); job.process = process;
        process.getOutputStream().close();
        // Capture (redacted, bounded) instead of discarding: a failed proot setup must say why (Tami AC71B1BA).
        CpaOutputTail tail = new CpaOutputTail(new String[]{r.managementKey, r.clientKey}, c.getApplicationInfo().dataDir)
                .sink(CpaCoreLog.open(c, p.n, "setup"));
        Thread drain = tail.capture(process.getInputStream(), "cpa-setup-tail");
        boolean ok = false;
        try {
            boolean finished = waitExact(process, 8000);
            if (!finished) { CpaInstallLog.step(c, p.n, "setup.fail", "did not finish within 8 s"); throw new IOException("ownership_setup"); }
            int code = process.exitValue();
            if (code != 0) { CpaInstallLog.step(c, p.n, "setup.fail", "exit code " + code); throw new IOException("ownership_setup"); }
            CpaArchive.check(job);
            ok = true;
        } finally {
            boolean stopped = stopExact(process);
            drain.join(500); job.process = null;
            if (!ok) CpaInstallLog.tail(c, p.n, "setup.out", tail.render());
            if (!stopped) throw new IOException("setup_stop_failed");
        }
    }
    private static void detachAndErase(File root) throws IOException {
        try {
            File detached = new File(directory(root.getParentFile()), "deleted-" + UUID.randomUUID());
            Os.rename(root.getPath(), detached.getPath());
            // The only CPA bind referred to the old absolute source. Owned processes are stopped
            // before this detach; no guest is given this fresh host-only cleanup path.
            eraseTree(detached);
        } catch (IOException failure) { throw failure; }
        catch (Exception failure) { throw new IOException("cleanup_detach"); }
    }
    private static void eraseTree(File root) throws IOException {
        // Exclusively owned source generation, not a guest rootfs path; never follows links.
        try {
            StructStat st = Os.lstat(root.getPath());
            if (OsConstants.S_ISDIR(st.st_mode)) {
                File[] children = root.listFiles(); if (children == null) throw new IOException("cleanup_list");
                for (File child : children) eraseTree(child);
            }
            if (!root.delete()) throw new IOException("cleanup_delete");
        } catch (IOException failure) { throw failure; }
        catch (Exception failure) { throw new IOException("cleanup_path"); }
    }
    static boolean alive(Process process) {
        if (process == null) return false;
        try { process.exitValue(); return false; } catch (IllegalThreadStateException expected) { return true; }
    }
    static boolean stopExact(Process process) {
        if (process == null) return true;
        try {
            process.destroy();
            if (!waitExact(process, 2000)) {
                if (android.os.Build.VERSION.SDK_INT < 26) return false;
                process.destroyForcibly(); if (!waitExact(process, 2000)) return false;
            }
            process.getInputStream().close(); process.getErrorStream().close(); process.getOutputStream().close(); return true;
        } catch (Exception failure) { return !alive(process); }
    }
    private static boolean waitExact(Process process, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (alive(process) && System.nanoTime() < deadline) Thread.sleep(20);
        return !alive(process);
    }
    static boolean available(int port) {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(false); socket.bind(new InetSocketAddress("127.0.0.1", port)); return true;
        } catch (IOException failure) { return false; }
    }
    static void requireWorker() {
        if (Looper.getMainLooper() != null && Looper.myLooper() == Looper.getMainLooper()) throw new IllegalStateException("CPA_BACKGROUND_REQUIRED");
    }
    /**
     * Tami AC561805 (core.out over the Genie Link): Android's org.json writes "/" as "\\/", which the
     * core's YAML parser rejects ("yaml: found unknown escape character"). Same JSON value, minus
     * that one escape; every other escape is kept exactly.
     */
    static String yamlSafeJson(String json) {
        StringBuilder out = new StringBuilder(json.length());
        for (int i = 0; i < json.length(); i++) {
            char ch = json.charAt(i);
            if (ch == '\\' && i + 1 < json.length()) {
                char next = json.charAt(++i);
                if (next == '/') out.append('/'); else out.append(ch).append(next);
            } else out.append(ch);
        }
        return out.toString();
    }
    /** Only our own JSON-form config is repaired; a YAML file the core rewrote is never touched. */
    static boolean needsConfigRepair(String text) {
        String t = text.trim();
        return t.startsWith("{") && !yamlSafeJson(t).equals(t);
    }
    /** Rewrites an installed config that still carries the rejected escape (installs before this fix). */
    static boolean repairConfig(File config) throws IOException {
        byte[] raw = new byte[(int) Math.min(config.length(), 1 << 20)];
        try (FileInputStream in = new FileInputStream(config)) {
            int at = 0, n;
            while (at < raw.length && (n = in.read(raw, at, raw.length - at)) > 0) at += n;
            if (at != raw.length || in.read() != -1) throw new IOException("config_repair");
        }
        String text = new String(raw, StandardCharsets.UTF_8);
        Arrays.fill(raw, (byte) 0);
        if (!needsConfigRepair(text)) return false;
        // MIND b3d7b322: back the original up first (same private dir, 0600, never overwritten).
        File backup = new File(config.getParentFile(), "config.json.before-repair");
        if (!backup.exists()) {
            byte[] original = text.getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream out = CpaInstall.exclusive(backup, 0600)) { out.write(original); out.getFD().sync(); }
            finally { Arrays.fill(original, (byte) 0); }
        }
        byte[] fixed = yamlSafeJson(text).getBytes(StandardCharsets.UTF_8);
        File tmp = new File(config.getParentFile(), "config.json.repair");
        if (tmp.exists() && !tmp.delete()) throw new IOException("config_repair");
        try (FileOutputStream out = CpaInstall.exclusive(tmp, 0600)) { out.write(fixed); out.getFD().sync(); }
        finally { Arrays.fill(fixed, (byte) 0); }
        try { Os.rename(tmp.getPath(), config.getPath()); }
        catch (Exception failure) { tmp.delete(); throw new IOException("config_repair"); }
        return true;
    }
    static byte[] initialConfig(Profile p, CpaStore.Record r) throws Exception {
        if (p.n != r.n) throw new IllegalArgumentException("CPA_INVALID_PROFILE");
        JSONObject config = new JSONObject().put("config-version", 8)
                .put("server", new JSONObject().put("server-id", r.serverId).put("host", "127.0.0.1")
                        .put("port", port(p)).put("discovery", new JSONObject().put("enabled", false))
                        .put("kv-store", new JSONObject().put("disabled", true)))
                .put("management", new JSONObject().put("allow-remote", false).put("secret-key", r.managementKey)
                        .put("disable-control-panel", true).put("disable-auto-update-panel", true))
                .put("access", new JSONObject().put("api-keys", new JSONArray().put(r.clientKey)))
                .put("oauth", new JSONObject().put("auth-dir", GUEST + "/state/oauth"))
                .put("plugins", new JSONObject().put("enabled", false))
                .put("observability", new JSONObject().put("logs", new JSONObject().put("debug", false)
                        .put("logging-to-file", false).put("request-log", false))
                        .put("usage", new JSONObject().put("usage-statistics-enabled", false))
                        .put("pprof", new JSONObject().put("enable", false)));
        return yamlSafeJson(config.toString()).getBytes(StandardCharsets.UTF_8);
    }
    static Thread discard(Process process) {
        Thread thread = new Thread(() -> {
            try (InputStream in = process.getInputStream()) { byte[] buffer = new byte[8192]; while (in.read(buffer) != -1) { /* discarded */ } }
            catch (IOException ignored) { /* exit/owned cancellation only */ }
        }, "cpa-output-discard"); thread.setDaemon(true); thread.start(); return thread;
    }
}
