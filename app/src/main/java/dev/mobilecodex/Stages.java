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
        if (tmux.state == State.RUNNING) sb.append("Preparing tmux…");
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
