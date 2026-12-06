package dev.mobilecodex;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

/** Which installed app a name means, which schemes may reach the phone, which https links open an app. */
public class AppMatchTest {
    private static final List<String[]> APPS = Arrays.asList(
            new String[]{"WhatsApp", "com.whatsapp"},
            new String[]{"WhatsApp Business", "com.whatsapp.w4b"},
            new String[]{"Spotify", "com.spotify.music"},
            new String[]{"Google Maps", "com.google.android.apps.maps"},
            new String[]{"Waze", "com.waze"});

    @Test public void exactLabelWinsOverPrefix() {
        List<String[]> r = AppMatch.find(APPS, "whatsapp");
        assertEquals(1, r.size());
        assertEquals("com.whatsapp", r.get(0)[1]);
    }

    @Test public void caseInsensitiveAndTrimmed() {
        assertEquals("com.spotify.music", AppMatch.find(APPS, "  SPOTIFY ").get(0)[1]);
    }

    @Test public void exactPackage() {
        List<String[]> r = AppMatch.find(APPS, "com.whatsapp.w4b");
        assertEquals(1, r.size());
        assertEquals("WhatsApp Business", r.get(0)[0]);
    }

    @Test public void prefixThenContains() {
        assertEquals("com.google.android.apps.maps", AppMatch.find(APPS, "google").get(0)[1]);
        assertEquals("com.google.android.apps.maps", AppMatch.find(APPS, "maps").get(0)[1]);
    }

    @Test public void ambiguousAndMissing() {
        assertEquals(2, AppMatch.find(APPS, "whats").size());
        assertTrue(AppMatch.find(APPS, "telegram").isEmpty());
        assertTrue(AppMatch.find(APPS, "").isEmpty());
        assertTrue(AppMatch.find(APPS, null).isEmpty());
    }

    @Test public void phoneSchemes() {
        assertTrue(AppMatch.phoneScheme("whatsapp://send?text=hi"));
        assertTrue(AppMatch.phoneScheme("tel:+15551234"));
        assertTrue(AppMatch.phoneScheme("SPOTIFY:track:1"));
        assertFalse(AppMatch.phoneScheme("intent://x#Intent;end"));
        assertFalse(AppMatch.phoneScheme("content://x/y"));
        assertFalse(AppMatch.phoneScheme("javascript:alert(1)"));
        assertFalse(AppMatch.phoneScheme("file:///etc/passwd"));
        assertFalse(AppMatch.phoneScheme("weird:thing"));
        assertFalse(AppMatch.phoneScheme("/home/codex1/x"));
    }

    @Test public void whatsappLinksOpenTheApp() {
        assertTrue(AppMatch.appLink("https://wa.me/15551234?text=hi"));
        assertTrue(AppMatch.appLink("https://api.whatsapp.com/send?phone=1"));
        assertTrue(AppMatch.appLink("HTTPS://WA.ME/1"));
        assertFalse(AppMatch.appLink("https://example.com/wa.me/1"));
        assertFalse(AppMatch.appLink("https://www.whatsapp.com/"));
    }

    @Test public void tsvLineIsOneCleanLine() {
        assertEquals("A B\tcom.x\n", AppMatch.tsvLine("A\tB\n", " com.x "));
    }
}
