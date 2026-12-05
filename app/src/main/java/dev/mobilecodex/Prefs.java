package dev.mobilecodex;

import android.content.Context;

/** App settings (SharedPreferences "mc"). */
final class Prefs {
    private Prefs() {}

    /**
     * "simple" (default: real Codex TUI in tmux), "exec" (codex exec per message) or "appserver".
     * Saved with key "engine2": 0.10's "simple" meant exec, so old values are not reused.
     */
    static String engine(Context c) {
        return c.getSharedPreferences("mc", Context.MODE_PRIVATE).getString("engine2", "simple");
    }

    static void setEngine(Context c, String e) {
        c.getSharedPreferences("mc", Context.MODE_PRIVATE).edit().putString("engine2", e).apply();
    }
}
