package dev.mobilecodex;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.IOException;
import java.util.Locale;

/**
 * One entry point for "open this": URLs and files that Codex (xdg-open / $BROWSER in the guest) or a tapped
 * chat link asks to show. Everything opens in the in-app browser (BrowserActivity).
 *
 * target: http(s) URL, file:// URL, absolute guest path (/home/codexN/work/x.html) or a path relative to the
 * account's work dir. A file is only ever opened when it lies inside p's own home; anything else (another
 * account's home, /etc, /tmp, also through ../ or symlinks) is refused with a toast. sandbox: links show a toast.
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
        String low = t.toLowerCase(Locale.ROOT);
        if (low.startsWith("sandbox:")) { Ui.toast(c, "That link points into Codex's sandbox, not a real file or page"); return; }
        if (OpenPath.isWeb(t)) { BrowserActivity.openUrl(c, OpenPath.webUrl(t)); return; }
        if (OpenPath.hasOtherScheme(t)) {
            if (low.startsWith("javascript:") || low.startsWith("data:") || low.startsWith("intent:") || low.startsWith("content:")) {
                Ui.toast(c, "Not opened: " + clip(t));
                return;
            }
            try { // mailto:, tel:, geo:, market:, ...: whatever app handles it
                c.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(t)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception e) {
                Ui.toast(c, "No app can open " + clip(t));
            }
            return;
        }
        if (p == null) { Ui.toast(c, "Open an account first: " + clip(t)); return; }
        String gp = OpenPath.guestPath(t, p.workDir());
        File home;
        try { home = p.hostHome(c).getCanonicalFile(); } catch (IOException e) { Ui.toast(c, "Can't open " + clip(t)); return; }
        File f = OpenPath.confine(home, p.home(), gp);
        if (f == null) { Ui.toast(c, "Not opened: only files inside " + p.home() + " can be opened (" + clip(t) + ")"); return; }
        if (!f.exists()) { Ui.toast(c, "No such file: " + clip(gp)); return; }
        String rel = f.getPath().substring(home.getPath().length());
        for (String seg : rel.split("/")) {
            if (seg.startsWith(".")) { Ui.toast(c, "Hidden files and folders are not opened: " + clip(gp)); return; }
        }
        if (f.isFile() && !OpenPath.inBrowser(f.getName())) { OpenProvider.view(c, f, null); return; } // PDF, zip, docx, apk...
        BrowserActivity.openFile(c, p.n, rel);
    }

    private static String clip(String s) { return s == null ? "" : s.length() > 120 ? s.substring(0, 117) + "…" : s; }
}
