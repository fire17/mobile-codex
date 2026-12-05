package dev.mobilecodex;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Simple engine conversation screen: the LIVE Codex TUI. A TerminalSession runs `tmux attach` for this
 * conversation; leaving (back) only detaches the client, Codex keeps running in tmux.
 */
public class TuiActivity extends Activity implements TerminalSessionClient, TerminalViewClient {
    static final String EXTRA_THREAD = "thread";
    private static final int TEXT_SIZE_PX = 26;

    private String threadId;
    private TerminalView view;
    private TerminalSession session;
    private Button ctrlButton;
    private boolean ctrlOn;
    private TextView title;

    private int dp(float v) { return Ui.dp(this, v); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        threadId = getIntent().getStringExtra(EXTRA_THREAD);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(4), dp(4), dp(8), dp(4));
        TextView back = Ui.text(this, "‹", 28, Ui.FG);
        back.setPadding(dp(12), 0, dp(10), dp(4));
        back.setOnClickListener(v -> finish());
        top.addView(back);
        title = Ui.text(this, "Codex", 15, Ui.FG);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView model = Ui.chip(this, "model ▾");
        model.setOnClickListener(v -> pickModel());
        top.addView(model);
        TextView close = Ui.chip(this, "Close");
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.leftMargin = dp(8);
        close.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle("Close this conversation?")
                .setMessage("Codex in this session will be stopped. It stays in Past; you can resume it later.")
                .setPositiveButton("Close", (d, w) -> {
                    CodexService s = CodexService.get();
                    if (s != null) s.close(threadId);
                    finish();
                }).setNegativeButton("Cancel", null).show());
        top.addView(close, clp);
        root.addView(top);

        view = new TerminalView(this, null);
        view.setTerminalViewClient(this);
        view.setTextSize(TEXT_SIZE_PX);
        view.setFocusable(true);
        view.setFocusableInTouchMode(true);
        root.addView(view, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        HorizontalScrollView hs = new HorizontalScrollView(this);
        LinearLayout keys = new LinearLayout(this);
        keys.addView(key("ESC", v -> view.handleKeyCode(KeyEvent.KEYCODE_ESCAPE, 0)));
        keys.addView(key("TAB", v -> view.handleKeyCode(KeyEvent.KEYCODE_TAB, 0)));
        ctrlButton = key("CTRL", v -> setCtrl(!ctrlOn));
        keys.addView(ctrlButton);
        keys.addView(key("/", v -> write("/")));
        keys.addView(key("←", v -> view.handleKeyCode(KeyEvent.KEYCODE_DPAD_LEFT, 0)));
        keys.addView(key("↑", v -> view.handleKeyCode(KeyEvent.KEYCODE_DPAD_UP, 0)));
        keys.addView(key("↓", v -> view.handleKeyCode(KeyEvent.KEYCODE_DPAD_DOWN, 0)));
        keys.addView(key("→", v -> view.handleKeyCode(KeyEvent.KEYCODE_DPAD_RIGHT, 0)));
        keys.addView(key("⏎", v -> view.handleKeyCode(KeyEvent.KEYCODE_ENTER, 0)));
        keys.addView(key("PASTE", v -> onPasteTextFromClipboard(session)));
        hs.addView(keys);
        root.addView(hs);

        setContentView(root);
        attach();
        view.requestFocus();
    }

    private Button key(String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.rgb(40, 40, 40));
        b.setMinWidth(dp(48));
        b.setMinimumWidth(dp(48));
        b.setPadding(dp(10), 0, dp(10), 0);
        b.setFocusable(false);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42));
        lp.setMargins(1, 1, 1, 1);
        b.setLayoutParams(lp);
        return b;
    }

    private void setCtrl(boolean on) {
        ctrlOn = on;
        ctrlButton.setBackgroundColor(on ? Color.rgb(0, 120, 200) : Color.rgb(40, 40, 40));
    }

    private void write(String s) {
        if (session != null && session.isRunning()) {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            session.write(b, 0, b.length);
        }
    }

    private void attach() {
        CodexService s = CodexService.get();
        CodexService.Conv c = s == null ? null : s.convs.get(threadId);
        if (c != null) title.setText(c.title);
        TmuxEngine eng = s == null || c == null || !s.tui(c) ? null : s.tmuxOf(c);
        Profile p = c == null ? Linux.current : Profile.find(this, c.profileN);
        String script = eng != null ? eng.attachScript(threadId)
                : "exec tmux -S " + TmuxEngine.sockFor(p == null ? 0 : p.n) + " attach -t " + TmuxEngine.sessionName(threadId);
        String[] argv = Linux.userShellArgv(this, p, script);
        session = new TerminalSession(argv[0], getFilesDir().getAbsolutePath(), argv, Linux.procEnv(this), 3000, this);
        view.attachSession(session);
    }

    /** Model change for a running TUI: type Codex's own /model command. */
    private void pickModel() {
        CodexService s = CodexService.get();
        if (s == null) return;
        if (s.models.isEmpty()) { s.loadModels(); write("/model"); view.handleKeyCode(KeyEvent.KEYCODE_ENTER, 0); return; }
        List<String> names = new ArrayList<>();
        for (JSONObject m : s.models) names.add(m.optString("displayName", m.optString("model")));
        names.add("Open Codex's /model picker…");
        new AlertDialog.Builder(this).setTitle("Model").setItems(names.toArray(new String[0]), (d, w) -> {
            if (w == names.size() - 1) { write("/model\r"); return; }
            JSONObject m = s.models.get(w);
            // /model in the TUI opens its own picker; typing the slug narrows it, Enter selects
            write("/model\r");
            view.postDelayed(() -> write(m.optString("model")), 400);
            pickEffortAfter(m);
        }).show();
    }

    private void pickEffortAfter(JSONObject m) {
        JSONArray opts = m.optJSONArray("supportedReasoningEfforts");
        if (opts == null || opts.length() == 0) return;
        Ui.toast(this, "Finish the selection in Codex (Enter), then choose the effort there.");
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (session != null && !session.isRunning()) attach();
    }

    @Override
    protected void onDestroy() {
        // detach only: the tmux client exits, Codex keeps running in its session
        if (session != null) session.finishIfRunning();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- TerminalSessionClient

    @Override public void onTextChanged(TerminalSession s) { view.onScreenUpdated(); }
    @Override public void onTitleChanged(TerminalSession s) {}
    @Override public void onSessionFinished(TerminalSession s) {
        // debug view only: the tmux client ended; the app restarts Codex itself if it died
        CodexService svc = CodexService.get();
        CodexService.Conv cv = svc == null ? null : svc.convs.get(threadId);
        if (cv != null && svc.tui(cv)) svc.tmuxOf(cv).poll();
        if (!isFinishing()) finish();
    }
    @Override public void onCopyTextToClipboard(TerminalSession s, String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("codex", text));
    }
    @Override public void onPasteTextFromClipboard(TerminalSession s) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip() || s == null) return;
        ClipData clip = cm.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) return;
        CharSequence t = clip.getItemAt(0).coerceToText(this);
        if (t != null && s.getEmulator() != null) s.getEmulator().paste(t.toString());
    }
    @Override public void onBell(TerminalSession s) {}
    @Override public void onColorsChanged(TerminalSession s) {}
    @Override public void onTerminalCursorStateChange(boolean state) {}
    @Override public Integer getTerminalCursorStyle() { return null; }

    // ---------------------------------------------------------------- TerminalViewClient

    @Override public float onScale(float scale) { return 1.0f; }
    @Override public void onSingleTapUp(MotionEvent e) {
        view.requestFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT);
    }
    @Override public boolean shouldBackButtonBeMappedToEscape() { return false; }
    @Override public boolean shouldEnforceCharBasedInput() { return true; }
    @Override public boolean shouldUseCtrlSpaceWorkaround() { return false; }
    @Override public boolean isTerminalViewSelected() { return true; }
    @Override public void copyModeChanged(boolean copyMode) {}
    @Override public boolean onKeyDown(int keyCode, KeyEvent e, TerminalSession s) { return false; }
    @Override public boolean onKeyUp(int keyCode, KeyEvent e) { return false; }
    @Override public boolean onLongPress(MotionEvent event) { return false; }
    @Override public boolean readControlKey() {
        boolean v = ctrlOn;
        if (v) runOnUiThread(() -> setCtrl(false));
        ctrlOn = false;
        return v;
    }
    @Override public boolean readAltKey() { return false; }
    @Override public boolean readShiftKey() { return false; }
    @Override public boolean readFnKey() { return false; }
    @Override public boolean onCodePoint(int codePoint, boolean ctrlDown, TerminalSession s) { return false; }
    @Override public void onEmulatorSet() {}

    @Override public void logError(String tag, String message) {}
    @Override public void logWarn(String tag, String message) {}
    @Override public void logInfo(String tag, String message) {}
    @Override public void logDebug(String tag, String message) {}
    @Override public void logVerbose(String tag, String message) {}
    @Override public void logStackTraceWithMessage(String tag, String message, Exception e) {}
    @Override public void logStackTrace(String tag, Exception e) {}
}
