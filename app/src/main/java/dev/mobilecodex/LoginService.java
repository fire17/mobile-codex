package dev.mobilecodex;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Foreground service that owns the `codex login` process, so its localhost:1455 callback server
 * stays alive (and unfrozen) while the user is away in the browser tab.
 * State is exposed through static fields that MainActivity polls (same process).
 */
public class LoginService extends Service {
    private static final Pattern AUTH_URL = Pattern.compile("https://auth\\.openai\\.com/\\S+");

    // --- shared state polled by MainActivity (same process) ---
    static volatile boolean running;
    static volatile String url;        // browser auth URL
    static volatile Integer exitCode;  // set when the process ended
    private static volatile Process proc;

    private PowerManager.WakeLock wake;

    static void cancel() {
        Process p = proc;
        if (p != null) p.destroy();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) { // restarted by the system after a kill: the login cannot be resumed
            stopSelf();
            return START_NOT_STICKY;
        }
        if (running) return START_STICKY;
        startForeground(1, notification("Signing in to ChatGPT…"));
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mobilecodex:login");
            wake.acquire(16 * 60 * 1000L);
        }
        synchronized (LoginService.class) {
            running = true;
            url = null;
            exitCode = null;
        }
        new Thread(this::runLogin, "codex-login").start();
        return START_STICKY;
    }

    private void runLogin() {
        File marker = new File(Linux.rootfs(this), "tmp/.mc-open-url");
        marker.delete();
        int code = -1;
        try {
            Process p = Linux.sh(this, "exec /usr/local/bin/codex login").start();
            proc = p;
            p.getOutputStream().close();
            watchMarker(marker, p);
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) {
                Matcher m = AUTH_URL.matcher(Linux.stripAnsi(line));
                if (url == null && m.find()) url = trimUrl(m.group());
            }
            code = p.waitFor();
        } catch (Exception ignored) {
        }
        proc = null;
        synchronized (LoginService.class) {
            exitCode = code;
            running = false;
        }
        if (wake != null && wake.isHeld()) wake.release();
        stopForeground(true);
        stopSelf();
    }

    private void watchMarker(File marker, Process p) {
        new Thread(() -> {
            while (proc == p) {
                if (marker.exists()) {
                    try {
                        String u = new String(java.nio.file.Files.readAllBytes(marker.toPath()), StandardCharsets.UTF_8).trim();
                        marker.delete();
                        if (u.startsWith("https://") && url == null) url = u;
                    } catch (Exception ignored) {
                    }
                }
                try { Thread.sleep(300); } catch (InterruptedException e) { return; }
            }
        }, "mc-open-watch").start();
    }

    static String trimUrl(String u) {
        while (!u.isEmpty() && ".,;:)]}>'\"".indexOf(u.charAt(u.length() - 1)) >= 0) u = u.substring(0, u.length() - 1);
        return u;
    }

    private Notification notification(String text) {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel("login", "Sign-in", NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, "login");
        } else {
            b = new Notification.Builder(this);
        }
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
        return b.setContentTitle("Mobile Codex")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)
                .setContentIntent(pi)
                .build();
    }

    @Override
    public void onDestroy() {
        if (wake != null && wake.isHeld()) wake.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
