package dev.mobilecodex;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Core settings: explicit Load, one setting per confirmed Save with the exact ETag of the last read.
 * Only the CpaSettings allowlist is shown; a 412 means it changed elsewhere and nothing was overwritten.
 */
public final class CpaSettingsActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicLong epoch = new AtomicLong();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), r -> new Thread(r, "cpa-settings"), new ThreadPoolExecutor.AbortPolicy());
    private int n;
    private long createdAt;
    private volatile String generation;
    private volatile boolean visible;
    private CpaClient.Cancel cancellation;
    private CpaSettings settings;
    private String etag;
    private boolean busy, saving, mustReload, invalidIdentity;
    private TextView state;
    private LinearLayout list;
    private Button load;
    private ProgressBar progress;

    static void show(Context context, int n, long createdAt) {
        if (n <= 0 || createdAt < 0) return;
        context.startActivity(new Intent(context, CpaSettingsActivity.class).putExtra("n", n).putExtra("profile_created", createdAt));
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        n = getIntent().getIntExtra("n", 0);
        createdAt = getIntent().getLongExtra("profile_created", -1);
        if (n <= 0 || createdAt < 0) { finish(); return; }
        if (saved != null) generation = saved.getString("generation");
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
        back.setContentDescription("Back to proxy setup");
        back.setOnClickListener(v -> finish());
        bar.addView(back);
        TextView title = text("Core settings · account " + n, 18, Ui.FG);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(dp(12), 0, 0, 0);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        root.addView(bar);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp(16), 0, dp(16), dp(24));
        TextView heading = text("Retry, cooldown, logging and proxy", 22, Ui.FG);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        column.addView(heading);
        column.addView(text("Each change is saved on its own after you confirm it. \"Core default\" means the setting is not in the configuration. Server address, port and management keys are not editable here.", 14, Ui.DIM));
        load = button("Load settings", Ui.FG, Ui.BG);
        load.setOnClickListener(v -> loadExplicitly());
        column.addView(load, spaced());
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        progress.setVisibility(View.GONE);
        column.addView(progress, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4)));
        state = text("Not loaded. Nothing is read until you tap Load.", 14, Ui.DIM);
        state.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        column.addView(state);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setBackground(Ui.round(Ui.CARD, dp(18)));
        column.addView(list, spaced());
        scroll.addView(column);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
        render();
    }
    @Override protected void onResume() { super.onResume(); visible = true; controls(); }
    @Override protected void onStop() {
        visible = false;
        if (!saving) {
            epoch.incrementAndGet();
            if (cancellation != null) cancellation.cancel();
            worker.getQueue().clear();
            busy = false;
        }
        super.onStop();
    }
    @Override protected void onDestroy() { worker.shutdownNow(); super.onDestroy(); }
    @Override protected void onSaveInstanceState(Bundle saved) { saved.putString("generation", generation); super.onSaveInstanceState(saved); }

    private CpaClient target(long requestEpoch) throws Exception {
        Profile profile = Profile.find(getApplicationContext(), n);
        if (profile == null || profile.createdAt != createdAt) { fail(requestEpoch, "This account changed or was removed. Go back and reopen it.", true); return null; }
        CpaStore.Record record = CpaStore.peek(getApplicationContext(), profile);
        if (record == null) { fail(requestEpoch, "No private core setup is saved. Go back to setup.", false); return null; }
        String expected = generation;
        if (expected != null && !expected.equals(record.generation)) { fail(requestEpoch, "The saved core changed. Go back and reopen this screen.", true); return null; }
        generation = record.generation;
        if (!CpaStore.isCurrent(getApplicationContext(), profile, record)) { fail(requestEpoch, "The account identity changed. Nothing was applied.", true); return null; }
        CpaRuntime.Snapshot runtime = CpaRuntime.status(getApplicationContext(), profile, record.generation);
        if (runtime.state != CpaRuntime.State.RUNNING) { fail(requestEpoch, "The core is not running. Start it from setup first; this screen never starts it.", false); return null; }
        if (CpaStore.rejected(getApplicationContext(), record)) { fail(requestEpoch, "The saved key is paused after a rejection. Return to setup for an explicit retry.", false); return null; }
        return new CpaClient(runtime.port, record.generation, record.serverId, record.managementKey,
                CpaStore.control(getApplicationContext(), profile, record, runtime.port));
    }
    private void loadExplicitly() {
        if (!visible || busy || invalidIdentity) return;
        busy = true;
        state.setText("Loading settings…");
        controls();
        long requestEpoch = epoch.incrementAndGet();
        CpaClient.Cancel token = new CpaClient.Cancel();
        cancellation = token;
        try {
            worker.execute(() -> {
                try {
                    CpaClient client = target(requestEpoch);
                    if (client == null) return;
                    CpaClient.Reply reply = client.readSettings(token);
                    if (token.cancelled()) return;
                    if (!reply.ok() || reply.settings == null || !CpaClient.validEtag(reply.etag)) {
                        fail(requestEpoch, safeFailure(reply.reason), reply.reason == CpaClient.Reason.STALE);
                        return;
                    }
                    CpaSettings loaded = reply.settings;
                    String tag = reply.etag;
                    post(requestEpoch, () -> {
                        settings = loaded; etag = tag; mustReload = false;
                        state.setText("Loaded. Tap a setting to change it.");
                        render();
                    });
                } catch (Exception failure) {
                    fail(requestEpoch, "Settings could not be read safely. No raw response is shown.", false);
                } finally {
                    post(requestEpoch, () -> { busy = false; controls(); });
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException full) {
            busy = false; state.setText("The previous request is still finishing. Tap again shortly."); controls();
        }
    }
    private void edit(CpaSettings.Setting setting) {
        if (settings == null || busy || mustReload) return;
        if (setting.kind == CpaSettings.Kind.BOOLEAN) {
            boolean current = Boolean.TRUE.equals(settings.value(setting));
            confirm(setting, CpaSettings.bool(setting, !current), current ? "Off" : "On");
            return;
        }
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(8), dp(20), 0);
        EditText input = new EditText(this);
        input.setSingleLine(true);
        if (setting.kind == CpaSettings.Kind.INTEGER) {
            input.setInputType(InputType.TYPE_CLASS_NUMBER);
            input.setHint("0 – 1000000");
            Object value = settings.value(setting);
            if (value != null) input.setText(String.valueOf(value));
        } else {
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            input.setHint("socks5://host:port (blank = none)");
            if (android.os.Build.VERSION.SDK_INT >= 26) input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            // Never prefill a proxy URL: it may embed credentials.
        }
        form.addView(input);
        new AlertDialog.Builder(this).setTitle(setting.label).setView(form)
                .setPositiveButton("Next", (d, w) -> {
                    try {
                        CpaSettings.Change change = setting.kind == CpaSettings.Kind.INTEGER
                                ? CpaSettings.integer(setting, input.getText().toString())
                                : CpaSettings.proxy(setting, input.getText().toString());
                        String shown = setting.kind == CpaSettings.Kind.INTEGER ? input.getText().toString().trim()
                                : (input.getText().toString().trim().isEmpty() ? "None" : CpaSettings.maskUserInfo(input.getText().toString().trim()));
                        confirm(setting, change, shown);
                    } catch (CpaSettings.Failure failure) { state.setText(editFailure(failure.code)); }
                })
                .setNegativeButton("Cancel", null).show();
    }
    private void confirm(CpaSettings.Setting setting, CpaSettings.Change change, String shown) {
        new AlertDialog.Builder(this).setTitle("Change " + setting.label + "?")
                .setMessage(settings.display(setting) + " → " + shown + "\n\nIf the configuration changed elsewhere since you loaded, nothing will be overwritten.")
                .setPositiveButton("Save", (d, w) -> save(change)).setNegativeButton("Cancel", null).show();
    }
    private void save(CpaSettings.Change change) {
        if (!visible || busy || mustReload || !CpaClient.validEtag(etag)) return;
        busy = true; saving = true;
        state.setText("Saving " + change.setting.label + "…");
        controls();
        long requestEpoch = epoch.incrementAndGet();
        String tag = etag;
        try {
            worker.execute(() -> {
                String outcome;
                try {
                    CpaClient client = target(requestEpoch);
                    if (client == null) { done(null); return; }
                    CpaClient.Reply reply = client.replaceSetting(change, tag, null);
                    switch (reply.reason) {
                        case PERSISTED_RUNTIME_UNVERIFIED: case OK:
                            outcome = change.setting.label + " saved. The core applies it in the background — tap Load to see the saved value."; break;
                        case PRECONDITION_FAILED: case CONFIG_CHANGED:
                            outcome = "Not saved: the configuration changed elsewhere since you loaded. Nothing was overwritten. Tap Load and try again."; break;
                        case INVALID_CONFIG: case READ_ONLY_FIELD: case INVALID_PATH: case INVALID_JSON: case BAD_INPUT:
                            outcome = "Not saved: the core rejected this value for " + change.setting.label + ". Tap Load and choose another value."; break;
                        case AMBIGUOUS_WRITE:
                            outcome = "Unknown whether it was saved (the connection was interrupted). Do not repeat it — tap Load to see the current value."; break;
                        default: outcome = "Not saved. " + safeFailure(reply.reason);
                    }
                } catch (Exception failure) { outcome = "Unknown whether it was saved. Tap Load to see the current value."; }
                done(outcome);
            });
        } catch (java.util.concurrent.RejectedExecutionException full) {
            busy = false; saving = false; state.setText("The previous request is still finishing. Try again shortly."); controls();
        }
    }
    /** Every save outcome requires a fresh Load before the next edit (the ETag is now stale either way). */
    private void done(String outcome) {
        main.post(() -> {
            if (isDestroyed()) return;
            busy = false; saving = false;
            if (outcome != null) { mustReload = true; settings = null; etag = null; state.setText(outcome); }
            render();
        });
    }
    private void render() {
        list.removeAllViews();
        list.setVisibility(settings == null ? View.GONE : View.VISIBLE);
        if (settings != null) {
            for (CpaSettings.Setting setting : CpaSettings.all()) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setMinimumHeight(dp(56));
                row.setPadding(dp(16), dp(10), dp(16), dp(10));
                TextView name = text(setting.label, 16, Ui.FG);
                name.setTypeface(Typeface.DEFAULT_BOLD);
                row.addView(name);
                String value = settings.display(setting);
                row.addView(text(value, 14, settings.present(setting) ? Ui.FG : Ui.DIM));
                row.setClickable(true);
                row.setFocusable(true);
                row.setContentDescription(setting.label + ". " + value + ". Double tap to change.");
                row.setOnClickListener(v -> edit(setting));
                list.addView(row);
            }
        }
        controls();
    }
    private void controls() {
        if (load == null) return;
        load.setEnabled(!busy && !invalidIdentity);
        load.setAlpha(load.isEnabled() ? 1f : 0.5f);
        progress.setVisibility(busy ? View.VISIBLE : View.GONE);
    }
    private void fail(long requestEpoch, String message, boolean identityChanged) {
        post(requestEpoch, () -> {
            if (identityChanged) { invalidIdentity = true; settings = null; etag = null; }
            state.setText(message);
            render();
        });
    }
    private void post(long requestEpoch, Runnable action) {
        main.post(() -> { if (visible && !isFinishing() && epoch.get() == requestEpoch) action.run(); });
    }
    private static String editFailure(CpaSettings.Code code) {
        switch (code) {
            case NEGATIVE_INTEGER: return "Negative values are not allowed here.";
            case TOO_LARGE: return "That number is above 1,000,000.";
            case INVALID_INTEGER: return "Enter a whole number.";
            case INVALID_URL: return "The proxy must start with http://, https://, socks5:// or socks5h:// and contain no spaces.";
            default: return "That value could not be applied.";
        }
    }
    private static String safeFailure(CpaClient.Reason reason) {
        switch (reason) {
            case REJECTED: case EMPTY_KEY: return "Management access is paused or missing. Return to setup for explicit repair.";
            case WRONG_IDENTITY: case STALE: return "The account or server identity did not match. Nothing was applied.";
            case CANCELLED: return "Cancelled. No automatic retry.";
            case TIMEOUT: case QUEUE_TIMEOUT: return "The local core did not answer in time. Retry requires another tap.";
            case QUEUE_FULL: return "Too many local requests at once. Retry shortly.";
            case REDIRECT: return "The local endpoint redirected; credentials were not forwarded.";
            case TOO_LARGE: case MALFORMED: case INVALID_JSON: return "The configuration was malformed or a setting had an unexpected type.";
            default: return "The request did not complete. No raw server error is shown.";
        }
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
        button.setSingleLine(false);
        return button;
    }
    private LinearLayout.LayoutParams spaced() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(12);
        return params;
    }
}
