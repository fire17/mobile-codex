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
        List<Profile> list = load(c);
        for (Profile p : list) if (p.n == n) return p;
        Profile p = new Profile(n, "", System.currentTimeMillis());
        list.add(p);
        save(c, list);
        return p;
    }

    static synchronized void remove(Context c, int n) {
        List<Profile> list = load(c);
        for (int i = list.size() - 1; i >= 0; i--) if (list.get(i).n == n) list.remove(i);
        save(c, list);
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
