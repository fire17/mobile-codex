package dev.mobilecodex;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Pure, immutable edits over ONE family's group list (pinned core 4b6f627 config_v8.go 382-541).
 * Slice 1 edits only group name, group base-url, add/remove group, add/remove key api-key.
 * Every other field already present (priority, headers, models, proxy, rules, unknown) is preserved verbatim.
 * The core remains the full validator; these checks only stop shapes it is known to reject.
 * SECRET-BEARING inputs: failures carry a fixed Code only, never a value.
 */
final class CpaProviderEdits {
    private CpaProviderEdits() {}
    enum Code { INVALID_INDEX, BLANK_NAME, INVALID_URL, BLANK_KEY, INVALID_KEY, DUPLICATE_KEY, TOO_MANY, NOT_EDITABLE }
    static final class Failure extends IllegalArgumentException {
        final Code code;
        Failure(Code code) { super("CPA_EDIT_" + code.name()); this.code = code; }
        @Override public String toString() { return getMessage(); }
    }
    static final int MAX_NAME = 256, MAX_URL = 2048, MAX_KEY = 4096;

    /** Display-safe summary of one group: never includes key values. */
    static final class GroupView {
        final String name, baseUrl;
        final int keys;
        final boolean disabled;
        GroupView(String name, String baseUrl, int keys, boolean disabled) { this.name = name; this.baseUrl = baseUrl; this.keys = keys; this.disabled = disabled; }
        @Override public String toString() { return "CpaGroupView[keys=" + keys + "]"; }
    }
    static GroupView view(CpaProviderGroups groups, int index) {
        JSONObject group = group(groups.export(), index);
        Object disabled = group.opt("disabled");
        return new GroupView(string(group, "name"), string(group, "base-url"), group.optJSONArray("keys").length(),
                Boolean.TRUE.equals(disabled));
    }
    /** Last four characters only, for "which key is this"; shorter keys are fully masked. */
    static String maskedKey(CpaProviderGroups groups, int groupIndex, int keyIndex) {
        JSONArray keys = group(groups.export(), groupIndex).optJSONArray("keys");
        index(keyIndex, keys.length());
        JSONObject key = keys.optJSONObject(keyIndex);
        String value = key == null ? "" : string(key, "api-key");
        if (value.isEmpty()) return "(no api-key)";
        return value.length() <= 8 ? "••••" : "••••" + value.substring(value.length() - 4);
    }

    static CpaProviderGroups addGroup(CpaProviderGroups groups, String name, String baseUrl, String apiKey) {
        JSONArray values = groups.export();
        if (values.length() >= CpaProviderOverview.MAX_GROUPS) throw fail(Code.TOO_MANY);
        JSONObject group = new JSONObject();
        put(group, "name", name(name));
        String url = url(baseUrl, groups.family);
        if (!url.isEmpty()) put(group, "base-url", url);
        JSONArray keys = new JSONArray();
        if (apiKey != null && !apiKey.isEmpty()) keys.put(keyObject(apiKey));
        put(group, "keys", keys);
        values.put(group);
        return CpaProviderGroups.fromDraft(groups.family, values);
    }
    static CpaProviderGroups renameGroup(CpaProviderGroups groups, int index, String name) {
        JSONArray values = groups.export();
        put(group(values, index), "name", name(name));
        return CpaProviderGroups.fromDraft(groups.family, values);
    }
    /** Blank removes the group base-url (core default endpoint); keys never carry base-url. */
    static CpaProviderGroups setBaseUrl(CpaProviderGroups groups, int index, String baseUrl) {
        JSONArray values = groups.export();
        JSONObject group = group(values, index);
        String url = url(baseUrl, groups.family);
        if (url.isEmpty()) {
            if (groups.family == CpaProviderRules.Family.OPENAI) throw fail(Code.INVALID_URL); // openai-compatibility requires base-url
            group.remove("base-url");
        } else put(group, "base-url", url);
        return CpaProviderGroups.fromDraft(groups.family, values);
    }
    static CpaProviderGroups removeGroup(CpaProviderGroups groups, int index) {
        JSONArray values = groups.export();
        index(index, values.length());
        values.remove(index);
        return CpaProviderGroups.fromDraft(groups.family, values);
    }
    static CpaProviderGroups addKey(CpaProviderGroups groups, int index, String apiKey) {
        JSONArray values = groups.export();
        JSONArray keys = group(values, index).optJSONArray("keys");
        String value = key(apiKey);
        for (int i = 0; i < keys.length(); i++) {
            JSONObject existing = keys.optJSONObject(i);
            if (existing != null && value.equals(existing.opt("api-key"))) throw fail(Code.DUPLICATE_KEY);
        }
        keys.put(keyObject(value));
        return CpaProviderGroups.fromDraft(groups.family, values);
    }
    static CpaProviderGroups removeKey(CpaProviderGroups groups, int groupIndex, int keyIndex) {
        JSONArray values = groups.export();
        JSONArray keys = group(values, groupIndex).optJSONArray("keys");
        index(keyIndex, keys.length());
        keys.remove(keyIndex);
        return CpaProviderGroups.fromDraft(groups.family, values);
    }

    private static JSONObject keyObject(String apiKey) {
        JSONObject key = new JSONObject();
        put(key, "api-key", key(apiKey));
        return key;
    }
    private static JSONObject group(JSONArray values, int index) {
        index(index, values.length());
        JSONObject group = values.optJSONObject(index);
        if (group == null || group.optJSONArray("keys") == null) throw fail(Code.NOT_EDITABLE);
        return group;
    }
    private static String name(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) throw fail(Code.BLANK_NAME);
        if (value.length() > MAX_NAME || hasControl(value)) throw fail(Code.BLANK_NAME);
        return value;
    }
    private static String url(String raw, CpaProviderRules.Family family) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) return "";
        if (value.length() > MAX_URL || hasControl(value) || value.indexOf(' ') >= 0) throw fail(Code.INVALID_URL);
        String lower = value.toLowerCase(java.util.Locale.ROOT);
        if (!(lower.startsWith("https://") || lower.startsWith("http://")) || value.length() <= lower.indexOf("://") + 3)
            throw fail(Code.INVALID_URL);
        return value;
    }
    private static String key(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) throw fail(Code.BLANK_KEY);
        if (value.length() > MAX_KEY || !value.matches("[\\x21-\\x7e]+")) throw fail(Code.INVALID_KEY);
        return value;
    }
    private static boolean hasControl(String value) {
        for (int i = 0; i < value.length(); i++) if (Character.isISOControl(value.charAt(i))) return true;
        return false;
    }
    private static String string(JSONObject object, String field) {
        Object value = object.opt(field);
        return value instanceof String ? (String) value : "";
    }
    private static void index(int index, int size) { if (index < 0 || index >= size) throw fail(Code.INVALID_INDEX); }
    /** Android's org.json declares a checked JSONException on put; String keys/values never trigger it. */
    private static void put(JSONObject object, String field, Object value) {
        try { object.put(field, value); }
        catch (Exception e) { throw fail(Code.NOT_EDITABLE); }
    }
    private static Failure fail(Code code) { return new Failure(code); }
}
