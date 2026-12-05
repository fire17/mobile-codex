package dev.mobilecodex;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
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

    static final String EXTRA_PROFILE = "profile";

    static volatile Listener listener;
    private static volatile boolean running;
    private static volatile int profileN;
    private static volatile String lastUrl;

    private static final String CHANNEL = "login";
    private static final Pattern AUTH_URL = Pattern.compile("https://auth\\.openai\\.com/\\S+");
    private static final Pattern SECRET = Pattern.compile(
            "(?i)(token|secret|key|bearer)\\s*[=:]\\s*\\S+|ey[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]+\\.?[A-Za-z0-9_-]*|sk-[A-Za-z0-9]+|\\?\\S+");

    private volatile Process proc;
    private PowerManager.WakeLock wake;

    static boolean isRunning() { return running; }
    /** The account (Linux user codex<N>) the running sign-in belongs to; 0 when idle. */
    static int profileN() { return running ? profileN : 0; }

    /** Asks a running sign-in to stop (cancel). */
    static void cancel(Context c) { c.stopService(new Intent(c, LoginService.class)); }

    /** Creating the first channel while an activity is in front makes Android 13+ ask for notification permission. */
    static void ensureChannel(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Signing in", NotificationManager.IMPORTANCE_LOW));
    }

    static boolean notificationsEnabled(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
        if (!nm.areNotificationsEnabled()) return false;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = nm.getNotificationChannel(CHANNEL);
            return ch == null || ch.getImportance() != NotificationManager.IMPORTANCE_NONE;
        }
        return true;
    }

    /** Brings MainActivity back to the front of its task, which finishes the Custom Tab sitting above it. */
    static Intent returnIntent(Context c) {
        return new Intent(c, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_SIGNED_IN, true);
    }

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
        Profile p = intent == null ? null : Profile.find(this, intent.getIntExtra(EXTRA_PROFILE, 0));
        if (p == null) { stopForeground(true); stopSelf(); return START_NOT_STICKY; }
        running = true;
        profileN = p.n;
        lastUrl = null;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mobilecodex:login");
        wake.acquire(15 * 60 * 1000L);
        new Thread(() -> runLogin(p), "codex-login").start();
        return START_NOT_STICKY;
    }

    private Notification notification() {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            ensureChannel(this);
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        return b.setContentTitle("Mobile Codex")
                .setContentText("Signing in to ChatGPT…")
                .setSmallIcon(R.drawable.ic_stat_codex)
                .setOngoing(true)
                .build();
    }

    private void runLogin(Profile profile) {
        File marker = new File(Linux.rootfs(this), "tmp/.mc-open-url");
        marker.delete();
        new File(Linux.rootfs(this), "tmp/" + Profile.META + ".mc-open-url").delete(); // else the next user can't overwrite it
        int exit = -1;
        String error = null;
        try {
            Process p = Linux.codexProcess(this, profile, "login").start(); // as codex<N>, CODEX_HOME=/home/codex<N>/.codex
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
        boolean ok = exit == 0 && profile.signedIn(this);
        if (ok) bringBack(l == null); // post the fallback first so the activity can cancel it when it returns
        if (l != null) l.onDone(exit, error == null ? null : shortError(error));
        if (wake != null && wake.isHeld()) wake.release();
        stopForeground(true);
        stopSelf();
    }

    /**
     * Started while our foreground-service notification is still up. On Android 10+ this is allowed
     * because our task (holding the Custom Tab) is the foreground task. If the start is blocked anyway,
     * the user still gets a one-tap "Signed in" notification that does the same thing.
     */
    private void bringBack(boolean startHere) {
        if (startHere) { // the activity is gone, so start it from here (NEW_TASK lands in our existing task)
            try {
                startActivity(returnIntent(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception ignored) {}
        }
        try {
            PendingIntent pi = PendingIntent.getActivity(this, 0, returnIntent(this),
                    PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.notify(2, b.setContentTitle("Mobile Codex").setContentText("Signed in ✓ Tap to return")
                    .setSmallIcon(R.drawable.ic_stat_codex).setAutoCancel(true).setContentIntent(pi).build());
        } catch (Exception ignored) {}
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
