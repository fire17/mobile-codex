package dev.mobilecodex;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

/**
 * Counts ONLY, from pinned core 4b6f627 config_v8.go: v8KeyFamilies70-74,
 * expandV8Groups413-458 and groupLegacyKeys512-540. No secret-bearing JSON is retained.
 * Counts are configured records, INCLUDING disabled/empty records, not usable/healthy credentials.
 */
final class CpaProviderOverview {
    // App parsing budgets, not claimed upstream limits. Transport separately caps the whole body.
    static final int MAX_GROUPS = 4096, MAX_KEY_ENTRIES = 16384;
    enum Reason { MALFORMED, TOO_LARGE }
    static final class Failure extends IllegalArgumentException {
        final Reason reason;
        Failure(Reason reason) { super("CPA_PROVIDER_OVERVIEW_" + reason.name()); this.reason = reason; }
        @Override public String toString() { return getMessage(); }
    }
    static final class FamilyCount {
        final CpaProviderRules.Family family;
        final int groups, keyEntries;
        private FamilyCount(CpaProviderRules.Family family, int groups, int keyEntries) {
            this.family = family; this.groups = groups; this.keyEntries = keyEntries;
        }
        @Override public String toString() { return "CpaFamilyCount[" + family.name() + ",groups=" + groups + ",keyEntries=" + keyEntries + "]"; }
    }
    private static final CpaProviderRules.Family[] FAMILIES = {
            CpaProviderRules.Family.CODEX, CpaProviderRules.Family.OPENAI, CpaProviderRules.Family.CLAUDE,
            CpaProviderRules.Family.GEMINI, CpaProviderRules.Family.INTERACTIONS, CpaProviderRules.Family.VERTEX,
            CpaProviderRules.Family.XAI, CpaProviderRules.Family.META
    };
    private static final String[] SECTIONS = {
            "codex", "openai-compatibility", "claude", "gemini", "interactions", "vertex", "xai", "meta"
    };
    /** Exact config key under api-keys for a family (not the GUI section id). */
    static String configSection(CpaProviderRules.Family family) {
        for (int i = 0; i < FAMILIES.length; i++) if (FAMILIES[i] == family) return SECTIONS[i];
        throw new Failure(Reason.MALFORMED);
    }
    final List<FamilyCount> families;
    final int totalGroups, totalKeyEntries;
    private CpaProviderOverview(List<FamilyCount> families, int groups, int entries) {
        this.families = Collections.unmodifiableList(new ArrayList<>(families));
        totalGroups = groups; totalKeyEntries = entries;
    }
    static CpaProviderOverview fromConfig(JSONObject root) {
        if (root == null) throw new Failure(Reason.MALFORMED);
        JSONObject upstream = null;
        if (root.has("api-keys")) {
            Object value = root.opt("api-keys");
            if (!(value instanceof JSONObject)) throw new Failure(Reason.MALFORMED);
            upstream = (JSONObject) value;
            Iterator<String> sections = upstream.keys();
            while (sections.hasNext()) {
                String section = sections.next(); boolean known = false;
                for (String allowed : SECTIONS) if (allowed.equals(section)) { known = true; break; }
                if (!known) throw new Failure(Reason.MALFORMED); // no invented aliases/families
            }
        }
        List<FamilyCount> counts = new ArrayList<>(FAMILIES.length);
        int allGroups = 0, allEntries = 0;
        for (int family = 0; family < FAMILIES.length; family++) {
            int groups = 0, entries = 0;
            if (upstream != null && upstream.has(SECTIONS[family])) {
                Object raw = upstream.opt(SECTIONS[family]);
                if (!(raw instanceof JSONArray)) throw new Failure(Reason.MALFORMED);
                JSONArray values = (JSONArray) raw;
                groups = values.length();
                allGroups = add(allGroups, groups, MAX_GROUPS);
                for (int group = 0; group < groups; group++) {
                    Object item = values.opt(group);
                    if (!(item instanceof JSONObject)) throw new Failure(Reason.MALFORMED);
                    Object keys = ((JSONObject) item).opt("keys");
                    if (!(keys instanceof JSONArray)) throw new Failure(Reason.MALFORMED);
                    JSONArray keyList = (JSONArray) keys;
                    entries = add(entries, keyList.length(), MAX_KEY_ENTRIES);
                    allEntries = add(allEntries, keyList.length(), MAX_KEY_ENTRIES);
                    for (int key = 0; key < keyList.length(); key++)
                        if (!(keyList.opt(key) instanceof JSONObject)) throw new Failure(Reason.MALFORMED);
                }
            }
            counts.add(new FamilyCount(FAMILIES[family], groups, entries));
        }
        return new CpaProviderOverview(counts, allGroups, allEntries);
    }
    private static int add(int current, int amount, int cap) {
        if (current < 0 || amount < 0 || amount > cap - current) throw new Failure(Reason.TOO_LARGE);
        return current + amount;
    }
    @Override public String toString() { return "CpaProviderOverview[counts-only]"; }
}
