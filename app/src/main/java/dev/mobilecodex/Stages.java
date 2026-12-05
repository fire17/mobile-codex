package dev.mobilecodex;

import android.content.Context;
import android.net.ConnectivityManager;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Progressive setup after stage 1 (rootfs + bare codex, done by MainActivity):
 *   tmux  (stage 2, background)  -> the Simple engine
 *   pkg   (stage 3, deferred)    -> the Full Package engine; only on unmetered Wi-Fi or when asked
 * Each stage runs at most once at a time, owns its own state, and a failure disables only its engine.
 * Process-wide singleton so the state survives activity changes (CodexService and screens read it).
 */
final class Stages {
    enum State { MISSING, RUNNING, READY, FAILED }

    static final class Stage {
        final String name;
        volatile State state = State.MISSING;
        volatile int percent = -1;      // -1 = indeterminate
        volatile String error;
        Stage(String name) { this.name = name; }
    }

    static final String PKG_URL =
            "https://github.com/openai/codex/releases/latest/download/codex-package-aarch64-unknown-linux-musl.tar.gz";
    static final String PKG_SIZE_LABEL = "190 MB";

    static final Stage tmux = new Stage("tmux");
    static final Stage pkg = new Stage("pkg");

    interface Listener { void onStagesChanged(); }
    static final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private static final Handler main = new Handler(Looper.getMainLooper());

    private Stages() {}

    static void changedPublic() { changed(); }

    private static void changed() {
        main.post(() -> { for (Listener l : listeners) l.onStagesChanged(); });
    }

    /** Marks what is already installed as ready (upgrades never re-download). Cheap; call any time. */
    static void detect(Context c) {
        if (tmux.state != State.RUNNING) tmux.state = tmuxInstalled(c) ? State.READY : (tmux.state == State.FAILED ? State.FAILED : State.MISSING);
        if (pkg.state != State.RUNNING) pkg.state = pkgInstalled(c) ? State.READY : (pkg.state == State.FAILED ? State.FAILED : State.MISSING);
        changed();
    }

    static boolean tmuxInstalled(Context c) {
        return new File(Linux.rootfs(c), "usr/bin/tmux").exists() && new File(Linux.rootfs(c), TmuxEngine.CONF.substring(1)).exists();
    }

    static boolean pkgInstalled(Context c) {
        return new File(Linux.rootfs(c), TmuxEngine.PKG_DIR.substring(1) + "/codex-package.json").exists();
    }

    /** Called once Linux + codex are ready: start stage 2 now, stage 3 only on unmetered Wi-Fi. */
    static void startBackground(Context c) {
        Context app = c.getApplicationContext();
        if (!Bootstrap.isReady(app)) return; // stage 1 first
        detect(app);
        if (tmux.state == State.MISSING) runTmux(app);
        if (pkg.state == State.MISSING && unmetered(app)) runPkg(app);
    }

    static boolean unmetered(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            return cm != null && cm.getActiveNetworkInfo() != null && cm.getActiveNetworkInfo().isConnected() && !cm.isActiveNetworkMetered();
        } catch (Exception e) {
            return false;
        }
    }

    /** Ensures the stage an engine needs; returns true if the engine can be used right now. */
    static boolean readyFor(Context c, String engine) {
        if ("simple".equals(engine)) return tmux.state == State.READY;
        if ("full".equals(engine)) return tmux.state == State.READY && pkg.state == State.READY;
        return true; // exec, appserver: stage 1 only
    }

    /** User asked for an engine that isn't ready: start (or retry) whatever it is missing. */
    static void request(Context c, String engine) {
        Context app = c.getApplicationContext();
        if (("simple".equals(engine) || "full".equals(engine)) && tmux.state != State.READY && tmux.state != State.RUNNING) runTmux(app);
        if ("full".equals(engine) && pkg.state != State.READY && pkg.state != State.RUNNING) runPkg(app);
    }

    /** One line for the home screen, or "" when nothing is in progress. */
    static String activity() {
        StringBuilder sb = new StringBuilder();
        if (!Migrations.status.isEmpty()) sb.append(Migrations.status);
        if (tmux.state == State.RUNNING) { if (sb.length() > 0) sb.append("  ·  "); sb.append("Preparing tmux…"); }
        if (pkg.state == State.RUNNING) {
            if (sb.length() > 0) sb.append("  ·  ");
            sb.append(pkg.percent >= 0 ? "Downloading Codex package " + pkg.percent + "%…" : "Preparing Codex package…");
        }
        return sb.toString();
    }

    /** Status label for an engine in the picker. */
    static String label(String engine) {
        if ("exec".equals(engine) || "appserver".equals(engine)) return "✓ ready";
        Stage s = "full".equals(engine) && tmux.state == State.READY ? pkg : tmux;
        if ("full".equals(engine) && tmux.state != State.READY && tmux.state != State.RUNNING && pkg.state == State.READY) s = tmux;
        switch (s.state) {
            case READY: return "full".equals(engine) && tmux.state != State.READY ? "⏳ preparing tmux" : "✓ ready";
            case RUNNING: return "⏳ preparing" + (s.percent >= 0 ? " " + s.percent + "%" : "…");
            case FAILED: return "✗ " + shortErr(s.error) + " · tap to retry";
            default: return s == pkg ? "⬇️ not downloaded · tap to download, " + PKG_SIZE_LABEL : "⏳ not prepared yet · tap to prepare";
        }
    }

    private static String shortErr(String e) {
        if (e == null || e.isEmpty()) return "failed";
        e = e.replace('\n', ' ').trim();
        return e.length() > 70 ? e.substring(0, 70) + "…" : e;
    }

    // ------------------------------------------------------------ per-account config

    /**
     * Seeds the account's config.toml (as that account, so ownership is right in both isolation modes):
     *  - sandbox_mode = "danger-full-access"
     *  - [projects."<home>/work"] trust_level = "trusted"  (tui/src/config_update.rs: projects."<key>".trust_level),
     *    so the TUI's "Trust this folder?" screen (tui/src/onboarding/trust_directory.rs) never swallows input
     *  - [features] code_mode_host = false  (core/src/tools/code_mode/mod.rs:128: the host binary isn't installed)
     */
    static void seedConfig(Context c, Profile p) {
        Context app = c.getApplicationContext();
        new Thread(() -> {
            Profile.repair(app, p, false); // ownership first, so the seed and codex can write CODEX_HOME
            String script = "H=\"${CODEX_HOME:-$HOME/.codex}\"; W=\"$HOME/work\"; mkdir -p \"$H\" \"$W\"; C=\"$H/config.toml\"; touch \"$C\"; "
                    + "grep -qs '^sandbox_mode' \"$C\" || { { echo 'sandbox_mode = \"danger-full-access\"'; cat \"$C\"; } > \"$C.new\" && mv \"$C.new\" \"$C\"; }; "
                    + "grep -qsF \"[projects.\\\"$W\\\"]\" \"$C\" || printf '\\n[projects.\"%s\"]\\ntrust_level = \"trusted\"\\n' \"$W\" >> \"$C\"; "
                    + "grep -qs 'code_mode_host' \"$C\" || { if grep -qs '^\\[features\\]' \"$C\"; then sed -i '/^\\[features\\]/a code_mode_host = false' \"$C\"; "
                    + "else printf '\\n[features]\\ncode_mode_host = false\\n' >> \"$C\"; fi; }; echo MC_CFG_OK";
            try {
                Process pr = Linux.shAs(app, p, script).start();
                pr.getOutputStream().close();
                try (InputStream in = pr.getInputStream()) { byte[] b = new byte[4096]; while (in.read(b) > 0) { } }
                pr.waitFor();
            } catch (Exception ignored) {}
        }, "seed-config").start();
    }

    static String selfTestScript() {
        String s = SELFTEST;
        int cut = s.indexOf("echo '--- codex transcript write probe");
        return cut > 0 ? s.substring(0, cut) + "echo \"id: $(id)\"; echo \"umask: $(umask)\"" : s;
    }

    private static final String SELFTEST = "H=\"${CODEX_HOME:-$HOME/.codex}\"; mkdir -p \"$H\"; cd \"$H\" || exit 0; D=mc-selftest; rm -rf $D; "
                + "t() { o=$(sh -c \"$2\" 2>&1); r=$?; if [ $r = 0 ]; then echo \"ok    $1\"; else echo \"FAIL  $1: $(echo \"$o\" | head -1)\"; fi; }; "
                + "t 'mkdir sessions/x' \"mkdir -p $D/sessions/x\"; "
                + "t 'touch file' \"touch $D/a\"; "
                + "t 'append' \"echo x >> $D/a\"; "
                + "t 'rename (mv)' \"mv $D/a $D/b\"; "
                + "t 'hard link' \"ln $D/b $D/hl\"; "
                + "t 'symlink' \"ln -s b $D/sl\"; "
                + "t 'flock' \"flock $D/b true\"; "
                + "t 'chmod 600' \"chmod 600 $D/b\"; "
                + "t 'chmod 700 dir' \"chmod 700 $D/sessions\"; "
                + "t 'utime (touch -m)' \"touch -m $D/b\"; "
                + "t 'real sessions dir' \"mkdir -p sessions && touch sessions/.mc-probe && rm -f sessions/.mc-probe\"; "
                + "if command -v python3 >/dev/null 2>&1; then t 'unix socket' \"python3 -c 'import socket;s=socket.socket(socket.AF_UNIX);s.bind(\\\"$D/sock\\\")'\"; "
                + "else echo 'skip  unix socket (no python3)'; fi; "
                + "t 'dir fsync (sync dir)' \"sync -f sessions 2>/dev/null || sync sessions\"; "
                + "rm -rf $D; echo; "
                // the same path the device fails on: codex persisting its transcript as this user. A dummy API key
                // means no model turn is spent and the account's login is not used; the probe session is removed.
                + "echo '--- codex transcript write probe (no model turn) ---'; "
                + "cd \"$HOME/work\" 2>/dev/null || cd /tmp; "
                + "OPENAI_API_KEY=mc-probe CODEX_API_KEY=mc-probe timeout 40 /usr/local/bin/codex exec --skip-git-repo-check -s danger-full-access "
                + "'mc diagnostics probe' </dev/null 2>&1 | grep -iE 'not permitted|permission denied|failed to save|os error' | head -8; "
                + "n=$(grep -rl 'mc diagnostics probe' \"$H/sessions\" 2>/dev/null | head -5); "
                + "if [ -n \"$n\" ]; then echo 'ok    transcript written'; rm -f $n; else echo 'FAIL  no transcript written'; fi; "
                + "echo; echo \"id: $(id)\"; echo \"umask: $(umask)\"; echo \"CODEX_HOME: $H\"; echo \"HOME: $HOME\"";

    /** Self-test of the file operations Codex needs, in CODEX_HOME, as the account's user, in the current mode. */
    static String selfTest(Context c, Profile p) {
        String script = SELFTEST;
        StringBuilder sb = new StringBuilder();
        String rep = Profile.repair(c, p, true);
        sb.append("ownership repair: ").append(rep == null ? "ok (CODEX_HOME writable)" : rep).append('\n');
        sb.append("proot: ").append(Linux.prootName()).append(Linux.strict ? " (strict isolation ON)" : " (strict isolation OFF, root)").append('\n');
        sb.append("account: ").append(p == null ? "root" : p.user()).append('\n');
        try {
            Process pr = Linux.shAs(c, p, script).start();
            pr.getOutputStream().close();
            try (InputStream in = pr.getInputStream()) {
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0 && sb.length() < 20000) sb.append(new String(b, 0, n, StandardCharsets.UTF_8));
            }
            pr.waitFor();
        } catch (Exception e) {
            sb.append("could not run: ").append(e.getMessage());
        }
        // CODEX_HOME as the user and as root, and the owner/mode proot keeps for it
        sb.append("\n--- ls -la CODEX_HOME as ").append(p == null ? "root" : p.user()).append(" ---\n");
        sb.append(cap(Linux.shAs(c, p, "ls -la \"${CODEX_HOME:-$HOME/.codex}\" 2>&1 | head -25")));
        if (p != null) {
            sb.append("--- ls -la as root ---\n");
            sb.append(cap(Linux.sh(c, "ls -la " + p.codexHome() + " 2>&1 | head -25; ls -ld " + p.home() + " 2>&1")));
            File home = p.hostHome(c);
            sb.append("--- meta (owner/mode proot sees) ---\n");
            sb.append(Profile.metaOf(home.getParentFile(), p.user())).append('\n');
            sb.append(Profile.metaOf(home, ".codex")).append('\n');
            File ch = new File(home, ".codex");
            for (String n : new String[]{"sessions", "tmp", "log", "config.toml", "auth.json"})
                if (new File(ch, n).exists() || new File(ch, Profile.META + n).exists()) sb.append(Profile.metaOf(ch, n)).append('\n');
            File rootCodex = new File(Linux.rootfs(c), "root/.codex");
            String[] left = rootCodex.list();
            if (left != null && left.length > 0) sb.append("leftovers in /root/.codex: ").append(String.join(" ", left)).append('\n');
        }
        return Linux.stripAnsi(sb.toString()).trim();
    }

    private static String cap(ProcessBuilder pb) {
        StringBuilder sb = new StringBuilder();
        try {
            Process pr = pb.start();
            pr.getOutputStream().close();
            try (InputStream in = pr.getInputStream()) {
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0 && sb.length() < 8000) sb.append(new String(b, 0, n, StandardCharsets.UTF_8));
            }
            pr.waitFor();
        } catch (Exception e) {
            sb.append(e.getMessage()).append('\n');
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ stage 2: tmux

    private static synchronized boolean claim(Stage s) {
        if (s.state == State.RUNNING) return false;
        s.state = State.RUNNING;
        s.percent = -1;
        s.error = null;
        return true;
    }

    static void runTmux(Context c) {
        if (!claim(tmux)) return;
        changed();
        new Thread(() -> {
            String out = rootCapture(c, "(test -x /usr/bin/tmux || apk add --no-cache tmux) 2>&1 | tail -3; chmod 755 /usr/bin/tmux 2>/dev/null; "
                    + "printf '%s\\n' 'set -g exit-empty off' 'set -g status off' 'set -g history-limit 20000' "
                    + "'set -g default-terminal xterm-256color' 'set -g escape-time 10' 'set -g remain-on-exit on' "
                    + "'set -g window-size manual' > " + TmuxEngine.CONF + "; chmod 644 " + TmuxEngine.CONF + "; chmod 1777 /tmp; "
                    + "test -x /usr/bin/tmux && echo MC_TMUX_OK");
            if (out.contains("MC_TMUX_OK") && tmuxInstalled(c)) {
                tmux.state = State.READY;
            } else {
                tmux.error = lastLine(out.replace("MC_TMUX_OK", ""));
                if (tmux.error.isEmpty()) tmux.error = "apk add tmux failed";
                tmux.state = State.FAILED;
            }
            changed();
        }, "stage-tmux").start();
    }

    // ------------------------------------------------------------ stage 3: complete Codex package

    static void runPkg(Context c) {
        if (!claim(pkg)) return;
        changed();
        new Thread(() -> {
            File part = new File(Linux.rootfs(c), "tmp/mc-pkg.tgz.part");
            try {
                download(part);
                pkg.percent = -1;
                changed();
                String out = rootCapture(c, "set -e; D=" + TmuxEngine.PKG_DIR + "; rm -rf /tmp/mc-pkg; mkdir -p /tmp/mc-pkg; "
                        + "tar xzf /tmp/mc-pkg.tgz.part -C /tmp/mc-pkg; "
                        + "test -f /tmp/mc-pkg/codex-package.json && test -x /tmp/mc-pkg/bin/codex; "
                        + "rm -rf \"$D\"; mkdir -p \"$(dirname \"$D\")\"; mv /tmp/mc-pkg \"$D\"; chmod -R a+rX \"$D\"; "
                        + "rm -f /tmp/mc-pkg.tgz.part; echo MC_PKG_OK");
                if (out.contains("MC_PKG_OK") && pkgInstalled(c)) {
                    pkg.state = State.READY;
                } else {
                    part.delete(); // a corrupt archive must not be resumed
                    pkg.error = "unpack failed: " + lastLine(out);
                    pkg.state = State.FAILED;
                }
            } catch (Exception e) {
                pkg.error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                pkg.state = State.FAILED; // the partial file stays for an HTTP Range resume
            }
            changed();
        }, "stage-pkg").start();
    }

    /** Resumable download (HTTP Range) with byte progress. */
    private static void download(File part) throws Exception {
        long have = part.exists() ? part.length() : 0;
        String url = PKG_URL;
        HttpURLConnection conn = null;
        for (int hops = 0; hops < 6; hops++) { // follow redirects manually so Range survives them
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(60000);
            if (have > 0) conn.setRequestProperty("Range", "bytes=" + have + "-");
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                url = new URL(new URL(url), conn.getHeaderField("Location")).toString();
                conn.disconnect();
                continue;
            }
            break;
        }
        int code = conn.getResponseCode();
        boolean append;
        long total;
        if (code == 206) {
            append = true;
            String range = conn.getHeaderField("Content-Range"); // bytes a-b/total
            total = range != null && range.contains("/") ? Long.parseLong(range.substring(range.indexOf('/') + 1).trim()) : have + conn.getContentLength();
        } else if (code == 200) {
            append = false; // server ignored Range: start over cleanly
            have = 0;
            total = conn.getContentLength();
        } else if (code == 416) {
            conn.disconnect();
            return; // already complete
        } else {
            conn.disconnect();
            throw new java.io.IOException("HTTP " + code);
        }
        try (InputStream in = conn.getInputStream();
             RandomAccessFile out = new RandomAccessFile(part, "rw")) {
            if (append) out.seek(have); else out.setLength(0);
            byte[] buf = new byte[256 * 1024];
            long done = have;
            int n, lastPct = -1;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                done += n;
                if (total > 0) {
                    int pct = (int) (done * 100 / total);
                    if (pct != lastPct) { lastPct = pct; pkg.percent = Math.min(pct, 100); changed(); }
                }
            }
            if (total > 0 && done < total) throw new java.io.IOException("download interrupted at " + (done * 100 / total) + "%");
        } finally {
            conn.disconnect();
        }
    }

    // ------------------------------------------------------------ helpers

    private static String rootCapture(Context c, String script) {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = Linux.sh(c, script).start();
            p.getOutputStream().close();
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0 && sb.length() < 20000) sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
            }
            p.waitFor();
        } catch (Exception e) {
            sb.append(e.getMessage());
        }
        return Linux.stripAnsi(sb.toString());
    }

    private static String lastLine(String s) {
        String[] lines = s.trim().split("\n");
        return lines.length == 0 ? "" : lines[lines.length - 1].trim();
    }
}
