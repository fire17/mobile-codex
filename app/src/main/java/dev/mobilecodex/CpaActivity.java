package dev.mobilecodex;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Native, local-only candidate. No provisioning, network probes or process launch on navigation. */
public final class CpaActivity extends Activity {
    private static final String EXTRA_N = "n";
    // Source-integrated identity-bound service; this is NOT a device/runtime validation verdict.
    private static final boolean RUNTIME_REQUESTS_READY = true;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicLong viewEpoch = new AtomicLong();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), r -> new Thread(r, "cpa-native-read"), new ThreadPoolExecutor.AbortPolicy());
    private volatile CpaClient.Cancel requestCancel;
    private volatile boolean visible;
    private int n;
    private volatile long profileCreatedAt = Long.MIN_VALUE;
    private volatile String generation;
    private boolean busy;
    private boolean ownedRunning;
    private boolean hasClientKey;
    private boolean rejected;
    private String runtimeState = "LOADING";
    private String runtimeReasonCode = "NONE";
    private int localPort;
    private ScrollView scroll;
    private int restoreScroll;
    private TextView status, detail, address, keyState, notice, version, installLog;
    private Button refresh, primary, stop, verify, retry, copyAddress, copyKey, cancel;
    private ProgressBar progress;

    static void show(Context c, Profile profile) {
        if (profile == null || profile.n <= 0) { Ui.toast(c, "Open an account first"); return; }
        c.startActivity(new Intent(c, CpaActivity.class).putExtra(EXTRA_N, profile.n)
                .putExtra("profile_created", profile.createdAt));
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        n = getIntent().getIntExtra(EXTRA_N, 0);
        profileCreatedAt = getIntent().getLongExtra("profile_created", Long.MIN_VALUE);
        if (n <= 0 || profileCreatedAt == Long.MIN_VALUE) { finish(); return; }
        if (saved != null) {
            profileCreatedAt = saved.getLong("profile_created", Long.MIN_VALUE);
            generation = saved.getString("generation");
            restoreScroll = saved.getInt("scroll", 0);
        }
        getWindow().setStatusBarColor(Ui.BG);
        getWindow().setNavigationBarColor(Ui.BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        root.setFitsSystemWindows(true);
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(8), dp(12), dp(8));
        Button back = button("Back", Ui.CHIP, Ui.FG);
        back.setContentDescription("Back to account");
        back.setOnClickListener(v -> finish());
        bar.addView(back);
        TextView title = Ui.text(this, "Proxy · account " + n, 18, Ui.FG);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(dp(12), 0, dp(8), 0);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        refresh = button("Refresh", Ui.CHIP, Ui.FG);
        refresh.setContentDescription("Refresh local proxy status without starting the core");
        refresh.setOnClickListener(v -> loadLocal());
        bar.addView(refresh);
        root.addView(bar);
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp(16), 0, dp(16), dp(24));
        TextView candidate = text("Test build: core setup only", 14, Ui.AMBER);
        candidate.setTypeface(Typeface.DEFAULT_BOLD);
        column.addView(candidate);
        column.addView(text("Local to this account. No provider sign-in, model tests or inference run from this screen.", 14, Ui.DIM));

        LinearLayout runtime = card("Setup & runtime");
        status = text("Loading local status…", 20, Ui.FG);
        status.setTypeface(Typeface.DEFAULT_BOLD);
        runtime.addView(status);
        detail = text("Reading private account state in the background.", 14, Ui.DIM);
        runtime.addView(detail);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        progress.setVisibility(View.GONE);
        runtime.addView(progress, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4)));
        primary = button("Install core", Ui.FG, Ui.BG);
        primary.setOnClickListener(v -> {
            if (recoveryRetry()) confirmRecoveryRetry();
            else if ("NOT_INSTALLED".equals(runtimeState) || "RECOVERY_REQUIRED".equals(runtimeState)) confirmInstall();
            else requestRuntime(false);
        });
        runtime.addView(primary, actionLayout());
        stop = button("Stop owned core", Ui.CHIP, Ui.FG);
        stop.setOnClickListener(v -> requestRuntime(true));
        runtime.addView(stop, actionLayout());
        cancel = button("Cancel current operation", Ui.CHIP, Ui.FG);
        cancel.setOnClickListener(v -> cancelOperation());
        runtime.addView(cancel, actionLayout());
        column.addView(runtime);

        // Tami AC71B1BA: the failed install showed no reason. Persistent step log, readable and copyable.
        LinearLayout logCard = card("Install log");
        logCard.addView(text("Each install and start step with its exact result. Keys and configuration are never written here.", 14, Ui.DIM));
        installLog = text("No steps recorded yet.", 13, Ui.FG);
        installLog.setTypeface(Typeface.MONOSPACE);
        installLog.setTextIsSelectable(true);
        logCard.addView(installLog);
        Button refreshLog = button("Refresh log", Ui.CHIP, Ui.FG);
        refreshLog.setOnClickListener(v -> showInstallLog());
        logCard.addView(refreshLog, actionLayout());
        Button copyLog = button("Copy log", Ui.CHIP, Ui.FG);
        copyLog.setOnClickListener(v -> {
            String text = CpaInstallLog.render(getApplicationContext(), n, CpaInstallLog.MAX_LINES);
            if (text.isEmpty()) { notice.setText("The install log is empty."); return; }
            String version = "unknown";
            try { version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception ignored) { /* label only */ }
            copy("Mobile Codex install log · account " + n, "Mobile Codex " + version + " · account " + n + "\n" + text, false);
            notice.setText("Install log copied. Paste it to your agent.");
        });
        logCard.addView(copyLog, actionLayout());
        column.addView(logCard);

        // Tami AC29D6A8: let the genie see logs and errors live to fix failures on the spot.
        LinearLayout genieCard = card("Genie link");
        genieCard.addView(text("Let your genie read core status, the install log and this app's log. Read-only: it cannot start, stop, install or see keys.", 14, Ui.DIM));
        Button openGenie = button("Open genie link", Ui.CHIP, Ui.FG);
        openGenie.setOnClickListener(v -> GenieLinkActivity.show(this));
        genieCard.addView(openGenie, actionLayout());
        column.addView(genieCard);

        LinearLayout connection = card("Connection");
        address = text("Local address available after account checks", 14, Ui.FG);
        address.setTextIsSelectable(true);
        connection.addView(address);
        copyAddress = button("Copy API address", Ui.CHIP, Ui.FG);
        copyAddress.setOnClickListener(v -> {
            if (localPort > 0 && !busy) copy("CPA API address", "http://127.0.0.1:" + localPort + "/v1", false);
        });
        connection.addView(copyAddress, actionLayout());
        keyState = text("Client key: not loaded", 14, Ui.DIM);
        connection.addView(keyState);
        copyKey = button("Copy client key", Ui.CHIP, Ui.FG);
        copyKey.setOnClickListener(v -> confirmCopyKey());
        connection.addView(copyKey, actionLayout());
        verify = button("Verify local connection", Ui.CHIP, Ui.FG);
        verify.setOnClickListener(v -> verifyConnection(false));
        connection.addView(verify, actionLayout());
        retry = button("Retry saved key…", Ui.CHIP, Ui.FG);
        retry.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle("Retry the saved management key?")
                .setMessage("This sends one explicit verification to the owned local core. A wrong key can count toward its temporary lockout. This does not replace or rotate a key.")
                .setNegativeButton("Cancel", null).setPositiveButton("Retry once", (d, w) -> verifyConnection(true)).show());
        connection.addView(retry, actionLayout());
        notice = text("Verification is explicit. Refresh reads local state only.", 14, Ui.DIM);
        notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        connection.addView(notice);
        column.addView(connection);

        LinearLayout limits = card("Source & safety limits");
        limits.addView(text("CLIProxyAPI 8.1.18 · Linux arm64 · no-plugin", 16, Ui.FG));
        limits.addView(text("On-demand download: 25.9 MB. Executable storage: 76.9 MB per account, plus private staging and configuration. The core is not bundled in the APK.", 14, Ui.DIM));
        limits.addView(text("Local loopback only. Archive hash and strict five-file layout must pass before installation. Shared-library plugins cannot run in this local build.", 14, Ui.DIM));
        version = text("Runtime version: not verified", 14, Ui.DIM);
        limits.addView(version);
        limits.addView(text("Core installation, foreground lifetime and phone behavior are not device-verified yet.", 14, Ui.AMBER));
        column.addView(limits);

        LinearLayout providers = card("Providers");
        providers.addView(text("Configured groups and keys per provider family. Tap a family to edit names, endpoints and API keys. Nothing is read until you tap Load; nothing is saved until you confirm.", 14, Ui.DIM));
        Button openProviders = button("Open providers", Ui.CHIP, Ui.FG);
        openProviders.setOnClickListener(v -> CpaProvidersActivity.show(this, n, profileCreatedAt)); // Cached public identity only.
        providers.addView(openProviders, actionLayout());
        column.addView(providers);

        LinearLayout settings = card("Core settings");
        settings.addView(text("Retries, cooldown, logging, usage statistics and outbound proxy. Each change is confirmed and saved on its own.", 14, Ui.DIM));
        Button openSettings = button("Open core settings", Ui.CHIP, Ui.FG);
        openSettings.setOnClickListener(v -> CpaSettingsActivity.show(this, n, profileCreatedAt)); // Cached public identity only.
        settings.addView(openSettings, actionLayout());
        column.addView(settings);

        LinearLayout pending = card("Not available in this candidate");
        pending.addView(text("Model discovery, per-model and per-key rules, new OAuth accounts, quota, routing monitor, agent setup, usage, plugins and the full advanced configuration tree remain requested work.", 14, Ui.DIM));
        pending.addView(text("Management-key replacement and client-list editing are disabled while rotation and recovery safety remain gated. Existing Codex logins are never imported.", 14, Ui.DIM));
        column.addView(pending);
        scroll.addView(column);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
        controls();
    }

    private int dp(float value) { return Ui.dp(this, value); }
    private TextView text(String value, int sp, int color) {
        TextView view = Ui.text(this, value, sp, color);
        view.setPadding(0, dp(6), 0, dp(6));
        return view;
    }
    private Button button(String title, int bg, int fg) {
        Button view = Ui.pill(this, title, bg, fg);
        view.setMinHeight(dp(48)); view.setMinimumHeight(dp(48));
        view.setMinWidth(dp(48)); view.setMinimumWidth(dp(48));
        view.setSingleLine(false);
        return view;
    }
    private LinearLayout.LayoutParams actionLayout() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(8);
        return params;
    }
    private LinearLayout card(String title) {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        view.setPadding(dp(18), dp(16), dp(18), dp(16));
        view.setBackground(Ui.round(Ui.CARD, dp(18)));
        TextView heading = text(title, 16, Ui.FG);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        view.addView(heading);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(16); view.setLayoutParams(params);
        return view;
    }

    @Override protected void onResume() { super.onResume(); visible = true; loadLocal(); }
    @Override protected void onStop() {
        visible = false;
        viewEpoch.incrementAndGet();
        CpaClient.Cancel token = requestCancel;
        if (token != null) token.cancel();
        worker.getQueue().clear();
        super.onStop();
    }
    @Override protected void onDestroy() { worker.shutdownNow(); super.onDestroy(); }
    @Override protected void onSaveInstanceState(Bundle state) {
        state.putLong("profile_created", profileCreatedAt);
        state.putString("generation", generation);
        state.putInt("scroll", scroll == null ? 0 : scroll.getScrollY());
        super.onSaveInstanceState(state);
    }

    private interface Work { void run(long epoch, CpaClient.Cancel cancel) throws Exception; }
    private void execute(String message, Work work) {
        if (!visible || busy) return;
        busy = true; notice.setText(message); controls();
        final long epoch = viewEpoch.incrementAndGet();
        final CpaClient.Cancel token = new CpaClient.Cancel();
        requestCancel = token;
        try {
            worker.execute(() -> {
                try { work.run(epoch, token); }
                catch (CpaStore.Failure failure) { post(epoch, () -> locked()); }
                catch (Exception failure) { post(epoch, () -> notice.setText("The local operation did not complete. Refresh to review the saved state; no retry was sent.")); }
                finally { post(epoch, () -> { busy = false; controls(); }); }
            });
        } catch (java.util.concurrent.RejectedExecutionException full) {
            busy = false; notice.setText("Another operation is still finishing. Try Refresh shortly."); controls();
        }
    }
    private void post(long epoch, Runnable action) {
        main.post(() -> { if (visible && !isFinishing() && viewEpoch.get() == epoch) action.run(); });
    }
    private Profile account() {
        Profile p = Profile.find(getApplicationContext(), n);
        if (p == null || (profileCreatedAt != Long.MIN_VALUE && p.createdAt != profileCreatedAt)) return null;
        return p;
    }
    private boolean current(Profile p, CpaStore.Record record) {
        Profile fresh = account();
        String expected = generation;
        return fresh != null && fresh.createdAt == p.createdAt
                && (expected == null || (record != null && expected.equals(record.generation)))
                && (record == null || CpaStore.isCurrent(getApplicationContext(), p, record));
    }
    private void loadLocal() {
        if (!visible) return;
        busy = false;
        execute("Reading local status only…", (epoch, token) -> {
            Profile p = account();
            if (p == null) { post(epoch, this::gone); return; }
            CpaRuntime.Snapshot cachedSnapshot = CpaRuntime.status(getApplicationContext(), p);
            final CpaStore.Record record;
            try { record = CpaStore.peek(getApplicationContext(), p); }
            catch (CpaStore.Failure unavailable) {
                String owned = CpaRuntime.ownedGeneration(p);
                Profile fresh = account();
                if (fresh == null) { post(epoch, this::gone); return; }
                if (owned != null && (generation == null || generation.equals(owned)) && !token.cancelled()) {
                    post(epoch, () -> {
                        generation = owned;
                        hasClientKey = false;
                        rejected = true;
                        render(cachedSnapshot);
                        keyState.setText("Client key: locked · no replacement was created");
                        notice.setText("Private custody is unreadable. Only stopping the exact cached owned core is available; no key or verification request is sent.");
                    });
                } else post(epoch, this::locked);
                return;
            }
            if (generation != null && (record == null || !generation.equals(record.generation))) { post(epoch, this::gone); return; }
            final CpaRuntime.Snapshot snapshot = record == null ? cachedSnapshot
                    : CpaRuntime.status(getApplicationContext(), p, record.generation);
            boolean blocked = record != null && CpaStore.rejected(getApplicationContext(), record);
            if (!current(p, record) || token.cancelled()) return;
            post(epoch, () -> {
                profileCreatedAt = p.createdAt;
                if (record != null) generation = record.generation;
                hasClientKey = record != null && !record.clientKey.isEmpty();
                rejected = blocked;
                render(snapshot);
                notice.setText(blocked ? "Saved key rejected. Automatic requests are paused; retry requires your confirmation. Key replacement is not available." : "Local status refreshed. No core was started and no upstream request was sent.");
                if (restoreScroll > 0) { final int y = restoreScroll; restoreScroll = 0; scroll.post(() -> scroll.scrollTo(0, y)); }
            });
        });
    }
    private void showInstallLog() {
        if (installLog == null) return;
        String text = CpaInstallLog.render(getApplicationContext(), n, 25);
        installLog.setText(text.isEmpty() ? "No steps recorded yet." : text);
    }
    private void render(CpaRuntime.Snapshot snapshot) {
        showInstallLog();
        runtimeState = snapshot.state.name(); localPort = snapshot.port;
        runtimeReasonCode = snapshot.reason;
        ownedRunning = "RUNNING".equals(runtimeState);
        version.setText("Runtime version: not verified in this status read");
        switch (runtimeState) {
            case "NOT_INSTALLED": status.setText("Core not installed"); break;
            case "INSTALLING": status.setText("Installing core…"); break;
            case "INSTALLED": status.setText("Core installed · not running"); break;
            case "STARTING": status.setText("Starting owned core…"); break;
            case "RUNNING": status.setText("Owned local core running"); break;
            case "STOPPED": status.setText("Core stopped"); break;
            case "FOREIGN_LISTENER": status.setText("Port belongs to another process"); break;
            case "CANCELLED": status.setText("Operation cancelled"); break;
            case "RECOVERY_REQUIRED": status.setText("Setup needs attention"); break;
            default: status.setText("Local operation failed"); break;
        }
        String why = runtimeReason(snapshot.reason);
        // Tami AC121394: a failed start shows the core's own (redacted) last lines, selectable for copying.
        detail.setText(snapshot.diagnostic.isEmpty() ? why : why + "\n\n" + snapshot.diagnostic);
        detail.setTextIsSelectable(!snapshot.diagnostic.isEmpty());
        address.setText("OpenAI: http://127.0.0.1:" + localPort + "/v1\nClaude: http://127.0.0.1:" + localPort + "\nGemini: http://127.0.0.1:" + localPort + "/v1beta");
        keyState.setText(hasClientKey ? "Client key: •••••••• · saved locally, not shown" : "Client key: not created. Explicit setup is required.");
        primary.setText(recoveryRetry() ? "Retry connection check"
                : "NOT_INSTALLED".equals(runtimeState) || "RECOVERY_REQUIRED".equals(runtimeState) ? "Review core installation"
                : RUNTIME_REQUESTS_READY ? "Start owned core" : "Runtime controls awaiting safety integration");
        controls();
    }
    private static String runtimeReason(String reason) {
        if ("INSTALL_SAFETY_UNRESOLVED".equals(reason)) return "Installation is blocked until the private guest destination safety adapter is ready. No download or installation was performed.";
        if ("FOREIGN_LISTENER".equals(reason) || "PORT_COLLISION".equals(reason)) return "The account's reserved port is busy. Nothing will adopt or stop that process.";
        if ("ISOLATION_REQUIRED".equals(reason)) return "Private Linux-user enforcement is required before this core can run.";
        if ("IDENTITY_UNVERIFIED".equals(reason)) return "The core started, but its identity wasn't confirmed, so it was stopped. Retrying starts it again and sends one check with the saved key.";
        if ("AUTH_REJECTED".equals(reason)) return "The core rejected the saved key, so it is stopped and automatic checks are paused. Retrying starts it again and sends one check with the saved key.";
        if ("PROCESS_EXITED".equals(reason)) return "The core stopped by itself. Its last output is below.";
        if ("START_FAILED".equals(reason)) return "The core didn't become ready, so it was stopped. Its last output is below.";
        if ("TIMEOUT".equals(reason)) return "Starting took too long and was stopped. You can try again.";
        if ("STOP_FAILED".equals(reason)) return "The owned process did not stop cleanly. Review its status before trying again.";
        if ("PROFILE_CHANGED".equals(reason) || "INVALID_PROFILE".equals(reason)) return "The account changed. Return to the account screen.";
        if ("NONE".equals(reason)) return "Only this account's owned local process can be controlled here.";
        return "The requested local operation needs attention. Refresh for current status; no automatic retry is sent.";
    }
    private void controls() {
        if (refresh == null) return;
        refresh.setEnabled(!busy);
        boolean retryCheck = recoveryRetry();
        boolean reviewInstall = !retryCheck && ("NOT_INSTALLED".equals(runtimeState) || "RECOVERY_REQUIRED".equals(runtimeState));
        boolean runtimeActive = "INSTALLING".equals(runtimeState) || "STARTING".equals(runtimeState);
        primary.setEnabled(!busy && !runtimeActive && localPort > 0 && !ownedRunning && !"FOREIGN_LISTENER".equals(runtimeState)
                && (retryCheck ? hasClientKey && RUNTIME_REQUESTS_READY : reviewInstall || RUNTIME_REQUESTS_READY));
        stop.setEnabled(RUNTIME_REQUESTS_READY && !busy && (ownedRunning || "STARTING".equals(runtimeState)));
        verify.setEnabled(!busy && ownedRunning && hasClientKey && !rejected);
        retry.setVisibility(rejected ? View.VISIBLE : View.GONE);
        retry.setEnabled(!busy && ownedRunning && hasClientKey);
        copyAddress.setEnabled(!busy && localPort > 0);
        copyKey.setEnabled(!busy && hasClientKey);
        cancel.setVisibility(busy || "INSTALLING".equals(runtimeState) ? View.VISIBLE : View.GONE);
        cancel.setEnabled(busy || "INSTALLING".equals(runtimeState));
        progress.setVisibility(busy || "INSTALLING".equals(runtimeState) || "STARTING".equals(runtimeState) ? View.VISIBLE : View.GONE);
    }
    private void locked() {
        hasClientKey = false; ownedRunning = false; rejected = true;
        status.setText("Private setup is locked");
        detail.setText("The encrypted setup could not be read. Nothing was replaced or regenerated. Key recovery is not available in this candidate.");
        notice.setText("Return to the account screen or Refresh after resolving device storage access.");
        address.setText("Local address unavailable while setup is locked");
        keyState.setText("Client key: unavailable · nothing was regenerated");
        version.setText("Runtime version: not verified");
        localPort = 0; controls();
    }
    private void gone() {
        hasClientKey = false; ownedRunning = false; localPort = 0;
        status.setText("Account changed or removed");
        detail.setText("This screen will not reuse its old account identity. Go back and reopen the intended account.");
        notice.setText("No result from the previous account was applied.");
        address.setText("Reopen an account to load its local address");
        keyState.setText("Client key: unavailable for the previous identity");
        version.setText("Runtime version: not verified");
        controls();
    }

    /** Only a failed identity check or rejected key; install/integrity reasons still go to install review. */
    private static boolean recoverableReason(String reason) {
        return "IDENTITY_UNVERIFIED".equals(reason) || "AUTH_REJECTED".equals(reason);
    }
    private boolean recoveryRetry() {
        return "RECOVERY_REQUIRED".equals(runtimeState) && recoverableReason(runtimeReasonCode);
    }
    private void confirmRecoveryRetry() {
        new AlertDialog.Builder(this).setTitle("Retry the connection check?")
                .setMessage("This clears the paused state for this account, starts its owned core in the foreground and sends one check with the saved key.\n\nA wrong key counts toward the core's temporary lockout. No key is replaced, and nothing retries automatically.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Retry once", (d, w) -> retryRecovery()).show();
    }
    /**
     * The core is already stopped in these states, so a plain verify would send nothing. Clear the
     * durable pause with consent, then request one foreground start; its startup verify is the one check.
     */
    private void retryRecovery() {
        execute("Clearing the pause and requesting one connection check…", (epoch, token) -> {
            Profile p = account();
            if (p == null) { post(epoch, this::gone); return; }
            CpaStore.Record r = CpaStore.peek(getApplicationContext(), p);
            if (r == null || !current(p, r)) { post(epoch, this::gone); return; }
            if (token.cancelled()) return;
            final CpaRuntime.Snapshot now = CpaRuntime.status(getApplicationContext(), p, r.generation);
            if (!"RECOVERY_REQUIRED".equals(now.state.name()) || !recoverableReason(now.reason)) {
                post(epoch, () -> { render(now); notice.setText("Status changed before the retry. Nothing was sent."); });
                return;
            }
            int port = CpaRuntime.port(p);
            CpaClient client = new CpaClient(port, r.generation, r.serverId, r.managementKey,
                    CpaStore.control(getApplicationContext(), p, r, port));
            try { CpaStore.clearRejection(getApplicationContext(), r); }
            catch (CpaStore.Failure unavailable) {
                post(epoch, () -> notice.setText("The paused state could not be cleared safely. Nothing was sent."));
                return;
            }
            if (!client.explicitRetry()) {
                post(epoch, () -> notice.setText("The retry could not be admitted. No check was sent and no key was replaced."));
                return;
            }
            if (!current(p, r) || token.cancelled()) return;
            CpaService.requestStart(getApplicationContext(), p);
            if (current(p, r)) post(epoch, () -> notice.setText("Foreground start requested with one connection check. Not confirmed yet; tap Refresh for actual status."));
        });
    }
    private void confirmInstall() {
        new AlertDialog.Builder(this).setTitle("Install the pinned local core?")
                .setMessage("CLIProxyAPI 8.1.18 · Linux arm64 · no-plugin\n\nDownload 25,947,315 bytes on demand. Executable storage 76,939,426 bytes per account plus staging.\n\nSHA-256:\nc06ba774ed0e59e41b316d2f8fa5e86d9c704c92717576685c20eb07e0683db5\n\nOnly this account's private configuration is affected. Same-version installation verifies integrity without updating; other or interrupted state requires recovery, never silent overwrite. No automatic start.\n\nInstallation is not yet device-verified.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Continue", (d, w) -> installRequested()).show();
    }
    private void installRequested() {
        if (!RUNTIME_REQUESTS_READY) {
            notice.setText("Foreground installation is wired but unavailable until service-side account-generation safety is confirmed. No download, key provisioning or installation was performed.");
            return;
        }
        execute("Requesting the confirmed foreground installation…", (epoch, token) -> {
            Profile p = account();
            if (p == null) { post(epoch, this::gone); return; }
            CpaStore.Record r = CpaStore.peek(getApplicationContext(), p);
            if (!current(p, r) || token.cancelled()) { post(epoch, this::gone); return; }
            CpaService.requestInstall(getApplicationContext(), p);
            if (current(p, r)) post(epoch, () -> notice.setText("Foreground installation requested, not yet completed. Tap Refresh for actual local progress. No automatic start will be requested."));
        });
    }
    private void requestRuntime(boolean stopping) {
        if (!RUNTIME_REQUESTS_READY) {
            notice.setText("Runtime controls are unavailable until service-side account-generation binding is confirmed. No process request was sent.");
            return;
        }
        execute(stopping ? "Requesting an exact owned stop…" : "Requesting foreground startup…", (epoch, token) -> {
            Profile p = account();
            if (p == null) { post(epoch, this::gone); return; }
            if (stopping) {
                String owned = CpaRuntime.ownedGeneration(p);
                if (owned == null || (generation != null && !generation.equals(owned))) { post(epoch, this::gone); return; }
                CpaService.requestStop(getApplicationContext(), p); // Exact cached owner can stop even with lost custody.
                if (account() != null) post(epoch, () -> notice.setText("Exact owned stop requested. Tap Refresh for actual status; no key was read or replaced."));
                return;
            }
            CpaStore.Record r = CpaStore.peek(getApplicationContext(), p);
            if (r == null || !current(p, r)) { post(epoch, () -> notice.setText("Explicit installation is required before runtime control.")); return; }
            CpaService.requestStart(getApplicationContext(), p);
            if (current(p, r)) post(epoch, () -> notice.setText("Foreground start requested, not yet confirmed running. Tap Refresh for actual status."));
        });
    }
    private void cancelOperation() {
        CpaClient.Cancel token = requestCancel;
        if (token != null) token.cancel();
        viewEpoch.incrementAndGet(); busy = false; controls();
        notice.setText("View work cancelled. Any service-owned operation must report its actual saved state on Refresh.");
        try {
            worker.execute(() -> {
                try {
                    Profile p = account();
                    if (p == null) return;
                    CpaStore.Record record = CpaStore.peek(getApplicationContext(), p);
                    if (record != null && current(p, record)) CpaRuntime.cancel(getApplicationContext(), p, record.generation);
                } catch (CpaStore.Failure lockedState) {
                    Profile p = account();
                    String owned = p == null ? null : CpaRuntime.ownedGeneration(p);
                    if (owned != null && owned.equals(generation)) CpaRuntime.cancel(getApplicationContext(), p, owned);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException full) {
            notice.setText("Cancellation is pending while the current operation unwinds. Refresh afterward.");
        }
    }
    private void verifyConnection(boolean explicitRetry) {
        execute("Verifying only the owned local management connection…", (epoch, token) -> {
            Profile p = account();
            if (p == null) { post(epoch, this::gone); return; }
            CpaStore.Record r = CpaStore.peek(getApplicationContext(), p);
            if (r == null || !current(p, r)) return;
            CpaRuntime.Snapshot snapshot = CpaRuntime.status(getApplicationContext(), p, r.generation);
            if (!"RUNNING".equals(snapshot.state.name())) { post(epoch, () -> notice.setText("Start and verify the owned runtime first. No request was sent.")); return; }
            CpaClient client = new CpaClient(snapshot.port, r.generation, r.serverId, r.managementKey,
                    CpaStore.control(getApplicationContext(), p, r, snapshot.port));
            if (explicitRetry) {
                CpaStore.clearRejection(getApplicationContext(), r);
                if (!client.explicitRetry()) { post(epoch, () -> notice.setText("The saved-key retry could not be admitted. No key was replaced.")); return; }
            }
            CpaClient.Reply reply = client.verify(token);
            if (reply.ok()) reply = client.readClientKeys(token);
            boolean keyListed = reply.ok() && reply.keys.contains(r.clientKey);
            boolean blocked = CpaStore.rejected(getApplicationContext(), r);
            final CpaClient.Reply observed = reply;
            if (!current(p, r) || token.cancelled()) return;
            post(epoch, () -> {
                rejected = blocked;
                if (observed.ok() && observed.metadata != null) {
                    String v = observed.metadata.version;
                    version.setText("Runtime version: " + (v != null && v.matches("[A-Za-z0-9._+\\-]{1,64}") ? v : "not supplied") + " · identity matched");
                    notice.setText(keyListed ? "Local management identity verified; the saved client key is listed. No inference was sent." : "Identity verified, but the saved client key is not listed. Key editing is not available; no write was sent.");
                } else notice.setText(clientReason(observed.reason));
            });
        });
    }
    private static String clientReason(CpaClient.Reason reason) {
        if (reason == CpaClient.Reason.REJECTED || reason == CpaClient.Reason.EMPTY_KEY) return "Management access is unavailable. Automatic requests remain paused; no key was changed.";
        if (reason == CpaClient.Reason.WRONG_IDENTITY || reason == CpaClient.Reason.STALE) return "The account or core identity changed. This response was not applied.";
        if (reason == CpaClient.Reason.CANCELLED) return "Verification cancelled. No inference or configuration write was sent.";
        if (reason == CpaClient.Reason.TIMEOUT) return "Local verification timed out. Refresh local status before an explicit retry.";
        if (reason == CpaClient.Reason.REDIRECT) return "The local endpoint redirected. Credentials were not forwarded.";
        return "Local verification did not complete safely. No raw server response or automatic retry is shown.";
    }
    private void confirmCopyKey() {
        new AlertDialog.Builder(this).setTitle("Copy this account's client key?")
                .setMessage("This is a sensitive client key, not the management key. Copy only into a trusted client. The screen never reveals its value.")
                .setNegativeButton("Cancel", null).setPositiveButton("Copy key", (d, w) -> execute("Reading the selected key privately…", (epoch, token) -> {
                    Profile p = account();
                    if (p == null) { post(epoch, this::gone); return; }
                    CpaStore.Record r = CpaStore.peek(getApplicationContext(), p);
                    if (r == null || !current(p, r) || token.cancelled()) return;
                    final String selectedKey = r.clientKey;
                    post(epoch, () -> copy("CPA client key · account " + n, selectedKey, true));
                })).show();
    }
    private void copy(String label, String value, boolean sensitive) {
        ClipboardManager manager = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (manager == null) { notice.setText("Clipboard is unavailable."); return; }
        ClipData clip = ClipData.newPlainText(label, value);
        final String tag = UUID.randomUUID().toString();
        PersistableBundle extras = new PersistableBundle();
        extras.putBoolean("android.content.extra.IS_SENSITIVE", sensitive);
        extras.putString("dev.mobilecodex.cpa.clip", tag);
        clip.getDescription().setExtras(extras);
        manager.setPrimaryClip(clip);
        notice.setText(sensitive ? "Client key copied as sensitive data. It stays masked here." : "Local API address copied.");
        if (sensitive) {
            main.postDelayed(() -> {
                try {
                    ClipData present = manager.getPrimaryClip();
                    if (present == null || present.getDescription().getExtras() == null
                            || !tag.equals(present.getDescription().getExtras().getString("dev.mobilecodex.cpa.clip"))
                            || present.getItemCount() != 1 || !value.contentEquals(present.getItemAt(0).getText())) return;
                    if (Build.VERSION.SDK_INT >= 28) manager.clearPrimaryClip();
                    else manager.setPrimaryClip(ClipData.newPlainText("", ""));
                } catch (RuntimeException ignored) { /* Never replace a newer or inaccessible clipboard. */ }
            }, 45000);
        }
    }
}
