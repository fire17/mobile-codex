package dev.mobilecodex;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.util.Arrays;
import static org.junit.Assert.*;

/** Synthetic parser fixtures only; not original core execution or native/provider proof. */
public class CpaProviderOverviewTest {
    private static final String[] SECTIONS = {"codex", "openai-compatibility", "claude", "gemini", "interactions", "vertex", "xai", "meta"};
    private static JSONObject group(int entries) throws Exception {
        JSONArray keys = new JSONArray();
        for (int i = 0; i < entries; i++) keys.put(new JSONObject().put("api-key", "CPA_SYNTHETIC_PROVIDER_KEY_" + i)
                .put("headers", new JSONObject().put("X-Synthetic", "CPA_SYNTHETIC_HEADER")));
        return new JSONObject().put("name", "CPA_SYNTHETIC_GROUP").put("base-url", "https://synthetic.invalid/private")
                .put("keys", keys);
    }
    private static void reject(JSONObject root, CpaProviderOverview.Reason reason) {
        try { CpaProviderOverview.fromConfig(root); fail("Malformed/capped synthetic provider shape accepted"); }
        catch (CpaProviderOverview.Failure failure) {
            assertEquals(reason, failure.reason);
            assertEquals("CPA_PROVIDER_OVERVIEW_" + reason.name(), failure.getMessage());
            assertEquals(failure.getMessage(), failure.toString());
            assertNull(failure.getCause());
        }
    }
    @Test public void eightCanonicalFamiliesCountConfiguredGroupsAndKeysIncludingDisabledOpenai() throws Exception {
        JSONObject upstream = new JSONObject();
        for (int i = 0; i < SECTIONS.length; i++) {
            JSONObject group = group(i % 3 + 1);
            if (i == 1) group.put("disabled", true); // pinned OpenAICompatibility.Disabled, not inferred usability
            upstream.put(SECTIONS[i], new JSONArray().put(group));
        }
        upstream.getJSONArray("codex").put(group(0)); // configured empty group is still a group
        JSONObject root = new JSONObject().put("api-keys", upstream).put("access", new JSONObject()
                .put("api-keys", new JSONArray().put("CPA_SYNTHETIC_CLIENT_ONLY")));
        CpaProviderOverview overview = CpaProviderOverview.fromConfig(root);
        assertEquals(8, overview.families.size()); assertEquals(9, overview.totalGroups); assertEquals(15, overview.totalKeyEntries);
        assertEquals(Arrays.asList(CpaProviderRules.Family.values()), Arrays.asList(overview.families.stream()
                .map(row -> row.family).toArray(CpaProviderRules.Family[]::new)));
        for (int i = 0; i < SECTIONS.length; i++) {
            assertEquals(i == 0 ? 2 : 1, overview.families.get(i).groups);
            assertEquals(i % 3 + 1, overview.families.get(i).keyEntries);
        }
    }
    @Test public void absentUpstreamFamiliesAreEmptyNotClientAccessKeys() throws Exception {
        for (JSONObject root : Arrays.asList(new JSONObject(), new JSONObject().put("api-keys", new JSONObject()),
                new JSONObject().put("access", new JSONObject().put("api-keys", new JSONArray().put("CPA_SYNTHETIC_CLIENT_ONLY"))))) {
            CpaProviderOverview overview = CpaProviderOverview.fromConfig(root);
            assertEquals(8, overview.families.size()); assertEquals(0, overview.totalGroups); assertEquals(0, overview.totalKeyEntries);
            for (CpaProviderOverview.FamilyCount row : overview.families) { assertEquals(0, row.groups); assertEquals(0, row.keyEntries); }
        }
    }
    @Test public void explicitNullOrWrongCollectionShapeIsNotFakedAsEmpty() throws Exception {
        reject(null, CpaProviderOverview.Reason.MALFORMED);
        for (Object bad : Arrays.asList(JSONObject.NULL, new JSONArray(), "CPA_SYNTHETIC_SCALAR", 1, false))
            reject(new JSONObject().put("api-keys", bad), CpaProviderOverview.Reason.MALFORMED);
        for (String section : SECTIONS) for (Object bad : Arrays.asList(JSONObject.NULL, new JSONObject(), "CPA_SYNTHETIC_SCALAR", 1, false))
            reject(new JSONObject().put("api-keys", new JSONObject().put(section, bad)), CpaProviderOverview.Reason.MALFORMED);
    }
    @Test public void malformedGroupKeysOrElementRejectsEntireSnapshot() throws Exception {
        for (Object badGroup : Arrays.asList(JSONObject.NULL, "CPA_SYNTHETIC_BAD_GROUP", new JSONArray(), 1))
            reject(new JSONObject().put("api-keys", new JSONObject().put("codex", new JSONArray().put(badGroup))), CpaProviderOverview.Reason.MALFORMED);
        for (Object badKeys : Arrays.asList(JSONObject.NULL, "CPA_SYNTHETIC_BAD_KEYS", new JSONObject(),
                new JSONArray().put("CPA_SYNTHETIC_BAD_ENTRY"), new JSONArray().put(JSONObject.NULL), new JSONArray().put(new JSONArray()))) {
            JSONObject upstream = new JSONObject().put("codex", new JSONArray().put(group(1)))
                    .put("meta", new JSONArray().put(new JSONObject().put("keys", badKeys)));
            reject(new JSONObject().put("api-keys", upstream), CpaProviderOverview.Reason.MALFORMED);
        }
        reject(new JSONObject().put("api-keys", new JSONObject().put("codex", new JSONArray().put(new JSONObject()))), CpaProviderOverview.Reason.MALFORMED);
    }
    @Test public void inventedFamiliesAndLegacyWireAliasesAreRejectedNotCounted() throws Exception {
        for (String unknown : Arrays.asList("deepseek", "zai", "codex-api-key", "api-key-entries"))
            reject(new JSONObject().put("api-keys", new JSONObject().put(unknown, new JSONArray().put(group(1)))), CpaProviderOverview.Reason.MALFORMED);
        // Such display labels may live inside a SOURCE-SUPPORTED OpenAI group; no invented family.
        JSONObject compatible = group(1).put("name", "CPA_SYNTHETIC_DEEPSEEK_LABEL");
        CpaProviderOverview overview = CpaProviderOverview.fromConfig(new JSONObject().put("api-keys",
                new JSONObject().put("openai-compatibility", new JSONArray().put(compatible))));
        assertEquals(CpaProviderRules.Family.OPENAI, overview.families.get(1).family); assertEquals(1, overview.totalGroups);
    }
    @Test public void immutableCountsDoNotRetainInputNamesUrlsHeadersKeysOrJson() throws Exception {
        JSONObject root = new JSONObject().put("api-keys", new JSONObject().put("codex", new JSONArray().put(group(2))));
        CpaProviderOverview overview = CpaProviderOverview.fromConfig(root);
        root.remove("api-keys");
        assertEquals(1, overview.totalGroups); assertEquals(2, overview.totalKeyEntries);
        try { overview.families.clear(); fail(); } catch (UnsupportedOperationException expected) { /* immutable */ }
        String diagnostic = overview.toString() + overview.families.toString();
        for (String secret : Arrays.asList("CPA_SYNTHETIC", "synthetic.invalid", "api-key", "headers", "base-url", "name"))
            assertFalse(diagnostic.contains(secret));
        for (Class<?> type : Arrays.asList(CpaProviderOverview.class, CpaProviderOverview.FamilyCount.class))
            for (java.lang.reflect.Field field : type.getDeclaredFields()) if (!java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                assertTrue(java.lang.reflect.Modifier.isFinal(field.getModifiers()));
                assertFalse(JSONObject.class.isAssignableFrom(field.getType())); assertFalse(JSONArray.class.isAssignableFrom(field.getType()));
                assertNotEquals(String.class, field.getType());
            }
    }
    private static JSONArray repeated(int count, Object item) { JSONArray out = new JSONArray(); for (int i = 0; i < count; i++) out.put(item); return out; }
    @Test public void totalGroupBudgetAcceptsExactAndRejectsOneMoreAcrossFamilies() throws Exception {
        JSONObject empty = group(0);
        JSONObject upstream = new JSONObject().put("codex", repeated(CpaProviderOverview.MAX_GROUPS / 2, empty))
                .put("claude", repeated(CpaProviderOverview.MAX_GROUPS / 2, empty));
        assertEquals(CpaProviderOverview.MAX_GROUPS, CpaProviderOverview.fromConfig(new JSONObject().put("api-keys", upstream)).totalGroups);
        upstream.put("meta", new JSONArray().put(empty));
        reject(new JSONObject().put("api-keys", upstream), CpaProviderOverview.Reason.TOO_LARGE);
        reject(new JSONObject().put("api-keys", new JSONObject().put("codex", repeated(CpaProviderOverview.MAX_GROUPS + 1, empty))), CpaProviderOverview.Reason.TOO_LARGE);
    }
    @Test public void totalKeyEntryBudgetAcceptsExactAndRejectsOneMoreAcrossFamilies() throws Exception {
        JSONObject group = new JSONObject().put("keys", repeated(CpaProviderOverview.MAX_KEY_ENTRIES / 2, new JSONObject()));
        JSONObject upstream = new JSONObject().put("codex", new JSONArray().put(group)).put("claude", new JSONArray().put(group));
        assertEquals(CpaProviderOverview.MAX_KEY_ENTRIES, CpaProviderOverview.fromConfig(new JSONObject().put("api-keys", upstream)).totalKeyEntries);
        upstream.put("meta", new JSONArray().put(group(1)));
        reject(new JSONObject().put("api-keys", upstream), CpaProviderOverview.Reason.TOO_LARGE);
        JSONObject tooMany = new JSONObject().put("keys", repeated(CpaProviderOverview.MAX_KEY_ENTRIES + 1, new JSONObject()));
        reject(new JSONObject().put("api-keys", new JSONObject().put("codex", new JSONArray().put(tooMany))), CpaProviderOverview.Reason.TOO_LARGE);
    }
}
