package dev.mobilecodex;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Owns the `codex login` process while the user is in the browser. Runs in the foreground with a
 * partial WakeLock so Android neither freezes the localhost:1455 callback server nor cuts the
 * app's network before codex exchanges the code for tokens.
 */
public class LoginService extends Service {
    interface Listener {
        void onUrl(String url);
        void onDone(int exit, String error);
    }

    static volatile Listener listener;
    private static volatile boolean running;
    private static volatile String lastUrl;

    private static final String CHANNEL = "login";
    private static final Pattern AUTH_URL = Pattern.compile("https://auth\\.openai\\.com/\\S+");
    private static final Pattern SECRET = Pattern.compile(
            "(?i)(token|secret|key|bearer)\\s*[=:]\\s*\\S+|ey[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]+\\.?[A-Za-z0-9_-]*|sk-[A-Za-z0-9]+|\\?\\S+");

    private volatile Process proc;
    private PowerManager.WakeLock wake;

    static boolean isRunning() { return running; }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(1, notification());
        if (running) { // already signing in: just hand the URL back again
            String u = lastUrl;
            Listener l = listener;
            if (u != null && l != null) l.onUrl(u);
            return START_NOT_STICKY;
        }
        running = true;
        lastUrl = null;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mobilecodex:login");
        wake.acquire(15 * 60 * 1000L);
        new Thread(this::runLogin, "codex-login").start();
        return START_NOT_STICKY;
    }

    private Notification notification() {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Sign in", NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        return b.setContentTitle("Mobile Codex")
                .setContentText("Signing in to ChatGPT…")
                .setSmallIcon(android.R.drawable.ic_popup_sync)
                .setOngoing(true)
                .build();
    }

    private void runLogin() {
        File marker = new File(Linux.rootfs(this), "tmp/.mc-open-url");
        marker.delete();
        int exit = -1;
        String error = null;
        try {
            Process p = Linux.sh(this, "exec /usr/local/bin/codex login").start();
            proc = p;
            p.getOutputStream().close();
            Thread poll = new Thread(() -> { // BROWSER=mc-open writes the URL here
                while (proc == p) {
                    if (marker.exists()) {
                        String u = readSmall(marker).trim();
                        marker.delete();
                        if (u.startsWith("https://")) url(u);
                    }
                    try { Thread.sleep(400); } catch (InterruptedException e) { return; }
                }
            });
            poll.setDaemon(true);
            poll.start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) {
                line = Linux.stripAnsi(line).trim();
                Matcher m = AUTH_URL.matcher(line);
                if (m.find()) url(trimUrl(m.group()));
                else if (line.toLowerCase().contains("error")) error = line;
            }
            exit = p.waitFor();
        } catch (Exception e) {
            error = e.getMessage();
        }
        proc = null;
        running = false;
        Listener l = listener;
        if (l != null) l.onDone(exit, error == null ? null : shortError(error));
        if (wake != null && wake.isHeld()) wake.release();
        stopForeground(true);
        stopSelf();
    }

    private void url(String u) {
        if (u.equals(lastUrl)) return;
        lastUrl = u;
        Listener l = listener;
        if (l != null) l.onUrl(u);
    }

    /** One redacted sentence for the status line; never raw output. */
    private static String shortError(String s) {
        s = SECRET.matcher(s).replaceAll("…");
        return s.length() > 160 ? s.substring(0, 160) + "…" : s;
    }

    private static String trimUrl(String u) {
        while (!u.isEmpty() && ".,;:)]}>'\"".indexOf(u.charAt(u.length() - 1)) >= 0) u = u.substring(0, u.length() - 1);
        return u;
    }

    private static String readSmall(File f) {
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[16384];
            int n = in.read(buf);
            return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : "";
        } catch (Exception e) {
            return "";
        }
    }

    @Override
    public void onDestroy() {
        Process p = proc;
        if (p != null) p.destroy();
        if (wake != null && wake.isHeld()) wake.release();
        super.onDestroy();
    }
}
