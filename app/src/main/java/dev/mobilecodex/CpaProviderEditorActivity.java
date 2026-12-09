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
 * Edit ONE provider family: explicit Load, local draft edits, confirmed Save with the exact ETag of that Load.
 * Keys are typed into password fields, shown only as ••••last4, never saved to instance state, logs or errors.
 * A concurrent change elsewhere yields 412: nothing is overwritten; the user must Load again.
 */
public final class CpaProviderEditorActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicLong epoch = new AtomicLong();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), r -> new Thread(r, "cpa-provider-edit"), new ThreadPoolExecutor.AbortPolicy());
    private int n;
    private long createdAt;
    private CpaProviderRules.Family family;
    private volatile String generation;
    private volatile boolean visible;
    private CpaClient.Cancel cancellation;
    /** base = exactly what Load returned (with etag); draft = local edits. Both private, never persisted. */
    private CpaProviderGroups base, draft;
    private String etag;
    private boolean busy, saving, mustReload, invalidIdentity;
    private TextView state, summary;
    private LinearLayout groupsList;
    private Button load, addGroup, save, discard;
    private ProgressBar progress;

    static void show(Context context, int n, long createdAt, CpaProviderRules.Family family) {
        if (n <= 0 || createdAt < 0 || family == null) return;
        context.startActivity(new Intent(context, CpaProviderEditorActivity.class)
                .putExtra("n", n).putExtra("profile_created", createdAt).putExtra("family", family.name()));
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        n = getIntent().getIntExtra("n", 0);
        createdAt = getIntent().getLongExtra("profile_created", -1);
        try { family = CpaProviderRules.Family.valueOf(getIntent().getStringExtra("family")); }
        catch (RuntimeException e) { family = null; }
        if (n <= 0 || createdAt < 0 || family == null) { finish(); return; }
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
        back.setContentDescription("Back to providers");
        back.setOnClickListener(v -> leave());
        bar.addView(back);
        TextView title = text(CpaProvidersActivity.label(family) + " · account " + n, 18, Ui.FG);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(dp(12), 0, 0, 0);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        root.addView(bar);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp(16), 0, dp(16), dp(24));
        TextView heading = text("Provider groups", 22, Ui.FG);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        column.addView(heading);
        column.addView(text("Edit names, endpoints and API keys. Changes stay on this screen until you tap Save. Other settings in each group (priority, headers, models, proxy, rules) are kept exactly as they are.", 14, Ui.DIM));
        load = button("Load " + CpaProvidersActivity.label(family) + " groups", Ui.FG, Ui.BG);
        load.setOnClickListener(v -> confirmLoad());
        column.addView(load, spaced());
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        progress.setVisibility(View.GONE);
        column.addView(progress, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4)));
        state = text("Not loaded. Nothing is read until you tap Load.", 14, Ui.DIM);
        state.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        column.addView(state);
        summary = text("", 16, Ui.FG);
        summary.setTypeface(Typeface.DEFAULT_BOLD);
        column.addView(summary);
        groupsList = new LinearLayout(this);
        groupsList.setOrientation(LinearLayout.VERTICAL);
        column.addView(groupsList, spaced());
        addGroup = button("Add group", Ui.CHIP, Ui.FG);
        addGroup.setOnClickListener(v -> promptAddGroup());
        column.addView(addGroup, spaced());
        save = button("Save changes", Ui.GREEN, Ui.BG);
        save.setOnClickListener(v -> confirmSave());
        column.addView(save, spaced());
        discard = button("Discard changes", Ui.CHIP, Ui.FG);
        discard.setOnClickListener(v -> { draft = base; render(); state.setText("Changes discarded. Nothing was sent."); });
        column.addView(discard, spaced());
        scroll.addView(column);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
        render();
    }

    @Override protected void onResume() { super.onResume(); visible = true; controls(); }
    @Override protected void onStop() {
        visible = false;
        // A running Load is cancelled; a running Save is NOT (cancelling a sent write only makes its outcome unknown).
        if (!saving) {
            epoch.incrementAndGet();
            if (cancellation != null) cancellation.cancel();
            worker.getQueue().clear();
            busy = false;
        }
        super.onStop();
    }
    @Override protected void onDestroy() { worker.shutdownNow(); super.onDestroy(); }
    @Override public void onBackPressed() { leave(); }
    @Override protected void onSaveInstanceState(Bundle saved) {
        saved.putString("generation", generation); // never the draft or any key
        super.onSaveInstanceState(saved);
    }

    private boolean dirty() { return draft != null && base != null && draft != base; }
    private void leave() {
        if (!dirty()) { finish(); return; }
        new AlertDialog.Builder(this).setTitle("Leave without saving?")
                .setMessage("Your unsaved provider changes will be lost. Nothing has been sent.")
                .setPositiveButton("Leave", (d, w) -> finish()).setNegativeButton("Stay", null).show();
    }
    private void confirmLoad() {
        if (!dirty()) { loadExplicitly(); return; }
        new AlertDialog.Builder(this).setTitle("Load again?")
                .setMessage("Loading replaces your unsaved changes with the current saved configuration.")
                .setPositiveButton("Load", (d, w) -> loadExplicitly()).setNegativeButton("Keep editing", null).show();
    }

    /** Resolves the exact owned, running, non-rejected core for this account, or reports why not. */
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
        state.setText("Loading " + CpaProvidersActivity.label(family) + " groups…");
        controls();
        long requestEpoch = epoch.incrementAndGet();
        CpaClient.Cancel token = new CpaClient.Cancel();
        cancellation = token;
        try {
            worker.execute(() -> {
                try {
                    CpaClient client = target(requestEpoch);
                    if (client == null) return;
                    CpaClient.Reply reply = client.readProviderGroups(family, token);
                    if (token.cancelled()) return;
                    if (!reply.ok() || reply.groups == null || !CpaClient.validEtag(reply.etag)) {
                        fail(requestEpoch, safeFailure(reply.reason), reply.reason == CpaClient.Reason.STALE);
                        return;
                    }
                    CpaProviderGroups loaded = reply.groups;
                    String tag = reply.etag;
                    post(requestEpoch, () -> {
                        base = loaded; draft = loaded; etag = tag; mustReload = false;
                        state.setText(loaded.groups == 0 ? "Loaded: no groups configured yet. Tap Add group to create one."
                                : "Loaded. Edit below, then tap Save. Includes disabled groups.");
                        render();
                    });
                } catch (Exception failure) {
                    fail(requestEpoch, "The provider groups could not be read safely. No raw response is shown.", false);
                } finally {
                    post(requestEpoch, () -> { busy = false; controls(); });
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException full) {
            busy = false;
            state.setText("The previous request is still finishing. Tap again shortly.");
            controls();
        }
    }

    private void confirmSave() {
        if (!dirty() || busy || mustReload || !CpaClient.validEtag(etag)) return;
        String message = "Replace the saved " + CpaProvidersActivity.label(family) + " configuration with your edits?\n\n"
                + base.groups + " → " + draft.groups + " groups · " + base.keyEntries + " → " + draft.keyEntries + " keys.\n\n"
                + "If it was changed elsewhere since you loaded, nothing will be overwritten.";
        new AlertDialog.Builder(this).setTitle("Save provider changes?").setMessage(message)
                .setPositiveButton("Save", (d, w) -> saveExplicitly()).setNegativeButton("Cancel", null).show();
    }
    private void saveExplicitly() {
        if (!visible || busy || mustReload) return;
        busy = true; saving = true;
        state.setText("Saving…");
        controls();
        long requestEpoch = epoch.incrementAndGet();
        CpaProviderGroups sending = draft;
        String tag = etag;
        try {
            worker.execute(() -> {
                String outcome; boolean reload = true, keepDraft = false;
                try {
                    CpaClient client = target(requestEpoch);
                    if (client == null) { saveDone(requestEpoch, null, false, true); return; }
                    CpaClient.Reply reply = client.replaceProviderGroups(sending, tag, null);
                    switch (reply.reason) {
                        case PERSISTED_RUNTIME_UNVERIFIED: case OK:
                            outcome = "Saved. The core applies it in the background — tap Load to see the saved configuration."; break;
                        case PRECONDITION_FAILED: case CONFIG_CHANGED:
                            outcome = "Not saved: the configuration changed elsewhere since you loaded. Nothing was overwritten. Your edits are kept below for reference; tap Load, then re-apply them."; keepDraft = true; break;
                        case INVALID_CONFIG: case READ_ONLY_FIELD: case INVALID_PATH: case INVALID_JSON: case BAD_INPUT:
                            outcome = "Not saved: the core rejected this configuration (for example a missing or invalid endpoint). Fix it below and save again."; reload = false; keepDraft = true; break;
                        case AMBIGUOUS_WRITE:
                            outcome = "Unknown whether it was saved (the connection was interrupted). Do not repeat the edit — tap Load to see what is saved now."; break;
                        default:
                            outcome = "Not saved. " + safeFailure(reply.reason); reload = false; keepDraft = true;
                    }
                } catch (Exception failure) {
                    outcome = "Unknown whether it was saved. Tap Load to see what is saved now.";
                }
                saveDone(requestEpoch, outcome, keepDraft, reload);
            });
        } catch (java.util.concurrent.RejectedExecutionException full) {
            busy = false; saving = false;
            state.setText("The previous request is still finishing. Tap Save again shortly.");
            controls();
        }
    }
    /** Save results are applied even if the screen was backgrounded mid-save: the user must learn the outcome. */
    private void saveDone(long requestEpoch, String outcome, boolean keepDraft, boolean reload) {
        main.post(() -> {
            if (isDestroyed()) return;
            busy = false; saving = false;
            if (outcome != null) {
                mustReload = reload;
                if (!keepDraft) { base = null; draft = null; etag = null; }
                state.setText(outcome);
            }
            render();
        });
    }

    private void promptAddGroup() {
        if (draft == null) return;
        LinearLayout form = form();
        EditText name = field(form, "Group name", false);
        EditText url = field(form, family == CpaProviderRules.Family.OPENAI ? "Base URL (required)" : "Base URL (optional)", false);
        EditText key = field(form, "API key (optional)", true);
        new AlertDialog.Builder(this).setTitle("Add " + CpaProvidersActivity.label(family) + " group").setView(form)
                .setPositiveButton("Add", (d, w) -> edit(() -> {
                    String endpoint = url.getText().toString();
                    if (family == CpaProviderRules.Family.OPENAI && endpoint.trim().isEmpty()) throw new CpaProviderEdits.Failure(CpaProviderEdits.Code.INVALID_URL);
                    return CpaProviderEdits.addGroup(draft, name.getText().toString(), endpoint, key.getText().toString());
                }))
                .setNegativeButton("Cancel", null).show();
    }
    private void promptText(String title, String hint, String current, boolean secret, java.util.function.Function<String, CpaProviderGroups> apply) {
        LinearLayout form = form();
        EditText input = field(form, hint, secret);
        if (current != null) input.setText(current);
        new AlertDialog.Builder(this).setTitle(title).setView(form)
                .setPositiveButton("OK", (d, w) -> edit(() -> apply.apply(input.getText().toString())))
                .setNegativeButton("Cancel", null).show();
    }
    private void promptRemoveKey(int group) {
        int count = CpaProviderEdits.view(draft, group).keys;
        if (count == 0) return;
        String[] labels = new String[count];
        for (int i = 0; i < count; i++) labels[i] = "Key " + (i + 1) + "  " + CpaProviderEdits.maskedKey(draft, group, i);
        new AlertDialog.Builder(this).setTitle("Remove which key?")
                .setItems(labels, (d, which) -> edit(() -> CpaProviderEdits.removeKey(draft, group, which)))
                .setNegativeButton("Cancel", null).show();
    }
    private void confirmRemoveGroup(int group, String name) {
        new AlertDialog.Builder(this).setTitle("Remove group?")
                .setMessage("Remove \"" + name + "\" and its keys from your edits? Nothing is sent until you tap Save.")
                .setPositiveButton("Remove", (d, w) -> edit(() -> CpaProviderEdits.removeGroup(draft, group)))
                .setNegativeButton("Cancel", null).show();
    }
    private interface Edit { CpaProviderGroups apply(); }
    private void edit(Edit edit) {
        if (draft == null || busy || mustReload) return;
        try { draft = edit.apply(); state.setText("Unsaved changes. Tap Save to apply them."); }
        catch (CpaProviderEdits.Failure failure) { state.setText(editFailure(failure.code)); }
        catch (CpaProviderOverview.Failure failure) { state.setText("That change would exceed the safety limits. Nothing was changed."); }
        render();
    }

    private void render() {
        groupsList.removeAllViews();
        if (draft == null) {
            summary.setText(mustReload ? "Tap Load to see the current configuration." : "");
            controls();
            return;
        }
        summary.setText(draft.groups + " groups · " + draft.keyEntries + " keys" + (dirty() ? " · unsaved" : ""));
        for (int i = 0; i < draft.groups; i++) {
            final int index = i;
            CpaProviderEdits.GroupView group = CpaProviderEdits.view(draft, i);
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(16), dp(12), dp(16), dp(12));
            card.setBackground(Ui.round(Ui.CARD, dp(18)));
            String name = group.name.isEmpty() ? "(unnamed group)" : group.name;
            TextView title = text(name + (group.disabled ? "  · disabled" : ""), 16, Ui.FG);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            card.addView(title);
            card.addView(text(group.baseUrl.isEmpty() ? "Default endpoint" : group.baseUrl, 14, Ui.DIM));
            card.addView(text(group.keys == 1 ? "1 key" : group.keys + " keys", 14, Ui.DIM));
            LinearLayout actions = new LinearLayout(this);
            actions.setOrientation(LinearLayout.VERTICAL);
            actions.addView(small("Rename", v -> promptText("Rename group", "Group name", group.name, false,
                    value -> CpaProviderEdits.renameGroup(draft, index, value))));
            actions.addView(small("Change endpoint", v -> promptText("Base URL", family == CpaProviderRules.Family.OPENAI
                    ? "https://… (required)" : "https://… (blank = default)", group.baseUrl, false,
                    value -> CpaProviderEdits.setBaseUrl(draft, index, value))));
            actions.addView(small("Add key", v -> promptText("Add API key", "API key", null, true,
                    value -> CpaProviderEdits.addKey(draft, index, value))));
            if (group.keys > 0) actions.addView(small("Remove a key", v -> promptRemoveKey(index)));
            actions.addView(small("Remove group", v -> confirmRemoveGroup(index, name)));
            card.addView(actions);
            card.setContentDescription(name + ". " + (group.baseUrl.isEmpty() ? "Default endpoint" : group.baseUrl) + ". " + group.keys + " keys.");
            LinearLayout.LayoutParams params = spaced();
            groupsList.addView(card, params);
        }
        controls();
    }
    private void controls() {
        if (load == null) return;
        boolean editable = draft != null && !busy && !mustReload;
        load.setEnabled(!busy && !invalidIdentity);
        addGroup.setVisibility(draft != null ? View.VISIBLE : View.GONE);
        addGroup.setEnabled(editable);
        save.setVisibility(dirty() ? View.VISIBLE : View.GONE);
        save.setEnabled(editable && dirty() && CpaClient.validEtag(etag));
        discard.setVisibility(dirty() && !busy ? View.VISIBLE : View.GONE);
        progress.setVisibility(busy ? View.VISIBLE : View.GONE);
        for (Button b : new Button[]{load, addGroup, save}) b.setAlpha(b.isEnabled() ? 1f : 0.5f);
    }
    private void fail(long requestEpoch, String message, boolean identityChanged) {
        post(requestEpoch, () -> {
            if (identityChanged) { invalidIdentity = true; base = null; draft = null; etag = null; }
            state.setText(message);
            render();
        });
    }
    private void post(long requestEpoch, Runnable action) {
        main.post(() -> { if (visible && !isFinishing() && epoch.get() == requestEpoch) action.run(); });
    }
    private static String editFailure(CpaProviderEdits.Code code) {
        switch (code) {
            case BLANK_NAME: return "A group needs a name (one line, up to 256 characters).";
            case INVALID_URL: return "The endpoint must start with https:// or http:// and contain no spaces.";
            case BLANK_KEY: return "The API key is empty.";
            case INVALID_KEY: return "The API key contains spaces or unsupported characters.";
            case DUPLICATE_KEY: return "That key is already in this group.";
            case TOO_MANY: return "Too many groups for this screen's safety limit.";
            default: return "That change could not be applied. Nothing was changed.";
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
            case TOO_LARGE: case MALFORMED: case INVALID_JSON: return "The configuration was malformed or too large to edit safely.";
            default: return "The request did not complete. No raw server error is shown.";
        }
    }
    private LinearLayout form() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(8), dp(20), 0);
        return form;
    }
    private EditText field(LinearLayout form, String hint, boolean secret) {
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setSingleLine(true);
        input.setInputType(secret
                ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        if (android.os.Build.VERSION.SDK_INT >= 26) input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        form.addView(input);
        return input;
    }
    private Button small(String label, View.OnClickListener click) {
        Button b = button(label, Ui.CHIP, Ui.FG);
        b.setOnClickListener(v -> { if (draft != null && !busy && !mustReload) click.onClick(v); });
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(8);
        b.setLayoutParams(params);
        return b;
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
