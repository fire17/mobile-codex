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

    static String stripAnsi(String s) { return ANSI.matcher(s).replaceAll(""); }
}
