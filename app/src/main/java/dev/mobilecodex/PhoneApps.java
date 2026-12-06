package dev.mobilecodex;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The phone's launchable apps, for Codex: `mc-app list` reads $HOME/.mc-open/apps.tsv (written here, per account,
 * mode 0600 + proot owner record), `mc-app open <name>` drops "app:<name>" into the outbox and Opener calls launch().
 * Only ever a launcher intent for an installed package: nothing from the guest becomes an arbitrary Intent.
 */
final class PhoneApps {
    private PhoneApps() {}

    /** {label, package} for every app with a launcher entry, sorted by label. */
    static List<String[]> list(Context c) {
        List<String[]> out = new ArrayList<>();
        try {
            PackageManager pm = c.getPackageManager();
            Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> ris = pm.queryIntentActivities(main, 0);
            java.util.HashSet<String> seen = new java.util.HashSet<>();
            for (ResolveInfo ri : ris) {
                String pkg = ri.activityInfo.packageName;
                if (pkg.equals(c.getPackageName()) || !seen.add(pkg)) continue;
                CharSequence l = ri.loadLabel(pm);
                out.add(new String[]{l == null ? pkg : l.toString(), pkg});
            }
        } catch (Exception ignored) {}
        Collections.sort(out, (a, b) -> a[0].compareToIgnoreCase(b[0]));
        return out;
    }

    /** Writes apps.tsv into each account's outbox dir (only that account can read it). Cheap; called on every start. */
    static void publish(Context c) {
        List<String[]> apps = list(c);
        StringBuilder sb = new StringBuilder();
        for (String[] a : apps) sb.append(AppMatch.tsvLine(a[0], a[1]));
        byte[] data = sb.toString().getBytes(StandardCharsets.UTF_8);
        for (Profile p : Profile.load(c)) {
            File dir = OpenPath.within(p.hostHome(c), ".mc-open");
            if (dir == null || !dir.isDirectory()) continue;
            File f = new File(dir, "apps.tsv"), tmp = new File(dir, "apps.tsv.new");
            try (OutputStream o = new FileOutputStream(tmp)) { o.write(data); } catch (Exception e) { tmp.delete(); continue; }
            if (!tmp.renameTo(f)) { tmp.delete(); continue; }
            // proot ownership record: 0600, owned by this account (uid = gid = 10000 + n)
            String id = String.valueOf(10000 + p.n);
            try (OutputStream o = new FileOutputStream(new File(dir, ".proot-meta-file.apps.tsv"))) {
                o.write(("600\n" + id + "\n" + id + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {}
        }
    }

    /** Launches the app a name/package means; toasts when none or several match. Main thread. */
    static boolean launch(Context c, Profile p, String query) {
        List<String[]> hits = AppMatch.find(list(c), query);
        if (hits.isEmpty()) { Ui.toast(c, "No app called \"" + query + "\" on this phone"); return false; }
        if (hits.size() > 1) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < hits.size() && i < 4; i++) sb.append(i == 0 ? "" : ", ").append(hits.get(i)[0]);
            Ui.toast(c, "Which one? " + sb);
            return false;
        }
        String[] a = hits.get(0);
        Intent i = c.getPackageManager().getLaunchIntentForPackage(a[1]);
        if (i == null) { Ui.toast(c, "Can't open " + a[0]); return false; }
        try {
            c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            Ui.toast(c, "Can't open " + a[0]);
            return false;
        }
        if (p != null) Opener.history(c).record(p.n, "app:" + a[1], a[0], "app", System.currentTimeMillis());
        return true;
    }
}
