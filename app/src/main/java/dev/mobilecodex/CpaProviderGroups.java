package dev.mobilecodex;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * One provider family's group list (pinned core 4b6f627 config_v8.go: api-keys/&lt;section&gt;).
 * SECRET-BEARING: core JSON reads do not redact provider keys. Never log or render raw JSON;
 * toString is counts-only. Stored as a private string so every export is an independent copy.
 */
final class CpaProviderGroups {
    /** Body cap for one family write; the transport separately caps every response body. */
    static final int MAX_BODY_BYTES = 1048576;
    final CpaProviderRules.Family family;
    final int groups, keyEntries;
    private final String json;
    private CpaProviderGroups(CpaProviderRules.Family family, JSONArray values, int keyEntries) {
        this.family = family; this.groups = values.length(); this.keyEntries = keyEntries;
        this.json = values.toString();
    }
    /** Extract from an already identity-checked full config. Absent section = empty family. */
    static CpaProviderGroups fromConfig(JSONObject root, CpaProviderRules.Family family) {
        if (family == null) throw new CpaProviderOverview.Failure(CpaProviderOverview.Reason.MALFORMED);
        CpaProviderOverview.fromConfig(root); // same strict whole-section validation as the overview
        JSONObject upstream = root.optJSONObject("api-keys");
        String section = CpaProviderOverview.configSection(family);
        if (upstream == null || !upstream.has(section)) return new CpaProviderGroups(family, new JSONArray(), 0);
        return fromDraft(family, (JSONArray) upstream.opt(section));
    }
    /** Validate a caller-built replacement list. Copies the input; later caller edits cannot leak in. */
    static CpaProviderGroups fromDraft(CpaProviderRules.Family family, JSONArray values) {
        if (family == null || values == null) throw new CpaProviderOverview.Failure(CpaProviderOverview.Reason.MALFORMED);
        if (values.length() > CpaProviderOverview.MAX_GROUPS) throw new CpaProviderOverview.Failure(CpaProviderOverview.Reason.TOO_LARGE);
        int entries = 0;
        for (int group = 0; group < values.length(); group++) {
            Object item = values.opt(group);
            if (!(item instanceof JSONObject)) throw new CpaProviderOverview.Failure(CpaProviderOverview.Reason.MALFORMED);
            Object keys = ((JSONObject) item).opt("keys");
            if (!(keys instanceof JSONArray)) throw new CpaProviderOverview.Failure(CpaProviderOverview.Reason.MALFORMED);
            JSONArray keyList = (JSONArray) keys;
            if (keyList.length() > CpaProviderOverview.MAX_KEY_ENTRIES - entries)
                throw new CpaProviderOverview.Failure(CpaProviderOverview.Reason.TOO_LARGE);
            entries += keyList.length();
            for (int key = 0; key < keyList.length(); key++)
                if (!(keyList.opt(key) instanceof JSONObject)) throw new CpaProviderOverview.Failure(CpaProviderOverview.Reason.MALFORMED);
        }
        CpaProviderGroups copy;
        try { copy = new CpaProviderGroups(family, new JSONArray(values.toString()), entries); }
        // Android's org.json declares a checked JSONException; the JVM test library's is unchecked.
        catch (Exception e) { throw new CpaProviderOverview.Failure(CpaProviderOverview.Reason.MALFORMED); }
        if (copy.json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_BODY_BYTES)
            throw new CpaProviderOverview.Failure(CpaProviderOverview.Reason.TOO_LARGE);
        return copy;
    }
    /** Independent deep copy for editing. Private data: never log or render it raw. */
    JSONArray export() {
        // json was produced by JSONArray.toString() at construction, so a parse failure is a broken invariant.
        try { return new JSONArray(json); }
        catch (Exception e) { throw new IllegalStateException("CPA_PROVIDER_GROUPS_COPY"); }
    }
    byte[] body() { return json.getBytes(java.nio.charset.StandardCharsets.UTF_8); }
    @Override public String toString() { return "CpaProviderGroups[" + family.name() + ",groups=" + groups + ",keyEntries=" + keyEntries + "]"; }
}
