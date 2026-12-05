package dev.mobilecodex;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class TerminalActivity extends Activity implements TerminalSessionClient, TerminalViewClient {
    private static final Pattern AUTH_URL = Pattern.compile("https://auth\\.openai\\.com/\\S+");
    private static final Pattern USER_CODE = Pattern.compile("\\b[A-Z0-9]{4}-[A-Z0-9]{4,5}\\b");
    private static final int TEXT_SIZE_PX = 28;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Set<String> seenUrls = new HashSet<>();
    private TextView status;
    private TerminalView terminalView;
    private TerminalSession session;
    private Button ctrlButton;
    private boolean ctrlOn;
    private String pendingUrl;
    private boolean polling;

    private final Runnable poller = new Runnable() {
        @Override public void run() {
            pollForUrls();
            if (polling) handler.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setBackgroundColor(Color.BLACK);
        status.setTypeface(Typeface.MONOSPACE);
        status.setTextSize(16);
        status.setGravity(Gravity.CENTER);
        status.setPadding(32, 32, 32, 32);
        status.setText("Preparing…");
        setContentView(status);
        startBootstrap();
    }

    private void startBootstrap() {
        status.setOnClickListener(null);
        Bootstrap.run(this, new Bootstrap.Listener() {
            @Override public void onProgress(String line) {
                runOnUiThread(() -> status.setText(line));
            }
            @Override public void onDone(boolean ok, String error) {
                runOnUiThread(() -> {
                    if (ok) {
                        showTerminal();
                    } else {
                        status.setText("Setup failed:\n" + error + "\n\nTap to retry.");
                        status.setOnClickListener(v -> startBootstrap());
                    }
                });
            }
        });
    }

    // ---------------------------------------------------------------- terminal UI

    private void showTerminal() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);

        terminalView = new TerminalView(this, null);
        terminalView.setTerminalViewClient(this);
        terminalView.setTextSize(TEXT_SIZE_PX);
        terminalView.setFocusable(true);
        terminalView.setFocusableInTouchMode(true);
        root.addView(terminalView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout keys = new LinearLayout(this);
        keys.setOrientation(LinearLayout.HORIZONTAL);
        keys.addView(key("ESC", v -> terminalView.handleKeyCode(KeyEvent.KEYCODE_ESCAPE, 0)));
        keys.addView(key("TAB", v -> terminalView.handleKeyCode(KeyEvent.KEYCODE_TAB, 0)));
        ctrlButton = key("CTRL", v -> setCtrl(!ctrlOn));
        keys.addView(ctrlButton);
        keys.addView(key("←", v -> terminalView.handleKeyCode(KeyEvent.KEYCODE_DPAD_LEFT, 0)));
        keys.addView(key("↑", v -> terminalView.handleKeyCode(KeyEvent.KEYCODE_DPAD_UP, 0)));
        keys.addView(key("↓", v -> terminalView.handleKeyCode(KeyEvent.KEYCODE_DPAD_DOWN, 0)));
        keys.addView(key("→", v -> terminalView.handleKeyCode(KeyEvent.KEYCODE_DPAD_RIGHT, 0)));
        keys.addView(key("LOGIN", v -> write("codex login --device-auth\r")));
        keys.addView(key("BROWSER", v -> openLogin("https://chatgpt.com/", null)));
        root.addView(keys, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        setContentView(root);
        startSession();
        terminalView.requestFocus();
        polling = true;
        handler.removeCallbacks(poller);
        handler.postDelayed(poller, 500);
    }

    private Button key(String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(11);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.rgb(40, 40, 40));
        b.setPadding(0, 0, 0, 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setFocusable(false);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(1, 1, 1, 1);
        b.setLayoutParams(lp);
        return b;
    }

    private void setCtrl(boolean on) {
        ctrlOn = on;
        if (ctrlButton != null) ctrlButton.setBackgroundColor(on ? Color.rgb(0, 120, 200) : Color.rgb(40, 40, 40));
    }

    private void write(String s) {
        if (session != null && session.isRunning()) {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            session.write(b, 0, b.length);
        }
    }

    private void startSession() {
        String files = getFilesDir().getAbsolutePath();
        String nativeDir = getApplicationInfo().nativeLibraryDir;
        String rootfs = Bootstrap.rootfs(this).getAbsolutePath();
        String proot = nativeDir + "/libproot.so";

        String[] args = {
                proot, "--kill-on-exit", "--link2symlink", "-0", "-L", "--sysvipc",
                "-r", rootfs,
                "-b", "/dev", "-b", "/proc", "-b", "/sys", "-b", "/proc/self/fd:/dev/fd",
                "-b", rootfs + "/tmp:/dev/shm", "-b", "/dev/urandom:/dev/random",
                "-w", "/root",
                "/usr/bin/env", "-i", "HOME=/root", "TERM=xterm-256color",
                "USER=root", "LOGNAME=root", "SHELL=/bin/bash", "TMPDIR=/tmp", "LANG=C.UTF-8", "BROWSER=/usr/local/bin/mc-open",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "/bin/bash", "-l"
        };
        String[] env = {
                "LD_LIBRARY_PATH=" + files + "/lib:" + nativeDir,
                "PROOT_LOADER=" + nativeDir + "/libproot-loader.so",
                "PROOT_TMP_DIR=" + files + "/tmp",
                "TMPDIR=" + files + "/tmp",
                "HOME=" + files,
                "TERM=xterm-256color",
                "LANG=C.UTF-8",
        };
        session = new TerminalSession(proot, files, args, env, 3000, this);
        terminalView.attachSession(session);
    }

    // ---------------------------------------------------------------- login URL detection

    private void pollForUrls() {
        File f = new File(Bootstrap.rootfs(this), "tmp/.mc-open-url");
        if (f.exists()) {
            String url = readFile(f).trim();
            f.delete();
            if (!url.isEmpty()) {
                seenUrls.add(url);
                openLogin(url, findUserCode());
            }
        }
        if (pendingUrl != null) { // second pass gives the device code a moment to be printed
            String url = pendingUrl;
            pendingUrl = null;
            openLogin(url, findUserCode());
            return;
        }
        String text = transcript();
        if (text == null) return;
        Matcher m = AUTH_URL.matcher(text);
        while (m.find()) {
            String url = trimUrl(m.group());
            if (seenUrls.add(url)) pendingUrl = url;
        }
    }

    private String transcript() {
        if (session == null) return null;
        TerminalEmulator em = session.getEmulator();
        if (em == null) return null;
        return em.getScreen().getTranscriptTextWithFullLinesJoined();
    }

    private String findUserCode() {
        String text = transcript();
        if (text == null) return null;
        Matcher m = USER_CODE.matcher(text);
        String last = null;
        while (m.find()) last = m.group();
        return last;
    }

    private static String trimUrl(String u) {
        while (!u.isEmpty() && ".,;:)]}>'\"".indexOf(u.charAt(u.length() - 1)) >= 0) u = u.substring(0, u.length() - 1);
        return u;
    }

    private static String readFile(File f) {
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[16384];
            int n = in.read(buf);
            return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : "";
        } catch (IOException e) {
            return "";
        }
    }

    private void openLogin(String url, String code) {
        Intent i = new Intent(this, LoginActivity.class);
        i.putExtra(LoginActivity.EXTRA_URL, url);
        if (code != null) i.putExtra(LoginActivity.EXTRA_CODE, code);
        startActivity(i);
    }

    @Override
    protected void onDestroy() {
        polling = false;
        handler.removeCallbacks(poller);
        if (session != null) session.finishIfRunning();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- TerminalSessionClient

    @Override public void onTextChanged(TerminalSession s) { if (terminalView != null) terminalView.onScreenUpdated(); }
    @Override public void onTitleChanged(TerminalSession s) {}
    @Override public void onSessionFinished(TerminalSession s) { if (terminalView != null) terminalView.onScreenUpdated(); }
    @Override public void onCopyTextToClipboard(TerminalSession s, String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("terminal", text));
    }
    @Override public void onPasteTextFromClipboard(TerminalSession s) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip()) return;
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
        terminalView.requestFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(terminalView, InputMethodManager.SHOW_IMPLICIT);
    }
    @Override public boolean shouldBackButtonBeMappedToEscape() { return false; }
    @Override public boolean shouldEnforceCharBasedInput() { return true; }
    @Override public boolean shouldUseCtrlSpaceWorkaround() { return false; }
    @Override public boolean isTerminalViewSelected() { return true; }
    @Override public void copyModeChanged(boolean copyMode) {}
    @Override public boolean onKeyDown(int keyCode, KeyEvent e, TerminalSession s) {
        if (s != null && !s.isRunning() && keyCode == KeyEvent.KEYCODE_ENTER) { restartSession(); return true; }
        return false;
    }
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
    @Override public boolean onCodePoint(int codePoint, boolean ctrlDown, TerminalSession s) {
        if (s != null && !s.isRunning() && (codePoint == '\r' || codePoint == '\n')) { restartSession(); return true; }
        return false;
    }
    @Override public void onEmulatorSet() {}

    private void restartSession() {
        handler.post(() -> {
            try { Bootstrap.prepareRuntime(this); } catch (IOException ignored) {}
            startSession();
        });
    }

    // ---------------------------------------------------------------- shared log methods

    @Override public void logError(String tag, String message) { android.util.Log.e(tag, message); }
    @Override public void logWarn(String tag, String message) { android.util.Log.w(tag, message); }
    @Override public void logInfo(String tag, String message) {}
    @Override public void logDebug(String tag, String message) {}
    @Override public void logVerbose(String tag, String message) {}
    @Override public void logStackTraceWithMessage(String tag, String message, Exception e) { android.util.Log.e(tag, message, e); }
    @Override public void logStackTrace(String tag, Exception e) { android.util.Log.e(tag, "error", e); }
}
