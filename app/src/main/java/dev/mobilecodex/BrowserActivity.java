package dev.mobilecodex;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;

/**
 * The in-app browser: full-screen WebView + slim top bar (back, title, open in Chrome, close).
 * http(s) URLs load directly (also 127.0.0.1:PORT servers Codex runs in the guest: the network is shared).
 * Files load from a HomeServer that serves ONLY the requesting account's home, only while this activity lives.
 * No file:// access at all.
 */
public class BrowserActivity extends Activity {
    private static final String EXTRA_URL = "url", EXTRA_N = "n", EXTRA_REL = "rel", EXTRA_KEY = "histKey";

    /** n = account the URL was opened for (0 = none), key = its OpenHistory entry (null = not recorded). */
    static void openUrl(Context c, String url, int n, String key) {
        c.startActivity(new Intent(c, BrowserActivity.class).putExtra(EXTRA_URL, url).putExtra(EXTRA_N, n)
                .putExtra(EXTRA_KEY, key).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    /** rel = path inside account n's home (already confined by Opener). */
    static void openFile(Context c, int n, String rel, String key) {
        c.startActivity(new Intent(c, BrowserActivity.class).putExtra(EXTRA_N, n).putExtra(EXTRA_REL, rel)
                .putExtra(EXTRA_KEY, key).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private WebView web;
    private TextView title;
    private HomeServer server;
    private int account;
    private String histKey, startUrl;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        String url = getIntent().getStringExtra(EXTRA_URL);
        int n = getIntent().getIntExtra(EXTRA_N, 0);
        String rel = getIntent().getStringExtra(EXTRA_REL);
        if (url == null && n > 0 && rel != null) {
            Profile p = Profile.find(this, n);
            if (p == null) { Ui.toast(this, "Account " + n + " is gone"); finish(); return; }
            try {
                File home = p.hostHome(this).getCanonicalFile();
                if (OpenPath.within(home, rel) == null) { Ui.toast(this, "Not opened: outside " + p.home()); finish(); return; }
                server = new HomeServer(home);
                url = server.url(rel);
            } catch (Exception e) {
                Ui.toast(this, "Can't serve the file: " + e.getMessage());
                finish();
                return;
            }
        }
        if (url == null) { finish(); return; }
        account = n;
        histKey = getIntent().getStringExtra(EXTRA_KEY);
        startUrl = url;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.rgb(32, 33, 36));
        int pad = Ui.dp(this, 4);
        bar.setPadding(pad, 0, pad, 0);
        bar.addView(barButton("‹", v -> { if (web.canGoBack()) web.goBack(); else finish(); }));
        title = new TextView(this);
        title.setTextColor(Color.WHITE);
        title.setTextSize(14);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPadding(Ui.dp(this, 6), 0, Ui.dp(this, 6), 0);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (account > 0) bar.addView(barButton("🕘", v -> HistoryActivity.show(this, account)));
        bar.addView(barButton(getIntent().getStringExtra(EXTRA_URL) == null ? "Open with" : "Chrome", v -> openExternal()));
        bar.addView(barButton("✕", v -> finish()));
        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 44)));

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) { return route(r.getUrl().toString()); }
            @SuppressWarnings("deprecation")
            @Override public boolean shouldOverrideUrlLoading(WebView v, String u) { return route(u); }
            @Override public void onPageFinished(WebView v, String u) { setTitleFrom(v); }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public void onReceivedTitle(WebView v, String t) { setTitleFrom(v); }
        });
        web.setDownloadListener((u, ua, cd, mime, len) -> {
            File local = localFile(u);
            if (local != null) { OpenProvider.view(this, local, null); return; } // a file of this home: "Open with…"
            Ui.toast(this, "Downloading " + (mime == null ? "file" : mime) + " in the browser");
            openExternalUrl(u);
        });
        root.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
        title.setText(url);
        web.loadUrl(url);
    }

    /** true = handled here (not loaded in the WebView). Only web pages stay in the WebView. */
    private boolean route(String u) {
        String l = u.toLowerCase(java.util.Locale.ROOT);
        if (l.startsWith("http://") || l.startsWith("https://") || l.startsWith("about:")) return false;
        if (l.startsWith("file:") || l.startsWith("javascript:") || l.startsWith("content:")) return true;
        openExternalUrl(u);
        return true;
    }

    private void setTitleFrom(WebView v) {
        String t = v.getTitle();
        if (t == null || t.isEmpty() || t.startsWith("http://127.0.0.1:")) {
            String u = v.getUrl();
            if (u != null && server != null && u.startsWith("http://127.0.0.1:" + server.port() + "/" + server.token)) {
                String rel = u.substring(("http://127.0.0.1:" + server.port() + "/" + server.token).length());
                String d = OpenPath.percentDecode(rel);
                t = "~" + (d == null ? rel : d);
            } else {
                t = u;
            }
        }
        title.setText(t);
        // the first page's real <title> becomes its history title (not links followed inside the page)
        String real = v.getTitle();
        String u = v.getUrl();
        if (histKey != null && account > 0 && real != null && !real.isEmpty() && !real.startsWith("http") && u != null && OpenHistory.webKey(u).equals(OpenHistory.webKey(startUrl))) {
            String k = histKey;
            int n = account;
            new Thread(() -> Opener.history(getApplicationContext()).retitle(n, k, real)).start();
        }
    }

    /** The home file behind a URL of this activity's HomeServer (confined like every request), else null. */
    private File localFile(String u) {
        if (server == null || u == null) return null;
        String base = "http://127.0.0.1:" + server.port();
        if (!u.startsWith(base + "/")) return null;
        File f = server.resolve(u.substring(base.length()));
        return f != null && f.isFile() ? f : null;
    }

    /** Web pages go to the default browser; a local file (only reachable while this screen is open) to "Open with…". */
    private void openExternal() {
        String u = web.getUrl();
        if (u == null) return;
        File local = localFile(u);
        if (local != null) OpenProvider.view(this, local, null);
        else if (server != null && u.startsWith("http://127.0.0.1:" + server.port() + "/")) Ui.toast(this, "Folders can't be opened outside");
        else openExternalUrl(u);
    }

    private void openExternalUrl(String u) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(u)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            Ui.toast(this, "No app can open " + u);
        }
    }

    private Button barButton(String label, View.OnClickListener l) {
        Button b = new Button(this, null, android.R.attr.borderlessButtonStyle);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(15);
        b.setMinWidth(Ui.dp(this, 44));
        b.setMinimumWidth(Ui.dp(this, 44));
        b.setPadding(Ui.dp(this, 8), 0, Ui.dp(this, 8), 0);
        b.setOnClickListener(l);
        return b;
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (web != null) { web.stopLoading(); web.destroy(); }
        if (server != null) server.stop();
        super.onDestroy();
    }
}
