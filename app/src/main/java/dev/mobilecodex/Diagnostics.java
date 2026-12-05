package dev.mobilecodex;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * "Run diagnostics": streams each step live (current step + elapsed seconds), then offers Share / Copy.
 * Everything is redacted (tokens/keys/JWTs/emails) before it is shown or shared.
 */
final class Diagnostics {
    private static final Pattern SECRET = Pattern.compile(
            "(?i)(token|secret|key|bearer|authorization)\\s*[=:]\\s*\\S+|ey[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]+\\.?[A-Za-z0-9_-]*|sk-[A-Za-z0-9_-]+|[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");

    static String redact(String s) { return SECRET.matcher(s).replaceAll("[redacted]"); }

    private final Activity act;
    private final Profile p;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final StringBuilder report = new StringBuilder();
    private TextView view;
    private ScrollView scroll;
    private AlertDialog dlg;
    private volatile String step = "";
    private volatile long stepStart;
    private volatile boolean done;

    private Diagnostics(Activity a, Profile p) { act = a; this.p = p; }

    static void run(Activity a, Profile p) { new Diagnostics(a, p).start(); }

    private void start() {
        view = new TextView(act);
        view.setTypeface(Typeface.MONOSPACE);
        view.setTextSize(11);
        view.setTextIsSelectable(true);
        int pad = (int) (16 * act.getResources().getDisplayMetrics().density);
        view.setPadding(pad, pad / 2, pad, pad / 2);
        scroll = new ScrollView(act);
        scroll.addView(view);
        dlg = new AlertDialog.Builder(act).setTitle("Diagnostics").setView(scroll)
                .setPositiveButton("Close", null)
                .setNeutralButton("Copy", null)
                .setNegativeButton("Share", null)
                .show();
        dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> copy());
        dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> share());
        header();
        ui.post(ticker);
        new Thread(this::steps, "diagnostics").start();
    }

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            render();
            if (!done) ui.postDelayed(this, 500);
        }
    };

    private void render() {
        String live = done ? "" : "\n⏳ running: " + step + " (" + (System.currentTimeMillis() - stepStart) / 1000 + " s)";
        String text;
        synchronized (report) { text = report.toString(); }
        view.setText(text + live);
        scroll.post(() -> scroll.fullScroll(ScrollView.FOCUS_DOWN));
    }

    private void line(String s) {
        synchronized (report) { report.append(redact(s)).append('\n'); }
        ui.post(this::render);
    }

    private void begin(String s) { step = s; stepStart = System.currentTimeMillis(); ui.post(this::render); }

    private void header() {
        String vn = "?";
        long vc = 0;
        try {
            android.content.pm.PackageInfo pi = act.getPackageManager().getPackageInfo(act.getPackageName(), 0);
            vn = pi.versionName;
            vc = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
        } catch (Exception ignored) {}
        line("Mobile Codex " + vn + " (" + vc + ") · Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ") · "
                + Build.MANUFACTURER + " " + Build.MODEL);
        line("proot: " + Linux.prootName() + " · isolation " + (Linux.strict ? "ON" : "OFF") + " · account " + (p == null ? "root" : p.user()));
        line("");
    }

    /** Runs a shell under the given launcher and streams its lines; returns full output. */
    private String stream(String title, ProcessBuilder pb, java.util.function.Predicate<String> keep) {
        begin(title);
        StringBuilder all = new StringBuilder();
        try {
            pb.redirectErrorStream(true);
            Process pr = pb.start();
            pr.getOutputStream().close();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(pr.getInputStream(), StandardCharsets.UTF_8))) {
                String l;
                while ((l = r.readLine()) != null) {
                    l = Linux.stripAnsi(l);
                    all.append(l).append('\n');
                    if (keep == null || keep.test(l)) line(l);
                }
            }
            pr.waitFor();
        } catch (Exception e) {
            line("could not run: " + e.getMessage());
        }
        return all.toString();
    }

    private static final String PROBE =
            "cd \"$HOME/work\" 2>/dev/null || cd /tmp; H=\"${CODEX_HOME:-$HOME/.codex}\"; "
            + "OPENAI_API_KEY=mc-probe CODEX_API_KEY=mc-probe timeout 40 /usr/local/bin/codex exec --skip-git-repo-check "
            + "-s danger-full-access -c approval_policy=\"never\" 'mc diagnostics probe' </dev/null 2>&1 "
            + "| grep -iE 'not permitted|permission denied|failed to save|os error|rollout writer|PATH aliases' | head -8; "
            + "n=$(grep -rl 'mc diagnostics probe' \"$H/sessions\" 2>/dev/null | head -5); "
            + "if [ -n \"$n\" ]; then echo 'PROBE PASS transcript written'; rm -f $n; else echo 'PROBE FAIL no transcript written'; fi";

    private void steps() {
        try {
            begin("ownership repair");
            String rep = Profile.repair(act, p, true);
            line("ownership repair: " + (rep == null ? "ok (CODEX_HOME writable)" : rep));

            line("");
            line("--- file operations in CODEX_HOME as " + (p == null ? "root" : p.user()) + " ---");
            stream("file operations", Linux.shAs(act, p, Stages.selfTestScript()), null);

            line("");
            line("--- codex transcript probe in 3 modes (no model turn) ---");
            String[] names = {"USERLAND as " + (p == null ? "root" : p.user()), "USERLAND as root (-0)", "Termux proot as root (-0)"};
            int[] modes = {Linux.MODE_USER, Linux.MODE_USERLAND_ROOT, Linux.MODE_TERMUX_ROOT};
            for (int i = 0; i < modes.length; i++) {
                line("[" + names[i] + "]");
                String out = stream("probe: " + names[i], Linux.shMode(act, p, modes[i], null, PROBE), null);
                if (!out.contains("PROBE PASS") && !out.contains("PROBE FAIL")) line("PROBE ? (no result)");
            }

            line("");
            line("--- proot -v 2 trace of the probe (" + (p == null ? "root" : p.user()) + "), failing calls only ---");
            String trace = stream("proot -v 2 trace", Linux.shMode(act, p, Linux.MODE_USER, "2", PROBE),
                    l -> false);
            int shown = 0;
            String[] tl = trace.split("\n");
            StringBuilder sel = new StringBuilder();
            for (int i = tl.length - 1; i >= 0 && shown < 40; i--) {
                String l = tl[i];
                if (l.contains("rollout-") || l.contains("arg0") || l.contains("EPERM") || l.contains("EACCES") || l.contains("= -1")
                        || l.contains("PROBE")) {
                    sel.insert(0, l + "\n");
                    shown++;
                }
            }
            for (String l : sel.toString().split("\n")) if (!l.isEmpty()) line(l);
            if (shown == 0) line("(no matching trace lines; " + tl.length + " lines total)");

            line("");
            line("--- CODEX_HOME listing and the owner/mode proot keeps ---");
            stream("listing", Linux.shAs(act, p, "ls -la \"${CODEX_HOME:-$HOME/.codex}\" 2>&1 | head -25"), null);
            if (p != null) {
                stream("listing as root", Linux.sh(act, "ls -la " + p.codexHome() + " 2>&1 | head -25; ls -ld " + p.home() + " 2>&1"), null);
                java.io.File home = p.hostHome(act);
                line(Profile.metaOf(home.getParentFile(), p.user()));
                line(Profile.metaOf(home, ".codex"));
                java.io.File ch = new java.io.File(home, ".codex");
                for (String n : new String[]{"sessions", "tmp", "log", "config.toml", "auth.json"})
                    if (new java.io.File(ch, n).exists() || new java.io.File(ch, Profile.META + n).exists()) line(Profile.metaOf(ch, n));
            }
            line("");
            line("done.");
        } catch (Throwable t) {
            line("diagnostics stopped: " + t);
        }
        done = true;
        ui.post(this::render);
    }

    private String text() { synchronized (report) { return redact(report.toString()); } }

    private void copy() {
        ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Mobile Codex diagnostics", text()));
        Ui.toast(act, "Copied");
    }

    private void share() {
        Intent i = new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, "Mobile Codex diagnostics")
                .putExtra(Intent.EXTRA_TEXT, text());
        act.startActivity(Intent.createChooser(i, "Share diagnostics"));
    }
}
