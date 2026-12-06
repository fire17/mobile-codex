package dev.mobilecodex;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure logic behind "open an app on the phone" (no Android, JVM-tested): which installed app a name means, and
 * which non-web schemes may be handed to the phone. Apps are {label, package} pairs from the launcher list.
 */
final class AppMatch {
    private AppMatch() {}

    /** The custom schemes of common apps that go straight to the phone (ACTION_VIEW); anything else is refused. */
    static final String[] PHONE_SCHEMES = {
            "mailto", "tel", "sms", "smsto", "mms", "geo", "market",
            "whatsapp", "tg", "spotify", "waze", "youtube", "vnd.youtube", "fb", "instagram", "twitter",
            "zoommtg", "zoomus", "msteams", "slack", "skype", "viber", "signal", "sgnl", "maps", "comgooglemaps",
            "google.navigation"};

    static boolean phoneScheme(String t) {
        int c = t == null ? -1 : t.indexOf(':');
        if (c <= 0) return false;
        String s = t.substring(0, c).toLowerCase(Locale.ROOT);
        for (String p : PHONE_SCHEMES) if (p.equals(s)) return true;
        return false;
    }

    /** https links an installed app opens better than a browser page: WhatsApp chats first. */
    static boolean appLink(String url) {
        String l = url == null ? "" : url.toLowerCase(Locale.ROOT);
        return l.startsWith("https://wa.me/") || l.startsWith("http://wa.me/")
                || l.startsWith("https://api.whatsapp.com/") || l.startsWith("https://chat.whatsapp.com/")
                || l.startsWith("https://web.whatsapp.com/send");
    }

    /**
     * The apps a query means, best first: exact package, exact label, label starts with it, label or package contains
     * it (all case-insensitive). One result = launch it; several = ambiguous (the caller lists them); none = not found.
     */
    static List<String[]> find(List<String[]> apps, String query) {
        List<String[]> out = new ArrayList<>();
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty() || apps == null) return out;
        for (String[] a : apps) if (a[1].equalsIgnoreCase(q)) { out.add(a); return out; }
        for (int pass = 0; pass < 3 && out.isEmpty(); pass++) {
            for (String[] a : apps) {
                String label = a[0].toLowerCase(Locale.ROOT), pkg = a[1].toLowerCase(Locale.ROOT);
                boolean hit = pass == 0 ? label.equals(q)
                        : pass == 1 ? label.startsWith(q)
                        : label.contains(q) || pkg.contains(q);
                if (hit) out.add(a);
            }
        }
        return out;
    }

    /** One line of apps.tsv: label TAB package (tabs/newlines in a label become spaces). */
    static String tsvLine(String label, String pkg) {
        return clean(label) + "\t" + clean(pkg) + "\n";
    }

    private static String clean(String s) { return s == null ? "" : s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim(); }
}
