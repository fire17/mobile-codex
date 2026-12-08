package dev.mobilecodex;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.system.Os;
import android.util.AtomicFile;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.UUID;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

/** Profile-private, no-backup custody. All lifecycle operations share Profile's lock. */
final class CpaStore {
    enum Reason { INVALID_RECORD, KEY_UNAVAILABLE, STORAGE_UNAVAILABLE, PROFILE_GONE }
    static final class Failure extends RuntimeException {
        final Reason reason;
        Failure(Reason reason) { super("CPA_" + reason.name()); this.reason = reason; }
    }
    static final class Record {
        final int n;
        final String generation, serverId;
        final String managementKey, clientKey;
        Record(int n, String generation, String serverId, String managementKey, String clientKey) {
            if (n <= 0 || !CpaCrypto.uuid(generation) || !CpaCrypto.uuid(serverId)
                    || !secret(managementKey) || !secret(clientKey)) throw new Failure(Reason.INVALID_RECORD);
            this.n = n; this.generation = generation; this.serverId = serverId;
            this.managementKey = managementKey; this.clientKey = clientKey;
        }
        @Override public String toString() { return "CpaRecord[private]"; }
    }
    private static final int RECORD_MARKER = 0x43504131, CLEARED = 0x43504130;
    private CpaStore() {}
    private static boolean secret(String s) {
        return s != null && s.length() >= 16 && s.length() <= 1024 && s.matches("[A-Za-z0-9_-]+");
    }
    private static String alias(int n) { return "mobilecodex.cpa.v1." + n; }
    private static File dir(Context c) { return new File(c.getNoBackupFilesDir(), "cpa-custody"); }
    private static File file(Context c, int n) { return new File(dir(c), "profile-" + n + ".enc"); }
    private static File latch(Context c, Record r) { return new File(dir(c), "rejected-" + r.n + "-" + r.generation); }
    /** Read-only absent-profile cleanup guard; never decrypts or touches Keystore. */
    static boolean hasArtifacts(Context c, int n) { return hasArtifacts(dir(c), n); }
    static boolean hasArtifacts(File custodyDir, int n) {
        synchronized (Profile.class) {
            if (n <= 0) return true;
            try {
                if (!custodyDir.exists()) return false;
                File[] children = custodyDir.listFiles();
                if (children == null) return true;
                String record = "profile-" + n + ".enc", rejection = "rejected-" + n + "-";
                for (File f : children) {
                    String name = f.getName();
                    if (name.equals(record + ".bak") || name.equals(record + ".new") || name.startsWith(rejection)) return true;
                    if (name.equals(record)) {
                        if (!f.isFile() || f.length() != 4) return true;
                        try (DataInputStream in = new DataInputStream(new FileInputStream(f))) {
                            if (in.readInt() != CLEARED || in.read() != -1) return true;
                        }
                    }
                }
                return false; // a valid CLEARED tombstone alone is not live profile state
            } catch (Exception e) { return true; }
        }
    }
    private static KeyStore keys() {
        try { KeyStore k = KeyStore.getInstance("AndroidKeyStore"); k.load(null); return k; }
        catch (Exception e) { throw new Failure(Reason.KEY_UNAVAILABLE); }
    }
    private static SecretKey key(int n, boolean create) {
        try {
            KeyStore k = keys();
            if (k.containsAlias(alias(n))) {
                java.security.Key existing = k.getKey(alias(n), null);
                if (existing instanceof SecretKey) return (SecretKey) existing;
                throw new Failure(Reason.KEY_UNAVAILABLE);
            }
            if (!create) throw new Failure(Reason.KEY_UNAVAILABLE);
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            generator.init(new KeyGenParameterSpec.Builder(alias(n), KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256).setRandomizedEncryptionRequired(true).build());
            return generator.generateKey();
        } catch (Failure e) { throw e; }
        catch (Exception e) { throw new Failure(Reason.KEY_UNAVAILABLE); }
    }
    private static boolean profileCurrent(Context c, Profile expected) {
        if (expected == null) return false;
        Profile current = Profile.find(c, expected.n);
        return current != null && current.n == expected.n && current.createdAt == expected.createdAt;
    }
    static Record peek(Context c, Profile p) {
        synchronized (Profile.class) {
            if (!profileCurrent(c, p)) throw new Failure(Reason.PROFILE_GONE);
            File f = file(c, p.n);
            // Read-only means no AtomicFile.openRead(): its backup recovery mutates disk.
            if (!f.exists()) {
                if (new File(f.getPath() + ".bak").exists() || new File(f.getPath() + ".new").exists())
                    throw new Failure(Reason.INVALID_RECORD);
                return null;
            }
            byte[] plain = null;
            try (DataInputStream in = new DataInputStream(new FileInputStream(f))) {
                if (f.length() > 20000) throw new Failure(Reason.INVALID_RECORD);
                int marker = in.readInt();
                if (marker == CLEARED && in.read() == -1) return null;
                if (marker != RECORD_MARKER) throw new Failure(Reason.INVALID_RECORD);
                String generation = in.readUTF();
                int size = in.readInt();
                if (size < 28 || size > 16384 || size != in.available()) throw new Failure(Reason.INVALID_RECORD);
                byte[] encrypted = new byte[size]; in.readFully(encrypted);
                plain = CpaCrypto.open(key(p.n, false), p.n, generation, encrypted);
                try (DataInputStream data = new DataInputStream(new ByteArrayInputStream(plain))) {
                    Record r = new Record(data.readInt(), data.readUTF(), data.readUTF(), data.readUTF(), data.readUTF());
                    if (r.n != p.n || !r.generation.equals(generation) || data.read() != -1)
                        throw new Failure(Reason.INVALID_RECORD);
                    return r;
                }
            } catch (Failure e) { throw e; }
            catch (Exception e) { throw new Failure(Reason.INVALID_RECORD); }
            finally { if (plain != null) Arrays.fill(plain, (byte) 0); }
        }
    }
    static Record provision(Context c, Profile p) {
        if (p == null || CpaRuntime.deleting(p.n)) throw new Failure(Reason.PROFILE_GONE);
        synchronized (Profile.class) {
            if (CpaRuntime.deleting(p.n)) throw new Failure(Reason.PROFILE_GONE);
            Record existing = peek(c, p);
            if (existing != null) return existing;
            Record r = new Record(p.n, UUID.randomUUID().toString(), UUID.randomUUID().toString(), random(), random());
            byte[] plain = null;
            try {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                try (DataOutputStream out = new DataOutputStream(bytes)) {
                    out.writeInt(r.n); out.writeUTF(r.generation); out.writeUTF(r.serverId);
                    out.writeUTF(r.managementKey); out.writeUTF(r.clientKey);
                }
                plain = bytes.toByteArray();
                byte[] encrypted = CpaCrypto.seal(key(p.n, true), p.n, r.generation, plain);
                ByteArrayOutputStream envelope = new ByteArrayOutputStream();
                try (DataOutputStream out = new DataOutputStream(envelope)) {
                    out.writeInt(RECORD_MARKER); out.writeUTF(r.generation); out.writeInt(encrypted.length); out.write(encrypted);
                }
                atomic(c, file(c, p.n), envelope.toByteArray());
                return r;
            } catch (Failure e) { throw e; }
            catch (Exception e) { throw new Failure(Reason.STORAGE_UNAVAILABLE); }
            finally { if (plain != null) Arrays.fill(plain, (byte) 0); }
        }
    }
    private static String random() {
        byte[] bytes = new byte[32]; new SecureRandom().nextBytes(bytes);
        StringBuilder value = new StringBuilder(64);
        for (byte b : bytes) value.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        Arrays.fill(bytes, (byte) 0); return value.toString();
    }
    static boolean isCurrent(Context c, Profile p, Record r) {
        if (p == null || CpaRuntime.deleting(p.n)) return false;
        synchronized (Profile.class) {
            if (CpaRuntime.deleting(p.n) || r == null || p.n != r.n || !profileCurrent(c, p)) return false;
            try { Record now = peek(c, p); return now != null && now.generation.equals(r.generation); }
            catch (Failure e) { return false; }
        }
    }
    static void clear(Context c, int n) {
        synchronized (Profile.class) {
            if (n <= 0) throw new Failure(Reason.PROFILE_GONE);
            // Durable tombstone invalidates every old generation BEFORE alias/file cleanup.
            atomic(c, file(c, n), new byte[]{0x43, 0x50, 0x41, 0x30});
            try { keys().deleteEntry(alias(n)); }
            catch (Exception e) { throw new Failure(Reason.KEY_UNAVAILABLE); }
            File[] files = dir(c).listFiles();
            if (files != null) for (File f : files) {
                if (f.getName().startsWith("rejected-" + n + "-") && !f.delete())
                    throw new Failure(Reason.STORAGE_UNAVAILABLE);
            }
        }
    }
    private static final Object TARGET_LOCK = new Object();
    private static File targetFile(Context c, int actualPort, String serverId) {
        if (actualPort < 1 || actualPort > 65535 || !CpaCrypto.uuid(serverId)) throw new Failure(Reason.INVALID_RECORD);
        return new File(dir(c), "target-loopback-" + actualPort + "-" + serverId + ".gate");
    }
    private static int targetState(File f) {
        if (new File(f.getPath() + ".bak").exists() || new File(f.getPath() + ".new").exists())
            throw new Failure(Reason.STORAGE_UNAVAILABLE);
        if (!f.exists()) return 0;
        try (FileInputStream in = new FileInputStream(f)) {
            int state = in.read();
            if (state < 0 || state > 2 || in.read() != -1) throw new Failure(Reason.STORAGE_UNAVAILABLE);
            return state;
        } catch (Exception e) { throw new Failure(Reason.STORAGE_UNAVAILABLE); }
    }
    /** Actual endpoint+expected UUID custody; independent of profile/generation lifetime. */
    static CpaClient.Control control(Context context, Profile p, Record r, int actualPort) {
        if (p == null || r == null || p.n != r.n) throw new Failure(Reason.INVALID_RECORD);
        File target = targetFile(context, actualPort, r.serverId);
        Context c = context.getApplicationContext();
        return new CpaClient.Control() {
            private void targetMatches(int port, String id) {
                if (port != actualPort || !r.serverId.equals(id)) throw new Failure(Reason.INVALID_RECORD);
            }
            public boolean current() { return isCurrent(c, p, r); }
            public boolean rejected() { return CpaStore.rejected(c, r); }
            public void reject() { CpaStore.reject(c, r); }
            public boolean targetRejected(int port, String id) {
                targetMatches(port, id);
                synchronized (TARGET_LOCK) {
                    try { return targetState(target) != 0; }
                    catch (Failure e) { return true; }
                }
            }
            public void beginTargetRequest(int port, String id) {
                targetMatches(port, id);
                synchronized (TARGET_LOCK) {
                    if (targetState(target) != 0) throw new Failure(Reason.STORAGE_UNAVAILABLE);
                    atomic(c, target, new byte[]{1}); // pending before ANY wire dispatch
                }
            }
            public void finishTargetRequest(int port, String id, boolean authRejected) {
                targetMatches(port, id);
                synchronized (TARGET_LOCK) {
                    int prior = targetState(target);
                    if (!authRejected && prior == 2) return; // never undo an observed rejection
                    atomic(c, target, new byte[]{(byte) (authRejected ? 2 : 0)});
                }
            }
            public void clearTargetRejection(int port, String id) {
                targetMatches(port, id);
                synchronized (TARGET_LOCK) {
                    // Caller is CpaClient.explicitRetry after explicit user repair consent.
                    atomic(c, target, new byte[]{0});
                    if (targetState(target) != 0) throw new Failure(Reason.STORAGE_UNAVAILABLE);
                }
            }
        };
    }
    static boolean rejected(Context c, Record r) {
        synchronized (Profile.class) {
            if (!isCurrent(c, Profile.find(c, r.n), r)) return true;
            File f = latch(c, r);
            return f.exists() || new File(f.getPath() + ".bak").exists() || new File(f.getPath() + ".new").exists();
        }
    }
    static void reject(Context c, Record r) {
        synchronized (Profile.class) {
            if (isCurrent(c, Profile.find(c, r.n), r)) atomic(c, latch(c, r), new byte[]{1});
        }
    }
    /** Explicit repair/retry action ONLY; never call from navigation or lifecycle rendering. */
    static void clearRejection(Context c, Record r) {
        synchronized (Profile.class) {
            if (!isCurrent(c, Profile.find(c, r.n), r)) throw new Failure(Reason.PROFILE_GONE);
            AtomicFile f = new AtomicFile(latch(c, r)); f.delete();
            if (rejected(c, r)) throw new Failure(Reason.STORAGE_UNAVAILABLE);
        }
    }
    private static void atomic(Context c, File f, byte[] bytes) {
        AtomicFile atomic = new AtomicFile(f); FileOutputStream out = null;
        try {
            File d = dir(c);
            if (!d.isDirectory() && !d.mkdirs()) throw new Failure(Reason.STORAGE_UNAVAILABLE);
            Os.chmod(d.getPath(), 0700);
            out = atomic.startWrite(); Os.fchmod(out.getFD(), 0600);
            out.write(bytes); out.getFD().sync(); atomic.finishWrite(out); out = null;
            Os.chmod(f.getPath(), 0600);
        } catch (Exception e) {
            if (out != null) atomic.failWrite(out);
            throw new Failure(Reason.STORAGE_UNAVAILABLE);
        }
    }
}
