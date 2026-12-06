package dev.mobilecodex;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/**
 * History of everything one account opened in the app (OpenHistory), newest first. Tap = reopen through
 * Opener.open (re-validated against the account's home every time); long-press = remove; "Clear" = remove all.
 * Only ever shows and reopens the account it was started for.
 */
public class HistoryActivity extends Activity {
    private static final String EXTRA_N = "n";

    static void show(Context c, int n) {
        if (n <= 0) { Ui.toast(c, "Open an account first"); return; }
        c.startActivity(new Intent(c, HistoryActivity.class).putExtra(EXTRA_N, n));
    }

    private int n;
    private LinearLayout list;
    private TextView empty;

    private int dp(float v) { return Ui.dp(this, v); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(Ui.BG);
        getWindow().setNavigationBarColor(Ui.BG);
        n = getIntent().getIntExtra(EXTRA_N, 0);
        if (n <= 0 || Profile.find(this, n) == null) { Ui.toast(this, "Account is gone"); finish(); return; }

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
        TextView title = Ui.text(this, "Opened · codex" + n, 16, Ui.FG);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView clear = Ui.chip(this, "Clear");
        clear.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setMessage("Clear the open history of this account?")
                .setPositiveButton("Clear", (d, w) -> { Opener.history(this).clear(n); render(); })
                .setNegativeButton("Cancel", null)
                .show());
        top.addView(clear);
        root.addView(top);

        empty = Ui.text(this, "Nothing opened yet. Pages, files and links Codex or you open show up here.", 14, Ui.DIM);
        empty.setPadding(dp(20), dp(24), dp(20), dp(8));
        root.addView(empty);

        ScrollView scroll = new ScrollView(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(10), dp(2), dp(10), dp(12));
        scroll.addView(list);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (list != null) render();
    }

    private void render() {
        list.removeAllViews();
        Profile p = Profile.find(this, n);
        List<OpenHistory.Entry> items = Opener.history(this).list(n);
        empty.setVisibility(items.isEmpty() ? android.view.View.VISIBLE : android.view.View.GONE);
        for (OpenHistory.Entry e : items) list.addView(row(p, e));
    }

    private LinearLayout row(Profile p, OpenHistory.Entry e) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(Ui.round(Ui.CARD, dp(12)));
        row.setPadding(dp(12), dp(10), dp(12), dp(10));

        TextView icon = Ui.text(this, icon(e.kind), 20, Ui.FG);
        icon.setPadding(0, 0, dp(12), 0);
        row.addView(icon);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t = Ui.text(this, e.title, 15, Ui.FG);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(t);
        TextView sub = Ui.text(this, shortTarget(p, e) + "  ·  " + Ui.ago(e.time), 12, Ui.DIM);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        col.addView(sub);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // reopen = the same validated path as any other open (outside the home, missing, hidden: refused with a toast)
        row.setOnClickListener(v -> {
            Profile cur = Profile.find(this, n);
            if (cur == null) { Ui.toast(this, "Account is gone"); return; }
            Opener.open(this, cur, e.target);
        });
        row.setOnLongClickListener(v -> {
            new AlertDialog.Builder(this)
                    .setMessage("Remove from history?\n" + e.title)
                    .setPositiveButton("Remove", (d, w) -> { Opener.history(this).remove(n, e.target); render(); })
                    .setNegativeButton("Cancel", null)
                    .show();
            return true;
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        row.setLayoutParams(lp);
        return row;
    }

    private static String icon(String kind) {
        switch (kind) {
            case "page": return "🌐";
            case "url": return "🔗";
            case "media": return "🖼";
            case "folder": return "📁";
            case "app": return "📱";
            default: return "📄";
        }
    }

    /** ~/work/snake.html for home files, host/path for URLs. */
    private static String shortTarget(Profile p, OpenHistory.Entry e) {
        String t = e.target;
        if (p != null && (t.equals(p.home()) || t.startsWith(p.home() + "/"))) return "~" + t.substring(p.home().length());
        if (t.startsWith("app:")) return t.substring(4);
        int se = t.indexOf("://");
        return se >= 0 ? t.substring(se + 3) : t;
    }
}
