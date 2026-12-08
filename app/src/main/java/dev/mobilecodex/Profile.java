package dev.mobilecodex;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * One signed-in account = one real Linux user `codex<N>` (uid/gid 10000+N, home /home/codex<N>)
 * inside the shared rootfs. The codex binary is shared; HOME and CODEX_HOME are not.
 * The store (filesDir/profiles.json) holds no secrets: just n, a display label and a timestamp.
 */
final class Profile {
    final int n;
    String label;
    final long createdAt;

    Profile(int n, String label, long createdAt) {
        this.n = n;
        this.label = label;
        this.createdAt = createdAt;
    }

    String user() { return "codex" + n; }
    int uid() { return 10000 + n; }
    String home() { return "/home/" + user(); }
    String codexHome() { return home() + "/.codex"; }
    String workDir() { return home() + "/work"; }
    File hostHome(Context c) { return new File(Linux.rootfs(c), "home/" + user()); }
    /** Existence checks only; auth.json is never read. */
    File authFile(Context c) { return new File(hostHome(c), ".codex/auth.json"); }
    boolean signedIn(Context c) { return authFile(c).exists(); }
    String displayLabel() { return label == null || label.isEmpty() ? "Account " + n : label; }

    // ------------------------------------------------------------ store

    private static File store(Context c) { return new File(c.getFilesDir(), "profiles.json"); }

    static synchronized List<Profile> load(Context c) {
        List<Profile> out = new ArrayList<>();
        File f = store(c);
        if (!f.exists()) return out;
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 1 << 20)];
            int off = 0, n;
            while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) off += n;
            JSONArray a = new JSONArray(new String(buf, 0, off, StandardCharsets.UTF_8));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                int pn = o.optInt("n", 0);
                if (pn > 0) out.add(new Profile(pn, o.optString("label", ""), o.optLong("createdAt", 0)));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static synchronized void save(Context c, List<Profile> list) {
        try {
            JSONArray a = new JSONArray();
            for (Profile p : list) {
                JSONObject o = new JSONObject();
                o.put("n", p.n);
                o.put("label", p.label == null ? "" : p.label);
                o.put("createdAt", p.createdAt);
                a.put(o);
            }
            File f = store(c), tmp = new File(c.getFilesDir(), "profiles.json.tmp");
            try (OutputStream out = new FileOutputStream(tmp)) {
                out.write(a.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f); }
        } catch (Exception ignored) {
        }
    }

    static synchronized Profile find(Context c, int n) {
        for (Profile p : load(c)) if (p.n == n) return p;
        return null;
    }

    static synchronized Profile add(Context c, int n) {
        if (CpaRuntime.deleting(n)) throw new IllegalStateException("CPA_REMOVAL_BUSY");
        List<Profile> list = load(c);
        for (Profile p : list) if (p.n == n) return p;
        Profile p = new Profile(n, "", System.currentTimeMillis());
        list.add(p);
        save(c, list);
        return p;
    }

    static void remove(Context c, int n) {
        CpaRuntime.RemovalGuard held = CpaRuntime.activeRemoval(n);
        if (held == null) {
            Profile current = find(c, n);
            if (current == null) return; // idempotent failed-create cleanup
            // An n-only legacy fallback has no authority to erase a live CPA generation.
            if (CpaRuntime.hasCpaState(c, n)) throw new IllegalStateException("CPA_REMOVAL_GUARD_REQUIRED");
            try (CpaRuntime.RemovalGuard guard = CpaRuntime.beginProfileRemoval(c, n, current.createdAt)) { remove(c, n); }
            return;
        }
        CpaRuntime.checkRemoval(c, held);
        synchronized (Profile.class) {
            CpaRuntime.checkRemoval(c, held);
            if (find(c, n) == null) return;
            List<Profile> list = load(c);
            for (int i = list.size() - 1; i >= 0; i--) if (list.get(i).n == n) list.remove(i);
            save(c, list);
            if (find(c, n) != null) throw new IllegalStateException("CPA_PROFILE_REMOVE_FAILED");
            Opener.history(c).clear(n); // a later account reusing codexN must not inherit this one's open history
            // the APIPlan dashboard keeps its owner key in WebView localStorage: drop it with the account
            try { new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> android.webkit.WebStorage.getInstance().deleteAllData()); } catch (Exception ignored) {}
        }
        // The OUTER guard stays held across physical removal and this record update; only its close releases it.
    }

    /** Label = the account email from account/read; kept in app-private storage only, never logged. */
    static synchronized void setLabel(Context c, int n, String label) {
        if (label == null || label.isEmpty()) return;
        List<Profile> list = load(c);
        boolean changed = false;
        for (Profile p : list) if (p.n == n && !label.equals(p.label)) { p.label = label; changed = true; }
        if (changed) save(c, list);
    }

    /** Next free N: above every stored profile and every existing /home/codex<N>, so uids are never reused while a home survives. */
    static int nextN(Context c) {
        int max = 0;
        for (Profile p : load(c)) max = Math.max(max, p.n);
        for (int n : homeNumbers(c)) max = Math.max(max, n);
        return max + 1;
    }

    static List<Integer> homeNumbers(Context c) {
        List<Integer> out = new ArrayList<>();
        String[] names = new File(Linux.rootfs(c), "home").list();
        if (names == null) return out;
        for (String s : names) {
            if (!s.matches("codex[0-9]{1,4}")) continue;
            int n = Integer.parseInt(s.substring(5));
            if (n > 0) out.add(n);
        }
        return out;
    }

    // ------------------------------------------------------------ Linux user lifecycle (run as root)

    /** Creates codex<N> (if missing) with a clean home, a .codex dir and a work dir. Sets U, H, ID. */
    private static String ensureUser(int n) {
        String u = "codex" + n;
        int id = 10000 + n;
        return "set -e; U=" + u + "; H=/home/" + u + "; ID=" + id + "; "
                + "chmod 1777 /tmp; if [ -f /usr/local/bin/codex ]; then chmod 755 /usr/local/bin/codex; fi; mkdir -p /home; "
                + "if ! id -u $U >/dev/null 2>&1; then "
                + "grep -q \"^$U:\" /etc/group || addgroup -g $ID $U; "
                + "adduser -D -h $H -s /bin/sh -u $ID -G $U $U; "
                + "fi; "
                + "mkdir -p $H/.codex $H/work $H/.tmp; ";
    }

    /** Sandbox config (landlock/seccomp do not work under proot), ownership, private home. */
    private static String finishUser() {
        return "C=$H/.codex/config.toml; "
                + "if ! grep -qs '^sandbox_mode' $C; then "
                + "{ echo 'sandbox_mode = \"danger-full-access\"'; cat $C 2>/dev/null || true; } > $C.new; mv $C.new $C; fi; "
                + "chown -R $ID:$ID $H || true; chmod 700 $H || true; "
                + "echo MC_OK $(id -u $U):$(id -g $U)";
    }

    static String createScript(int n) { return ensureUser(n) + finishUser(); }

    /** Same user creation via the shared migrate.sh (installed by Migrations); falls back to the inline script. */
    static String createScriptShared(int n) {
        return "if [ -f /usr/local/lib/mobilecodex/migrate.sh ]; then sh /usr/local/lib/mobilecodex/migrate.sh create " + n
                + "; else " + createScript(n).replace("set -e; ", "") + "; fi";
    }

    /** Moves the pre-accounts root login (/root/.codex, /root/work) into codex1. auth.json is moved, never read. */
    static String migrateScript() {
        return ensureUser(1)
                + "if [ -d /root/.codex ]; then "
                + "for f in /root/.codex/* /root/.codex/.[!.]*; do [ -e \"$f\" ] || continue; b=${f##*/}; "
                + "rm -rf \"$H/.codex/$b\"; mv \"$f\" \"$H/.codex/$b\"; done; "
                + "rmdir /root/.codex 2>/dev/null || true; fi; "
                + "if [ -d /root/work ]; then "
                + "for f in /root/work/* /root/work/.[!.]*; do [ -e \"$f\" ] || continue; b=${f##*/}; "
                + "[ -e \"$H/work/$b\" ] || mv \"$f\" \"$H/work/$b\"; done; fi; "
                + finishUser();
    }

    // ------------------------------------------------------------ ownership (USERLAND proot meta files)

    /*
     * The USERLAND proot keeps each file's emulated owner and mode in "<dir>/.proot-meta-file.<name>", text
     * "<octal mode>\n<uid>\n<gid>\n" (fake_id0/helper_functions.c write_meta_file/read_meta_file); a file
     * without one counts as owned by whoever asks, mode 755. Files from before USERLAND (the rootfs, a migrated
     * login) have none, so the app writes them itself: the home 0700 and everything in it owned by the user.
     * Files codex creates later get their meta file from proot (owner = the user running it).
     */
    static final String META = ".proot-meta-file.";
    private static final int STAMP_VERSION = 1;

    private static File stampMarker(Context c, int n) { return new File(c.getFilesDir(), ".owned-codex" + n + "-v" + STAMP_VERSION); }

    /** chown -R codex<N> + chmod 700 on the home, done on the host side. Idempotent; full walk once per home. */
    static void own(Context c, Profile p, boolean force) {
        File home = p.hostHome(c);
        if (!home.isDirectory()) return;
        File homes = home.getParentFile();
        new File(home, ".tmp").mkdirs(); // TMPDIR, so temp files stay inside the private home
        writeMeta(homes.getParentFile(), "home", 0755, 0); // /home: root, 755
        writeMeta(homes, p.user(), 0700, p.uid());      // /home/codex<N>: the user, 700
        if (!force && stampMarker(c, p.n).exists()) return;
        walk(home, p.uid());
        try { new java.io.FileOutputStream(stampMarker(c, p.n)).close(); } catch (Exception ignored) {}
    }

    private static void walk(File dir, int uid) {
        String[] names = dir.list();
        if (names == null) return;
        for (String name : names) {
            if (name.startsWith(META)) continue;
            File f = new File(dir, name);
            boolean isDir, isLink, exec;
            try {
                android.system.StructStat st = android.system.Os.lstat(f.getPath());
                isDir = android.system.OsConstants.S_ISDIR(st.st_mode);
                isLink = android.system.OsConstants.S_ISLNK(st.st_mode);
                exec = (st.st_mode & 0100) != 0;
            } catch (Exception e) {
                continue;
            }
            int mode = isDir ? 0700 : isLink ? 0777 : exec ? 0700 : 0600;
            Integer kept = metaMode(new File(dir, META + name));
            if (kept != null && !isDir) mode = kept & ~077; // keep the owner bits codex chose, drop group/other
            writeMeta(dir, name, mode, uid);
            if (isDir && !isLink) walk(f, uid);
        }
    }

    private static Integer metaMode(File meta) {
        if (!meta.exists()) return null;
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(meta))) {
            String l = r.readLine();
            return l == null ? null : Integer.parseInt(l.trim(), 8);
        } catch (Exception e) {
            return null;
        }
    }

    private static void writeMeta(File dir, String name, int mode, int uid) {
        if (dir == null) return;
        try (OutputStream out = new FileOutputStream(new File(dir, META + name))) {
            out.write((Integer.toOctalString(mode) + "\n" + uid + "\n" + uid + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------ ownership repair (by proot itself)

    private static final java.util.Set<Integer> repaired = java.util.concurrent.ConcurrentHashMap.newKeySet();
    static final java.util.Map<Integer, String> repairError = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<Integer, Object> repairLocks = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Strict isolation only. Blocking; once per account per app process (force = again, for diagnostics).
     * 1. host side: drop meta files inside the home that claim uid 0 (left by the root-era login and migration)
     * 2. as root under the SAME USERLAND proot: move migration leftovers of /root/.codex (codex1), chown -R the home
     *    to the user, 700 dirs / 600 files in .codex, 700 home: proot writes its own consistent meta files
     * 3. as the user: create CODEX_HOME/sessions, tmp, log and write+delete a probe file in sessions.
     * Returns null when the account can write its CODEX_HOME, else a one-line reason.
     */
    static String repair(Context c, Profile p, boolean force) {
        if (p == null || !Linux.strict) return null;
        if (!force && repaired.contains(p.n)) return repairError.get(p.n);
        // one lock PER ACCOUNT: repairing codex2 (e.g. the post-update check) must never make codex1 wait.
        // A repair only touches its own home (+ /root/.codex leftovers for codex1, + the idempotent /home record).
        synchronized (repairLocks.computeIfAbsent(p.n, k -> new Object())) {
            if (!force && repaired.contains(p.n)) return repairError.get(p.n);
            File home = p.hostHome(c);
            if (home.isDirectory()) dropRootMeta(home);
            if (home.isDirectory()) own(c, p, false); // host-side records for /home and the home itself (0700, the user)
            String rootOut = capture(Linux.sh(c, "[ -f /usr/local/lib/mobilecodex/migrate.sh ] && exec sh /usr/local/lib/mobilecodex/migrate.sh repair " + p.n + "; "
                    + "H=" + p.home() + "; ID=" + p.uid() + "; [ -d $H ] || exit 0; mkdir -p $H/.codex $H/work $H/.tmp; "
                    + (p.n == 1 ? "if [ -d /root/.codex ]; then for f in /root/.codex/* /root/.codex/.[!.]*; do [ -e \"$f\" ] || continue; "
                    + "b=${f##*/}; [ \"$b\" = auth.json ] && continue; [ -e \"$H/.codex/$b\" ] || mv \"$f\" \"$H/.codex/$b\" 2>&1; done; fi; " : "")
                    + "chown -R $ID:$ID $H 2>&1; chmod 700 $H $H/.codex 2>&1; "
                    + "find $H/.codex $H/.tmp -type d ! -name '" + META + "*' -exec chmod 700 {} + 2>&1; "
                    // never strip execute bits (Full runs binaries from CODEX_HOME/packages)
                    + "find $H/.codex -type f ! -name '" + META + "*' -exec chmod u+rw,go-rwx {} + 2>&1; "
                    + "[ -d $H/.codex/packages ] && find $H/.codex/packages -type f ! -name '" + META + "*' -exec chmod 700 {} + 2>&1; echo MC_ROOT_OK"));
            String userOut = capture(Linux.shAs(c, p, "H=\"${CODEX_HOME:-$HOME/.codex}\"; "
                    + "mkdir -p \"$H/sessions\" \"$H/tmp\" \"$H/log\" 2>&1 && touch \"$H/sessions/.mc-probe\" 2>&1 "
                    + "&& rm -f \"$H/sessions/.mc-probe\" && echo MC_USER_OK"));
            String err = null;
            if (!userOut.contains("MC_USER_OK")) {
                String last = lastLine(userOut.replace("MC_USER_OK", ""));
                err = "Account files aren't writable for " + p.user() + (last.isEmpty() ? "" : ": " + last);
            }
            repaired.add(p.n);
            if (err == null) repairError.remove(p.n); else repairError.put(p.n, err);
            if (!rootOut.contains("MC_ROOT_OK") && err != null) err += " (repair: " + lastLine(rootOut) + ")";
            return err;
        }
    }

    /** Deletes meta files under dir whose owner (2nd line) is 0. */
    private static void dropRootMeta(File dir) {
        String[] names = dir.list();
        if (names == null) return;
        for (String name : names) {
            File f = new File(dir, name);
            if (name.startsWith(META)) {
                try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f))) {
                    r.readLine();
                    String uid = r.readLine();
                    if (uid != null && "0".equals(uid.trim())) f.delete();
                } catch (Exception ignored) {}
                continue;
            }
            try {
                android.system.StructStat st = android.system.Os.lstat(f.getPath());
                if (android.system.OsConstants.S_ISDIR(st.st_mode)) dropRootMeta(f);
            } catch (Exception ignored) {}
        }
    }

    /** Owner/mode as the USERLAND proot sees it (meta file next to the path). */
    static String metaOf(File dir, String name) {
        File m = new File(dir, META + name);
        if (!m.exists()) return name + ": (no meta: anyone, 755)";
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(m))) {
            return name + ": mode " + r.readLine() + " uid " + r.readLine() + " gid " + r.readLine();
        } catch (Exception e) {
            return name + ": unreadable meta (" + e.getMessage() + ")";
        }
    }

    private static String capture(ProcessBuilder pb) {
        StringBuilder sb = new StringBuilder();
        try {
            Process pr = pb.start();
            pr.getOutputStream().close();
            try (java.io.InputStream in = pr.getInputStream()) {
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0 && sb.length() < 20000) sb.append(new String(b, 0, n, StandardCharsets.UTF_8));
            }
            pr.waitFor();
        } catch (Exception e) {
            sb.append(e.getMessage());
        }
        return Linux.stripAnsi(sb.toString());
    }

    private static String lastLine(String s) {
        String[] l = s.trim().split("\n");
        return l.length == 0 ? "" : l[l.length - 1].trim();
    }

    /** Leftovers of a removed account: its home's meta file and the stamp marker. */
    static void forget(Context c, int n) {
        new File(new File(Linux.rootfs(c), "home"), META + "codex" + n).delete();
        stampMarker(c, n).delete();
    }

    static String removeScript(int n) {
        String u = "codex" + n;
        return "deluser --remove-home " + u + " 2>/dev/null || deluser " + u + " 2>/dev/null; "
                + "delgroup " + u + " 2>/dev/null; rm -rf /home/" + u + "; "
                + "if id -u " + u + " >/dev/null 2>&1; then echo MC_FAIL; else echo MC_OK; fi";
    }
}
