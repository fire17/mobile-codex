package dev.mobilecodex;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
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

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.util.Date;
import org.json.JSONObject;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Native front screen: background Linux + Codex setup, ChatGPT sign-in, then a minimal chat. */
public class MainActivity extends Activity implements CodexService.Listener {
    private static final int BG = Color.rgb(13, 13, 13);
    private static final int FG = Color.rgb(236, 236, 236);
    private static final int DIM = Color.rgb(142, 142, 160);
    private static final int BUBBLE_ME = Color.rgb(48, 48, 48);
    private static final int BUBBLE_AI = Color.rgb(28, 28, 30);

    static final String INSTALL_SCRIPT =
            "set -e; mkdir -p /usr/local/bin /root/.codex /root/work; cd /tmp; "
            + "wget -q -O c.tgz https://github.com/openai/codex/releases/latest/download/codex-aarch64-unknown-linux-musl.tar.gz; "
            + "tar xzf c.tgz; mv -f codex-aarch64-unknown-linux-musl /usr/local/bin/codex; chmod 755 /usr/local/bin/codex; rm -f c.tgz; "
            + "grep -qs '^sandbox_mode' /root/.codex/config.toml || "
            + "{ echo 'sandbox_mode = \"danger-full-access\"'; cat /root/.codex/config.toml 2>/dev/null; } > /root/.codex/c.new && mv /root/.codex/c.new /root/.codex/config.toml; "
            + "/usr/local/bin/codex --version";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;

    // welcome screen
    private TextView status, version;
    private ProgressBar spinner;
    private Button signIn;

    private boolean urlOpened, loginStarted;
    private boolean chatStarted;

    // home screen (after sign-in): usage card + conversations card
    private View homeRoot;
    private LinearLayout sessionsBox;
    private TextView engineLine;
    private boolean onHome;
    private TextView homeAccount, homeVersion, homeTokens, homeUpdated;
    private LinearLayout limitsBox;
    private Button refresh;
    private volatile boolean fetching;
    private boolean ready;
    private LinearLayout notifyBox;
    static final String EXTRA_SIGNED_IN = "signedIn";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        prefs = getSharedPreferences("mc", MODE_PRIVATE);
        LoginService.ensureChannel(this); // triggers the Android 13+ notification prompt at first launch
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
        status = text("Preparing Linux…", 14, DIM);
        status.setPadding(dp(10), 0, 0, 0);
        row.addView(status);
        root.addView(row);

        notifyBox = new LinearLayout(this);
        notifyBox.setOrientation(LinearLayout.VERTICAL);
        notifyBox.setGravity(Gravity.CENTER);
        notifyBox.setPadding(0, 0, 0, dp(16));
        notifyBox.setVisibility(View.GONE);
        TextView nt = text("Allow notifications so sign-in can finish in the background", 14, FG);
        nt.setGravity(Gravity.CENTER);
        nt.setPadding(0, 0, 0, dp(10));
        notifyBox.addView(nt);
        Button enable = pill("Enable", Color.rgb(48, 48, 48), FG);
        enable.setOnClickListener(v -> openNotificationSettings());
        notifyBox.addView(enable);
        root.addView(notifyBox);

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
            ready = true;
            updateSignInGate();
        });
    }

    /** Sign in stays disabled until notifications are allowed (the foreground service needs its notification). */
    private void updateSignInGate() {
        if (signIn == null || chatStarted) return;
        boolean ok = LoginService.notificationsEnabled(this);
        notifyBox.setVisibility(ok || !ready ? View.GONE : View.VISIBLE);
        boolean enabled = ready && ok && !LoginService.isRunning();
        signIn.setEnabled(enabled);
        signIn.setAlpha(enabled ? 1f : 0.35f);
    }

    private void openNotificationSettings() {
        Intent i;
        if (Build.VERSION.SDK_INT >= 26) {
            i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        } else {
            i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()));
        }
        try { startActivity(i); } catch (ActivityNotFoundException e) {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
        }
    }

    // ------------------------------------------------------------ background setup

    private void setup() {
        String cached = prefs.getString("codexVersion", null);
        if (Bootstrap.isReady(this) && cached != null && Linux.codexBin(this).exists()) {
            version.setText(cached);
            new Thread(() -> {
                try { Bootstrap.prepareRuntime(this); } catch (IOException ignored) {}
                setReady();
                runCapture("/usr/local/bin/codex --version >/dev/null 2>&1"); // warm the page cache
            }).start();
            return;
        }
        setStatus("Preparing Linux…", true);
        Bootstrap.run(this, new Bootstrap.Listener() {
            @Override public void onProgress(String line) { setStatus("Preparing Linux… " + shortProgress(line), true); }
            @Override public void onDone(boolean ok, String error) {
                if (!ok) { fail("Linux setup failed: " + error); return; }
                installCodex();
            }
        });
    }

    private static String shortProgress(String line) {
        Matcher m = Pattern.compile("(\\d+%|\\d+ files)").matcher(line);
        return m.find() ? m.group(1) : "";
    }

    private void installCodex() {
        setStatus("Installing Codex…", true);
        new Thread(() -> {
            String out = runCapture(Linux.codexBin(this).exists() ? "/usr/local/bin/codex --version" : INSTALL_SCRIPT);
            String v = lastLine(out);
            if (v != null && v.toLowerCase().contains("codex")) {
                prefs.edit().putString("codexVersion", v).apply();
                ui.post(() -> version.setText(v));
                setReady();
            } else {
                fail("Codex install failed:\n" + tail(out, 400));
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

    /** The login runs in LoginService (foreground + WakeLock) so it survives while the browser is in front. */
    private final LoginService.Listener loginListener = new LoginService.Listener() {
        @Override public void onUrl(String url) { ui.post(() -> openUrlOnce(url)); }
        @Override public void onDone(int exit, String error) { ui.post(() -> finishLogin(exit, error)); }
    };

    private void startLogin() {
        signIn.setEnabled(false);
        signIn.setAlpha(0.35f);
        urlOpened = false;
        loginStarted = true;
        version.setText("");
        setStatus("Opening sign-in…", true);
        LoginService.listener = loginListener;
        Intent svc = new Intent(this, LoginService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc); else startService(svc);
    }

    private void finishLogin(int exit, String error) {
        if (exit == 0 && Linux.authFile(this).exists()) {
            // Back to the front of our task: this closes the Custom Tab above us. onNewIntent moves to chat.
            startActivity(LoginService.returnIntent(this));
            return;
        }
        if (checkSignedIn()) return;
        setStatus("Sign-in didn't finish. Please try again.", false);
        version.setText(error == null ? "" : error);
        updateSignInGate();
    }

    /** Existence check only; auth.json is never read. */
    private boolean checkSignedIn() {
        if (chatStarted) return true;
        if (!Linux.authFile(this).exists()) return false;
        setStatus("Signed in ✓", false);
        version.setText("");
        ui.postDelayed(this::showChat, 700);
        return true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (LoginService.isRunning()) { LoginService.listener = loginListener; loginStarted = true; }
        if (loginStarted && status != null) checkSignedIn(); // back from the browser
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(2);
        updateSignInGate();
        if (chatStarted && onHome) { refreshUsage(); renderSessions(); } // auto-refresh when returning to home
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (status != null) checkSignedIn();
    }

    private void openUrlOnce(String url) {
        if (urlOpened) return;
        urlOpened = true;
        setStatus("Finish signing in in the browser…", true);
        openCustomTab(url);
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

    /** Signed in: build the (kept) chat view and land on the home screen. */
    private void showChat() {
        if (chatStarted) return;
        chatStarted = true;
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(2); // "Tap to return" no longer needed
        CodexService.ensureStarted(this);
        CodexService.listeners.add(this);
        showHome();
    }

    @Override
    public void onChanged(String threadId) {
        if (threadId == null && onHome) ui.post(this::renderSessions);
    }

    // ------------------------------------------------------------ home

    private void showHome() {
        if (homeRoot == null) homeRoot = buildHome();
        setContentView(homeRoot);
        onHome = true;
        refreshUsage();
        renderSessions();
        CodexService s = CodexService.get();
        if (s != null) s.refreshPast();
    }

    private void openThread(String id) {
        CodexService s = CodexService.get();
        if (s != null && s.tui()) startActivity(new Intent(this, TuiActivity.class).putExtra(TuiActivity.EXTRA_THREAD, id));
        else startActivity(new Intent(this, ChatActivity.class).putExtra(ChatActivity.EXTRA_THREAD, id));
    }

    private View buildHome() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        sv.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(28), dp(24), dp(24));
        sv.addView(root);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("Mobile Codex", 26, FG);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setOnLongClickListener(v -> { startActivity(new Intent(this, TerminalActivity.class)); return true; });
        titleRow.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView gear = text("⚙", 24, DIM);
        gear.setPadding(dp(12), 0, dp(4), 0);
        gear.setOnClickListener(v -> showSettings());
        titleRow.addView(gear);
        root.addView(titleRow);
        homeAccount = text("", 14, DIM);
        homeAccount.setPadding(0, dp(4), 0, dp(20));
        root.addView(homeAccount);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(round(BUBBLE_AI, dp(18)));
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView ut = text("Usage limits", 16, FG);
        ut.setTypeface(Typeface.DEFAULT_BOLD);
        head.addView(ut, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        refresh = pill("Refresh", Color.rgb(48, 48, 48), FG);
        refresh.setTextSize(13);
        refresh.setPadding(dp(14), dp(6), dp(14), dp(6));
        refresh.setOnClickListener(v -> refreshUsage());
        head.addView(refresh);
        card.addView(head);
        limitsBox = new LinearLayout(this);
        limitsBox.setOrientation(LinearLayout.VERTICAL);
        limitsBox.setPadding(0, dp(8), 0, 0);
        card.addView(limitsBox);
        homeUpdated = text("", 12, DIM);
        homeUpdated.setPadding(0, dp(10), 0, 0);
        card.addView(homeUpdated);
        root.addView(card);

        // conversations card
        LinearLayout sc = new LinearLayout(this);
        sc.setOrientation(LinearLayout.VERTICAL);
        sc.setBackground(round(BUBBLE_AI, dp(18)));
        sc.setPadding(dp(18), dp(16), dp(18), dp(12));
        LinearLayout sh = new LinearLayout(this);
        sh.setGravity(Gravity.CENTER_VERTICAL);
        TextView st = text("Conversations", 16, FG);
        st.setTypeface(Typeface.DEFAULT_BOLD);
        sh.addView(st, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button nw = pill("+ New", Color.WHITE, Color.BLACK);
        nw.setTextSize(13);
        nw.setPadding(dp(14), dp(6), dp(14), dp(6));
        nw.setOnClickListener(v -> newConversation());
        sh.addView(nw);
        sc.addView(sh);
        engineLine = text("", 12, DIM);
        engineLine.setPadding(0, dp(4), 0, 0);
        sc.addView(engineLine);
        sessionsBox = new LinearLayout(this);
        sessionsBox.setOrientation(LinearLayout.VERTICAL);
        sc.addView(sessionsBox);
        LinearLayout.LayoutParams scl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scl.topMargin = dp(16);
        root.addView(sc, scl);

        homeTokens = text("", 13, DIM);
        homeTokens.setPadding(0, dp(16), 0, 0);
        root.addView(homeTokens);
        homeVersion = text("", 12, DIM);
        homeVersion.setPadding(0, dp(4), 0, dp(20));
        root.addView(homeVersion);
        updateHomeStatic();
        return sv;
    }

    // ------------------------------------------------------------ conversations

    private void newConversation() {
        CodexService s = CodexService.get();
        if (s == null) { CodexService.ensureStarted(this); Toast.makeText(this, "Starting Codex…", Toast.LENGTH_SHORT).show(); return; }
        s.newThread((id, err) -> {
            if (id != null) openThread(id);
            else Toast.makeText(this, "Couldn't start: " + err, Toast.LENGTH_LONG).show();
        });
    }

    private void renderSessions() {
        if (sessionsBox == null) return;
        sessionsBox.removeAllViews();
        CodexService s = CodexService.get();
        if (s == null) { engineLine.setText("Starting…"); return; }
        String eng = s.app() ? "App Server" : s.tui() ? "Simple (Codex TUI)" : "Exec";
        String line = s.fellBack ? "App Server unavailable, using Exec" : "Engine: " + eng;
        if (s.tui() && s.tmux.installing()) line = "Installing tmux…";
        else if (s.tui() && s.tmux.setupError != null) line = "Simple engine: " + s.tmux.setupError;
        engineLine.setText(line);
        updateHomeStatic();
        if (s.convs.isEmpty()) {
            TextView none = text("No open conversations. Tap + New.", 14, DIM);
            none.setPadding(0, dp(10), 0, dp(4));
            sessionsBox.addView(none);
        }
        java.util.List<CodexService.Conv> open = new java.util.ArrayList<>(s.convs.values());
        java.util.Collections.sort(open, (a, b) -> Long.compare(b.lastActivity, a.lastActivity));
        java.util.Set<String> openIds = new java.util.HashSet<>();
        for (CodexService.Conv c : open) {
            openIds.add(c.id);
            if (c.sessionId != null) openIds.add(c.sessionId);
            String meta = s.tui() ? (c.preview.isEmpty() ? Ui.ago(c.lastActivity) : c.preview)
                    : (c.model == null ? "default model" : c.model) + (c.effort == null ? "" : " · " + c.effort) + " · " + Ui.ago(c.lastActivity);
            sessionsBox.addView(sessionRow(Ui.glyph(c.state), Ui.glyphColor(c.state), c.title, meta, null,
                    v -> openThread(c.id),
                    v -> { confirmClose(c); return true; }));
        }
        if (!s.past.isEmpty()) {
            TextView ph = text("Past", 13, DIM);
            ph.setPadding(0, dp(14), 0, dp(2));
            sessionsBox.addView(ph);
            int n = 0;
            for (org.json.JSONObject t : s.past) {
                String id = t.optString("id");
                if (openIds.contains(id) || n++ >= 15) continue;
                String title = t.optString("name", "");
                if (title.isEmpty() || "null".equals(title)) title = t.optString("preview", "Conversation");
                long upd = Ui.toMillis(t.optLong("updatedAt", 0));
                String meta = (t.isNull("model") ? "" : t.optString("model", "")) + (upd > 0 ? (t.isNull("model") ? "" : " · ") + Ui.ago(upd) : "");
                sessionsBox.addView(sessionRow("○", DIM, CodexService.oneLine(title), meta, "Resume",
                        v -> s.resume(id, (tid, err) -> {
                            if (tid != null) openThread(tid);
                            else Toast.makeText(this, "Couldn't resume: " + err, Toast.LENGTH_LONG).show();
                        }), null));
            }
        }
    }

    private View sessionRow(String glyph, int glyphColor, String title, String meta, String action,
                            View.OnClickListener click, View.OnLongClickListener longClick) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, dp(10));
        TextView g = text(glyph, 16, glyphColor);
        g.setPadding(0, 0, dp(12), 0);
        row.addView(g);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t = text(title, 15, FG);
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        col.addView(t);
        if (meta != null && !meta.isEmpty()) col.addView(text(meta, 12, DIM));
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (action != null) {
            TextView a = text(action, 13, FG);
            a.setBackground(round(Color.rgb(48, 48, 48), dp(14)));
            a.setPadding(dp(12), dp(5), dp(12), dp(5));
            a.setOnClickListener(click);
            row.addView(a);
        }
        row.setOnClickListener(click);
        if (longClick != null) row.setOnLongClickListener(longClick);
        return row;
    }

    private void confirmClose(CodexService.Conv c) {
        new android.app.AlertDialog.Builder(this)
                .setTitle(c.title)
                .setItems(new String[]{"Open", "Close" + ("running".equals(c.state) ? " (stops it)" : ""), "Archive"}, (d, w) -> {
                    CodexService s = CodexService.get();
                    if (s == null) return;
                    if (w == 0) openThread(c.id);
                    else if (w == 1) s.close(c.id);
                    else s.archive(c.id);
                }).show();
    }

    private void showSettings() {
        String cur = Prefs.engine(this);
        String[] labels = {
                "Simple (default)\nThe real Codex app (TUI) running in tmux in the background; you see and type into it live.",
                "Exec\nOne codex exec process per message; native chat view, replies appear step by step.",
                "App Server\nOne long-lived codex app-server: native chat with live token streaming, compact, fork, approvals."};
        String[] values = {"simple", "exec", "appserver"};
        int sel = "appserver".equals(cur) ? 2 : "exec".equals(cur) ? 1 : 0;
        new android.app.AlertDialog.Builder(this)
                .setTitle("Engine")
                .setSingleChoiceItems(labels, sel, (d, w) -> {
                    String e = values[w];
                    Prefs.setEngine(this, e);
                    CodexService s = CodexService.get();
                    if (s != null) s.setEngine(e);
                    d.dismiss();
                    renderSessions();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void updateHomeStatic() {
        if (homeVersion == null) return;
        String v = prefs.getString("codexVersion", "");
        homeVersion.setText(v);
        long total = 0;
        CodexService s = CodexService.get();
        if (s != null) for (CodexService.Conv c : s.convs.values()) total += c.tokensTotal;
        homeTokens.setText(total == 0 ? "" : "Tokens in open conversations: " + fmt(total));
    }

    private static String fmt(long n) { return String.format(java.util.Locale.US, "%,d", n); }

    private void refreshUsage() {
        if (fetching || homeRoot == null) return;
        fetching = true;
        refresh.setEnabled(false);
        refresh.setText("…");
        homeUpdated.setText("Checking limits…");
        new Thread(() -> {
            Usage.Result r = Usage.fetch(this);
            ui.post(() -> { fetching = false; showUsage(r); });
        }).start();
    }

    private void showUsage(Usage.Result r) {
        refresh.setEnabled(true);
        refresh.setText("Refresh");
        updateHomeStatic();
        StringBuilder acct = new StringBuilder();
        if (r.plan != null) acct.append(cap(r.plan)).append(" plan");
        if (r.email != null) acct.append(acct.length() > 0 ? " · " : "").append(r.email); // shown on device only
        if (r.credits != null) acct.append(acct.length() > 0 ? " · " : "").append("credits: ").append(r.credits);
        if (acct.length() > 0) homeAccount.setText(acct);
        if (r.primary == null && r.secondary == null) {
            limitsBox.removeAllViews();
            limitsBox.addView(text(r.error != null ? "Couldn't read limits: " + shorten(r.error) : "No limit data reported.", 14, DIM));
        } else {
            limitsBox.removeAllViews();
            addWindow(r.primary, "5-hour");
            addWindow(r.secondary, "Weekly");
        }
        homeUpdated.setText("As of " + DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date(r.fetchedAt)));
    }

    private void addWindow(Usage.Window w, String fallbackLabel) {
        if (w == null) return;
        String label = w.windowMins == 300 ? "5-hour" : w.windowMins == 10080 ? "Weekly"
                : w.windowMins > 0 ? (w.windowMins % 1440 == 0 ? (w.windowMins / 1440) + "-day" : w.windowMins % 60 == 0 ? (w.windowMins / 60) + "-hour" : w.windowMins + "-min")
                : fallbackLabel;
        LinearLayout row = new LinearLayout(this);
        row.setPadding(0, dp(12), 0, dp(4));
        TextView l = text(label, 15, FG);
        row.addView(l, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(text(w.usedPercent + "% used", 15, FG));
        limitsBox.addView(row);
        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgress(Math.max(0, Math.min(100, w.usedPercent)));
        int c = w.usedPercent >= 90 ? Color.rgb(239, 83, 80) : w.usedPercent >= 70 ? Color.rgb(255, 183, 77) : Color.rgb(102, 187, 106);
        bar.setProgressTintList(ColorStateList.valueOf(c));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(Color.rgb(60, 60, 64)));
        limitsBox.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8)));
        if (w.resetsAt > 0) {
            long mins = Math.max(0, (w.resetsAt * 1000 - System.currentTimeMillis()) / 60000);
            String in = mins >= 1440 ? (mins / 1440) + " d " + ((mins % 1440) / 60) + " h" : (mins / 60) + " h " + (mins % 60) + " m";
            TextView rt = text("resets in " + in, 12, DIM);
            rt.setPadding(0, dp(4), 0, 0);
            limitsBox.addView(rt);
        }
    }

    private static String cap(String s) { return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1); }

    private static String shorten(String s) { return s.length() > 120 ? s.substring(0, 120) + "…" : s; }

    @Override
    protected void onDestroy() {
        if (LoginService.listener == loginListener) LoginService.listener = null;
        CodexService.listeners.remove(this);
        super.onDestroy();
    }
}
