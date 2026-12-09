package dev.mobilecodex;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

/** Synthetic values only. Edits must preserve every untouched field and never echo a key in failures. */
public class CpaProviderEditsTest {
    private static CpaProviderGroups codex() throws Exception {
        JSONObject group = new JSONObject().put("name", "CPA_SYNTHETIC_GROUP").put("base-url", "https://synthetic.invalid/v1")
                .put("priority", 7).put("headers", new JSONObject().put("X-CPA-SYNTHETIC", "kept"))
                .put("models", new JSONArray().put(new JSONObject().put("name", "CPA_SYNTHETIC_MODEL")))
                .put("CPA_SYNTHETIC_UNKNOWN", JSONObject.NULL)
                .put("keys", new JSONArray().put(new JSONObject().put("api-key", "CPA_SYNTHETIC_KEY_0001").put("prefix", JSONObject.NULL)));
        return CpaProviderGroups.fromDraft(CpaProviderRules.Family.CODEX, new JSONArray().put(group));
    }
    private static void fails(CpaProviderEdits.Code code, Runnable edit) {
        try { edit.run(); fail("expected " + code); }
        catch (CpaProviderEdits.Failure e) {
            assertEquals(code, e.code); assertFalse(e.toString().contains("CPA_SYNTHETIC")); assertFalse(e.toString().contains("http"));
        }
    }
    @Test public void renameAndBaseUrlPreserveEveryUntouchedField() throws Exception {
        CpaProviderGroups before = codex();
        CpaProviderGroups after = CpaProviderEdits.setBaseUrl(CpaProviderEdits.renameGroup(before, 0, "  CPA_SYNTHETIC_RENAMED "), 0, "http://127.0.0.1:9/v1");
        JSONObject group = after.export().getJSONObject(0);
        assertEquals("CPA_SYNTHETIC_RENAMED", group.getString("name"));
        assertEquals("http://127.0.0.1:9/v1", group.getString("base-url"));
        assertEquals(7, group.getInt("priority"));
        assertEquals("kept", group.getJSONObject("headers").getString("X-CPA-SYNTHETIC"));
        assertEquals("CPA_SYNTHETIC_MODEL", group.getJSONArray("models").getJSONObject(0).getString("name"));
        assertTrue(group.has("CPA_SYNTHETIC_UNKNOWN")); assertTrue(group.isNull("CPA_SYNTHETIC_UNKNOWN"));
        assertTrue(group.getJSONArray("keys").getJSONObject(0).isNull("prefix")); // key null = inherit, kept
        assertEquals("CPA_SYNTHETIC_GROUP", before.export().getJSONObject(0).getString("name")); // input untouched
        JSONObject cleared = CpaProviderEdits.setBaseUrl(after, 0, "  ").export().getJSONObject(0);
        assertFalse(cleared.has("base-url"));
    }
    @Test public void addAndRemoveGroupsAndKeysAreImmutableAndCounted() throws Exception {
        CpaProviderGroups base = codex();
        CpaProviderGroups added = CpaProviderEdits.addGroup(base, "CPA_SYNTHETIC_NEW", "", "CPA_SYNTHETIC_KEY_0002");
        assertEquals(2, added.groups); assertEquals(2, added.keyEntries); assertEquals(1, base.groups);
        JSONObject fresh = added.export().getJSONObject(1);
        assertFalse(fresh.has("base-url")); assertEquals(1, fresh.getJSONArray("keys").length());
        assertFalse(fresh.getJSONArray("keys").getJSONObject(0).has("base-url")); // base-url never on a key
        CpaProviderGroups empty = CpaProviderEdits.addGroup(base, "CPA_SYNTHETIC_EMPTY", null, "");
        assertEquals(0, empty.export().getJSONObject(1).getJSONArray("keys").length()); // keys list always present
        CpaProviderGroups more = CpaProviderEdits.addKey(added, 0, " CPA_SYNTHETIC_KEY_0003 ");
        assertEquals(3, more.keyEntries);
        assertEquals("CPA_SYNTHETIC_KEY_0003", more.export().getJSONObject(0).getJSONArray("keys").getJSONObject(1).getString("api-key"));
        CpaProviderGroups fewer = CpaProviderEdits.removeKey(more, 0, 0);
        assertEquals(2, fewer.keyEntries);
        assertEquals("CPA_SYNTHETIC_KEY_0003", fewer.export().getJSONObject(0).getJSONArray("keys").getJSONObject(0).getString("api-key"));
        CpaProviderGroups gone = CpaProviderEdits.removeGroup(fewer, 0);
        assertEquals(1, gone.groups); assertEquals("CPA_SYNTHETIC_NEW", gone.export().getJSONObject(0).getString("name"));
        assertEquals(0, CpaProviderEdits.removeGroup(gone, 0).groups);
    }
    @Test public void invalidInputsFailWithFixedCodesAndNoValues() throws Exception {
        CpaProviderGroups base = codex();
        fails(CpaProviderEdits.Code.BLANK_NAME, () -> CpaProviderEdits.renameGroup(base, 0, "   "));
        fails(CpaProviderEdits.Code.BLANK_NAME, () -> CpaProviderEdits.renameGroup(base, 0, "CPA_SYNTHETIC\nNAME"));
        for (String url : new String[]{"ftp://synthetic.invalid", "synthetic.invalid", "https://", "https://CPA_SYNTHETIC host", "https://x\u0001y"})
            fails(CpaProviderEdits.Code.INVALID_URL, () -> CpaProviderEdits.setBaseUrl(base, 0, url));
        // trim() strips edge whitespace/control chars, so a padded valid URL is accepted cleaned, not rejected.
        assertEquals("https://x", CpaProviderEdits.setBaseUrl(base, 0, " https://x\u0000 ").export().getJSONObject(0).getString("base-url"));
        fails(CpaProviderEdits.Code.BLANK_KEY, () -> CpaProviderEdits.addKey(base, 0, "  "));
        fails(CpaProviderEdits.Code.INVALID_KEY, () -> CpaProviderEdits.addKey(base, 0, "CPA_SYNTHETIC KEY"));
        fails(CpaProviderEdits.Code.DUPLICATE_KEY, () -> CpaProviderEdits.addKey(base, 0, "CPA_SYNTHETIC_KEY_0001"));
        fails(CpaProviderEdits.Code.INVALID_INDEX, () -> CpaProviderEdits.renameGroup(base, 1, "CPA_SYNTHETIC_X"));
        fails(CpaProviderEdits.Code.INVALID_INDEX, () -> CpaProviderEdits.removeGroup(base, -1));
        fails(CpaProviderEdits.Code.INVALID_INDEX, () -> CpaProviderEdits.removeKey(base, 0, 1));
        CpaProviderGroups openai = CpaProviderGroups.fromDraft(CpaProviderRules.Family.OPENAI, new JSONArray()
                .put(new JSONObject().put("name", "CPA_SYNTHETIC_COMPAT").put("base-url", "https://synthetic.invalid").put("keys", new JSONArray())));
        fails(CpaProviderEdits.Code.INVALID_URL, () -> CpaProviderEdits.setBaseUrl(openai, 0, ""));
    }
    @Test public void viewsAndMasksNeverRevealFullKeys() throws Exception {
        CpaProviderGroups base = CpaProviderEdits.addKey(codex(), 0, "CPA_S");
        CpaProviderEdits.GroupView view = CpaProviderEdits.view(base, 0);
        assertEquals("CPA_SYNTHETIC_GROUP", view.name); assertEquals(2, view.keys); assertFalse(view.disabled);
        assertFalse(view.toString().contains("CPA_SYNTHETIC"));
        assertEquals("••••0001", CpaProviderEdits.maskedKey(base, 0, 0));
        assertEquals("••••", CpaProviderEdits.maskedKey(base, 0, 1)); // short keys fully masked
        assertFalse(CpaProviderEdits.maskedKey(base, 0, 0).contains("CPA_SYNTHETIC"));
    }
}
