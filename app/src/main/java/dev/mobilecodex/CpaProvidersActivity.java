package dev.mobilecodex;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.EnumMap;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Counts-only destination. Navigation/search/lifecycle never read custody or request config. */
public final class CpaProvidersActivity extends Activity {
    private static final CpaProviderRules.Family[] FAMILIES = {
            CpaProviderRules.Family.CODEX, CpaProviderRules.Family.OPENAI,
            CpaProviderRules.Family.CLAUDE, CpaProviderRules.Family.GEMINI,
            CpaProviderRules.Family.INTERACTIONS, CpaProviderRules.Family.VERTEX,
            CpaProviderRules.Family.XAI, CpaProviderRules.Family.META
    };
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicLong epoch = new AtomicLong();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), r -> new Thread(r, "cpa-provider-read"), new ThreadPoolExecutor.AbortPolicy());
    private final EnumMap<CpaProviderRules.Family, LinearLayout> rows = new EnumMap<>(CpaProviderRules.Family.class);
    private final EnumMap<CpaProviderRules.Family, TextView> counts = new EnumMap<>(CpaProviderRules.Family.class);
    private int n;
    private long createdAt;
    private volatile String generation;
    private volatile boolean visible;
    private CpaClient.Cancel cancellation;
    private CpaProviderOverview snapshot;
    private boolean busy, invalidIdentity, interruptedLoad;
    private TextView state, summary, noMatches;
    private EditText search;
    private Button load, cancel;
    private ProgressBar progress;

    static void show(Context context, int n, long createdAt) {
        if (n <= 0 || createdAt < 0) return;
        context.startActivity(new Intent(context, CpaProvidersActivity.class)
                .putExtra("n", n).putExtra("profile_created", createdAt));
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        n = getIntent().getIntExtra("n", 0);
        createdAt = getIntent().getLongExtra("profile_created", -1);
        if (n <= 0 || createdAt < 0) { finish(); return; }
        String query = "";
        if (saved != null) {
            generation = saved.getString("generation");
            query = saved.getString("family_query", "");
        }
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
        TextView title = text("Providers · account " + n, 18, Ui.FG);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(dp(12), 0, 0, 0);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        root.addView(bar);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp(16), 0, dp(16), dp(24));
        TextView heading = text("Configured provider overview", 22, Ui.FG);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        column.addView(heading);
        column.addView(text("Test build. Counts include disabled configured entries; they do not show healthy accounts, usable keys or available models.", 14, Ui.DIM));
        column.addView(text("Nothing is fetched until you tap Load. No provider connection, quota, sign-in or inference request is made by this overview.", 14, Ui.DIM));
        load = button("Load configured providers", Ui.FG, Ui.BG);
        load.setOnClickListener(v -> loadExplicitly());
        column.addView(load, spaced());
        cancel = button("Cancel loading", Ui.CHIP, Ui.FG);
        cancel.setVisibility(View.GONE);
        cancel.setOnClickListener(v -> cancelLoading());
        column.addView(cancel, spaced());
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        progress.setVisibility(View.GONE);
        column.addView(progress, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4)));
        state = text("Not loaded. Tap Load to read this account's owned local core.", 14, Ui.DIM);
        state.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        column.addView(state);
        summary = text("Configured totals: not loaded", 16, Ui.FG);
        summary.setTypeface(Typeface.DEFAULT_BOLD);
        column.addView(summary);

        search = new EditText(this);
        search.setTextColor(Ui.FG);
        search.setHintTextColor(Ui.DIM);
        search.setTextSize(16);
        search.setHint("Search provider families");
        search.setContentDescription("Search provider families locally; does not fetch data");
        search.setSingleLine(true);
        search.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        search.setMinimumHeight(dp(48));
        search.setPadding(dp(14), dp(10), dp(14), dp(10));
        search.setBackground(Ui.round(Ui.CHIP, dp(12)));
        column.addView(search, spaced());
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setBackground(Ui.round(Ui.CARD, dp(18)));
        for (CpaProviderRules.Family family : FAMILIES) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setMinimumHeight(dp(64));
            row.setPadding(dp(16), dp(10), dp(16), dp(10));
            row.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            TextView name = text(label(family), 16, Ui.FG);
            name.setTypeface(Typeface.DEFAULT_BOLD);
            row.addView(name);
            TextView count = text("Not loaded", 14, Ui.DIM);
            row.addView(count);
            row.setContentDescription(label(family) + ". Not loaded. Double tap to edit.");
            TextView edit = text("Tap to view and edit groups", 13, Ui.DIM);
            row.addView(edit);
            row.setClickable(true);
            row.setFocusable(true);
            row.setOnClickListener(v -> CpaProviderEditorActivity.show(this, n, createdAt, family));
            rows.put(family, row);
            counts.put(family, count);
            list.addView(row);
        }
        column.addView(list, spaced());
        noMatches = text("No matching provider families. Change the local search; nothing will be fetched.", 14, Ui.DIM);
        noMatches.setVisibility(View.GONE);
        column.addView(noMatches);
        column.addView(text("DeepSeek and z.ai configurations remain inside their source wire families, not extra backend collections. Tap a family to edit its groups and keys; model discovery is not available yet.", 14, Ui.DIM));
        scroll.addView(column);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            public void onTextChanged(CharSequence s, int start, int before, int count) { filterLocally(); }
            public void afterTextChanged(Editable value) { }
        });
        search.setText(query);
        filterLocally();
        controls();
    }

    @Override protected void onResume() {
        super.onResume();
        visible = true;
        busy = false;
        if (snapshot != null) state.setText("Previous loaded snapshot. Tap Load to refresh; resuming sends no request.");
        else if (interruptedLoad && !invalidIdentity)
            state.setText("Load cancelled when this screen left the foreground. No snapshot loaded. Tap Load to retry; resuming sends no request.");
        interruptedLoad = false;
        controls();
    }
    @Override protected void onStop() {
        interruptedLoad = busy;
        visible = false;
        epoch.incrementAndGet();
        if (cancellation != null) cancellation.cancel();
        worker.getQueue().clear();
        busy = false;
        super.onStop();
    }
    @Override protected void onDestroy() { worker.shutdownNow(); super.onDestroy(); }
    @Override protected void onSaveInstanceState(Bundle saved) {
        saved.putString("generation", generation); // Opaque generation only, never keys or raw configuration.
        saved.putString("family_query", search.getText().toString());
        super.onSaveInstanceState(saved);
    }

    /** The ONLY entry to custody, local runtime observation and HTTP; called only by the Load tap. */
    private void loadExplicitly() {
        if (!visible || busy || invalidIdentity) return;
        busy = true;
        state.setText(snapshot == null ? "Loading configured provider counts…" : "Loading… Previous counts remain visible until a complete snapshot is verified.");
        controls();
        long requestEpoch = epoch.incrementAndGet();
        CpaClient.Cancel token = new CpaClient.Cancel();
        cancellation = token;
        try {
            worker.execute(() -> {
                try {
                    Profile profile = Profile.find(getApplicationContext(), n);
                    if (profile == null || profile.createdAt != createdAt) {
                        fail(requestEpoch, "This account changed or was removed. Go back and reopen the intended account.", true);
                        return;
                    }
                    CpaStore.Record record = CpaStore.peek(getApplicationContext(), profile);
                    if (record == null) { fail(requestEpoch, "No private core setup is saved. Go back to setup; nothing was started or created.", false); return; }
                    String expected = generation;
                    if (expected != null && !expected.equals(record.generation)) {
                        fail(requestEpoch, "The saved core generation changed. Go back and reopen this overview.", true);
                        return;
                    }
                    generation = record.generation;
                    if (!CpaStore.isCurrent(getApplicationContext(), profile, record) || token.cancelled()) {
                        fail(requestEpoch, "The account identity changed before loading. No snapshot was applied.", true);
                        return;
                    }
                    CpaRuntime.Snapshot runtime = CpaRuntime.status(getApplicationContext(), profile, record.generation);
                    if (runtime.state != CpaRuntime.State.RUNNING) {
                        fail(requestEpoch, "The exact owned core is not running. Return to setup to review its status; Load never starts it.", false);
                        return;
                    }
                    if (CpaStore.rejected(getApplicationContext(), record)) {
                        fail(requestEpoch, "The saved key is paused after a rejection. Return to setup for an explicit retry; no retry was sent here.", false);
                        return;
                    }
                    CpaClient client = new CpaClient(runtime.port, record.generation, record.serverId, record.managementKey,
                            CpaStore.control(getApplicationContext(), profile, record, runtime.port));
                    CpaClient.Reply reply = client.readProviderOverview(token);
                    if (token.cancelled()) return;
                    if (!CpaStore.isCurrent(getApplicationContext(), profile, record)) {
                        fail(requestEpoch, "The account changed while loading. The response was not applied.", true);
                        return;
                    }
                    if (!reply.ok() || reply.providers == null) {
                        fail(requestEpoch, safeFailure(reply.reason), reply.reason == CpaClient.Reason.STALE);
                        return;
                    }
                    CpaProviderOverview complete = reply.providers;
                    validate(complete);
                    // Do not render even a counts-only result against an obsolete owned runtime identity.
                    CpaRuntime.Snapshot finalRuntime = CpaRuntime.status(getApplicationContext(), profile, record.generation);
                    if (finalRuntime.state != CpaRuntime.State.RUNNING
                            || !CpaStore.isCurrent(getApplicationContext(), profile, record) || token.cancelled()) {
                        fail(requestEpoch, "The owned core stopped or changed while loading. Previous counts are not a fresh status.", false);
                        return;
                    }
                    post(requestEpoch, () -> {
                        snapshot = complete;
                        summary.setText(complete.totalGroups + " configured groups · " + complete.totalKeyEntries + " configured key entries");
                        for (CpaProviderOverview.FamilyCount family : complete.families) {
                            counts.get(family.family).setText(family.groups + " configured groups · " + family.keyEntries + " configured key entries");
                            rows.get(family.family).setContentDescription(label(family.family) + ". " + family.groups
                                    + " configured groups. " + family.keyEntries + " configured key entries. Includes disabled entries. Double tap to edit.");
                        }
                        state.setText(complete.totalGroups == 0 && complete.totalKeyEntries == 0
                                ? "Loaded: no configured provider entries. All eight families are empty. This is not a health check."
                                : "Loaded from the identity-verified local configuration. Includes disabled entries; not a health or quota check.");
                        filterLocally();
                    });
                } catch (CpaStore.Failure unavailable) {
                    fail(requestEpoch, "Private setup could not be read safely. Return to setup; no keys were replaced or created.", false);
                } catch (Exception failure) {
                    fail(requestEpoch, "The provider overview could not be read safely. No raw server response or automatic retry is shown.", false);
                } finally {
                    post(requestEpoch, () -> { busy = false; controls(); });
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException full) {
            busy = false;
            state.setText("The previous load is still unwinding. Tap Load again shortly; nothing retried automatically.");
            controls();
        }
    }

    private static void validate(CpaProviderOverview overview) {
        if (overview.families == null || overview.families.size() != FAMILIES.length
                || overview.totalGroups < 0 || overview.totalKeyEntries < 0) throw new IllegalArgumentException("CPA_OVERVIEW_INVALID");
        EnumMap<CpaProviderRules.Family, Boolean> seen = new EnumMap<>(CpaProviderRules.Family.class);
        int groups = 0, keys = 0;
        for (CpaProviderOverview.FamilyCount row : overview.families) {
            if (row == null || row.family == null || row.groups < 0 || row.keyEntries < 0
                    || seen.put(row.family, true) != null) throw new IllegalArgumentException("CPA_OVERVIEW_INVALID");
            groups = Math.addExact(groups, row.groups);
            keys = Math.addExact(keys, row.keyEntries);
        }
        for (CpaProviderRules.Family family : FAMILIES) if (!seen.containsKey(family)) throw new IllegalArgumentException("CPA_OVERVIEW_INVALID");
        if (groups != overview.totalGroups || keys != overview.totalKeyEntries) throw new IllegalArgumentException("CPA_OVERVIEW_INVALID");
    }
    private void fail(long requestEpoch, String message, boolean identityChanged) {
        post(requestEpoch, () -> {
            if (identityChanged) {
                invalidIdentity = true;
                snapshot = null;
                summary.setText("Configured totals: unavailable for the previous identity");
                for (CpaProviderRules.Family family : FAMILIES) {
                    counts.get(family).setText("Unavailable for the previous identity");
                    rows.get(family).setContentDescription(label(family) + ". Unavailable for the previous identity.");
                }
            }
            state.setText(message + (snapshot == null ? "" : " Previous counts are retained, not refreshed."));
            controls();
        });
    }
    private void post(long requestEpoch, Runnable action) {
        main.post(() -> { if (visible && !isFinishing() && epoch.get() == requestEpoch) action.run(); });
    }
    private void cancelLoading() {
        if (cancellation != null) cancellation.cancel();
        epoch.incrementAndGet();
        worker.getQueue().clear();
        busy = false;
        state.setText(snapshot == null ? "Load cancelled. No snapshot loaded; no automatic retry." : "Load cancelled. Previous counts retained; no automatic retry.");
        controls();
    }
    private void filterLocally() {
        String query = search.getText().toString().trim().toLowerCase(Locale.ROOT);
        int matched = 0;
        for (CpaProviderRules.Family family : FAMILIES) {
            boolean match = query.isEmpty() || (label(family) + " " + family.section).toLowerCase(Locale.ROOT).contains(query);
            rows.get(family).setVisibility(match ? View.VISIBLE : View.GONE);
            if (match) matched++;
        }
        noMatches.setVisibility(matched == 0 ? View.VISIBLE : View.GONE);
    }
    private void controls() {
        if (load == null) return;
        load.setEnabled(!busy && !invalidIdentity);
        load.setAlpha(load.isEnabled() ? 1f : 0.5f);
        cancel.setVisibility(busy ? View.VISIBLE : View.GONE);
        progress.setVisibility(busy ? View.VISIBLE : View.GONE);
    }
    private static String safeFailure(CpaClient.Reason reason) {
        switch (reason.name()) {
            case "REJECTED": case "EMPTY_KEY": return "Management access is paused or missing. Return to setup for explicit repair; no key was changed.";
            case "WRONG_IDENTITY": case "STALE": return "The account or server identity did not match. No new snapshot was applied.";
            case "CANCELLED": return "Loading was cancelled. No automatic retry.";
            case "TIMEOUT": case "QUEUE_TIMEOUT": return "The local read timed out. Previous counts are not refreshed; retry requires another tap.";
            case "QUEUE_FULL": return "The bounded local request queue is full. No automatic retry.";
            case "REDIRECT": return "The local endpoint redirected. Management credentials were not forwarded.";
            case "TOO_LARGE": case "MALFORMED": case "INVALID_JSON": return "The configuration response was malformed or exceeded its safety limit. No partial counts were applied.";
            default: return "The guarded provider read did not complete. No raw configuration or server error is displayed.";
        }
    }
    static String label(CpaProviderRules.Family family) {
        switch (family) {
            case CODEX: return "Codex";
            case OPENAI: return "OpenAI compatible";
            case CLAUDE: return "Claude";
            case GEMINI: return "Gemini";
            case INTERACTIONS: return "Gemini Interactions";
            case VERTEX: return "Vertex AI";
            case XAI: return "xAI";
            case META: return "Meta";
            default: throw new IllegalArgumentException("CPA_OVERVIEW_FAMILY");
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
        button.setMinWidth(dp(48)); button.setMinimumWidth(dp(48));
        button.setSingleLine(false);
        return button;
    }
    private LinearLayout.LayoutParams spaced() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(12);
        return params;
    }
}
