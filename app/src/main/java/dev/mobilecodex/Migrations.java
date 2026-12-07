package dev.mobilecodex;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Versioned, idempotent, in-place rootfs migrations, so installing a new APK over an old one updates Linux
 * without uninstalling (and without signing in again). The steps live in assets/migrate.sh (also used by CI).
 * Schema is persisted in filesDir/rootfs.schema and mirrored in /etc/mobilecodex-schema; it advances after
 * every successful step, so an interrupted update resumes where it stopped. A failing step stops the chain
 * (retried next launch) and never disables what already works.
 */
final class Migrations {
    /** Must equal LATEST in assets/migrate.sh. */
    static final int ROOTFS_SCHEMA = 12;

    static final String[] DESCRIPTIONS = {
            "",
            "DNS and hosts",
            "CA certificates",
            "tmux configuration",
            "Codex binary",
            "account config",
            "account users and ownership",
            "account folders",
            "code mode host",
            "Full package permissions",
            "open in the app (xdg-open)",
            "open phone apps (mc-app)",
            "APIPlan",
    };
    /** Steps that also run as each account's own user (after the root part). */
    private static boolean perAccount(int n) { return n == 5 || n == 7 || n == 8 || n == 12; }

    static volatile String status = "";   // "Updating Linux… (step k/N: description)" or a failure line
    /** Live log of the current/last update (status lines with timings + each command's output tail), for the UI. */
    static final StringBuffer log = new StringBuffer();
    private static long t0;

    private static void say(String s) {
        status = s;
        logLine("▸ " + s.replace("Updating Linux… ", ""));
        Stages.changedPublic();
    }

    static void logLine(String s) {
        long ms = t0 == 0 ? 0 : System.currentTimeMillis() - t0;
        log.append(String.format(java.util.Locale.US, "[%5.1fs] ", ms / 1000.0)).append(s).append('\n');
        if (log.length() > 60000) log.delete(0, log.length() - 60000);
    }

    /** capture + the last lines of its output into the log (never auth.json contents: these scripts never print it). */
    private static String step(String label, ProcessBuilder pb) {
        long a = System.currentTimeMillis();
        String out = capture(pb);
        String tail = out.trim();
        String[] ls = tail.isEmpty() ? new String[0] : tail.split("\n");
        StringBuilder t = new StringBuilder();
        for (int i = Math.max(0, ls.length - 4); i < ls.length; i++) t.append("      ").append(ls[i]).append('\n');
        logLine(label + "  (" + (System.currentTimeMillis() - a) + " ms)" + (t.length() > 0 ? "\n" + t.toString().replaceAll("\n$", "") : ""));
        return out;
    }
    static volatile boolean running;
    private static final Object lock = new Object();

    private Migrations() {}

    static File schemaFile(Context c) { return new File(c.getFilesDir(), "rootfs.schema"); }

    static int schema(Context c) {
        try (InputStream in = new java.io.FileInputStream(schemaFile(c))) {
            byte[] b = new byte[16];
            int n = in.read(b);
            return n > 0 ? Integer.parseInt(new String(b, 0, n, StandardCharsets.UTF_8).trim()) : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    private static void setSchema(Context c, int v) {
        write(schemaFile(c), String.valueOf(v));
        write(new File(Linux.rootfs(c), "etc/mobilecodex-schema"), String.valueOf(v));
    }

    private static void write(File f, String s) {
        try (OutputStream o = new FileOutputStream(f)) { o.write((s + "\n").getBytes(StandardCharsets.UTF_8)); } catch (Exception ignored) {}
    }

    private static long appVersion(Context c) {
        try {
            android.content.pm.PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    /** Blocking. Runs pending steps; returns null when Linux is up to date, else a one-line reason. */
    static String run(Context c) {
        synchronized (lock) {
            running = true;
            log.setLength(0);
            t0 = System.currentTimeMillis();
            logLine("start · schema " + schema(c) + " → " + ROOTFS_SCHEMA);
            try {
                installScript(c);
                List<Profile> ps = Profile.load(c);
                StringBuilder ids = new StringBuilder();
                for (Profile p : ps) ids.append(' ').append(p.n);
                int from = schema(c);
                for (int n = from + 1; n <= ROOTFS_SCHEMA; n++) {
                    say("Updating Linux… (step " + (n - from) + "/" + (ROOTFS_SCHEMA - from) + ": " + DESCRIPTIONS[n] + ")");
                    String out = step("root step " + n, Linux.sh(c, "sh /usr/local/lib/mobilecodex/migrate.sh root " + n + ids));
                    if (!out.contains("MC_STEP_OK")) return fail(n, out);
                    if (perAccount(n)) {
                        for (Profile p : ps) {
                            String uo = step(p.user() + " step " + n, Linux.shAs(c, p, "sh /usr/local/lib/mobilecodex/migrate.sh user " + n));
                            if (!uo.contains("MC_STEP_OK")) return fail(n, p.user() + ": " + uo);
                        }
                    }
                    setSchema(c, n);
                }
                // native libs (proot) may have changed with the APK: re-run the cheap repair once per version
                long v = appVersion(c);
                long last = c.getSharedPreferences("mc", Context.MODE_PRIVATE).getLong("migratedAppVersion", -1);
                if (v != last) {
                    // once per app version. Not forced: an account already repaired this session (e.g. the one being
                    // opened right now) is skipped, so it never waits behind every other account's chown
                    for (Profile p : ps) {
                        say("Updating Linux… (checking " + p.user() + ")");
                        long a = System.currentTimeMillis();
                        String e = Profile.repair(c, p, false);
                        logLine(p.user() + " ownership  (" + (System.currentTimeMillis() - a) + " ms)" + (e == null ? "" : "  " + e));
                    }
                    if (Linux.strict) step("root all homes", Linux.sh(c, "sh /usr/local/lib/mobilecodex/migrate.sh root all")); // homes of every account on disk
                    for (Profile p : ps) step(p.user() + " folders", Linux.shAs(c, p, "sh /usr/local/lib/mobilecodex/migrate.sh user 7"));
                    c.getSharedPreferences("mc", Context.MODE_PRIVATE).edit().putLong("migratedAppVersion", v).apply();
                }
                // the code-mode host is best effort in step 8 (offline phones): keep trying until it is there
                if (!new File(Linux.rootfs(c), "usr/local/bin/codex-code-mode-host").exists()) {
                    say("Updating Linux… (code mode host)");
                    step("code mode host", Linux.sh(c, "sh /usr/local/lib/mobilecodex/migrate.sh host"));
                }
                // every launch (cheap, idempotent): mc-app + the AGENTS.md "you can open phone apps" block for EVERY
                // account, including ones added after step 11 ran
                step("phone apps", Linux.sh(c, "sh /usr/local/lib/mobilecodex/migrate.sh apps" + ids));
                PhoneApps.publish(c);
                // APIPlan is best effort in step 12 (bun needs a download): keep trying until the read-only source is
                // unpacked, and give every account (including ones added later) its own commands
                // (`migrate.sh apiplan` is a one-line no-op when /opt/apiplan already holds this APK's exact source)
                File root = Linux.rootfs(c);
                if (!new File(root, "opt/apiplan.sha").exists()) {
                    say("Updating Linux… (APIPlan)");
                }
                step("APIPlan source", Linux.sh(c, "sh /usr/local/lib/mobilecodex/migrate.sh apiplan"));
                String apiplanSha = readTrim(new File(root, "opt/apiplan.sha"));
                if (!apiplanSha.isEmpty()) {
                    for (Profile p : ps) {
                        if (apiplanSha.equals(readTrim(new File(p.hostHome(c), ".apiplan/.mc-source-sha")))) continue;
                        say("Updating Linux… (APIPlan for " + p.user() + ")");
                        step("APIPlan for " + p.user(), Linux.shAs(c, p, "sh /usr/local/lib/mobilecodex/migrate.sh user 12"));
                    }
                }
                status = "";
                logLine("done");
                return null;
            } finally {
                running = false;
                Stages.changedPublic();
            }
        }
    }

    private static String fail(int n, String out) {
        String l = lastLine(out.replace("MC_STEP_OK", ""));
        status = "Linux update step " + n + " (" + DESCRIPTIONS[n] + ") failed: " + (l.isEmpty() ? "unknown" : l) + " · will retry";
        logLine("FAILED: " + status);
        return status;
    }

    /** assets/migrate.sh -> /usr/local/lib/mobilecodex/migrate.sh (world-readable, so accounts can run user steps). */
    private static void installScript(Context c) {
        File dir = new File(Linux.rootfs(c), "usr/local/lib/mobilecodex");
        dir.mkdirs();
        File f = new File(dir, "migrate.sh");
        try (InputStream in = c.getAssets().open("migrate.sh"); OutputStream out = new FileOutputStream(f)) {
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
        } catch (Exception ignored) {}
        f.setReadable(true, false);
        f.setExecutable(true, false);
        File shim = new File(dir, "mc-open"); // the xdg-open shim, installed into /usr/local/bin by step 10
        try (InputStream in = c.getAssets().open("mc-open"); OutputStream out = new FileOutputStream(shim)) {
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
        } catch (Exception ignored) {}
        shim.setReadable(true, false);
        shim.setExecutable(true, false);
        for (String a : new String[]{"mc-app", "agents-phone.md"}) { // installed by step 11 / `migrate.sh apps`
            File f2 = new File(dir, a);
            try (InputStream in = c.getAssets().open(a); OutputStream out = new FileOutputStream(f2)) {
                byte[] b = new byte[8192];
                int k;
                while ((k = in.read(b)) > 0) out.write(b, 0, k);
            } catch (Exception ignored) {}
            f2.setReadable(true, false);
            f2.setExecutable(true, false);
        }
        installApiplanSource(c, dir);
        dir.setReadable(true, false);
        dir.setExecutable(true, false);
    }

    /**
     * assets/apiplan-source.tar (the reviewed APIPlan export, ~9 MB) -> /usr/local/lib/mobilecodex, once per app
     * version. migrate.sh checks its sha256 before unpacking anything, so a bad copy is refused, never used.
     */
    private static void installApiplanSource(Context c, File dir) {
        long v = appVersion(c);
        File f = new File(dir, "apiplan-source.tar");
        android.content.SharedPreferences sp = c.getSharedPreferences("mc", Context.MODE_PRIVATE);
        if (f.exists() && sp.getLong("apiplanTarVersion", -1) == v) return;
        File tmp = new File(dir, "apiplan-source.tar.new");
        try (InputStream in = c.getAssets().open("apiplan-source.tar"); OutputStream out = new FileOutputStream(tmp)) {
            byte[] b = new byte[65536];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
        } catch (Exception e) {
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(f)) { tmp.delete(); return; }
        f.setReadable(true, false);
        sp.edit().putLong("apiplanTarVersion", v).apply();
    }

    // ------------------------------------------------------------ escape hatch: full rootfs replacement

    /**
     * Not used yet. Unpacks a new rootfs archive into rootfs.new, carries /home and /root/.codex across
     * (renames on the same filesystem: nothing is copied or read), then swaps directories. A crash before
     * the final rename leaves the old rootfs in place; rootfs.old is removed afterwards.
     */
    static void replaceRootfs(Context c, File archive) throws java.io.IOException {
        File files = c.getFilesDir();
        File cur = Linux.rootfs(c), next = new File(files, "rootfs.new"), old = new File(files, "rootfs.old");
        Bootstrap.deleteRecursive(next);
        Bootstrap.mkdirs(next);
        TarGz.extract(archive, next, (count, name) -> { });
        for (String keep : new String[]{"home", "root/.codex", "root/work"}) {
            File from = new File(cur, keep), to = new File(next, keep);
            if (!from.exists()) continue;
            Bootstrap.deleteRecursive(to);
            Bootstrap.mkdirs(to.getParentFile());
            if (!from.renameTo(to)) throw new java.io.IOException("could not move " + keep);
        }
        Bootstrap.deleteRecursive(old);
        if (!cur.renameTo(old)) throw new java.io.IOException("could not retire the old rootfs");
        if (!next.renameTo(cur)) { old.renameTo(cur); throw new java.io.IOException("could not activate the new rootfs"); }
        Bootstrap.deleteRecursive(old);
        setSchema(c, 0); // the fresh rootfs gets every migration again
    }

    // ------------------------------------------------------------ helpers

    private static String capture(ProcessBuilder pb) {
        StringBuilder sb = new StringBuilder();
        try {
            Process pr = pb.start();
            pr.getOutputStream().close();
            try (InputStream in = pr.getInputStream()) {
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

    private static String readTrim(File f) {
        try (InputStream in = new java.io.FileInputStream(f)) {
            byte[] b = new byte[128];
            int n = in.read(b);
            return n > 0 ? new String(b, 0, n, StandardCharsets.UTF_8).trim() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private static String lastLine(String s) {
        String[] l = s.trim().split("\n");
        return l.length == 0 ? "" : l[l.length - 1].trim();
    }
}
