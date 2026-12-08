package dev.mobilecodex;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

/** Local drafts only. GUI pin c33a939; no selected-core compatibility or request execution. */
final class CpaProviderRules {
    private CpaProviderRules() {}
    static final long MAX_SAFE_INTEGER = 9007199254740991L;
    enum Code { INVALID_JSON, INVALID_FAMILY, INVALID_SCOPE, NOT_APPLICABLE, WRONG_KIND,
        INVALID_STRING, INVALID_BOOLEAN, INVALID_INTEGER, NEGATIVE_INTEGER, INVALID_STRING_LIST,
        INVALID_THINKING, THINKING_RANGE, INVALID_RULE, INVALID_STATUS, INVALID_ACTION, INVALID_INDEX }
    static final class Failure extends IllegalArgumentException {
        final Code code;
        Failure(Code code) { super("CPA_RULES_" + code.name()); this.code = code; }
        @Override public String toString() { return getMessage(); }
    }
    enum Family {
        CODEX("codex-api-key"), OPENAI("openai-compatibility"), CLAUDE("claude-api-key"),
        GEMINI("gemini-api-key"), INTERACTIONS("interactions-api-key"), VERTEX("vertex-api-key"),
        XAI("xai-api-key"), META("meta-api-key");
        final String section;
        Family(String section) { this.section = section; }
        static Family fromSection(String section) {
            for (Family family : values()) if (family.section.equals(section)) return family;
            throw fail(Code.INVALID_FAMILY);
        }
    }
    enum Scope { GROUP, KEY, MODEL }
    enum Kind { BOOLEAN, STRING, INTEGER, STRINGS, THINKING, RULES }
    enum Field {
        DISPLAY_NAME("display-name", Kind.STRING), MAX_CONTEXT_LENGTH("max-context-length", Kind.INTEGER),
        IS_COMPAT("is-compat", Kind.BOOLEAN), FORCE_MAPPING("force-mapping", Kind.BOOLEAN),
        SUPPORT_CONFIGURATION_UPDATE("support-configuration-update", Kind.BOOLEAN),
        IMAGE("image", Kind.BOOLEAN), INPUT_MODALITIES("input-modalities", Kind.STRINGS),
        OUTPUT_MODALITIES("output-modalities", Kind.STRINGS), USE_MAX_COMPLETION_TOKENS("use-max-completion-tokens", Kind.BOOLEAN),
        THINKING("thinking", Kind.THINKING), REQUEST_RETRY("request-retry", Kind.INTEGER),
        SUPPORT_PROMPT_CACHE_KEY("support-prompt-cache-key", Kind.BOOLEAN), REQUEST_SCOPED_ERRORS("request-scoped-errors", Kind.RULES),
        DISABLE_CODEX_CLOAKING("disable-codex-cloaking", Kind.BOOLEAN), ALPHA_SEARCH("alpha-search", Kind.BOOLEAN),
        REBUILD_MID_SYSTEM_MESSAGE("rebuild-mid-system-message", Kind.BOOLEAN), FINGERPRINT_PROFILE("fingerprint-profile", Kind.STRING),
        EXPERIMENTAL_CCH_SIGNING("experimental-cch-signing", Kind.BOOLEAN);
        final String wire;
        final Kind kind;
        Field(String wire, Kind kind) { this.wire = wire; this.kind = kind; }
        boolean deprecated() { return this == EXPERIMENTAL_CCH_SIGNING; }
        boolean applicable(Family family, Scope scope) {
            if (family == null || scope == null) return false;
            switch (this) {
                case DISPLAY_NAME: case FORCE_MAPPING: case THINKING: return scope == Scope.MODEL;
                case MAX_CONTEXT_LENGTH: case IS_COMPAT: return scope == Scope.MODEL && family != Family.VERTEX;
                case SUPPORT_CONFIGURATION_UPDATE:
                    return scope == Scope.MODEL && (family == Family.CODEX || family == Family.XAI || family == Family.META);
                case IMAGE: case INPUT_MODALITIES: case OUTPUT_MODALITIES: case USE_MAX_COMPLETION_TOKENS:
                    return scope == Scope.MODEL && family == Family.OPENAI;
                case REQUEST_RETRY: return scope == Scope.GROUP;
                case SUPPORT_PROMPT_CACHE_KEY: return scope == Scope.GROUP && family == Family.OPENAI;
                case REQUEST_SCOPED_ERRORS:
                    return (scope == Scope.GROUP && family != Family.VERTEX)
                            || (scope == Scope.KEY && family != Family.VERTEX && family != Family.OPENAI);
                case DISABLE_CODEX_CLOAKING: case ALPHA_SEARCH: return scope == Scope.KEY && family == Family.CODEX;
                case REBUILD_MID_SYSTEM_MESSAGE: case FINGERPRINT_PROFILE: case EXPERIMENTAL_CCH_SIGNING:
                    return scope == Scope.KEY && family == Family.CLAUDE;
                default: return false;
            }
        }
    }
    enum ThinkingBudget { MIN("min"), MAX("max"); final String wire; ThinkingBudget(String wire) { this.wire = wire; } }
    enum ThinkingFlag { ZERO_ALLOWED("zero-allowed"), DYNAMIC_ALLOWED("dynamic-allowed"); final String wire; ThinkingFlag(String wire) { this.wire = wire; } }
    enum Action {
        STOP("stop"), STOP_AND_COOLDOWN("stop-and-cooldown"), CONTINUE("continue"), CONTINUE_AND_COOLDOWN("continue-and-cooldown");
        final String wire;
        Action(String wire) { this.wire = wire; }
        static Action fromWire(String wire) {
            for (Action action : values()) if (action.wire.equals(wire)) return action;
            throw fail(Code.INVALID_ACTION);
        }
    }
    static final class Thinking {
        private final JSONObject value;
        private Thinking(JSONObject value) { this.value = copy(value); validateThinking(this.value); }
        static Thinking empty() { return new Thinking(new JSONObject()); }
        static Thinking from(JSONObject value) { return new Thinking(value); }
        JSONObject export() { return copy(value); }
        Thinking withBudget(ThinkingBudget field, Number next) {
            if (field == null) throw fail(Code.INVALID_THINKING);
            return new Thinking(changed(value, field.wire, next == null ? null : integer(next, true)));
        }
        Thinking withFlag(ThinkingFlag field, Boolean next) {
            if (field == null) throw fail(Code.INVALID_THINKING);
            return new Thinking(changed(value, field.wire, next));
        }
        Thinking withLevels(List<String> next) { return new Thinking(changed(value, "levels", strings(next, true))); }
        @Override public String toString() { return "CpaThinking[private]"; }
    }
    static final class ErrorRule {
        private final JSONObject value;
        private ErrorRule(JSONObject value) { this.value = copy(value); validateRule(this.value); }
        static ErrorRule from(JSONObject value) { return new ErrorRule(value); }
        static ErrorRule create(Number status, Action action) {
            long checked = status(status);
            if (action == null) throw fail(Code.INVALID_ACTION);
            return new ErrorRule(changed(changed(new JSONObject(), "status", checked), "action", action.wire));
        }
        JSONObject export() { return copy(value); }
        ErrorRule withStatus(Number status) {
            return new ErrorRule(changed(value, "status", status(status)));
        }
        ErrorRule withAction(Action action) {
            if (action == null) throw fail(Code.INVALID_ACTION);
            return new ErrorRule(changed(value, "action", action.wire));
        }
        ErrorRule withMatch(List<String> next) { return new ErrorRule(changed(value, "match", strings(next, false))); }
        ErrorRule withRegex(List<String> next) { return new ErrorRule(changed(value, "match-regexr", strings(next, false))); }
        @Override public String toString() { return "CpaErrorRule[private]"; }
    }
    static final class Draft {
        final Family family;
        final Scope scope;
        private final JSONObject value;
        private Draft(Family family, Scope scope, JSONObject value) {
            if (family == null) throw fail(Code.INVALID_FAMILY);
            if (scope == null) throw fail(Code.INVALID_SCOPE);
            this.family = family; this.scope = scope; this.value = copy(value);
            validateKnown();
        }
        static Draft from(Family family, Scope scope, JSONObject value) { return new Draft(family, scope, value); }
        JSONObject export() { return copy(value); }
        /** Null in a typed edit means remove, never JSON null. Imported unknown/null fields are preserved. */
        Draft unset(Field field) { require(field, null); return next(field, null); }
        boolean hasOverride(Field field) { require(field, null); return !value.isNull(field.wire); }
        Draft withBoolean(Field field, Boolean next) { require(field, Kind.BOOLEAN); return next(field, next); }
        Draft withString(Field field, String next) { require(field, Kind.STRING); return next(field, next); }
        Draft withInteger(Field field, Number next) {
            require(field, Kind.INTEGER); return next(field, next == null ? null : integer(next, field != Field.REQUEST_RETRY));
        }
        Draft withStrings(Field field, List<String> next) { require(field, Kind.STRINGS); return next(field, strings(next, true)); }
        Draft withThinking(Thinking next) { require(Field.THINKING, Kind.THINKING); return next(Field.THINKING, next == null ? null : next.export()); }
        Draft withErrors(List<ErrorRule> next) {
            require(Field.REQUEST_SCOPED_ERRORS, Kind.RULES);
            if (next == null) return unset(Field.REQUEST_SCOPED_ERRORS);
            JSONArray array = new JSONArray();
            for (ErrorRule rule : next) {
                if (rule == null) throw fail(Code.INVALID_RULE);
                array.put(rule.export());
            }
            return next(Field.REQUEST_SCOPED_ERRORS, array);
        }
        /** Only an explicit configure action copies inherited rules; existing local overrides win. */
        Draft configureErrors(List<ErrorRule> inherited) {
            require(Field.REQUEST_SCOPED_ERRORS, Kind.RULES);
            return hasOverride(Field.REQUEST_SCOPED_ERRORS) ? this : withErrors(inherited == null ? Collections.emptyList() : inherited);
        }
        List<ErrorRule> errors() {
            require(Field.REQUEST_SCOPED_ERRORS, Kind.RULES);
            List<ErrorRule> out = new ArrayList<>(); Object raw = value.opt(Field.REQUEST_SCOPED_ERRORS.wire);
            if (missing(raw)) return Collections.emptyList();
            JSONArray array = (JSONArray) raw;
            for (int i = 0; i < array.length(); i++) out.add(ErrorRule.from((JSONObject) array.opt(i)));
            return Collections.unmodifiableList(out);
        }
        Draft addRule(ErrorRule rule) {
            List<ErrorRule> out = new ArrayList<>(errors()); if (rule == null) throw fail(Code.INVALID_RULE);
            out.add(rule); return withErrors(out);
        }
        Draft replaceRule(int index, ErrorRule rule) {
            List<ErrorRule> out = new ArrayList<>(errors()); index(index, out.size());
            if (rule == null) throw fail(Code.INVALID_RULE); out.set(index, rule); return withErrors(out);
        }
        Draft removeRule(int index) { List<ErrorRule> out = new ArrayList<>(errors()); index(index, out.size()); out.remove(index); return withErrors(out); }
        Draft moveRule(int from, int to) {
            List<ErrorRule> out = new ArrayList<>(errors()); index(from, out.size()); index(to, out.size());
            ErrorRule rule = out.remove(from); out.add(to, rule); return withErrors(out);
        }
        private void require(Field field, Kind kind) {
            if (field == null || !field.applicable(family, scope)) throw fail(Code.NOT_APPLICABLE);
            if (kind != null && field.kind != kind) throw fail(Code.WRONG_KIND);
        }
        private Draft next(Field field, Object next) { return new Draft(family, scope, changed(value, field.wire, next)); }
        private void validateKnown() {
            for (Field field : Field.values()) {
                if (!field.applicable(family, scope)) continue; // opaque unsupported fields are not rewritten
                Object raw = value.opt(field.wire); if (missing(raw)) continue;
                switch (field.kind) {
                    case BOOLEAN: if (!(raw instanceof Boolean)) throw fail(Code.INVALID_BOOLEAN); break;
                    case STRING: if (!(raw instanceof String)) throw fail(Code.INVALID_STRING); break;
                    case INTEGER: integer(raw, field != Field.REQUEST_RETRY); break;
                    case STRINGS: validateStrings(raw, true); break;
                    case THINKING:
                        if (!(raw instanceof JSONObject)) throw fail(Code.INVALID_THINKING);
                        validateThinking((JSONObject) raw); break;
                    case RULES:
                        if (!(raw instanceof JSONArray)) throw fail(Code.INVALID_RULE);
                        JSONArray rules = (JSONArray) raw;
                        for (int i = 0; i < rules.length(); i++) {
                            Object rule = rules.opt(i); if (!(rule instanceof JSONObject)) throw fail(Code.INVALID_RULE);
                            validateRule((JSONObject) rule);
                        }
                        break;
                }
            }
        }
        @Override public String toString() { return "CpaProviderDraft[private]"; }
    }
    private static void index(int index, int size) { if (index < 0 || index >= size) throw fail(Code.INVALID_INDEX); }
    private static void validateThinking(JSONObject value) {
        for (String name : new String[]{"min", "max"}) if (!missing(value.opt(name))) integer(value.opt(name), true);
        if (!missing(value.opt("min")) && !missing(value.opt("max"))
                && integer(value.opt("min"), true) > integer(value.opt("max"), true)) throw fail(Code.THINKING_RANGE);
        if (!missing(value.opt("levels"))) validateStrings(value.opt("levels"), true);
        for (String name : new String[]{"zero-allowed", "dynamic-allowed"}) {
            Object raw = value.opt(name); if (!missing(raw) && !(raw instanceof Boolean)) throw fail(Code.INVALID_BOOLEAN);
        }
    }
    private static long status(Object value) {
        final long status;
        try { status = integer(value, false); }
        catch (Failure e) { throw fail(Code.INVALID_STATUS); }
        if (status < 100 || status > 599) throw fail(Code.INVALID_STATUS);
        return status;
    }
    private static void validateRule(JSONObject value) {
        status(value.opt("status"));
        Object action = value.opt("action");
        if (!(action instanceof String)) throw fail(Code.INVALID_ACTION);
        Action.fromWire((String) action);
        for (String field : new String[]{"match", "match-regexr"}) if (!missing(value.opt(field))) validateStrings(value.opt(field), false);
    }
    private static long integer(Object value, boolean nonnegative) {
        if (!(value instanceof Number)) throw fail(Code.INVALID_INTEGER);
        final java.math.BigInteger number;
        try { number = new java.math.BigDecimal(value.toString()).toBigIntegerExact(); }
        catch (Exception e) { throw fail(Code.INVALID_INTEGER); }
        java.math.BigInteger limit = java.math.BigInteger.valueOf(MAX_SAFE_INTEGER);
        if (number.compareTo(limit.negate()) < 0 || number.compareTo(limit) > 0) throw fail(Code.INVALID_INTEGER);
        if (nonnegative && number.signum() < 0) throw fail(Code.NEGATIVE_INTEGER);
        return number.longValue();
    }
    private static JSONArray strings(List<String> values, boolean nonblank) {
        if (values == null) return null;
        JSONArray out = new JSONArray();
        for (String value : values) { if (value == null || (nonblank && blank(value))) throw fail(Code.INVALID_STRING_LIST); out.put(value); }
        return out;
    }
    private static void validateStrings(Object raw, boolean nonblank) {
        if (!(raw instanceof JSONArray)) throw fail(Code.INVALID_STRING_LIST);
        JSONArray values = (JSONArray) raw;
        for (int i = 0; i < values.length(); i++) {
            Object value = values.opt(i);
            if (!(value instanceof String) || (nonblank && blank((String) value))) throw fail(Code.INVALID_STRING_LIST);
        }
    }
    /** ECMAScript trim whitespace used by the pinned nonblank validator; do not trim stored text. */
    private static boolean blank(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!((c >= 0x09 && c <= 0x0d) || c == 0x20 || c == 0xa0 || c == 0x1680
                    || (c >= 0x2000 && c <= 0x200a) || c == 0x2028 || c == 0x2029
                    || c == 0x202f || c == 0x205f || c == 0x3000 || c == 0xfeff)) return false;
        }
        return true;
    }
    private static boolean missing(Object value) { return value == null || value == JSONObject.NULL; }
    private static Failure fail(Code code) { return new Failure(code); }
    private static JSONObject changed(JSONObject value, String key, Object next) {
        JSONObject out = copy(value);
        try { if (next == null) out.remove(key); else out.put(key, next); return out; }
        catch (Exception e) { throw fail(Code.INVALID_JSON); }
    }
    private static JSONObject copy(JSONObject value) {
        if (value == null) throw fail(Code.INVALID_JSON);
        return (JSONObject) copyValue(value, 0);
    }
    private static Object copyValue(Object value, int depth) {
        if (depth > 48) throw fail(Code.INVALID_JSON);
        try {
            if (value instanceof JSONObject) {
                JSONObject out = new JSONObject(); Iterator<String> keys = ((JSONObject) value).keys();
                while (keys.hasNext()) { String key = keys.next(); out.put(key, copyValue(((JSONObject) value).get(key), depth + 1)); }
                return out;
            }
            if (value instanceof JSONArray) {
                JSONArray out = new JSONArray(); JSONArray values = (JSONArray) value;
                for (int i = 0; i < values.length(); i++) {
                    Object item = values.opt(i);
                    out.put(copyValue(item == null ? JSONObject.NULL : item, depth + 1));
                }
                return out;
            }
            if (value == JSONObject.NULL || value instanceof String || value instanceof Boolean) return value;
            if (value instanceof Number) {
                // Preserve finite JSON numbers without retaining a caller's mutable Number object.
                String decimal = new java.math.BigDecimal(value.toString()).toString();
                JSONObject parsed = new JSONObject("{\"n\":" + decimal + "}");
                Object number = parsed.get("n"); if (!(number instanceof Number) || !Double.isFinite(((Number) number).doubleValue())) throw fail(Code.INVALID_JSON);
                return number;
            }
            throw fail(Code.INVALID_JSON);
        } catch (Failure e) { throw e; }
        catch (Exception e) { throw fail(Code.INVALID_JSON); }
    }
}
