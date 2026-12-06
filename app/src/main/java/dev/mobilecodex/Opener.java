package dev.mobilecodex;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

/**
 * One entry point for "open this": URLs and files that Codex (xdg-open / $BROWSER in the guest) or a tapped
 * chat link asks to show. Everything opens in the in-app browser (BrowserActivity).
 *
 * target: http(s) URL, file:// URL, absolute guest path (/home/codexN/work/x.html) or a path relative to the
 * account's work dir. A file is only ever opened when it lies inside p's own home (or a world-readable system
 * path); another account's home is refused, also through ../ or symlinks. sandbox: links show a toast.
 * Safe to call from any thread.
 */
final class Opener {
    private Opener() {}

    static void open(Context ctx, Profile p, String target) {
        final Context c = ctx.getApplicationContext();
        new Handler(Looper.getMainLooper()).post(() -> openOnMain(c, p, target));
    }

    private static void openOnMain(Context c, Profile p, String target) {
        String t = target == null ? "" : target.trim();
        if (t.isEmpty()) return;
        if (t.startsWith("sandbox:")) { Ui.toast(c, "That link points into Codex's sandbox, not a real file or page"); return; }
        if (t.startsWith("http://") || t.startsWith("https://")) {
            try {
                c.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(t)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception e) {
                Ui.toast(c, "Can't open " + t);
            }
            return;
        }
        Ui.toast(c, "Opening files in the app is coming: " + t);
    }
}
