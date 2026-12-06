package dev.mobilecodex;

import android.content.Context;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Runs processes inside the Alpine rootfs through proot.
 *
 * ONE choke point: {@link #prootArgs} builds every proot command line. With a {@link Profile} the
 * process runs as that account's real Linux user (proot -i uid:gid, HOME/CODEX_HOME in its home);
 * with null it runs as root (-0), which is only used for setup and user management.
 */
final class Linux {
    static final String PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";
    static final String CODEX = "/usr/local/bin/codex";
    private static final Pattern ANSI = Pattern.compile(
            "\u001B\\[[0-?]*[ -/]*[@-~]|\u001B\\][^\u0007\u001B]*(\u0007|\u001B\\\\)|\u001B[@-Z\\\\-_]|\r");

    private Linux() {}

    // ------------------------------------------------------------ which proot

    /** libproot.so = proot built with USERLAND (real per-user file permissions); libproot-termux.so = prebuilt fallback. */
    private static volatile String proot = "libproot.so", loader = "libproot-loader.so";
    private static volatile boolean chosen, enforcing;

    /** True when the USERLAND proot is in use, i.e. a 0700 home is really private from other accounts. */
    static boolean enforcing() { return enforcing && strict; }

    /**
     * Strict account isolation, default ON (owner decision): each account runs as its own Linux user
     * (USERLAND proot + -i uid:gid). OFF is a hidden emergency fallback: root in the Termux proot, homes separate.
     */
    static volatile boolean strict = true;

    static void loadStrict(Context c) { strict = Prefs.strictIsolation(c); }

    /** Which proot binary a command line uses right now (diagnostics). */
    static String prootName() { return strict ? proot : termuxOrDefault(); }

    private static volatile String termux = null, termuxLoader = null;

    private static String termuxOrDefault() { return termux != null ? termux : proot; }

    /** Called before any proot launch: Termux proot detection is cheap and independent of the USERLAND probe. */
    static void initTermux(Context c) {
        if (termux != null) return;
        String nativeDir = c.getApplicationInfo().nativeLibraryDir;
        if (new File(nativeDir, "libproot-termux.so").exists()) { termux = "libproot-termux.so"; termuxLoader = "libproot-termux-loader.so"; }
    }

    /**
     * Blocking, once per process, after the rootfs exists: runs a tiny command through the USERLAND proot and
     * falls back to the prebuilt Termux proot if that fails, so a bad build can never brick the app.
     */
    static synchronized void chooseProot(Context c) {
        loadStrict(c);
        if (chosen) return;
        String nativeDir = c.getApplicationInfo().nativeLibraryDir;
        boolean haveUserland = new File(nativeDir, "libproot.so").exists() && new File(nativeDir, "libproot-loader.so").exists();
        boolean haveTermux = new File(nativeDir, "libproot-termux.so").exists();
        if (haveTermux) { termux = "libproot-termux.so"; termuxLoader = "libproot-termux-loader.so"; }
        if (haveUserland && (!haveTermux || probe(c))) {
            enforcing = true;
        } else if (haveTermux) {
            proot = "libproot-termux.so";
            loader = "libproot-termux-loader.so";
            enforcing = false;
        }
        chosen = true;
    }

    private static boolean probe(Context c) {
        Process p = null;
        try {
            List<String> cmd = prootArgs(c, null, "dumb");
            cmd.addAll(Arrays.asList("/bin/sh", "-c", "echo MC_PROBE_$((40+2))"));
            p = build(c, cmd).start();
            p.getOutputStream().close();
            final Process fp = p;
            Thread killer = new Thread(() -> { try { Thread.sleep(15000); } catch (InterruptedException ignored) {} fp.destroy(); });
            killer.setDaemon(true);
            killer.start();
            StringBuilder sb = new StringBuilder();
            try (java.io.InputStream in = p.getInputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0 && sb.length() < 8192) sb.append(new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8));
            }
            return p.waitFor() == 0 && sb.toString().contains("MC_PROBE_42");
        } catch (Exception e) {
            return false;
        } finally {
            if (p != null) p.destroy();
        }
    }

    static File rootfs(Context c) { return Bootstrap.rootfs(c); }
    static File codexBin(Context c) { return new File(rootfs(c), "usr/local/bin/codex"); }
    /** Pre-accounts (root) login; only used to detect what to migrate. Never read. */
    static File rootAuthFile(Context c) { return new File(rootfs(c), "root/.codex/auth.json"); }

    /** proot + /usr/bin/env -i with a clean environment, as profile p's user (or root when p is null). */
    static List<String> prootArgs(Context c, Profile p, String term) {
        return prootArgsMode(c, p, term, strict ? MODE_USER : MODE_TERMUX_ROOT, null);
    }

    /** Diagnostics: run under a specific proot/identity (the 3-mode probe). */
    static final int MODE_USER = 0, MODE_USERLAND_ROOT = 1, MODE_TERMUX_ROOT = 2;

    static String loaderFor(int mode) {
        return mode == MODE_TERMUX_ROOT && termuxLoader != null ? termuxLoader : loader;
    }

    static List<String> prootArgsMode(Context c, Profile p, String term, int mode, String verbose) {
        initTermux(c);
        String nativeDir = c.getApplicationInfo().nativeLibraryDir;
        String root = rootfs(c).getAbsolutePath();
        String bin = mode == MODE_TERMUX_ROOT ? termuxOrDefault() : proot;
        List<String> cmd = new ArrayList<>(Arrays.asList(nativeDir + "/" + bin));
        if (verbose != null) { cmd.add("-v"); cmd.add(verbose); }
        // --link2symlink always: Android SELinux denies link(2) for app processes
        cmd.addAll(Arrays.asList("--kill-on-exit", "--link2symlink"));
        if (p == null || mode != MODE_USER) cmd.add("-0");
        else { cmd.add("-i"); cmd.add(p.uid() + ":" + p.uid()); }
        cmd.addAll(Arrays.asList("-L", "--sysvipc",
                "-r", root,
                "-b", "/dev", "-b", "/proc", "-b", "/sys", "-b", "/proc/self/fd:/dev/fd",
                "-b", root + "/tmp:/dev/shm",
                "-w", p == null ? "/root" : p.workDir(),
                "/usr/bin/env", "-i"));
        if (p == null) {
            cmd.addAll(Arrays.asList("HOME=/root", "USER=root", "LOGNAME=root"));
        } else {
            cmd.addAll(Arrays.asList("HOME=" + p.home(), "USER=" + p.user(), "LOGNAME=" + p.user(),
                    "CODEX_HOME=" + p.codexHome(), "TMPDIR=" + p.home() + "/.tmp"));
        }
        // an account's own commands (APIPlan's shims in ~/.local/bin) come last: they never shadow a system tool
        String path = p == null ? PATH : PATH + ":" + p.home() + "/.local/bin";
        cmd.addAll(Arrays.asList("TERM=" + term, "LANG=C.UTF-8", "PATH=" + path, "BROWSER=/usr/local/bin/xdg-open"));
        if ("dumb".equals(term)) cmd.add("NO_COLOR=1");
        // codex uses rustls with native roots (rustls-native-certs), which honors SSL_CERT_FILE.
        if (new File(root, "etc/ssl/certs/ca-certificates.crt").exists()) {
            cmd.add("SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt");
            cmd.add("SSL_CERT_DIR=/etc/ssl/certs");
        }
        return cmd;
    }

    /** Host-side environment proot itself needs. */
    static String[] hostEnv(Context c) {
        String files = c.getFilesDir().getAbsolutePath();
        String nativeDir = c.getApplicationInfo().nativeLibraryDir;
        return new String[] {
                "LD_LIBRARY_PATH=" + files + "/lib:" + nativeDir,
                "PROOT_LOADER=" + nativeDir + "/" + (strict || termuxLoader == null ? loader : termuxLoader),
                "PROOT_TMP_DIR=" + files + "/tmp",
        };
    }

    private static ProcessBuilder build(Context c, List<String> cmd) {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(c.getFilesDir());
        pb.redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        for (String kv : hostEnv(c)) {
            int i = kv.indexOf('=');
            env.put(kv.substring(0, i), kv.substring(i + 1));
        }
        return pb;
    }

    /** /bin/sh -c script as profile p's user (root when p is null). */
    /** /bin/sh -c script under an explicit diagnostics mode (env = the account's, identity per mode). */
    static ProcessBuilder shMode(Context c, Profile p, int mode, String verbose, String script) {
        List<String> cmd = prootArgsMode(c, p, "dumb", mode, verbose);
        cmd.addAll(Arrays.asList("/bin/sh", "-c", PRIVATE + script));
        ProcessBuilder pb = build(c, cmd);
        pb.environment().put("PROOT_LOADER", c.getApplicationInfo().nativeLibraryDir + "/" + loaderFor(mode));
        return pb;
    }

    static ProcessBuilder shAs(Context c, Profile p, String script, String... extraEnv) {
        List<String> cmd = prootArgs(c, p, "dumb");
        cmd.addAll(Arrays.asList(extraEnv));
        cmd.add("/bin/sh");
        cmd.add("-c");
        cmd.add(p == null ? script : PRIVATE + script);
        return build(c, cmd);
    }

    /**
     * Every file an account creates is private to it (USERLAND proot records the mode at creation). Belt and braces:
     * USERLAND checks a path's parent directories only up to the caller's cwd (fake_id0/helper_functions.c
     * check_dir_perms), so private files, not just a private home, are what keep accounts apart.
     */
    private static final String PRIVATE = "umask 077; ";

    /** /bin/sh -c script as root. Setup and user management only. */
    static ProcessBuilder sh(Context c, String script, String... extraEnv) {
        return shAs(c, null, script, extraEnv);
    }

    /** The codex binary itself, run as profile p's user with its own HOME and CODEX_HOME. */
    static ProcessBuilder codexProcess(Context c, Profile p, String... args) {
        List<String> cmd = prootArgs(c, p, "dumb");
        if (p != null) cmd.addAll(Arrays.asList("/bin/sh", "-c", PRIVATE + "exec " + CODEX + " \"$@\"", "codex"));
        else cmd.add(CODEX);
        cmd.addAll(Arrays.asList(args));
        return build(c, cmd);
    }

    // ------------------------------------------------------------ engines (A): all through prootArgs

    /** The account the engines currently serve (set by MainActivity when an account is opened). */
    static volatile Profile current;

    /** Work dir of the current account (root's legacy dir only if no account is selected). */
    static String workDir() { Profile p = current; return p == null ? "/root/work" : p.workDir(); }

    /** CODEX_HOME of profile p, as a host path (for reading rollouts). */
    static File hostCodexHome(Context c, Profile p) {
        return p == null ? new File(rootfs(c), "root/.codex") : new File(p.hostHome(c), ".codex");
    }

    /** codex as the current account, with stdout optionally kept clean of stderr noise (JSON-RPC). */
    static ProcessBuilder codexProcess(Context c, boolean quietStderr, String... args) {
        Profile p = current;
        if (!quietStderr) return codexProcess(c, p, args);
        StringBuilder sb = new StringBuilder("exec " + CODEX);
        for (String a : args) sb.append(' ').append(quote(a));
        sb.append(" 2>/dev/null");
        return userShell(c, sb.toString());
    }

    /** A shell as the current account's user, in its work dir (tmux, /diff, /mention, rollout listing). */
    static ProcessBuilder userShell(Context c, String script, String... extraEnv) {
        return userShellAs(c, current, script, extraEnv);
    }

    /** A shell as profile p's user (root's legacy dir when p is null), in its work dir. */
    static ProcessBuilder userShellAs(Context c, Profile p, String script, String... extraEnv) {
        String wd = p == null ? "/root/work" : p.workDir();
        return shAs(c, p, "mkdir -p " + wd + " && cd " + wd + " && " + script, extraEnv);
    }

    /** proot argv for a TerminalSession running script as profile p's user with a real TERM. */
    static String[] userShellArgv(Context c, Profile p, String script) {
        List<String> cmd = prootArgs(c, p, "xterm-256color");
        cmd.add("COLORTERM=truecolor");
        cmd.addAll(Arrays.asList("/bin/sh", "-c", (p == null ? "" : PRIVATE) + script));
        return cmd.toArray(new String[0]);
    }

    /** Host env for a TerminalSession (proot's own variables plus a sane outer TERM). */
    static String[] procEnv(Context c) {
        List<String> env = new ArrayList<>(Arrays.asList(hostEnv(c)));
        env.add("TMPDIR=" + c.getFilesDir().getAbsolutePath() + "/tmp");
        env.add("HOME=" + c.getFilesDir().getAbsolutePath());
        env.add("TERM=xterm-256color");
        env.add("LANG=C.UTF-8");
        return env.toArray(new String[0]);
    }

    static void writeRootFile(Context c, String rel, String content) throws java.io.IOException {
        try (java.io.OutputStream o = new java.io.FileOutputStream(new File(rootfs(c), rel))) {
            o.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    static String quote(String s) { return "'" + s.replace("'", "'\\''") + "'"; }

    static String stripAnsi(String s) { return ANSI.matcher(s).replaceAll(""); }
}
