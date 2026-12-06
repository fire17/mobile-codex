package dev.mobilecodex;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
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
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** One conversation on the long-lived app-server: streaming, expanded mode, model/effort chips, slash commands. */
public class ChatActivity extends Activity implements CodexService.Listener {
    static final String EXTRA_THREAD = "thread";

    /** name, description, available on mobile */
    static final String[][] SLASH = {
            {"new", "Start a new conversation", "y"},
            {"resume", "Resume a past conversation", "y"},
            {"model", "Choose the model (next turn)", "y"},
            {"effort", "Choose reasoning effort (next turn)", "y"},
            {"status", "Limits, model and thread info", "y"},
            {"compact", "Summarize the conversation to free context", "y"},
            {"review", "Review uncommitted changes (or: /review <instructions>)", "y"},
            {"diff", "Show git diff in the work dir", "y"},
            {"init", "Create an AGENTS.md for this project", "y"},
            {"mention", "Insert a file path (@file)", "y"},
            {"approvals", "Approval policy for next turns", "y"},
            {"rename", "Rename this conversation", "y"},
            {"fork", "Fork this conversation", "y"},
            {"archive", "Archive this conversation", "y"},
            {"stop", "Interrupt the running turn", "y"},
            {"expand", "Show/hide activity cards (tools, commands, files)", "y"},
            {"live", "Live stream status / turn it on or off", "y"},
            {"quit", "Close this conversation", "y"},
            {"exit", "Close this conversation", "y"},
            {"usage", "Show usage limits", "y"},
            {"pwd", "Show the working directory", "y"},
            {"permissions", "Not available on mobile", "n"},
            {"presets", "Not available on mobile", "n"},
            {"ide", "Not available on mobile", "n"},
            {"keymap", "Not available on mobile", "n"},
            {"vim", "Not available on mobile", "n"},
            {"experimental", "Not available on mobile", "n"},
            {"memories", "Not available on mobile", "n"},
            {"skills", "Not available on mobile", "n"},
            {"hooks", "Not available on mobile", "n"},
            {"worktree", "Not available on mobile", "n"},
            {"config", "Not available on mobile", "n"},
            {"plan", "Not available on mobile", "n"},
            {"voice", "Not available on mobile", "n"},
            {"goal", "Not available on mobile", "n"},
            {"agents", "Not available on mobile", "n"},
            {"copy", "Not available on mobile (long-press a message)", "n"},
            {"export", "Not available on mobile", "n"},
            {"cd", "Not available on mobile", "n"},
            {"theme", "Not available on mobile", "n"},
            {"statusline", "Not available on mobile", "n"},
            {"mcp", "Not available on mobile", "n"},
            {"apps", "Not available on mobile", "n"},
            {"plugins", "Not available on mobile", "n"},
            {"logout", "Not available on mobile", "n"},
            {"feedback", "Not available on mobile", "n"},
            {"clear", "Not available on mobile", "n"},
    };

    private final Handler ui = new Handler(Looper.getMainLooper());
    private String threadId;
    private LinearLayout messages, suggest;
    private ScrollView scroll;
    private EditText input;
    private Button send;
    private TextView titleView, modelChip, effortChip, expandBtn, statusLine, terminalBtn;
    private final Map<String, View> rendered = new HashMap<>();
    private int renderedCount;
    private boolean renderPending;

    private CodexService svc() { return CodexService.get(); }

    private CodexService.Conv conv() {
        CodexService s = svc();
        return s == null ? null : s.convs.get(threadId);
    }

    private int dp(float v) { return Ui.dp(this, v); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(Ui.BG);
        getWindow().setNavigationBarColor(Ui.BG);
        threadId = getIntent().getStringExtra(EXTRA_THREAD);
        buildUi();
        CodexService.listeners.add(this);
        CodexService.Conv c = conv();
        if (c != null) c.expanded = getSharedPreferences("mc", MODE_PRIVATE).getBoolean("act:" + threadId, true);
        renderAll();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        String t = intent.getStringExtra(EXTRA_THREAD);
        if (t != null && !t.equals(threadId)) {
            threadId = t;
            CodexService.Conv c = conv();
            if (c != null) c.expanded = getSharedPreferences("mc", MODE_PRIVATE).getBoolean("act:" + threadId, true);
            renderAll();
        }
    }

    @Override
    protected void onDestroy() {
        CodexService.listeners.remove(this);
        ui.removeCallbacks(ticker);
        super.onDestroy();
    }

    /** While a turn runs, card timers and spinners tick once a second. */
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            CodexService.Conv c = conv();
            if (c == null || !("running".equals(c.state) || "approval".equals(c.state))) { tickerOn = false; return; }
            for (CodexService.Item it : c.items) {
                if (it.done || Cards.isBubble(it.type)) continue;
                View v = rendered.get(it.id);
                if (v instanceof CardView) ((CardView) v).bind(it);
            }
            ui.postDelayed(this, 1000);
        }
    };
    private boolean tickerOn;

    @Override
    public void onChanged(String tid) {
        if (tid != null && !tid.equals(threadId)) return;
        if (renderPending) return;
        renderPending = true;
        ui.postDelayed(() -> { renderPending = false; renderIncremental(); }, 60); // coalesce streaming deltas
    }

    // ------------------------------------------------------------ layout

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(4), dp(6), dp(8), dp(2));
        TextView back = Ui.text(this, "‹", 30, Ui.FG);
        back.setPadding(dp(12), 0, dp(10), dp(4));
        back.setOnClickListener(v -> finish());
        top.addView(back);
        titleView = Ui.text(this, "", 16, Ui.FG);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleView.setOnLongClickListener(v -> {
            CodexService s = svc();
            // hidden debug screen: the live Codex TUI behind this conversation (Simple engine), else a shell
            if (s != null && s.tui(threadId)) startActivity(new Intent(this, TuiActivity.class).putExtra(TuiActivity.EXTRA_THREAD, threadId));
            else startActivity(new Intent(this, TerminalActivity.class));
            return true;
        });
        top.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        // Simple/Full: the real Codex TUI behind this conversation, one tap away
        terminalBtn = Ui.chip(this, "Terminal");
        terminalBtn.setContentDescription("Open the Codex terminal");
        terminalBtn.setVisibility(View.GONE);
        terminalBtn.setOnClickListener(v -> {
            CodexService s = svc();
            if (s != null && s.tui(threadId)) startActivity(new Intent(this, TuiActivity.class).putExtra(TuiActivity.EXTRA_THREAD, threadId));
        });
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = dp(6);
        top.addView(terminalBtn, tlp);
        // everything this account opened in the app (pages, files, links), one tap to reopen
        TextView historyBtn = Ui.text(this, "🕘", 20, Ui.FG);
        historyBtn.setContentDescription("Opened history");
        historyBtn.setPadding(dp(10), 0, dp(4), 0);
        historyBtn.setOnClickListener(v -> {
            CodexService.Conv cv = conv();
            Profile p = cv == null || cv.profileN == 0 ? Linux.current : Profile.find(this, cv.profileN);
            HistoryActivity.show(this, p == null ? 0 : p.n);
        });
        top.addView(historyBtn);
        expandBtn = Ui.text(this, "⊕", 24, Ui.FG);
        expandBtn.setPadding(dp(10), 0, dp(6), 0);
        expandBtn.setOnClickListener(v -> toggleExpanded());
        top.addView(expandBtn);
        root.addView(top);

        LinearLayout chips = new LinearLayout(this);
        chips.setPadding(dp(14), dp(2), dp(14), dp(6));
        modelChip = Ui.chip(this, "model");
        modelChip.setOnClickListener(v -> pickModel());
        chips.addView(modelChip);
        effortChip = Ui.chip(this, "effort");
        effortChip.setOnClickListener(v -> pickEffort());
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        elp.leftMargin = dp(8);
        chips.addView(effortChip, elp);
        root.addView(chips);

        scroll = new ScrollView(this);
        // messages never take focus (streaming updates must not pull it from the input); copy = long-press
        scroll.setFocusable(false);
        scroll.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        messages = new LinearLayout(this);
        messages.setOrientation(LinearLayout.VERTICAL);
        messages.setPadding(dp(12), dp(4), dp(12), dp(8));
        scroll.addView(messages);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        statusLine = Ui.text(this, "", 12, Ui.DIM);
        statusLine.setPadding(dp(16), dp(2), dp(16), dp(2));
        statusLine.setSingleLine(true);
        statusLine.setEllipsize(android.text.TextUtils.TruncateAt.END);
        root.addView(statusLine);

        ScrollView sugScroll = new ScrollView(this);
        suggest = new LinearLayout(this);
        suggest.setOrientation(LinearLayout.VERTICAL);
        suggest.setBackground(Ui.round(Ui.CARD, dp(12)));
        sugScroll.addView(suggest);
        sugScroll.setVisibility(View.GONE);
        LinearLayout.LayoutParams slp0 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220));
        slp0.leftMargin = dp(10);
        slp0.rightMargin = dp(10);
        root.addView(sugScroll, slp0);

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(10), dp(6), dp(10), dp(10));
        input = new EditText(this);
        input.setHint("Ask Codex…  ( / for commands)");
        input.setHintTextColor(Ui.DIM);
        input.setTextColor(Ui.FG);
        input.setTextSize(16);
        input.setMaxLines(6);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setBackground(Ui.round(Color.rgb(33, 33, 33), dp(22)));
        input.setPadding(dp(16), dp(10), dp(16), dp(10));
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable e) { updateSuggestions(sugScroll, e.toString()); }
        });
        bar.addView(input, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        send = Ui.pill(this, "Send", Color.WHITE, Color.BLACK);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = dp(8);
        bar.addView(send, slp);
        send.setOnClickListener(v -> onSend());
        root.addView(bar);
        setContentView(root);
    }

    // ------------------------------------------------------------ rendering

    private void renderAll() {
        messages.removeAllViews();
        rendered.clear();
        renderedCount = 0;
        renderIncremental();
    }

    private void renderIncremental() {
        CodexService.Conv c = conv();
        if (c == null) {
            titleView.setText("Conversation closed");
            send.setEnabled(false);
            return;
        }
        titleView.setText(c.title);
        modelChip.setText((c.nextModel != null ? c.nextModel : c.model == null ? "model" : c.model) + " ▾");
        String eff = c.nextEffort != null ? c.nextEffort : c.effort;
        effortChip.setText((eff == null ? "effort" : eff) + " ▾");
        expandBtn.setText(c.expanded ? "⊖" : "⊕");
        CodexService s0 = svc();
        terminalBtn.setVisibility(s0 != null && s0.tui(threadId) ? View.VISIBLE : View.GONE);
        boolean running = "running".equals(c.state) || "approval".equals(c.state);
        send.setText(running && input.getText().length() == 0 ? "Stop" : "Send");

        boolean atBottom = scroll.getChildAt(0) == null
                || scroll.getScrollY() + scroll.getHeight() >= scroll.getChildAt(0).getHeight() - dp(80);

        for (int i = renderedCount; i < c.items.size(); i++) {
            CodexService.Item it = c.items.get(i);
            View v = makeView(it, c.expanded);
            rendered.put(it.id, v);
            messages.addView(v);
        }
        renderedCount = c.items.size();
        // update live items (streaming text, command output): running ones + the recent tail; finished history is static
        int n = c.items.size();
        for (int i = 0; i < n; i++) {
            CodexService.Item it = c.items.get(i);
            if (it.done && i < n - 40) continue;
            View v = rendered.get(it.id);
            if (v != null) bind(v, it, c.expanded);
        }
        renderApprovals(c);
        statusLine.setText(statusText(c));
        if (running && !tickerOn) { tickerOn = true; ui.postDelayed(ticker, 1000); }
        // never fullScroll(): it moves focus to the last focusable child and steals the keyboard from the input
        if (atBottom) scroll.post(() -> scroll.scrollTo(0, Math.max(0, messages.getBottom() - scroll.getHeight())));
    }

    private String statusText(CodexService.Conv c) {
        String base;
        switch (c.state) {
            case "running": {
                String act = "thinking…";
                for (int i = c.items.size() - 1; i >= 0; i--) {
                    CodexService.Item it = c.items.get(i);
                    if (it.done) continue;
                    if ("commandExecution".equals(it.type)) { act = "running `" + CodexService.oneLine(it.title) + "`…"; break; }
                    if ("fileChange".equals(it.type)) { act = "editing files…"; break; }
                    if ("mcpToolCall".equals(it.type) || "dynamicToolCall".equals(it.type)) { act = "calling " + it.title + "…"; break; }
                    if ("webSearch".equals(it.type)) { act = "searching the web…"; break; }
                    if ("agentMessage".equals(it.type)) { act = "writing…"; break; }
                    if ("reasoning".equals(it.type)) { act = "thinking…"; break; }
                }
                if (c.activity != null && act.equals("thinking…")) act = c.activity;
                base = "● " + act;
                break;
            }
            case "approval": base = "⏸ waiting for your approval"; break;
            case "starting": base = "◌ Starting Codex…"; break;
            case "idle": base = c.live ? "◉ live" : ""; break;
            case "error": base = "✗ " + (c.lastError == null ? "error" : Cards.humanError(c.lastError)[0]); break;
            default: base = "";
        }
        String t = Cards.statusTokens(c.tokensTotal, c.contextTokens, c.contextWindow);   // ctx% from the latest turn, clamped
        if (!t.isEmpty()) base = base.isEmpty() ? t : base + "  ·  " + t;
        return base;
    }

    private boolean isChat(String type) { return "userMessage".equals(type) || "agentMessage".equals(type); }

    private View makeView(CodexService.Item it, boolean expanded) {
        if (!Cards.isBubble(it.type)) {   // activity card: tap to expand (CardView)
            CardView cv = new CardView(this);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(4);
            cv.setLayoutParams(lp);
            bind(cv, it, expanded);
            return cv;
        }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        box.setLayoutParams(lp);
        boolean mine = "userMessage".equals(it.type);
        // assistant bubbles render markdown (MdView: never focusable, links tap through Opener); user/info stay plain
        TextView t = "agentMessage".equals(it.type) ? null : Ui.text(this, "", 15, Ui.FG);
        View bubble = t != null ? t : mdBubble();
        bubble.setOnLongClickListener(v -> {   // copy (text selection would need focus, which belongs to the input)
            android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("codex", it.text.toString()));
            toast("Copied");
            return true;
        });
        if ("info".equals(it.type)) { t.setTextColor(Ui.DIM); t.setTextSize(13); }
        if (isChat(it.type)) {
            bubble.setBackground(Ui.round(mine ? Ui.ME : Ui.CARD, dp(18)));
            bubble.setPadding(dp(14), dp(10), dp(14), dp(10));
        } else {
            bubble.setPadding(dp(6), dp(2), dp(6), dp(2));
        }
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tl.gravity = mine ? Gravity.END : Gravity.START;
        if (mine) tl.leftMargin = dp(48); else if (isChat(it.type)) tl.rightMargin = dp(32);
        box.addView(bubble, tl);
        box.setTag("chat");
        bind(box, it, expanded);
        return box;
    }

    private void bind(View v, CodexService.Item it, boolean expanded) {
        if (v instanceof CardView) {
            // errors and interrupts are always visible; other activity follows the ⊕/⊖ toggle (default: shown)
            boolean show = expanded || "error".equals(it.type) || "interrupt".equals(it.type);
            v.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) ((CardView) v).bind(it);
            return;
        }
        LinearLayout box = (LinearLayout) v;
        if (box.getChildAt(0) instanceof MdView) {   // markdown bubble; the ▍ cursor while it grows
            ((MdView) box.getChildAt(0)).setMarkdown(it.text.length() == 0 ? "…" : it.text.toString(), !it.done && it.text.length() > 0);
            box.setVisibility(View.VISIBLE);
            return;
        }
        TextView t = (TextView) box.getChildAt(0);
        String s = it.text.toString();
        if ("agentMessage".equals(it.type) && s.isEmpty()) s = "…";
        if ("agentMessage".equals(it.type) && !it.done && !s.equals("…")) s = s + " ▍";   // growing, token by token
        if (!s.contentEquals(t.getText())) t.setText(s);
        box.setVisibility(View.VISIBLE);
    }

    private MdView mdBubble() {
        MdView m = new MdView(this);
        m.links = url -> {   // http(s), files and paths open in-app via Opener; sandbox: links are never spans
            CodexService.Conv cv = conv();
            Opener.open(this, cv == null || cv.profileN == 0 ? Linux.current : Profile.find(this, cv.profileN), url);
        };
        return m;
    }

    private LinearLayout approvalBox;

    private void renderApprovals(CodexService.Conv c) {
        if (approvalBox != null) { messages.removeView(approvalBox); approvalBox = null; }
        CodexService s = svc();
        if (s == null) return;
        List<CodexService.Approval> mine = new ArrayList<>();
        for (CodexService.Approval a : s.approvals) if (threadId.equals(a.threadId)) mine.add(a);
        if (mine.isEmpty()) return;
        approvalBox = new LinearLayout(this);
        approvalBox.setOrientation(LinearLayout.VERTICAL);
        for (CodexService.Approval a : mine) {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(Ui.round(Color.rgb(58, 46, 20), dp(12)));
            card.setPadding(dp(12), dp(10), dp(12), dp(10));
            card.addView(Ui.text(this, "Approval needed", 13, Ui.AMBER));
            TextView t = Ui.text(this, a.summary, 14, Ui.FG);
            t.setPadding(0, dp(4), 0, dp(8));
            card.addView(t);
            LinearLayout row = new LinearLayout(this);
            Button ok = Ui.pill(this, "Approve", Color.WHITE, Color.BLACK);
            ok.setOnClickListener(v -> s.answerApproval(a, true));
            row.addView(ok);
            Button no = Ui.pill(this, "Deny", Ui.CHIP, Ui.FG);
            no.setOnClickListener(v -> s.answerApproval(a, false));
            LinearLayout.LayoutParams nl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            nl.leftMargin = dp(8);
            row.addView(no, nl);
            card.addView(row);
            LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cl.topMargin = dp(8);
            approvalBox.addView(card, cl);
        }
        messages.addView(approvalBox);
    }

    private void toggleExpanded() {
        CodexService.Conv c = conv();
        if (c == null) return;
        c.expanded = !c.expanded;
        getSharedPreferences("mc", MODE_PRIVATE).edit().putBoolean("act:" + threadId, c.expanded).apply();
        renderAll();
    }

    // ------------------------------------------------------------ model / effort

    private void pickModel() {
        CodexService s = svc();
        CodexService.Conv c = conv();
        if (s == null || c == null) return;
        if (s.models.isEmpty()) { s.loadModels(); toast("Loading models…"); return; }
        String[] names = new String[s.models.size()];
        for (int i = 0; i < names.length; i++) {
            JSONObject m = s.models.get(i);
            names[i] = m.optString("displayName", m.optString("model")) + (m.optBoolean("isDefault") ? "  (default)" : "");
        }
        new AlertDialog.Builder(this).setTitle("Model for next turn").setItems(names, (d, which) -> {
            JSONObject m = s.models.get(which);
            c.nextModel = m.optString("model", m.optString("id"));
            // keep effort only if the new model supports it
            if (c.nextEffort != null && !supports(m, c.nextEffort)) c.nextEffort = null;
            renderIncremental();
        }).show();
    }

    private static boolean supports(JSONObject model, String effort) {
        JSONArray a = model.optJSONArray("supportedReasoningEfforts");
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o != null && effort.equals(o.optString("reasoningEffort"))) return true;
        }
        return a == null;
    }

    private void pickEffort() {
        CodexService s = svc();
        CodexService.Conv c = conv();
        if (s == null || c == null) return;
        String modelName = c.nextModel != null ? c.nextModel : c.model;
        JSONArray opts = null;
        for (JSONObject m : s.models) if (m.optString("model").equals(modelName) || m.optString("id").equals(modelName)) opts = m.optJSONArray("supportedReasoningEfforts");
        List<String> efforts = new ArrayList<>();
        for (int i = 0; opts != null && i < opts.length(); i++) efforts.add(opts.optJSONObject(i).optString("reasoningEffort"));
        if (efforts.isEmpty()) { efforts.add("low"); efforts.add("medium"); efforts.add("high"); }
        String[] arr = efforts.toArray(new String[0]);
        new AlertDialog.Builder(this).setTitle("Reasoning effort (next turn)").setItems(arr, (d, which) -> {
            c.nextEffort = arr[which];
            renderIncremental();
        }).show();
    }

    // ------------------------------------------------------------ sending + slash commands

    private void onSend() {
        CodexService s = svc();
        CodexService.Conv c = conv();
        if (s == null || c == null) return;
        String text = input.getText().toString().trim();
        if (text.isEmpty()) {
            if ("running".equals(c.state) || "approval".equals(c.state)) s.interrupt(threadId);
            return;
        }
        input.setText("");
        if (text.startsWith("/")) { runSlash(text); return; }
        s.send(threadId, text);
    }

    private void updateSuggestions(View container, String s) {
        suggest.removeAllViews();
        if (!s.startsWith("/") || s.contains(" ")) { container.setVisibility(View.GONE); return; }
        String q = s.substring(1).toLowerCase();
        int n = 0;
        CodexService svc = svc();
        boolean exec = svc != null && !svc.app(threadId) && !svc.tui(threadId);
        boolean tui = svc != null && svc.tui(threadId);
        for (String[] cmd : SLASH) {
            if (!cmd[0].startsWith(q)) continue;
            String why = exec ? simpleLimit(cmd[0]) : null;
            if (tui && "n".equals(cmd[2])) why = tuiPicker(cmd[0]) ? "Codex picker: opens in the debug terminal (long-press title)" : "Sent to Codex";
            boolean ok = ("y".equals(cmd[2]) && why == null) || (tui && "n".equals(cmd[2]) && !tuiPicker(cmd[0]));
            TextView row = Ui.text(this, "/" + cmd[0] + "   " + (why != null ? why : cmd[1]), 14, ok ? Ui.FG : Ui.DIM);
            row.setPadding(dp(14), dp(9), dp(14), dp(9));
            if (ok) row.setOnClickListener(v -> {
                input.setText("/" + cmd[0] + ("review".equals(cmd[0]) || "rename".equals(cmd[0]) ? " " : ""));
                input.setSelection(input.getText().length());
                if (!"review".equals(cmd[0]) && !"rename".equals(cmd[0])) onSend();
            });
            suggest.addView(row);
            n++;
        }
        container.setVisibility(n == 0 ? View.GONE : View.VISIBLE);
    }

    /** Exec engine: commands that need another engine (null = works). */
    static String simpleLimit(String cmd) {
        switch (cmd) {
            case "fork": return "Needs Simple or App Server engine";
            case "approvals": return "Exec never asks (full access)";
            default: return null;
        }
    }

    /** Simple engine: Codex's own commands that open an interactive picker in the TUI. */
    static boolean tuiPicker(String cmd) {
        switch (cmd) {
            case "permissions": case "presets": case "skills": case "theme": case "statusline": case "resume":
            case "agents": case "experimental": case "mcp": case "apps": case "plugins": case "memories":
            case "hooks": case "approve": case "config": case "keymap":
                return true;
            default: return false;
        }
    }

    private void runSlash(String line) {
        CodexService s = svc();
        if (s == null || conv() == null) return;
        String cmd = line.substring(1).split("\\s+", 2)[0].toLowerCase();
        String arg = line.contains(" ") ? line.substring(line.indexOf(' ') + 1).trim() : "";
        switch (cmd) {
            case "new":
                s.newThread(conv().engine, (id, err) -> {
                    if (id != null) startActivity(new Intent(this, ChatActivity.class).putExtra(EXTRA_THREAD, id));
                    else toast("Couldn't start: " + err);
                });
                break;
            case "resume":
                finish(); // the home screen lists past sessions with Resume
                break;
            case "model": pickModel(); break;
            case "effort": pickEffort(); break;
            case "status":
            case "usage":
                status();
                break;
            case "compact": s.compact(threadId); break;
            case "review": s.review(threadId, arg); break;
            case "diff": runLocal("git status --short 2>&1; echo; git diff 2>&1 | head -c 20000", "git diff"); break;
            case "pwd": local("Working directory: " + Linux.workDir()); break;
            case "init":
                if (s.tui(threadId)) { s.tuiCommand(threadId, "/init"); local("Sent /init to Codex."); break; }
                s.send(threadId, "Generate a file named AGENTS.md that serves as a contributor guide for this repository. "
                        + "Inspect the project first (structure, build/test commands, coding style, conventions) and keep it concise.");
                break;
            case "mention": mention(); break;
            case "approvals":
                if (s.tui(threadId)) { s.tuiCommand(threadId, "/approvals"); local("Sent /approvals to Codex (picker: long-press the title)."); break; }
                if (!s.app(threadId)) { local("/approvals: " + simpleLimit("approvals")); break; }
                approvals();
                break;
            case "rename":
                if (s.tui(threadId) && !arg.isEmpty()) { s.rename(threadId, arg); s.tuiCommand(threadId, "/rename " + arg); break; }
                if (arg.isEmpty()) { input.setText("/rename "); input.setSelection(input.getText().length()); }
                else s.rename(threadId, arg);
                break;
            case "fork":
                if (s.tui(threadId)) { s.tuiCommand(threadId, "/fork"); local("Sent /fork to Codex."); break; }
                s.fork(threadId, (id, err) -> {
                    if (id != null) startActivity(new Intent(this, ChatActivity.class).putExtra(EXTRA_THREAD, id));
                    else toast("Fork failed: " + err);
                });
                break;
            case "archive": s.archive(threadId); finish(); break;
            case "stop": s.interrupt(threadId); break;
            case "expand": toggleExpanded(); break;
            case "live": {
                if ("off".equalsIgnoreCase(arg) || "on".equalsIgnoreCase(arg)) {
                    Prefs.setLive(this, "on".equalsIgnoreCase(arg));
                    local("Live stream " + arg.toLowerCase() + " for new turns (Simple engine).");
                    break;
                }
                CodexService.Conv lc = conv();
                LiveLink link = s.liveFor(lc);
                local("Live stream: " + (!Prefs.live(this) ? "off (/live on)" : !s.liveAllowed(lc) ? "not used by the " + CodexService.engineTag(lc.engine) + " engine"
                        : lc.live ? "connected · this chat and the Terminal share thread " + lc.sessionId
                        : link != null && !link.error.isEmpty() ? "unavailable: " + link.error : "connects on the next message"));
                break;
            }
            case "quit":
            case "exit":
                s.close(threadId);
                finish();
                break;
            default: {
                if (s.tui(threadId)) { // real Codex: hand any other slash command to the TUI itself
                    s.tuiCommand(threadId, line);
                    local(tuiPicker(cmd) ? "Sent " + line + " to Codex. It opens a picker: long-press the title to use it." : "Sent " + line + " to Codex.");
                    return;
                }
                if (!s.app(threadId) && simpleLimit(cmd) != null) { local("/" + cmd + ": " + simpleLimit(cmd)); return; }
                for (String[] k : SLASH) if (k[0].equals(cmd)) { local("/" + cmd + " is not available on mobile."); return; }
                local("Unknown command /" + cmd);
            }
        }
    }

    private void local(String msg) {
        CodexService.Conv c = conv();
        if (c == null) return;
        c.info("info", msg);
        renderIncremental();
    }

    private void status() {
        CodexService.Conv c = conv();
        if (c == null) return;
        StringBuilder sb = new StringBuilder();
        sb.append("Model: ").append(c.model == null ? "default" : c.model);
        if (c.nextModel != null) sb.append(" → ").append(c.nextModel).append(" (next turn)");
        sb.append("\nEffort: ").append(c.effort == null ? "default" : c.effort);
        if (c.nextEffort != null) sb.append(" → ").append(c.nextEffort).append(" (next turn)");
        sb.append("\nApprovals: ").append(c.nextApproval == null ? "never (full access)" : c.nextApproval);
        sb.append("\nThread: ").append(threadId);
        if (c.tokensTotal > 0) sb.append(String.format(java.util.Locale.US, "\nTokens: %,d", c.tokensTotal));
        if (c.contextWindow > 0) sb.append(String.format(java.util.Locale.US, " of %,d context", c.contextWindow));
        sb.append("\nLimits: checking…");
        CodexService.Item it = c.info("info", sb.toString());
        renderIncremental();
        new Thread(() -> {
            CodexService.Conv cv = conv();
            Usage.Result r = Usage.fetch(this, cv == null || cv.profileN == 0 ? Linux.current : Profile.find(this, cv.profileN));
            ui.post(() -> {
                String lim = Usage.describe(r);
                String t = it.text.toString().replace("Limits: checking…", "Limits: " + lim);
                it.text.setLength(0);
                it.text.append(t);
                renderIncremental();
            });
        }).start();
    }

    private void approvals() {
        CodexService.Conv c = conv();
        if (c == null) return;
        String[] labels = {"Never ask (full access, default)", "Ask when needed (on-request)", "Ask for untrusted commands"};
        String[] values = {null, "on-request", "untrusted"};
        new AlertDialog.Builder(this).setTitle("Approval policy (next turns)").setItems(labels, (d, w) -> {
            c.nextApproval = values[w];
            local("Approval policy: " + labels[w]);
        }).show();
    }

    private void mention() {
        new Thread(() -> {
            String out = capture("find . -maxdepth 3 -type f -not -path '*/.git/*' 2>/dev/null | sed 's|^\\./||' | head -200");
            ui.post(() -> {
                String[] files = out.trim().isEmpty() ? new String[0] : out.trim().split("\n");
                if (files.length == 0) { local("No files in " + Linux.workDir() + " yet."); return; }
                new AlertDialog.Builder(this).setTitle("Mention a file").setItems(files, (d, w) -> {
                    input.append("@" + files[w] + " ");
                    input.setSelection(input.getText().length());
                }).show();
            });
        }).start();
    }

    private void runLocal(String script, String label) {
        CodexService.Conv c = conv();
        if (c == null) return;
        CodexService.Item it = c.info("info", label + "…");
        renderIncremental();
        new Thread(() -> {
            String out = capture(script);
            ui.post(() -> {
                it.text.setLength(0);
                it.text.append(label).append(":\n").append(out.trim().isEmpty() ? "(nothing)" : out.trim());
                renderIncremental();
            });
        }).start();
    }

    private String capture(String script) {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = Linux.userShell(this, script).start();
            p.getOutputStream().close();
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0 && sb.length() < 30000) sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
            }
            p.waitFor();
        } catch (Exception e) {
            sb.append(e.getMessage());
        }
        return Linux.stripAnsi(sb.toString());
    }

    private void toast(String s) { android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show(); }
}
