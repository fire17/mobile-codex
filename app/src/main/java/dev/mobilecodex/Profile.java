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
                + "mkdir -p $H/.codex $H/work; ";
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

    static String removeScript(int n) {
        String u = "codex" + n;
        return "deluser --remove-home " + u + " 2>/dev/null || deluser " + u + " 2>/dev/null; "
                + "delgroup " + u + " 2>/dev/null; rm -rf /home/" + u + "; "
                + "if id -u " + u + " >/dev/null 2>&1; then echo MC_FAIL; else echo MC_OK; fi";
    }
}
