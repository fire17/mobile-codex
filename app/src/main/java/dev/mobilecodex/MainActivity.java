package dev.mobilecodex;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Native front screen: background Linux + Codex setup, ChatGPT sign-in, then a minimal chat. */
public class MainActivity extends Activity {
    private static final int BG = Color.rgb(13, 13, 13);
    private static final int FG = Color.rgb(236, 236, 236);
    private static final int DIM = Color.rgb(142, 142, 160);
    private static final int BUBBLE_ME = Color.rgb(48, 48, 48);
    private static final int BUBBLE_AI = Color.rgb(28, 28, 30);


    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;

    // welcome screen
    private TextView status, version;
    private ProgressBar spinner;
    private Button signIn;

    // chat screen
    private LinearLayout messages;
    private ScrollView scroll;
    private EditText input;
    private Button send;

    private volatile Process chatProc;
    private boolean chatStarted;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        prefs = getSharedPreferences("mc", MODE_PRIVATE);
        showWelcome();
        setup();
    }

    // ------------------------------------------------------------ helpers

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private static GradientDrawable round(int color, float radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        return g;
    }

    private TextView text(String s, float sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    private void setStatus(String s, boolean busy) {
        ui.post(() -> {
            status.setText(s);
            spinner.setVisibility(busy ? View.VISIBLE : View.GONE);
        });
    }

    private Button pill(String label, int bg, int fg) {
        Button bt = new Button(this);
        bt.setText(label);
        bt.setAllCaps(false);
        bt.setTextSize(17);
        bt.setTextColor(fg);
        bt.setTypeface(Typeface.DEFAULT_BOLD);
        bt.setBackground(round(bg, dp(28)));
        bt.setPadding(dp(28), dp(14), dp(28), dp(14));
        bt.setStateListAnimator(null);
        return bt;
    }

    // ------------------------------------------------------------ welcome screen

    private void showWelcome() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(BG);
        root.setPadding(dp(32), dp(32), dp(32), dp(32));

        TextView logo = text("◎", 56, FG);
        logo.setGravity(Gravity.CENTER);
        root.addView(logo);

        TextView title = text("Mobile Codex", 30, FG);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(8), 0, dp(6));
        title.setOnLongClickListener(v -> { startActivity(new Intent(this, TerminalActivity.class)); return true; });
        root.addView(title);

        TextView sub = text("Codex, running on your phone.", 15, DIM);
        sub.setGravity(Gravity.CENTER);
        root.addView(sub);

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER);
        row.setPadding(0, dp(36), 0, dp(20));
        spinner = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        row.addView(spinner, new LinearLayout.LayoutParams(dp(18), dp(18)));
        status = text("Unpacking Linux…", 14, DIM);
        status.setPadding(dp(10), 0, 0, 0);
        row.addView(status);
        root.addView(row);

        signIn = pill("Sign in with ChatGPT", Color.WHITE, Color.BLACK);
        signIn.setEnabled(false);
        signIn.setAlpha(0.35f);
        signIn.setOnClickListener(v -> startLogin());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        root.addView(signIn, lp);

        version = text("", 12, DIM);
        version.setGravity(Gravity.CENTER);
        version.setPadding(0, dp(28), 0, 0);
        root.addView(version);

        setContentView(root);
    }

    private void setReady() {
        ui.post(() -> {
            if (Linux.authFile(this).exists()) {
                setStatus("Signed in ✓", false);
                showChat();
                return;
            }
            setStatus("Ready", false);
            signIn.setEnabled(true);
            signIn.setAlpha(1f);
        });
    }

    // ------------------------------------------------------------ background setup

    private void setup() {
        String cached = prefs.getString("codexVersion", null);
        if (Bootstrap.isReady(this) && cached != null) {
            version.setText(cached);
            new Thread(() -> {
                try { Bootstrap.prepareRuntime(this); } catch (IOException ignored) {}
                setReady();
                runCapture("/usr/local/bin/codex --version >/dev/null 2>&1"); // warm the page cache
            }).start();
            return;
        }
        setStatus("Unpacking Linux…", true);
        Bootstrap.run(this, new Bootstrap.Listener() {
            @Override public void onProgress(String line) { setStatus(line, true); }
            @Override public void onDone(boolean ok, String error) {
                if (!ok) { fail("Linux setup failed."); return; }
                checkCodex();
            }
        });
    }

    private void checkCodex() {
        setStatus("Starting Codex…", true);
        new Thread(() -> {
            String out = runCapture("/usr/local/bin/codex --version");
            String v = lastLine(out);
            if (v != null && v.toLowerCase().contains("codex")) {
                prefs.edit().putString("codexVersion", v).apply();
                ui.post(() -> version.setText(v));
                setReady();
            } else {
                fail("Codex did not start.");
            }
        }).start();
    }

    private void fail(String msg) {
        ui.post(() -> {
            setStatus("Something went wrong — tap to retry", false);
            version.setText(msg);
            status.setOnClickListener(v -> { status.setOnClickListener(null); version.setText(""); setup(); });
        });
    }

    /** Runs a script in proot and returns stripped combined output (blocking). */
    private String runCapture(String script) {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = Linux.sh(this, script).start();
            p.getOutputStream().close();
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
            }
            p.waitFor();
        } catch (Exception e) {
            sb.append("\n").append(e);
        }
        return Linux.stripAnsi(sb.toString());
    }

    private static String lastLine(String s) {
        String[] lines = s.trim().split("\n");
        return lines.length == 0 ? null : lines[lines.length - 1].trim();
    }

    private static String tail(String s, int n) {
        return s.length() <= n ? s : s.substring(s.length() - n);
    }

    // ------------------------------------------------------------ sign in

    private boolean openedForThisRun;
    private boolean polling;

    private void startLogin() {
        signIn.setEnabled(false);
        signIn.setAlpha(0.35f);
        openedForThisRun = false;
        setStatus("Opening sign-in…", true);
        Intent svc = new Intent(this, LoginService.class);
        if (LoginService.running) LoginService.cancel();
        ui.postDelayed(() -> {
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(svc); else startService(svc);
            startPolling();
        }, LoginService.running ? 800 : 0);
    }

    private void startPolling() {
        if (polling) return;
        polling = true;
        ui.postDelayed(loginPoll, 400);
    }

    private final Runnable loginPoll = new Runnable() {
        @Override public void run() {
            boolean signedIn = Linux.authFile(MainActivity.this).exists();
            if (signedIn && !LoginService.running) {
                polling = false;
                setStatus("Signed in ✓", false);
                ui.postDelayed(MainActivity.this::showChat, 700);
                return;
            }
            String u = LoginService.url;
            if (u != null && !openedForThisRun) {
                openedForThisRun = true;
                setStatus("Finish signing in in the browser…", true);
                openCustomTab(u);
            }
            if (!LoginService.running && LoginService.exitCode != null) {
                polling = false;
                setStatus("Sign-in didn't finish. Try again.", false);
                signIn.setEnabled(true);
                signIn.setAlpha(1f);
                return;
            }
            ui.postDelayed(this, 500);
        }
    };

    @Override
    protected void onResume() {
        super.onResume();
        if (signIn != null && !chatStarted && !polling && (LoginService.running || LoginService.exitCode != null)) {
            startPolling();
        }
    }

    private void openCustomTab(String url) {
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        Bundle extras = new Bundle();
        extras.putBinder("android.support.customtabs.extra.SESSION", null);
        i.putExtras(extras);
        i.putExtra("android.support.customtabs.extra.TOOLBAR_COLOR", BG);
        try {
            startActivity(i);
        } catch (ActivityNotFoundException e) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (ActivityNotFoundException e2) {
                Intent w = new Intent(this, LoginActivity.class);
                w.putExtra(LoginActivity.EXTRA_URL, url);
                startActivity(w);
            }
        }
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
        } catch (IOException e) {
            return "";
        }
    }

    // ------------------------------------------------------------ chat

    private void showChat() {
        if (chatStarted) return;
        chatStarted = true;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        TextView title = text("Mobile Codex", 18, FG);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(14), 0, dp(10));
        title.setOnLongClickListener(v -> { startActivity(new Intent(this, TerminalActivity.class)); return true; });
        root.addView(title);

        scroll = new ScrollView(this);
        messages = new LinearLayout(this);
        messages.setOrientation(LinearLayout.VERTICAL);
        messages.setPadding(dp(12), dp(8), dp(12), dp(8));
        scroll.addView(messages);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(10), dp(8), dp(10), dp(10));
        input = new EditText(this);
        input.setHint("Ask Codex…");
        input.setHintTextColor(DIM);
        input.setTextColor(FG);
        input.setTextSize(16);
        input.setMaxLines(5);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setBackground(round(Color.rgb(33, 33, 33), dp(22)));
        input.setPadding(dp(16), dp(10), dp(16), dp(10));
        bar.addView(input, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        send = pill("Send", Color.WHITE, Color.BLACK);
        send.setPadding(dp(18), dp(10), dp(18), dp(10));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = dp(8);
        bar.addView(send, slp);
        send.setOnClickListener(v -> onSend());
        root.addView(bar);

        setContentView(root);
        bubble("Hi! I'm Codex, running in Debian Linux on this phone. Ask me anything.", false);
    }

    private TextView bubble(String s, boolean mine) {
        TextView t = text(s, 15, FG);
        t.setTextIsSelectable(true);
        t.setBackground(round(mine ? BUBBLE_ME : BUBBLE_AI, dp(18)));
        t.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = mine ? Gravity.END : Gravity.START;
        lp.topMargin = dp(6);
        if (mine) lp.leftMargin = dp(48); else lp.rightMargin = dp(48);
        messages.addView(t, lp);
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        return t;
    }

    private void onSend() {
        if (chatProc != null) { // acts as Stop while running
            chatProc.destroy();
            return;
        }
        String prompt = input.getText().toString().trim();
        if (prompt.isEmpty()) return;
        input.setText("");
        bubble(prompt, true);
        TextView reply = bubble("thinking…", false);
        reply.setTextColor(DIM);
        send.setText("Stop");
        final boolean first = !prefs.getBoolean("hasSession", false);
        new Thread(() -> {
            String q = "'" + prompt.replace("'", "'\\''") + "'";
            String flags = "--skip-git-repo-check -s danger-full-access -o /tmp/.mc-last";
            String cmd = "mkdir -p /root/work && cd /root/work && rm -f /tmp/.mc-last && "
                    + (first ? "/usr/local/bin/codex exec " + flags + " " + q
                             : "/usr/local/bin/codex exec " + flags + " resume --last " + q
                               + " || /usr/local/bin/codex exec " + flags + " " + q);
            String out;
            int code = -1;
            try {
                Process p = Linux.sh(this, cmd).start();
                chatProc = p;
                p.getOutputStream().close();
                StringBuilder sb = new StringBuilder();
                try (InputStream in = p.getInputStream()) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                }
                code = p.waitFor();
                out = Linux.stripAnsi(sb.toString());
            } catch (Exception e) {
                out = e.toString();
            }
            chatProc = null;
            File last = new File(Linux.rootfs(this), "tmp/.mc-last");
            String answer = last.exists() ? readSmall(last).trim() : "";
            if (answer.isEmpty()) answer = code == 0 ? tail(out.trim(), 4000) : "⚠ " + tail(out.trim(), 1500);
            if (code == 0) prefs.edit().putBoolean("hasSession", true).apply();
            final String a = answer.isEmpty() ? "(no output)" : answer;
            ui.post(() -> {
                reply.setText(a);
                reply.setTextColor(FG);
                send.setText("Send");
                scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
            });
        }).start();
    }

    @Override
    protected void onDestroy() {
        Process p = chatProc;
        if (p != null) p.destroy();
        super.onDestroy();
    }
}
