package dev.mobilecodex;

import android.content.Context;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Runs non-interactive shell scripts inside the Alpine rootfs through proot. */
final class Linux {
    static final String PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";
    private static final Pattern ANSI = Pattern.compile(
            "\u001B\\[[0-?]*[ -/]*[@-~]|\u001B\\][^\u0007\u001B]*(\u0007|\u001B\\\\)|\u001B[@-Z\\\\-_]|\r");

    private Linux() {}

    static File rootfs(Context c) { return Bootstrap.rootfs(c); }
    static File codexBin(Context c) { return new File(rootfs(c), "usr/local/bin/codex"); }
    static File authFile(Context c) { return new File(rootfs(c), "root/.codex/auth.json"); }

    static ProcessBuilder sh(Context c, String script, String... extraEnv) {
        String files = c.getFilesDir().getAbsolutePath();
        String nativeDir = c.getApplicationInfo().nativeLibraryDir;
        String root = rootfs(c).getAbsolutePath();
        List<String> cmd = new ArrayList<>(Arrays.asList(
                nativeDir + "/libproot.so", "--kill-on-exit", "--link2symlink", "-0", "-L", "--sysvipc",
                "-r", root,
                "-b", "/dev", "-b", "/proc", "-b", "/sys", "-b", "/proc/self/fd:/dev/fd",
                "-b", root + "/tmp:/dev/shm",
                "-w", "/root",
                "/usr/bin/env", "-i", "HOME=/root", "TERM=dumb", "NO_COLOR=1", "LANG=C.UTF-8",
                "PATH=" + PATH, "BROWSER=/usr/local/bin/mc-open"));
        // codex uses rustls with native roots (rustls-native-certs), which honors SSL_CERT_FILE.
        if (new File(root, "etc/ssl/certs/ca-certificates.crt").exists()) {
            cmd.add("SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt");
            cmd.add("SSL_CERT_DIR=/etc/ssl/certs");
        }
        cmd.addAll(Arrays.asList(extraEnv));
        cmd.add("/bin/sh");
        cmd.add("-c");
        cmd.add(script);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(c.getFilesDir());
        pb.redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.put("LD_LIBRARY_PATH", files + "/lib:" + nativeDir);
        env.put("PROOT_LOADER", nativeDir + "/libproot-loader.so");
        env.put("PROOT_TMP_DIR", files + "/tmp");
        return pb;
    }

    /** Codex's working directory (cwd for app-server threads and shell helpers). */
    static final String WORK_DIR = "/root/work";

    /**
     * THE single place that launches the codex binary: env, user flags and cwd for every codex process
     * (sign-in, app-server, usage). Multi-account work swaps the user/home here only.
     */
    static ProcessBuilder codexProcess(Context c, String... args) {
        return codexProcess(c, false, args);
    }

    /** @param quietStderr drop stderr so JSON-RPC stdout lines are never interleaved with log output */
    static ProcessBuilder codexProcess(Context c, boolean quietStderr, String... args) {
        StringBuilder sb = new StringBuilder("exec /usr/local/bin/codex");
        for (String a : args) sb.append(' ').append(quote(a));
        if (quietStderr) sb.append(" 2>/dev/null");
        return userShell(c, sb.toString());
    }

    /** A shell as the Codex user, in the work dir (used by codex itself and by /diff, /mention). */
    static ProcessBuilder userShell(Context c, String script, String... extraEnv) {
        return sh(c, "mkdir -p " + WORK_DIR + " && cd " + WORK_DIR + " && " + script, extraEnv);
    }

    /** proot argv (for TerminalSession) running {@code script} as the Codex user with a real TERM. */
    static String[] userShellArgv(Context c, String script) {
        java.util.List<String> cmd = sh(c, "mkdir -p " + WORK_DIR + " && cd " + WORK_DIR + " && " + script,
                "TERM=xterm-256color", "COLORTERM=truecolor").command();
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String a : cmd) out.add("TERM=dumb".equals(a) || "NO_COLOR=1".equals(a) ? "LANG=C.UTF-8" : a);
        return out.toArray(new String[0]);
    }

    static String[] procEnv(Context c) {
        String files = c.getFilesDir().getAbsolutePath();
        String nativeDir = c.getApplicationInfo().nativeLibraryDir;
        return new String[]{
                "LD_LIBRARY_PATH=" + files + "/lib:" + nativeDir,
                "PROOT_LOADER=" + nativeDir + "/libproot-loader.so",
                "PROOT_TMP_DIR=" + files + "/tmp",
                "TMPDIR=" + files + "/tmp",
                "HOME=" + files,
                "TERM=xterm-256color",
                "LANG=C.UTF-8",
        };
    }

    static void writeRootFile(Context c, String rel, String content) throws java.io.IOException {
        try (java.io.OutputStream o = new java.io.FileOutputStream(new File(rootfs(c), rel))) {
            o.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    static String quote(String s) { return "'" + s.replace("'", "'\\''") + "'"; }

    static String stripAnsi(String s) { return ANSI.matcher(s).replaceAll(""); }
}
