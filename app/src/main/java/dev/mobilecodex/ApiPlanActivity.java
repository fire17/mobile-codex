package dev.mobilecodex;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

/**
 * APIPlan for the account it was opened for: the local server (start / stop / address / key), the accounts that
 * have APIPlan, its health (`apiplan doctor`), and every apiplan command (shortcuts + free text), output inline.
 * Same dark cards as the rest of the app. Everything runs as that account's own Linux user.
 */
public class ApiPlanActivity extends Activity {
    private static final String EXTRA_N = "n";

    static void show(Context c, int n) {
        if (n <= 0) { Ui.toast(c, "Open an account first"); return; }
        c.startActivity(new Intent(c, ApiPlanActivity.class).putExtra(EXTRA_N, n));
    }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private int n;
    private TextView serverState, serverUrl, serverHint;
    private Button startStop;
    private LinearLayout accountsBox, doctorBox;
    private TextView output, outputTitle;
    private EditText cmd;
    private boolean busy;

    private int dp(float v) { return Ui.dp(this, v); }

    private Profile profile() { return Profile.find(this, n); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(Ui.BG);
        getWindow().setNavigationBarColor(Ui.BG);
        n = getIntent().getIntExtra(EXTRA_N, 0);
        if (n <= 0 || profile() == null) { Ui.toast(this, "Account is gone"); finish(); return; }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(4), dp(6), dp(10), dp(6));
        TextView back = Ui.text(this, "‹", 30, Ui.FG);
        back.setPadding(dp(12), 0, dp(10), dp(4));
        back.setOnClickListener(v -> finish());
        top.addView(back);
        TextView title = Ui.text(this, "APIPlan · codex" + n, 16, Ui.FG);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView refresh = Ui.chip(this, "Refresh");
        refresh.setOnClickListener(v -> refreshAll());
        top.addView(refresh);
        root.addView(top);

        ScrollView scroll = new ScrollView(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(14), dp(4), dp(14), dp(20));
        scroll.addView(col);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        col.addView(serverCard());
        col.addView(testCard());
        col.addView(accountsCard());
        col.addView(doctorCard());
        col.addView(overviewCard());
        col.addView(keysCard());
        col.addView(peopleCard());
        col.addView(commandsCard());
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (serverState != null) refreshAll();
    }

    // ------------------------------------------------------------ cards

    private LinearLayout card(String title, View action) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.round(Ui.CARD, dp(18)));
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = Ui.text(this, title, 16, Ui.FG);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        head.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (action != null) head.addView(action);
        card.addView(head);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        card.setLayoutParams(lp);
        return card;
    }

    private LinearLayout serverCard() {
        startStop = Ui.pill(this, "Start", android.graphics.Color.WHITE, android.graphics.Color.BLACK);
        startStop.setTextSize(13);
        startStop.setPadding(dp(14), dp(6), dp(14), dp(6));
        startStop.setOnClickListener(v -> toggleServer());
        LinearLayout card = card("Server", startStop);
        serverState = Ui.text(this, "…", 14, Ui.DIM);
        serverState.setPadding(0, dp(8), 0, 0);
        card.addView(serverState);
        serverUrl = Ui.text(this, "", 13, Ui.FG);
        serverUrl.setTypeface(Typeface.MONOSPACE);
        serverUrl.setPadding(0, dp(6), 0, 0);
        serverUrl.setTextIsSelectable(true);
        card.addView(serverUrl);

        LinearLayout chips = new LinearLayout(this);
        chips.setPadding(0, dp(10), 0, 0);
        TextView copyUrl = Ui.chip(this, "Copy address");
        copyUrl.setOnClickListener(v -> copy("APIPlan address", ApiPlan.url(profile()) + "/v1"));
        chips.addView(copyUrl);
        TextView copyKey = Ui.chip(this, "Copy key");
        copyKey.setOnClickListener(v -> {
            String k = ApiPlan.key(this, profile());
            if (k.isEmpty()) Ui.toast(this, "Start the server once to create its key");
            else copy("APIPlan key", k);
        });
        LinearLayout.LayoutParams kl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        kl.leftMargin = dp(8);
        chips.addView(copyKey, kl);
        TextView logBtn = Ui.chip(this, "Server log");
        logBtn.setOnClickListener(v -> showOutput("Server log", ApiPlan.log(profile()).isEmpty() ? "(no output yet)" : Linux.stripAnsi(ApiPlan.log(profile()))));
        LinearLayout.LayoutParams ll = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ll.leftMargin = dp(8);
        chips.addView(logBtn, ll);
        card.addView(chips);

        serverHint = Ui.text(this, "OpenAI and Anthropic compatible: base URL above, key as the API key. "
                + "Only this phone can reach it, and only with this account's key.", 12, Ui.DIM);
        serverHint.setPadding(0, dp(10), 0, 0);
        card.addView(serverHint);
        return card;
    }

    // ------------------------------------------------------------ test + dashboard

    private EditText testModel, testPrompt;
    private TextView testOut;

    private LinearLayout testCard() {
        TextView dash = Ui.chip(this, "Open dashboard");
        dash.setOnClickListener(v -> {
            Profile p = profile();
            if (p == null) return;
            if (ApiPlan.key(this, p).isEmpty()) { Ui.toast(this, "Start the server once first"); return; }
            BrowserActivity.openUrl(this, ApiPlan.dashboardUrl(this, p), p.n, null);
        });
        LinearLayout card = card("Test the server", dash);
        TextView note = Ui.text(this, "Sends one real request through this account's server (uses your ChatGPT plan). "
                + "Leave the key empty to use this account's own key.", 12, Ui.DIM);
        note.setPadding(0, dp(6), 0, 0);
        card.addView(note);
        testModel = field("model", "gpt");
        card.addView(testModel);
        EditText testKey = field("key (optional)", "");
        card.addView(testKey);
        testPrompt = field("prompt", "Say hi in five words");
        testPrompt.setSingleLine(false);
        testPrompt.setMinLines(2);
        card.addView(testPrompt);
        Button send = Ui.pill(this, "Send", android.graphics.Color.WHITE, android.graphics.Color.BLACK);
        send.setTextSize(13);
        send.setPadding(dp(14), dp(6), dp(14), dp(6));
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sl.topMargin = dp(10);
        card.addView(send, sl);
        testOut = Ui.text(this, "", 13, Ui.FG);
        testOut.setTextIsSelectable(true);
        testOut.setPadding(dp(10), dp(8), dp(10), dp(8));
        testOut.setBackground(Ui.round(Ui.BG, dp(10)));
        testOut.setVisibility(View.GONE);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tl.topMargin = dp(10);
        card.addView(testOut, tl);
        send.setOnClickListener(v -> {
            Profile p = profile();
            if (p == null) return;
            String model = testModel.getText().toString().trim();
            String prompt = testPrompt.getText().toString().trim();
            if (model.isEmpty() || prompt.isEmpty()) { Ui.toast(this, "Model and prompt, please"); return; }
            String k = testKey.getText().toString().trim();
            String useKey = k.isEmpty() ? ApiPlan.key(this, p) : k;
            send.setEnabled(false);
            testOut.setVisibility(View.VISIBLE);
            testOut.setText("Sending to " + ApiPlan.url(p) + " · " + model + " …");
            new Thread(() -> {
                String r = ApiPlan.test(p, useKey, model, prompt);
                ui.post(() -> { send.setEnabled(true); if (!isFinishing()) testOut.setText(r); });
            }, "apiplan-test").start();
        });
        return card;
    }

    private EditText field(String hint, String value) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value);
        e.setHintTextColor(Ui.DIM);
        e.setTextColor(Ui.FG);
        e.setTextSize(14);
        e.setSingleLine(true);
        e.setBackground(Ui.round(Ui.CHIP, dp(12)));
        e.setPadding(dp(12), dp(8), dp(12), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        e.setLayoutParams(lp);
        return e;
    }

    // ------------------------------------------------------------ overview (read-only views, APIPlan owner GREEN/YELLOW)

    private LinearLayout overviewCard() {
        LinearLayout card = card("Overview", null);
        TextView note = Ui.text(this, "Pools, policy, fallback, isolation and usage. All read-only: nothing here changes "
                + "APIPlan or spends anything.", 12, Ui.DIM);
        note.setPadding(0, dp(6), 0, 0);
        card.addView(note);
        card.addView(chipRow(new String[][]{{"Pool", "pool"}, {"Policy", "policy show"}, {"Policy check", "policy check"},
                {"Fallback", "fallback show"}, {"Pending", "fallback pending"}}, false));
        card.addView(chipRow(new String[][]{{"Isolation audit", "subpools audit --since 7d"}, {"Blast radius…", "subpools blast %person"},
                {"View links", "view list"}, {"Minters", "minters list"}}, false));
        card.addView(chipRow(new String[][]{{"Usage by person", "usage --by-person --since 7d"}, {"Usage by key", "keys usage --since 7d --by key"},
                {"Usage by model", "keys usage --since 7d --by model"}, {"Usage by day", "keys usage --since 7d --by day"}}, false));
        card.addView(chipRow(new String[][]{{"Promos", "roster promos"}, {"Roster", "roster omp"}, {"Live models", "live-models"},
                {"Version", "--version"}}, false));
        TextView net = Ui.text(this, "These two ask ChatGPT once (read-only, free):", 12, Ui.DIM);
        net.setPadding(0, dp(10), 0, 0);
        card.addView(net);
        card.addView(chipRow(new String[][]{{"Voices", "voices"}, {"Plan limits", "usage --account --provider openai"}}, false));
        TextView chg = Ui.text(this, "Changes (amber, each asks first). A view link is shown once: copy it then.", 12, Ui.DIM);
        chg.setPadding(0, dp(12), 0, 0);
        card.addView(chg);
        card.addView(chipRow(new String[][]{{"View link for…", "view mint %person --ttl 30d --print"},
                {"Owner view link", "view mint --owner --label %label --ttl 30d --print"},
                {"Revoke view link", "view revoke %id"}, {"Revoke minter", "minters revoke %id"}}, true));
        card.addView(chipRow(new String[][]{{"Fallback mode", "fallback mode %mode"}, {"Fallback model", "fallback model %model"},
                {"Approve fallback", "fallback approve %person"}, {"Revoke fallback", "fallback revoke %person"},
                {"Exempt", "fallback exempt %id"}}, true));
        card.addView(chipRow(new String[][]{{"Voice check (1 real call)", "live-check"}}, true));
        return card;
    }

    // ------------------------------------------------------------ keys + people (writes only after a confirm)

    private LinearLayout keysCard() {
        LinearLayout card = card("Keys", null);
        TextView note = Ui.text(this, "Sub-keys for apps and devices. A new key is shown once: copy it then. "
                + "This account's own server key keeps working.", 12, Ui.DIM);
        note.setPadding(0, dp(6), 0, 0);
        card.addView(note);
        card.addView(chipRow(new String[][]{{"List", "keys list"}, {"Usage", "keys usage"}}, false));
        card.addView(chipRow(new String[][]{{"+ New key", "keys new %label"}, {"Revoke", "keys revoke %id"},
                {"Freeze", "keys freeze %id"}, {"Unfreeze", "keys unfreeze %id"}, {"Rename", "keys label %id %label"}}, true));
        return card;
    }

    private TextView peopleState, createPolicy;
    private HorizontalScrollView peopleWrites;
    private boolean peopleReady;

    private LinearLayout peopleCard() {
        LinearLayout card = card("People", null);
        TextView note = Ui.text(this, "Who uses this server, what they may see, and their sub-keys.", 12, Ui.DIM);
        note.setPadding(0, dp(6), 0, 0);
        card.addView(note);
        peopleState = Ui.text(this, "…", 12, Ui.DIM);
        peopleState.setPadding(0, dp(6), 0, 0);
        card.addView(peopleState);
        createPolicy = Ui.chip(this, "Create policy");
        createPolicy.setTextColor(Ui.AMBER);
        createPolicy.setVisibility(View.GONE);
        createPolicy.setOnClickListener(v -> confirmCreatePolicy());
        LinearLayout.LayoutParams cpl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cpl.topMargin = dp(8);
        card.addView(createPolicy, cpl);
        card.addView(chipRow(new String[][]{{"List", "people list"}, {"Unmapped", "people list --unmapped"},
                {"Sub-keys of…", "people children %person --json"}}, false));
        peopleWrites = chipRow(new String[][]{{"Exposure", "people exposure %person %level"}, {"Pin pool", "people pin %person %provider %subpool"},
                {"Sub-keys on", "people children %person --enable"}, {"Sub-keys off", "people children %person --disable"}}, true);
        card.addView(peopleWrites);
        // agent-key only prints the person's agent key id: a read, no confirm
        card.addView(chipRow(new String[][]{{"Agent key of…", "people agent-key %person"}}, false));
        return card;
    }

    /** People edits need a policy.json with that person in it; on a fresh phone there is none (zero-config). */
    private void renderPeople(String json) {
        int count = -1;
        try { count = new JSONObject(json.substring(json.indexOf('{'))).getJSONArray("people").length(); } catch (Exception ignored) { }
        peopleReady = count > 0;
        if (count > 0) {
            peopleState.setText(count + " people in this account's policy");
            peopleState.setTextColor(Ui.GREEN);
        } else {
            peopleState.setText(count == 0
                    ? "No people policy yet: every key is its own person, so there is nobody to edit. "
                      + "Create policy adds a minimal one (just you, nothing enforced); then these edits work."
                    : "Could not read people (is APIPlan installed?)");
            peopleState.setTextColor(Ui.AMBER);
        }
        createPolicy.setVisibility(count == 0 ? View.VISIBLE : View.GONE);
        peopleWrites.setAlpha(peopleReady ? 1f : 0.4f);
    }

    private void confirmCreatePolicy() {
        Profile p = profile();
        if (p == null || busy) return;
        new android.app.AlertDialog.Builder(this)
                .setTitle("Create policy?")
                .setMessage("Writes a minimal people policy for " + p.user() + ": one person (you, as the owner of "
                        + "this account's server key), mode off, so nothing is enforced and nothing changes for "
                        + "requests. Only if there is no policy yet; an existing one is never touched.")
                .setPositiveButton("Create", (d, w) -> {
                    busy = true;
                    showOutput("Create policy", "…");
                    new Thread(() -> {
                        String out = ApiPlan.createPolicy(this, p);
                        ui.post(() -> {
                            busy = false;
                            if (isFinishing()) return;
                            // "fences missing" is expected on a phone (no owner/work fence file): it is info, not a fault
                            showOutput("Create policy", (out.isEmpty() ? "(no output)" : out)
                                    + (out.contains("fences") ? "\n\n(fences missing is expected on a phone: info only)" : ""));
                            refreshAll();
                        });
                    }, "apiplan-create-policy").start();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** A scrollable row of chips. Placeholders (%id, %label, …) are asked for first; write=true asks to confirm. */
    private HorizontalScrollView chipRow(String[][] items, boolean write) {
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        row.setPadding(0, dp(10), 0, 0);
        for (int i = 0; i < items.length; i++) {
            String label = items[i][0], tmpl = items[i][1];
            TextView c = Ui.chip(this, label);
            if (write) c.setTextColor(Ui.AMBER);
            c.setOnClickListener(v -> fill(label, tmpl, write));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.leftMargin = dp(8);
            row.addView(c, lp);
        }
        hs.addView(row);
        return hs;
    }

    private void fill(String title, String tmpl, boolean write) {
        if (write && tmpl.startsWith("people ") && !peopleReady) {
            Ui.toast(this, "No people policy yet on this account: nothing to edit");
            return;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("%([a-z]+)").matcher(tmpl);
        java.util.List<String> names = new java.util.ArrayList<>();
        while (m.find()) names.add(m.group(1));
        if (names.isEmpty()) { submit(title, tmpl, write); return; }
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(8), dp(20), 0);
        java.util.List<EditText> inputs = new java.util.ArrayList<>();
        for (String nm : names) {
            EditText e = field(hint(nm), "");
            form.addView(e);
            inputs.add(e);
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle(title)
                .setView(form)
                .setPositiveButton("Next", (d, w) -> {
                    String a = tmpl;
                    for (int i = 0; i < names.size(); i++) a = a.replace("%" + names.get(i), inputs.get(i).getText().toString().trim());
                    submit(title, a, write);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static String hint(String nm) {
        switch (nm) {
            case "id": return "key id (from List)";
            case "label": return "label, e.g. laptop";
            case "person": return "person id (from People › List)";
            case "level": return "none, view or alerts";
            case "provider": return "openai or anthropic";
            case "subpool": return "subpool name";
            case "mode": return "off, approval, remember or auto";
            case "model": return "model id, e.g. gpt-5.5";
            default: return nm;
        }
    }

    private void submit(String title, String args, boolean write) {
        if (!write) { runCmd(args); return; }
        String ok = ApiPlan.allowedWrite(args);
        if (ok == null) { Ui.toast(this, "Use plain names: letters, digits, . _ -"); return; }
        new android.app.AlertDialog.Builder(this)
                .setTitle(title + "?")
                .setMessage("apiplan " + ok + "\n\nThis changes " + profile().user() + "'s APIPlan.")
                .setPositiveButton("Do it", (d, w) -> runWrite(ok))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void runWrite(String ok) {
        Profile p = profile();
        if (p == null || busy) return;
        busy = true;
        showOutput("apiplan " + ok, "…");
        new Thread(() -> {
            String out = ApiPlan.run(this, p, ok, 60);
            ui.post(() -> {
                busy = false;
                if (isFinishing()) return;
                // a new key is printed once: show it selectable here and nowhere else (never logged)
                showOutput("apiplan " + ok, out.isEmpty() ? "(no output)" : out);
            });
        }, "apiplan-write").start();
    }

    private LinearLayout accountsCard() {
        LinearLayout card = card("Accounts", null);
        accountsBox = new LinearLayout(this);
        accountsBox.setOrientation(LinearLayout.VERTICAL);
        accountsBox.setPadding(0, dp(6), 0, 0);
        card.addView(accountsBox);
        return card;
    }

    private long refreshedAt;

    private LinearLayout doctorCard() {
        LinearLayout acts = new LinearLayout(this);
        TextView ref = Ui.chip(this, "Refresh models");
        ref.setOnClickListener(v -> {
            long left = 60000 - (System.currentTimeMillis() - refreshedAt);
            if (left > 0) { Ui.toast(this, "Just refreshed, try again in " + (left / 1000 + 1) + " s"); return; }
            refreshedAt = System.currentTimeMillis();
            runCmd(ApiPlan.REFRESH_OPENAI);
        });
        acts.addView(ref);
        TextView full = Ui.chip(this, "Details");
        full.setOnClickListener(v -> runCmd("doctor"));
        LinearLayout.LayoutParams fl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fl.leftMargin = dp(8);
        acts.addView(full, fl);
        LinearLayout card = card("Health", acts);
        doctorBox = new LinearLayout(this);
        doctorBox.setOrientation(LinearLayout.VERTICAL);
        doctorBox.setPadding(0, dp(6), 0, 0);
        card.addView(doctorBox);
        return card;
    }

    private LinearLayout commandsCard() {
        LinearLayout card = card("Commands", null);
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this);
        chips.setPadding(0, dp(10), 0, 0);
        String[][] quick = {
                {"Status", "status"}, {"Models", "models"}, {"Commands", "commands"},
                {"Usage", "usage --provider openai --json"}, {"Keys", "keys list"}, {"Doctor", "doctor"},
                {"Sync preview", "sync --dry-run"}, {"Sync", "sync"}, {"Path", "path"}, {"Help", "help"},
        };
        for (int i = 0; i < quick.length; i++) {
            String label = quick[i][0], args = quick[i][1];
            TextView c = Ui.chip(this, label);
            // sync rewrites the command shims: amber, and it asks first
            boolean write = args.equals("sync");
            if (write) c.setTextColor(Ui.AMBER);
            c.setOnClickListener(v -> { if (write) submit(label, args, true); else runCmd(args); });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.leftMargin = dp(8);
            chips.addView(c, lp);
        }
        hs.addView(chips);
        card.addView(hs);

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(12), 0, 0);
        TextView prompt = Ui.text(this, "apiplan", 14, Ui.DIM);
        prompt.setTypeface(Typeface.MONOSPACE);
        prompt.setPadding(0, 0, dp(8), 0);
        row.addView(prompt);
        cmd = new EditText(this);
        cmd.setHint("models openai");
        cmd.setHintTextColor(Ui.DIM);
        cmd.setTextColor(Ui.FG);
        cmd.setTextSize(14);
        cmd.setTypeface(Typeface.MONOSPACE);
        cmd.setSingleLine(true);
        cmd.setImeOptions(EditorInfo.IME_ACTION_GO);
        cmd.setBackground(Ui.round(Ui.CHIP, dp(12)));
        cmd.setPadding(dp(12), dp(8), dp(12), dp(8));
        cmd.setOnEditorActionListener((v, id, e) -> { runTyped(); return true; });
        row.addView(cmd, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button go = Ui.pill(this, "Run", Ui.CHIP, Ui.FG);
        go.setTextSize(13);
        go.setPadding(dp(14), dp(6), dp(14), dp(6));
        go.setOnClickListener(v -> runTyped());
        LinearLayout.LayoutParams gl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gl.leftMargin = dp(8);
        row.addView(go, gl);
        card.addView(row);

        outputTitle = Ui.text(this, "", 12, Ui.DIM);
        outputTitle.setPadding(0, dp(12), 0, 0);
        outputTitle.setVisibility(View.GONE);
        card.addView(outputTitle);
        HorizontalScrollView os = new HorizontalScrollView(this);
        output = Ui.text(this, "", 12, Ui.FG);
        output.setTypeface(Typeface.MONOSPACE);
        output.setTextIsSelectable(true);
        output.setPadding(dp(10), dp(8), dp(10), dp(8));
        output.setBackground(Ui.round(Ui.BG, dp(10)));
        output.setVisibility(View.GONE);
        os.addView(output);
        LinearLayout.LayoutParams ol = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ol.topMargin = dp(6);
        card.addView(os, ol);
        return card;
    }

    // ------------------------------------------------------------ actions

    private void refreshAll() {
        Profile p = profile();
        if (p == null) return;
        boolean inst = ApiPlan.installed(this, p);
        startStop.setEnabled(inst);
        serverUrl.setText(ApiPlan.url(p) + "/v1");
        if (!inst) {
            serverState.setText("○ APIPlan is not installed for " + p.user() + " yet (it installs on app start; needs internet once)");
            serverState.setTextColor(Ui.AMBER);
        }
        renderAccounts();
        new Thread(() -> {
            boolean up = inst && ApiPlan.up(p);
            boolean keyOk = up && ApiPlan.keyWorks(this, p);
            String doc = inst ? ApiPlan.run(this, p, "doctor --json", 40) : "";
            String ppl = inst ? ApiPlan.run(this, p, "people list --json", 30) : "";
            ui.post(() -> {
                if (isFinishing()) return;
                if (inst) renderServer(p, up, keyOk);
                renderDoctor(doc, inst);
                renderPeople(ppl);
            });
        }, "apiplan-refresh").start();
    }

    private void renderServer(Profile p, boolean up, boolean keyOk) {
        boolean mine = ApiPlan.owned(p);
        if (up && keyOk) {
            serverState.setText("● Running on port " + ApiPlan.port(p) + " · key accepted");
            serverState.setTextColor(Ui.GREEN);
        } else if (up) {
            serverState.setText("◐ Running on port " + ApiPlan.port(p) + " · key not accepted (Server log)");
            serverState.setTextColor(Ui.AMBER);
        } else if (mine) {
            serverState.setText("◌ Starting…");
            serverState.setTextColor(Ui.AMBER);
        } else {
            serverState.setText("○ Stopped");
            serverState.setTextColor(Ui.DIM);
        }
        startStop.setText(up || mine ? "Stop" : "Start");
    }

    private void toggleServer() {
        Profile p = profile();
        if (p == null) return;
        if (ApiPlan.owned(p)) {
            ApiPlan.stop(p);
            Ui.toast(this, "Server stopped");
            ui.postDelayed(this::refreshAll, 600);
            return;
        }
        String err = ApiPlan.start(this, p);
        if (err != null) { Ui.toast(this, err); return; }
        serverState.setText("◌ Starting…");
        serverState.setTextColor(Ui.AMBER);
        startStop.setText("Stop");
        // the first start compiles APIPlan's TypeScript: give it a few seconds, then check again
        for (int s : new int[]{2500, 6000, 12000, 20000}) ui.postDelayed(this::refreshAll, s);
    }

    private void renderAccounts() {
        accountsBox.removeAllViews();
        List<Profile> ps = Profile.load(this);
        for (Profile q : ps) {
            boolean inst = ApiPlan.installed(this, q);
            boolean run = ApiPlan.owned(q);
            String state = !inst ? "not installed yet" : run ? "server on :" + ApiPlan.port(q) : "installed";
            int color = !inst ? Ui.AMBER : run ? Ui.GREEN : Ui.DIM;
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(6), 0, dp(6));
            TextView dot = Ui.text(this, !inst ? "○" : run ? "●" : "✓", 14, color);
            dot.setPadding(0, 0, dp(10), 0);
            row.addView(dot);
            TextView name = Ui.text(this, q.displayLabel() + "  ·  " + q.user(), 14, q.n == n ? Ui.FG : Ui.DIM);
            name.setTypeface(q.n == n ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            row.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(Ui.text(this, state, 12, color));
            if (q.n != n) row.setOnClickListener(v -> { show(this, q.n); finish(); });
            accountsBox.addView(row);
        }
        TextView note = Ui.text(this, "Each account has its own APIPlan, its own login and its own server.", 12, Ui.DIM);
        note.setPadding(0, dp(6), 0, 0);
        accountsBox.addView(note);
    }

    /** `apiplan doctor --json` -> one row per check: providers first (= which logins APIPlan sees), then the rest. */
    private void renderDoctor(String json, boolean inst) {
        doctorBox.removeAllViews();
        if (!inst) { doctorBox.addView(Ui.text(this, "Available once APIPlan is installed.", 13, Ui.DIM)); return; }
        try {
            JSONObject o = new JSONObject(json.substring(json.indexOf('{')));
            JSONArray rows = o.getJSONArray("rows");
            for (int pass = 0; pass < 2; pass++) {
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject r = rows.getJSONObject(i);
                    String k = r.optString("key");
                    boolean prov = k.startsWith("provider ");
                    if ((pass == 0) != prov) continue;
                    if (!prov && !(k.equals("daemon") || k.equals("bin dir on PATH") || k.equals("catalog openai") || k.equals("runtime"))) continue;
                    doctorBox.addView(checkRow(prov ? k.substring(9) : k, r.optString("state"), r.optString("detail")));
                }
            }
            int probs = o.optInt("problems");
            TextView sum = Ui.text(this, probs == 0 ? "All clear · v" + o.optString("version") : probs + " thing(s) to look at · v" + o.optString("version"), 12, probs == 0 ? Ui.GREEN : Ui.AMBER);
            sum.setPadding(0, dp(8), 0, 0);
            doctorBox.addView(sum);
        } catch (Exception e) {
            TextView t = Ui.text(this, json.isEmpty() ? "No answer from apiplan doctor" : json, 12, Ui.DIM);
            t.setTypeface(Typeface.MONOSPACE);
            doctorBox.addView(t);
        }
    }

    private LinearLayout checkRow(String name, String state, String detail) {
        int color = "ok".equals(state) ? Ui.GREEN : "bad".equals(state) ? Ui.RED : "warn".equals(state) ? Ui.AMBER : Ui.DIM;
        String glyph = "ok".equals(state) ? "●" : "bad".equals(state) ? "✗" : "warn".equals(state) ? "◐" : "·";
        LinearLayout row = new LinearLayout(this);
        row.setPadding(0, dp(5), 0, dp(5));
        TextView g = Ui.text(this, glyph, 14, color);
        g.setPadding(0, 0, dp(10), 0);
        row.addView(g);
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        TextView t = Ui.text(this, name, 14, Ui.FG);
        c.addView(t);
        TextView d = Ui.text(this, detail, 12, Ui.DIM);
        c.addView(d);
        row.addView(c, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    private void runTyped() {
        String a = cmd.getText().toString().trim();
        if (a.startsWith("apiplan ")) a = a.substring(8).trim();
        if (a.isEmpty()) return;
        runCmd(a);
    }

    private void runCmd(String args) {
        Profile p = profile();
        if (p == null) return;
        if (!ApiPlan.installed(this, p)) { Ui.toast(this, "APIPlan is not installed for " + p.user() + " yet"); return; }
        if (busy) { Ui.toast(this, "Still running the last command"); return; }
        String ok = ApiPlan.allowed(args);
        if (ok == null) {
            showOutput("apiplan " + args, "Not available from the app. Read-only views run here: status, models, "
                    + "commands, doctor, pool, policy show|check, fallback show|pending, subpools audit|blast, "
                    + "view list, minters list, roster, live-models, voices, keys list|usage, people list, "
                    + "usage --by-person | --app | --provider openai | --account --provider openai, path, help. "
                    + "Changes: the amber chips (they ask first). The server: use Start above. "
                    + "Anything else (talk, hotswap, install, account, route…): the terminal.");
            return;
        }
        busy = true;
        showOutput("apiplan " + ok, "…");
        new Thread(() -> {
            String out = ApiPlan.run(this, p, ok, 90);
            ui.post(() -> {
                busy = false;
                if (!isFinishing()) {
                    showOutput("apiplan " + ok, out.isEmpty() ? "(no output)" : out);
                    if (ok.equals(ApiPlan.REFRESH_OPENAI)) refreshAll();
                }
            });
        }, "apiplan-cmd").start();
    }

    private void showOutput(String title, String text) {
        outputTitle.setText(title);
        outputTitle.setVisibility(View.VISIBLE);
        output.setText(text);
        output.setVisibility(View.VISIBLE);
    }

    private void copy(String label, String s) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) return;
        cm.setPrimaryClip(ClipData.newPlainText(label, s));
        Ui.toast(this, label + " copied");
    }
}
