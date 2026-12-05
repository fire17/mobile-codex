package dev.mobilecodex;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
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
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Native front screen: background Linux + Codex setup, then the Accounts screen. Every account is a
 * real Linux user codex<N> in the shared rootfs (see Profile); its home/usage and chat run as that user.
 */
public class MainActivity extends Activity {
    private static final int BG = Color.rgb(13, 13, 13);
    private static final int FG = Color.rgb(236, 236, 236);
    private static final int DIM = Color.rgb(142, 142, 160);
    private static final int BUBBLE_ME = Color.rgb(48, 48, 48);
    private static final int BUBBLE_AI = Color.rgb(28, 28, 30);

    static final String INSTALL_SCRIPT =
            "set -e; mkdir -p /usr/local/bin /home; chmod 1777 /tmp; cd /tmp; "
            + "wget -q -O c.tgz https://github.com/openai/codex/releases/latest/download/codex-aarch64-unknown-linux-musl.tar.gz; "
            + "tar xzf c.tgz; mv -f codex-aarch64-unknown-linux-musl /usr/local/bin/codex; chmod 755 /usr/local/bin/codex; rm -f c.tgz; "
            + "/usr/local/bin/codex --version";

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
    private boolean urlOpened, loginStarted;
    private boolean chatStarted;

    // home screen (after sign-in); chat view is built once and kept so the conversation survives
    private View homeRoot, chatRoot;
    private boolean onHome;
    private TextView homeAccount, homeVersion, homeTokens, homeUpdated;
    private LinearLayout limitsBox;
    private Button refresh;
    private volatile boolean fetching;
    private long sessionIn, sessionCached, sessionOut;
    private boolean ready;
    private LinearLayout notifyBox;
    static final String EXTRA_SIGNED_IN = "signedIn";

    // accounts
    private View welcomeRoot;
    private LinearLayout accountsBox;
    private TextView subtitle;
    private Profile cur; // the account whose home + chat are showing
    private boolean onAccounts = true;
    private volatile boolean busyAccounts; // creating or removing a Linux user
    private volatile boolean cardsFetching;
    private final Map<Integer, Usage.Result> usageCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Integer, TextView> cardName = new HashMap<>(), cardMeta = new HashMap<>();
    private final Map<Integer, LinearLayout> cardBars = new HashMap<>();
    private final Map<Integer, ImageView> cardPic = new HashMap<>();
    private ImageView homePic;
    private volatile boolean picsFetching;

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
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        sv.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(BG);
        root.setPadding(dp(32), dp(32), dp(32), dp(32));
        sv.addView(root);

        TextView logo = text("◎", 56, FG);
        logo.setGravity(Gravity.CENTER);
        root.addView(logo);

        TextView title = text("Mobile Codex", 30, FG);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(8), 0, dp(6));
        title.setOnLongClickListener(v -> { openTerminal(); return true; });
        root.addView(title);

        TextView sub = text("Codex, running on your phone.", 15, DIM);
        sub.setGravity(Gravity.CENTER);
        root.addView(sub);
        subtitle = sub;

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

        accountsBox = new LinearLayout(this);
        accountsBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(accountsBox, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        signIn = pill("Sign in with ChatGPT", Color.WHITE, Color.BLACK);
        signIn.setEnabled(false);
        signIn.setAlpha(0.35f);
        signIn.setOnClickListener(v -> { if (LoginService.isRunning()) LoginService.cancel(this); else startLogin(null); });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        root.addView(signIn, lp);

        version = text("", 12, DIM);
        version.setGravity(Gravity.CENTER);
        version.setPadding(0, dp(28), 0, 0);
        root.addView(version);

        welcomeRoot = sv;
        setContentView(sv);
    }

    /** Called on a background thread once Linux + Codex are ready: migrate, tidy, then show accounts. */
    private void setReady() {
        Linux.chooseProot(this);
        reconcileProfiles();
        ui.post(() -> {
            ready = true;
            List<Profile> ps = Profile.load(this);
            int signedIn = 0;
            for (Profile p : ps) if (p.signedIn(this)) signedIn++;
            setStatus(ps.isEmpty() ? "Ready" : signedIn + (signedIn == 1 ? " account" : " accounts"), false);
            showAccounts();
            if (loginStarted || prefs.getInt("loginN", 0) != 0) checkSignedIn();
        });
    }

    /**
     * Blocking, as root. (1) First run of the accounts version: the old /root login moves into codex1.
     * (2) Any /home/codex<N> holding a login but no profile is adopted. (3) A sign-in that died with the
     * app is cleaned up. auth.json is only ever checked for existence and moved, never read.
     */
    private void reconcileProfiles() {
        if (Profile.load(this).isEmpty() && Linux.rootAuthFile(this).exists()) {
            setStatus("Moving your account to its own Linux user…", true);
            String out = runCapture(Profile.migrateScript());
            Profile p1 = new Profile(1, "", 0);
            if (out.contains("MC_OK") && p1.signedIn(this)) {
                Profile.own(this, p1, true);
                Profile.add(this, 1);
                if (prefs.getBoolean("hasSession", false)) prefs.edit().putBoolean("hasSession_1", true).remove("hasSession").apply();
            }
        }
        for (int n : Profile.homeNumbers(this)) {
            if (Profile.find(this, n) != null || !new Profile(n, "", 0).signedIn(this)) continue;
            if (runCapture(Profile.createScript(n)).contains("MC_OK")) Profile.add(this, n);
        }
        for (Profile p : Profile.load(this)) Profile.own(this, p, false); // homes from before USERLAND
        int n = prefs.getInt("loginN", 0);
        if (n != 0 && !LoginService.isRunning()) {
            Profile p = Profile.find(this, n);
            if (p == null || !p.signedIn(this)) {
                if (prefs.getBoolean("loginCreated", false)) {
                    runCapture(Profile.removeScript(n));
                    Profile.forget(this, n);
                    Profile.remove(this, n);
                }
                prefs.edit().remove("loginN").remove("loginCreated").apply();
            }
        }
    }

    /** Sign in stays disabled until notifications are allowed (the foreground service needs its notification). */
    private void updateSignInGate() {
        if (signIn == null) return;
        boolean ok = LoginService.notificationsEnabled(this);
        notifyBox.setVisibility(ok || !ready ? View.GONE : View.VISIBLE);
        boolean none = Profile.load(this).isEmpty();
        if (LoginService.isRunning()) {
            signIn.setText("Cancel sign-in");
            signIn.setTextColor(FG);
            signIn.setBackground(round(Color.rgb(48, 48, 48), dp(28)));
            signIn.setEnabled(true);
            signIn.setAlpha(1f);
            return;
        }
        signIn.setText(none ? "Sign in with ChatGPT" : "+ Add account");
        signIn.setTextColor(none ? Color.BLACK : FG);
        signIn.setBackground(round(none ? Color.WHITE : Color.rgb(48, 48, 48), dp(28)));
        boolean enabled = ready && ok && !busyAccounts;
        signIn.setEnabled(enabled);
        signIn.setAlpha(enabled ? 1f : 0.35f);
    }

    // ------------------------------------------------------------ accounts screen

    private void showAccounts() {
        onAccounts = true;
        onHome = false;
        if (welcomeRoot != null) setContentView(welcomeRoot);
        renderAccounts();
    }

    private void renderAccounts() {
        if (accountsBox == null) return;
        accountsBox.removeAllViews();
        cardName.clear();
        cardMeta.clear();
        cardBars.clear();
        cardPic.clear();
        List<Profile> ps = Profile.load(this);
        if (subtitle != null) subtitle.setText(ps.isEmpty() ? "Codex, running on your phone." : "Your accounts");
        for (Profile p : ps) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(12);
            accountsBox.addView(card(p), lp);
            Usage.Result r = usageCache.get(p.n);
            if (r != null) fillCard(p, r);
        }
        if (!ps.isEmpty()) {
            View gap = new View(this);
            accountsBox.addView(gap, new LinearLayout.LayoutParams(1, dp(8)));
        }
        updateSignInGate();
        fetchCards(ps);
        fetchPics(ps);
    }

    // ------------------------------------------------------------ account pictures

    /** Initials right away; the photo replaces them when (and if) it arrives. */
    private void showPic(ImageView v, Profile p, int px) {
        Avatar.Info i = Avatar.cached(p.n);
        String email = i != null && i.email != null ? i.email : p.label;
        v.setImageBitmap(Avatar.initials(email, i == null ? null : i.userId, p.displayLabel(), px));
        if (i == null || i.imageUrl == null) return;
        new Thread(() -> {
            Bitmap b = Avatar.photo(this, p.n, i.imageUrl);
            if (b != null) {
                Bitmap round = Avatar.circle(b, px);
                ui.post(() -> v.setImageBitmap(round));
            }
        }, "avatar").start();
    }

    /** Off the UI thread and separate from the usage bars: accountSession/list can take up to 30 s. */
    private void fetchPics(List<Profile> ps) {
        if (picsFetching) return;
        picsFetching = true;
        new Thread(() -> {
            for (Profile p : ps) {
                if (!p.signedIn(this)) continue;
                Avatar.Info before = Avatar.cached(p.n);
                Avatar.Info i = Avatar.fetchInfo(this, p);
                if (i == before) continue;
                ui.post(() -> {
                    ImageView v = cardPic.get(p.n);
                    if (v != null && onAccounts) showPic(v, p, dp(40));
                    if (homePic != null && cur != null && cur.n == p.n) showPic(homePic, p, dp(36));
                });
            }
            picsFetching = false;
        }, "pics").start();
    }

    private View card(Profile p) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(round(BUBBLE_AI, dp(18)));
        c.setPadding(dp(18), dp(14), dp(18), dp(14));
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageView pic = new ImageView(this);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(dp(40), dp(40));
        plp.rightMargin = dp(12);
        head.addView(pic, plp);
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        head.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        c.addView(head);
        TextView name = text(p.displayLabel(), 16, FG);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setSingleLine(true);
        texts.addView(name);
        boolean in = p.signedIn(this);
        TextView meta = text(in ? "Checking…" : "Signed out · tap to sign in", 13, DIM);
        meta.setPadding(0, dp(2), 0, 0);
        texts.addView(meta);
        cardPic.put(p.n, pic);
        showPic(pic, p, dp(40));
        LinearLayout bars = new LinearLayout(this);
        bars.setOrientation(LinearLayout.VERTICAL);
        c.addView(bars);
        cardName.put(p.n, name);
        cardMeta.put(p.n, meta);
        cardBars.put(p.n, bars);
        c.setOnClickListener(v -> openProfile(p));
        c.setOnLongClickListener(v -> { confirmRemove(p); return true; });
        return c;
    }

    private void fillCard(Profile p, Usage.Result r) {
        TextView name = cardName.get(p.n), meta = cardMeta.get(p.n);
        LinearLayout bars = cardBars.get(p.n);
        if (name == null) return;
        if (r.email != null) name.setText(r.email); // shown on device only
        StringBuilder m = new StringBuilder();
        if (r.plan != null) m.append(cap(r.plan)).append(" plan");
        if (r.primary == null && r.secondary == null && r.error != null) m.append(m.length() > 0 ? " · " : "").append("limits unavailable");
        meta.setText(m.length() == 0 ? p.user() : m.toString());
        bars.removeAllViews();
        miniBar(bars, r.primary, "5h");
        miniBar(bars, r.secondary, "Week");
    }

    private void miniBar(LinearLayout box, Usage.Window w, String label) {
        if (w == null) return;
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, 0);
        TextView l = text(label, 12, DIM);
        row.addView(l, new LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.WRAP_CONTENT));
        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgress(Math.max(0, Math.min(100, w.usedPercent)));
        bar.setProgressTintList(ColorStateList.valueOf(barColor(w.usedPercent)));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(Color.rgb(60, 60, 64)));
        row.addView(bar, new LinearLayout.LayoutParams(0, dp(5), 1f));
        TextView pct = text(w.usedPercent + "%", 12, DIM);
        pct.setGravity(Gravity.END);
        row.addView(pct, new LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(row);
    }

    private static int barColor(int used) {
        return used >= 90 ? Color.rgb(239, 83, 80) : used >= 70 ? Color.rgb(255, 183, 77) : Color.rgb(102, 187, 106);
    }

    /** Lazily reads each signed-in account's plan + limits, one at a time, each as its own Linux user. */
    private void fetchCards(List<Profile> ps) {
        if (cardsFetching) return;
        cardsFetching = true;
        new Thread(() -> {
            for (Profile p : ps) {
                if (!p.signedIn(this)) continue;
                Usage.Result old = usageCache.get(p.n);
                if (old != null && System.currentTimeMillis() - old.fetchedAt < 60000) continue;
                Usage.Result r = Usage.fetch(this, p);
                remember(p, r);
                ui.post(() -> { if (onAccounts) fillCard(p, r); });
            }
            cardsFetching = false;
        }, "cards").start();
    }

    private void remember(Profile p, Usage.Result r) {
        usageCache.put(p.n, r);
        if (r.email != null) Profile.setLabel(this, p.n, r.email);
    }

    private void confirmRemove(Profile p) {
        if (busyAccounts || LoginService.profileN() == p.n) return;
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Sign out & remove?")
                .setMessage(p.displayLabel() + "\n\nSigns out and deletes the Linux user " + p.user() + " with everything in its home.")
                .setPositiveButton("Remove", (d, w) -> removeProfile(p))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void removeProfile(Profile p) {
        busyAccounts = true;
        updateSignInGate();
        setStatus("Removing " + p.user() + "…", true);
        new Thread(() -> {
            if (p.signedIn(this)) runCaptureAs(p, "timeout 20 /usr/local/bin/codex logout >/dev/null 2>&1; true");
            String out = runCapture(Profile.removeScript(p.n));
            boolean gone = out.contains("MC_OK");
            if (gone) { Profile.forget(this, p.n); Avatar.forget(this, p.n); Profile.remove(this, p.n); }
            usageCache.remove(p.n);
            prefs.edit().remove("hasSession_" + p.n).apply();
            ui.post(() -> {
                busyAccounts = false;
                if (cur != null && cur.n == p.n) { cur = null; homeRoot = null; chatRoot = null; chatStarted = false; }
                setStatus(gone ? "Removed" : "Couldn't remove " + p.user(), false);
                renderAccounts();
            });
        }).start();
    }

    private void openTerminal() {
        Intent i = new Intent(this, TerminalActivity.class);
        if (cur != null && !onAccounts) i.putExtra(TerminalActivity.EXTRA_PROFILE, cur.n); // else root
        startActivity(i);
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

    /** Runs a script in proot as root and returns stripped combined output (blocking). Setup/user management only. */
    private String runCapture(String script) { return runCaptureAs(null, script); }

    /** Runs a script in proot as the profile's Linux user (root when null); stripped combined output (blocking). */
    private String runCaptureAs(Profile profile, String script) {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = Linux.shAs(this, profile, script).start();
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

    /** Sign in a new account (existing == null: create the next Linux user first) or re-sign an existing one. */
    private void startLogin(Profile existing) {
        if (busyAccounts || LoginService.isRunning()) return;
        busyAccounts = true;
        updateSignInGate();
        version.setText("");
        setStatus(existing == null ? "Creating a Linux user…" : "Opening sign-in…", true);
        new Thread(() -> {
            Profile p = existing;
            boolean created = false;
            if (p == null) {
                int n = Profile.nextN(this);
                String out = runCapture(Profile.createScript(n));
                if (!out.contains("MC_OK")) {
                    runCapture(Profile.removeScript(n));
                    Profile.forget(this, n);
                    ui.post(() -> {
                        busyAccounts = false;
                        setStatus("Couldn't create a Linux user", false);
                        version.setText(tail(out.trim(), 300));
                        updateSignInGate();
                    });
                    return;
                }
                p = Profile.add(this, n);
                Profile.own(this, p, true);
                created = true;
            }
            prefs.edit().putInt("loginN", p.n).putBoolean("loginCreated", created).apply();
            final Profile fp = p;
            ui.post(() -> {
                urlOpened = false;
                loginStarted = true;
                setStatus("Opening sign-in…", true);
                LoginService.listener = loginListener;
                Intent svc = new Intent(this, LoginService.class).putExtra(LoginService.EXTRA_PROFILE, fp.n);
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc); else startService(svc);
                busyAccounts = false;
                ui.postDelayed(this::updateSignInGate, 300);
            });
        }).start();
    }

    private Profile loginProfile() {
        int n = prefs.getInt("loginN", 0);
        return n == 0 ? null : Profile.find(this, n);
    }

    private void finishLogin(int exit, String error) {
        int n = prefs.getInt("loginN", 0);
        if (n == 0) { updateSignInGate(); return; } // already handled (e.g. by onResume)
        Profile p = loginProfile();
        if (p != null && p.signedIn(this)) {
            if (exit == 0) {
                // Back to the front of our task: this closes the Custom Tab above us. onNewIntent opens the account.
                startActivity(LoginService.returnIntent(this));
                return;
            }
            checkSignedIn();
            return;
        }
        abandonLogin(n, error);
    }

    /** Sign-in failed or was cancelled: a user we just created is deleted again (deluser --remove-home). */
    private void abandonLogin(int n, String error) {
        boolean created = prefs.getBoolean("loginCreated", false);
        prefs.edit().remove("loginN").remove("loginCreated").apply();
        loginStarted = false;
        setStatus("Sign-in didn't finish. Please try again.", false);
        version.setText(error == null ? "" : error);
        if (!created) { updateSignInGate(); return; }
        busyAccounts = true;
        updateSignInGate();
        new Thread(() -> {
            runCapture(Profile.removeScript(n));
            Profile.forget(this, n);
            Profile.remove(this, n);
            ui.post(() -> { busyAccounts = false; renderAccounts(); });
        }).start();
    }

    /** Existence check only; auth.json is never read. */
    private boolean checkSignedIn() {
        Profile p = loginProfile();
        if (p == null || !p.signedIn(this)) return false;
        prefs.edit().remove("loginN").remove("loginCreated").apply();
        loginStarted = false;
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(2);
        setStatus("Signed in ✓", false);
        version.setText("");
        renderAccounts();
        ui.postDelayed(() -> openProfile(p), 700);
        return true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (LoginService.isRunning()) { LoginService.listener = loginListener; loginStarted = true; }
        if (loginStarted && status != null) checkSignedIn(); // back from the browser
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(2);
        updateSignInGate();
        if (chatStarted && onHome) refreshUsage(); // auto-refresh when returning to home
        else if (onAccounts && ready) renderAccounts();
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

    /** Opens an account: its home (usage) + its chat, all run as that account's Linux user. */
    private void openProfile(Profile p) {
        if (busyAccounts) return;
        if (!p.signedIn(this)) { startLogin(p); return; }
        onAccounts = false;
        if (cur == null || cur.n != p.n || chatRoot == null) {
            Process running = chatProc;
            if (running != null) running.destroy(); // a reply still streaming for the previous account
            cur = p;
            homeRoot = null;
            chatRoot = null;
            sessionIn = sessionCached = sessionOut = 0;
            chatStarted = true;
            buildChat();
        }
        showHome();
    }

    // ------------------------------------------------------------ home

    private void showHome() {
        if (homeRoot == null) homeRoot = buildHome();
        setContentView(homeRoot);
        onHome = true;
        refreshUsage();
    }

    private void openChat() {
        onHome = false;
        setContentView(chatRoot);
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    @Override
    public void onBackPressed() {
        if (chatStarted && !onAccounts && !onHome) { showHome(); return; }
        if (!onAccounts && welcomeRoot != null) { showAccounts(); return; }
        super.onBackPressed();
    }

    private View buildHome() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        sv.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(28), dp(24), dp(24));
        sv.addView(root);

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = text("‹", 30, FG);
        back.setPadding(0, 0, dp(14), dp(4));
        back.setOnClickListener(v -> showAccounts());
        top.addView(back);
        homePic = new ImageView(this);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(dp(36), dp(36));
        hlp.rightMargin = dp(12);
        top.addView(homePic, hlp);
        showPic(homePic, cur, dp(36));
        TextView title = text(cur.displayLabel(), 22, FG);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        title.setOnLongClickListener(v -> { openTerminal(); return true; });
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(top);
        homeAccount = text(cur.user() + (Linux.enforcing() ? " · private home" : ""), 14, DIM);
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

        homeTokens = text("", 14, DIM);
        homeTokens.setPadding(0, dp(18), 0, 0);
        root.addView(homeTokens);
        homeVersion = text("", 12, DIM);
        homeVersion.setPadding(0, dp(6), 0, dp(28));
        root.addView(homeVersion);

        Button open = pill("Open chat", Color.WHITE, Color.BLACK);
        open.setOnClickListener(v -> openChat());
        root.addView(open, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        updateHomeStatic();
        return sv;
    }

    private void updateHomeStatic() {
        if (homeVersion == null) return;
        String v = prefs.getString("codexVersion", "");
        homeVersion.setText(v);
        long total = sessionIn + sessionOut;
        homeTokens.setText(total == 0 ? "Tokens this session: none yet"
                : "Tokens this session: " + fmt(total) + "  (in " + fmt(sessionIn)
                  + (sessionCached > 0 ? ", cached " + fmt(sessionCached) : "") + " · out " + fmt(sessionOut) + ")");
    }

    private static String fmt(long n) { return String.format(java.util.Locale.US, "%,d", n); }

    private void refreshUsage() {
        if (fetching || homeRoot == null || cur == null) return;
        fetching = true;
        refresh.setEnabled(false);
        refresh.setText("…");
        homeUpdated.setText("Checking limits…");
        new Thread(() -> {
            Profile p = cur;
            Usage.Result r = Usage.fetch(this, p);
            remember(p, r);
            ui.post(() -> {
                fetching = false;
                if (p == cur) showUsage(r);
                else if (onHome) refreshUsage(); // the account changed while this was in flight
            });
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
        bar.setProgressTintList(ColorStateList.valueOf(barColor(w.usedPercent)));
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

    // ------------------------------------------------------------ chat view

    private void buildChat() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(6), dp(6), dp(6), dp(6));
        TextView back = text("‹", 30, FG);
        back.setPadding(dp(12), 0, dp(12), dp(4));
        back.setOnClickListener(v -> showHome());
        top.addView(back);
        TextView title = text(cur.displayLabel(), 18, FG);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        title.setOnLongClickListener(v -> { openTerminal(); return true; });
        top.addView(title);
        root.addView(top);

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

        chatRoot = root;
        bubble("Hi! I'm Codex, running in Linux on this phone. Ask me anything.", false);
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
        final Profile who = cur;
        final Button sendBtn = send;
        final ScrollView sc = scroll;
        final String sessionKey = "hasSession_" + who.n;
        final String lastFile = "/tmp/.mc-last-" + who.n;
        final boolean first = !prefs.getBoolean(sessionKey, false);
        new Thread(() -> {
            String q = "'" + prompt.replace("'", "'\\''") + "'";
            String flags = "--json --skip-git-repo-check -s danger-full-access -o " + lastFile;
            String cmd = "mkdir -p " + who.workDir() + " && cd " + who.workDir() + " && rm -f " + lastFile + " && "
                    + (first ? "/usr/local/bin/codex exec " + flags + " " + q
                             : "/usr/local/bin/codex exec " + flags + " resume --last " + q
                               + " || /usr/local/bin/codex exec " + flags + " " + q);
            String out;
            int code = -1;
            try {
                Process p = Linux.shAs(this, who, cmd).start(); // as codex<N>, CODEX_HOME in its home
                chatProc = p;
                p.getOutputStream().close();
                StringBuilder sb = new StringBuilder(); // non-JSON lines and error messages only
                try (java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = in.readLine()) != null) {
                        String t = line.trim();
                        if (!t.startsWith("{")) { sb.append(line).append('\n'); continue; }
                        try {
                            JSONObject ev = new JSONObject(t);
                            String type = ev.optString("type");
                            if ("turn.completed".equals(type)) {
                                JSONObject u = ev.optJSONObject("usage");
                                if (u != null) addTokens(u.optLong("input_tokens"), u.optLong("cached_input_tokens"), u.optLong("output_tokens"));
                            } else if ("turn.failed".equals(type)) {
                                JSONObject e = ev.optJSONObject("error");
                                if (e != null) sb.append(e.optString("message")).append('\n');
                            } else if ("error".equals(type)) {
                                sb.append(ev.optString("message")).append('\n');
                            }
                        } catch (Exception ignored) {}
                    }
                }
                code = p.waitFor();
                out = Linux.stripAnsi(sb.toString());
            } catch (Exception e) {
                out = e.toString();
            }
            chatProc = null;
            File last = new File(Linux.rootfs(this), lastFile.substring(1));
            String answer = last.exists() ? readSmall(last).trim() : "";
            if (answer.isEmpty()) answer = code == 0 ? tail(out.trim(), 4000) : "⚠ " + tail(out.trim(), 1500);
            if (code == 0) prefs.edit().putBoolean(sessionKey, true).apply();
            final String a = answer.isEmpty() ? "(no output)" : answer;
            ui.post(() -> {
                reply.setText(a);
                reply.setTextColor(FG);
                sendBtn.setText("Send");
                sc.post(() -> sc.fullScroll(View.FOCUS_DOWN));
            });
        }).start();
    }

    private synchronized void addTokens(long in, long cached, long out) {
        sessionIn += in;
        sessionCached += cached;
        sessionOut += out;
    }

    @Override
    protected void onDestroy() {
        if (LoginService.listener == loginListener) LoginService.listener = null;
        Process p = chatProc;
        if (p != null) p.destroy();
        super.onDestroy();
    }
}
