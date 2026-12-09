package dev.mobilecodex;

import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

/** Synthetic values only. Allowlisted extraction, strict typing, bounded writes and masked display. */
public class CpaSettingsTest {
    private static JSONObject config() throws Exception {
        return new JSONObject()
                .put("management", new JSONObject().put("secret-key", "CPA_SYNTHETIC_SECRET"))
                .put("routing", new JSONObject()
                        .put("retry", new JSONObject().put("request-retry", 3).put("max-retry-interval", 30))
                        .put("cooldown", new JSONObject().put("disable-cooling", true)))
                .put("observability", new JSONObject().put("logs", new JSONObject().put("debug", false).put("logs-max-total-size-mb", 0)))
                .put("requests", new JSONObject().put("proxy-url", "socks5://CPA_SYNTHETIC_USER:CPA_SYNTHETIC_PASS@127.0.0.1:1080"));
    }
    private static void fails(CpaSettings.Code code, Runnable r) {
        try { r.run(); fail("expected " + code); }
        catch (CpaSettings.Failure e) { assertEquals(code, e.code); assertFalse(e.toString().contains("CPA_SYNTHETIC")); }
    }
    @Test public void extractsOnlyAllowlistedTypedValuesAndMarksAbsentAsDefault() throws Exception {
        CpaSettings s = CpaSettings.fromConfig(config());
        assertEquals(3L, s.value(CpaSettings.Setting.REQUEST_RETRY));
        assertEquals(30L, s.value(CpaSettings.Setting.MAX_RETRY_INTERVAL));
        assertEquals(Boolean.TRUE, s.value(CpaSettings.Setting.DISABLE_COOLING));
        assertEquals(Boolean.FALSE, s.value(CpaSettings.Setting.DEBUG));
        assertEquals(0L, s.value(CpaSettings.Setting.LOGS_MAX_TOTAL_SIZE_MB)); // explicit 0 is not "default"
        assertFalse(s.present(CpaSettings.Setting.MAX_RETRY_CREDENTIALS));
        assertEquals("Core default", s.display(CpaSettings.Setting.MAX_RETRY_CREDENTIALS));
        assertEquals("On", s.display(CpaSettings.Setting.DISABLE_COOLING));
        assertEquals("socks5://••••@127.0.0.1:1080", s.display(CpaSettings.Setting.PROXY_URL));
        assertFalse(s.toString().contains("CPA_SYNTHETIC"));
        assertEquals(12, CpaSettings.all().size());
        assertEquals("Core default", CpaSettings.fromConfig(new JSONObject()).display(CpaSettings.Setting.DEBUG));
    }
    @Test public void wrongTypesAreMalformedNeverCoerced() throws Exception {
        for (Object bad : new Object[]{"3", 3.5, true}) {
            JSONObject root = new JSONObject().put("routing", new JSONObject().put("retry", new JSONObject().put("request-retry", bad)));
            try { CpaSettings.fromConfig(root); fail(); }
            catch (CpaProviderOverview.Failure e) { assertEquals(CpaProviderOverview.Reason.MALFORMED, e.reason); }
        }
        JSONObject root = new JSONObject().put("observability", new JSONObject().put("logs", new JSONObject().put("debug", "true")));
        try { CpaSettings.fromConfig(root); fail(); }
        catch (CpaProviderOverview.Failure e) { assertEquals(CpaProviderOverview.Reason.MALFORMED, e.reason); }
        JSONObject nullValue = new JSONObject().put("observability", new JSONObject().put("logs", new JSONObject().put("debug", JSONObject.NULL)));
        assertFalse(CpaSettings.fromConfig(nullValue).present(CpaSettings.Setting.DEBUG));
    }
    @Test public void writesAreTypedBoundedAndExactJson() {
        assertEquals("true", new String(CpaSettings.bool(CpaSettings.Setting.DEBUG, true).body()));
        assertEquals("0", new String(CpaSettings.integer(CpaSettings.Setting.REQUEST_RETRY, " 0 ").body()));
        assertEquals("1000000", new String(CpaSettings.integer(CpaSettings.Setting.REQUEST_RETRY, "1000000").body()));
        assertEquals("\"\"", new String(CpaSettings.proxy(CpaSettings.Setting.PROXY_URL, "  ").body()));
        assertEquals("\"http://127.0.0.1:8080\"", new String(CpaSettings.proxy(CpaSettings.Setting.PROXY_URL, "http://127.0.0.1:8080").body()));
        fails(CpaSettings.Code.NEGATIVE_INTEGER, () -> CpaSettings.integer(CpaSettings.Setting.REQUEST_RETRY, "-1"));
        fails(CpaSettings.Code.TOO_LARGE, () -> CpaSettings.integer(CpaSettings.Setting.REQUEST_RETRY, "1000001"));
        fails(CpaSettings.Code.TOO_LARGE, () -> CpaSettings.integer(CpaSettings.Setting.REQUEST_RETRY, "99999999999"));
        for (String bad : new String[]{"", "1.5", "1e3", "CPA_SYNTHETIC", "0x10"})
            fails(CpaSettings.Code.INVALID_INTEGER, () -> CpaSettings.integer(CpaSettings.Setting.REQUEST_RETRY, bad));
        for (String bad : new String[]{"ftp://x", "127.0.0.1:8080", "http://", "http://CPA_SYNTHETIC host", "http://x\u0001y"})
            fails(CpaSettings.Code.INVALID_URL, () -> CpaSettings.proxy(CpaSettings.Setting.PROXY_URL, bad));
        fails(CpaSettings.Code.WRONG_KIND, () -> CpaSettings.bool(CpaSettings.Setting.REQUEST_RETRY, true));
        fails(CpaSettings.Code.WRONG_KIND, () -> CpaSettings.integer(CpaSettings.Setting.DEBUG, "1"));
        fails(CpaSettings.Code.WRONG_KIND, () -> CpaSettings.proxy(CpaSettings.Setting.DEBUG, ""));
        assertFalse(CpaSettings.proxy(CpaSettings.Setting.PROXY_URL, "http://CPA_SYNTHETIC_U:P@h").toString().contains("CPA_SYNTHETIC"));
    }
    @Test public void maskUserInfoOnlyHidesCredentials() {
        assertEquals("http://••••@h:1/p@x", CpaSettings.maskUserInfo("http://u:p@h:1/p@x"));
        assertEquals("http://h:1/p@x", CpaSettings.maskUserInfo("http://h:1/p@x")); // '@' in path is not userinfo
        assertEquals("http://h", CpaSettings.maskUserInfo("http://h"));
    }
}
