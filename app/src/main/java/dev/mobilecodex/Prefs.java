package dev.mobilecodex;

import android.content.Context;

/** App settings (SharedPreferences "mc"). */
final class Prefs {
    private Prefs() {}

    /** "simple" (default) or "appserver". */
    static String engine(Context c) {
        return c.getSharedPreferences("mc", Context.MODE_PRIVATE).getString("engine", "simple");
    }

    static void setEngine(Context c, String e) {
        c.getSharedPreferences("mc", Context.MODE_PRIVATE).edit().putString("engine", e).apply();
    }
}
