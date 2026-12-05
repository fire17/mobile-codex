package dev.mobilecodex;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.format.DateUtils;
import android.util.TypedValue;
import android.widget.Button;
import android.widget.TextView;

/** Shared look for the native screens (same dark style everywhere). */
final class Ui {
    static final int BG = Color.rgb(13, 13, 13);
    static final int FG = Color.rgb(236, 236, 236);
    static final int DIM = Color.rgb(142, 142, 160);
    static final int CARD = Color.rgb(28, 28, 30);
    static final int CHIP = Color.rgb(48, 48, 48);
    static final int ME = Color.rgb(48, 48, 48);
    static final int GREEN = Color.rgb(102, 187, 106);
    static final int AMBER = Color.rgb(255, 183, 77);
    static final int RED = Color.rgb(239, 83, 80);

    private Ui() {}

    static int dp(Context c, float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics());
    }

    static GradientDrawable round(int color, float radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        return g;
    }

    static TextView text(Context c, String s, float sp, int color) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    static Button pill(Context c, String label, int bg, int fg) {
        Button bt = new Button(c);
        bt.setText(label);
        bt.setAllCaps(false);
        bt.setTextSize(15);
        bt.setTextColor(fg);
        bt.setTypeface(Typeface.DEFAULT_BOLD);
        bt.setBackground(round(bg, dp(c, 24)));
        bt.setPadding(dp(c, 18), dp(c, 8), dp(c, 18), dp(c, 8));
        bt.setMinHeight(0);
        bt.setMinimumHeight(0);
        bt.setStateListAnimator(null);
        return bt;
    }

    static TextView chip(Context c, String label) {
        TextView t = text(c, label, 13, FG);
        t.setBackground(round(CHIP, dp(c, 14)));
        t.setPadding(dp(c, 10), dp(c, 5), dp(c, 10), dp(c, 5));
        t.setSingleLine(true);
        return t;
    }

    /** ● running / ✓ idle / ⏸ waiting / ✗ error */
    static String glyph(String state) {
        switch (state == null ? "" : state) {
            case "running": return "●";
            case "approval": return "⏸";
            case "error": return "✗";
            case "notLoaded": return "○";
            case "starting": return "◌";
            default: return "✓";
        }
    }

    static int glyphColor(String state) {
        switch (state == null ? "" : state) {
            case "running": return GREEN;
            case "approval": return AMBER;
            case "error": return RED;
            default: return DIM;
        }
    }

    static String ago(long millis) {
        if (millis <= 0) return "";
        return DateUtils.getRelativeTimeSpanString(millis, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString();
    }

    static void toast(Context c, String s) { android.widget.Toast.makeText(c, s, android.widget.Toast.LENGTH_LONG).show(); }

    /** Server timestamps may be unix seconds or millis. */
    static long toMillis(long t) { return t > 0 && t < 100000000000L ? t * 1000 : t; }
}
