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

    /** Engine a codex session id was last used with (Past list resumes it on the same engine). */
    static String sessionEngine(Context c, String sessionId, String dflt) {
        return c.getSharedPreferences("mc", Context.MODE_PRIVATE).getString("seng:" + sessionId, dflt);
    }

    static void rememberSessionEngine(Context c, String sessionId, String engine) {
        if (sessionId == null || engine == null) return;
        c.getSharedPreferences("mc", Context.MODE_PRIVATE).edit().putString("seng:" + sessionId, engine).apply();
    }

    static boolean strictIsolation(Context c) {
        return c.getSharedPreferences("mc", Context.MODE_PRIVATE).getBoolean("strictIsolation", true);
    }

    static void setStrictIsolation(Context c, boolean on) {
        c.getSharedPreferences("mc", Context.MODE_PRIVATE).edit().putBoolean("strictIsolation", on).apply();
    }

    /** Live stream through the account's shared app-server (default on; off = follow the session file only). */
    static boolean live(Context c) {
        return c.getSharedPreferences("mc", Context.MODE_PRIVATE).getBoolean("liveStream", true);
    }

    static void setLive(Context c, boolean on) {
        c.getSharedPreferences("mc", Context.MODE_PRIVATE).edit().putBoolean("liveStream", on).apply();
    }

    static void setEngine(Context c, String e) {
        c.getSharedPreferences("mc", Context.MODE_PRIVATE).edit().putString("engine2", e).apply();
    }
}
