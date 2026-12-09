package dev.mobilecodex;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Genie Link pairing screen: one code, "Share with my genie", Start/Stop, Forget.
 * The genie can only READ status and logs (see GenieLink). Nothing connects until the person taps Start.
 */
public final class GenieLinkActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView state, pairing, batteryNote;
    private Button startStop, share, forget, battery;
    private static final String PREFS = "mobilecodex.genie.ui";

    static void show(Context c) { c.startActivity(new Intent(c, GenieLinkActivity.class)); }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().setStatusBarColor(Ui.BG);
        getWindow().setNavigationBarColor(Ui.BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        root.setFitsSystemWindows(true);
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(12), dp(8), dp(16), dp(8));
        Button back = button("Back", Ui.CHIP, Ui.FG);
        back.setOnClickListener(v -> finish());
        bar.addView(back);
        TextView title = text("Genie link", 18, Ui.FG);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(dp(12), 0, 0, 0);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        root.addView(bar);

        ScrollView scroll = new ScrollView(this);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp(16), 0, dp(16), dp(24));
        TextView heading = text("Let your genie see what goes wrong", 22, Ui.FG);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        column.addView(heading);
        column.addView(text("Your genie can read the core status, the install log and this app's own log, so it can find and fix failures. It cannot start, stop, install, change settings or read your keys.", 14, Ui.DIM));
        column.addView(text("One genie only. The code works once, for 30 minutes. A notification with Stop shows whenever the link is on.", 14, Ui.DIM));
        state = text("", 16, Ui.FG);
        state.setTypeface(Typeface.DEFAULT_BOLD);
        column.addView(state, spaced());
        pairing = text("", 13, Ui.FG);
        pairing.setTypeface(Typeface.MONOSPACE);
        pairing.setTextIsSelectable(true);
        column.addView(pairing, spaced());
        share = button("Share with my genie", Ui.FG, Ui.BG);
        share.setOnClickListener(v -> sharePairing());
        column.addView(share, spaced());
        startStop = button("", Ui.CHIP, Ui.FG);
        startStop.setOnClickListener(v -> {
            if (GenieLinkService.Companion.getRunning()) GenieLinkService.Companion.stop(this);
            else GenieLinkService.Companion.start(this);
            main.postDelayed(this::render, 600);
        });
        column.addView(startStop, spaced());
        // Tami's Galaxy cut the link's network ~2 min after screen-off (Doze), process alive. One calm, optional
        // exemption, offered only while the link runs; never re-prompted after a decline (MIND 3e7243e7).
        batteryNote = text("To stay reachable with the screen off, Android must let this app use the network in the background.", 13, Ui.DIM);
        column.addView(batteryNote, spaced());
        battery = button("Keep link on with screen off", Ui.CHIP, Ui.FG);
        battery.setOnClickListener(v -> requestBatteryExemption());
        column.addView(battery, spaced());
        forget = button("Forget my genie", Ui.CHIP, Ui.RED);
        forget.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle("Forget your genie?")
                .setMessage("It will no longer be able to connect. A new pairing code is made.")
                .setPositiveButton("Forget", (d, w) -> {
                    // MIND b3d7b322: Forget also turns the standing link off; it stays off until a new Start tap.
                    GenieLinkService.Companion.stop(this);
                    GenieBinding.INSTANCE.forget(this); render(); })
                .setNegativeButton("Cancel", null).show());
        column.addView(forget, spaced());
        scroll.addView(column);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
    }

    @Override protected void onResume() {
        super.onResume();
        // Kotlin () -> Unit from Java must return kotlin.Unit explicitly.
        GenieLink.INSTANCE.setOnChange(() -> { main.post(this::render); return kotlin.Unit.INSTANCE; });
        new Thread(() -> {
            GenieBinding.INSTANCE.freshCodeIfStale(getApplicationContext());
            GenieBinding.INSTANCE.nodeId(getApplicationContext()); // creates the identity off the UI thread
            main.post(this::render);
        }, "genie-identity").start();
        render();
    }
    @Override protected void onPause() { GenieLink.INSTANCE.setOnChange(null); super.onPause(); }

    private void render() {
        boolean running = GenieLinkService.Companion.getRunning();
        boolean bound = GenieBinding.INSTANCE.isBound(this);
        String genie = GenieBinding.INSTANCE.genie(this);
        state.setText(!running ? "Link off" : GenieLink.INSTANCE.getOnline()
                ? (bound ? "Link on · paired with " + (genie == null || genie.isEmpty() ? "your genie" : genie) : "Link on · waiting for your genie to pair")
                : "Link starting…");
        startStop.setText(running ? "Stop link" : "Start link");
        share.setEnabled(!bound);
        share.setAlpha(bound ? 0.5f : 1f);
        forget.setEnabled(bound);
        forget.setAlpha(bound ? 1f : 0.5f);
        boolean showBattery = running && android.os.Build.VERSION.SDK_INT >= 23 && !ignoringBattery()
                && !getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("battery_declined", false);
        batteryNote.setVisibility(showBattery ? android.view.View.VISIBLE : android.view.View.GONE);
        battery.setVisibility(showBattery ? android.view.View.VISIBLE : android.view.View.GONE);
        if (bound) pairing.setText("Paired. Forget to pair a different genie.");
        else {
            try { pairing.setText(GenieBinding.INSTANCE.pairingLine(this)); }
            catch (Throwable notReady) { pairing.setText("Preparing pairing code…"); }
        }
    }
    private boolean ignoringBattery() {
        if (android.os.Build.VERSION.SDK_INT < 23) return true;
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
    }
    private void requestBatteryExemption() {
        // Asked once: whatever the person answers in the system dialog, this button is not shown again.
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("battery_declined", true).apply();
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:" + getPackageName())));
        } catch (Throwable unsupported) {
            try { startActivity(new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
            catch (Throwable none) { /* settings screen unavailable */ }
        }
        main.postDelayed(this::render, 600);
    }
    private void sharePairing() {
        String line;
        try { line = GenieBinding.INSTANCE.pairingLine(this); } catch (Throwable notReady) { return; }
        if (!GenieLinkService.Companion.getRunning()) GenieLinkService.Companion.start(this);
        startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, line), "Share with my genie"));
        main.postDelayed(this::render, 600);
    }

    private int dp(float value) { return Ui.dp(this, value); }
    private TextView text(String message, int sp, int color) {
        TextView view = Ui.text(this, message, sp, color);
        view.setPadding(0, dp(6), 0, dp(6));
        return view;
    }
    private Button button(String message, int bg, int fg) {
        Button button = Ui.pill(this, message, bg, fg);
        button.setMinHeight(dp(48)); button.setMinimumHeight(dp(48));
        return button;
    }
    private LinearLayout.LayoutParams spaced() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(12);
        return params;
    }
}
