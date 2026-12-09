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
    private TextView state, pairing;
    private Button startStop, share, forget;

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
        forget = button("Forget my genie", Ui.CHIP, Ui.RED);
        forget.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle("Forget your genie?")
                .setMessage("It will no longer be able to connect. A new pairing code is made.")
                .setPositiveButton("Forget", (d, w) -> { GenieBinding.INSTANCE.forget(this); render(); })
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
        if (bound) pairing.setText("Paired. Forget to pair a different genie.");
        else {
            try { pairing.setText(GenieBinding.INSTANCE.pairingLine(this)); }
            catch (Throwable notReady) { pairing.setText("Preparing pairing code…"); }
        }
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
