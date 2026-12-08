package dev.mobilecodex;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;
import static dev.mobilecodex.CpaProviderRules.*;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/** Goldens transcribed from GUI c33a939 ProviderTemplateFields/providerGroups; NOT backend proof. */
public class CpaProviderRulesTest {
    private static JSONObject json(String text) throws Exception { return new JSONObject(text); }
    private static Draft empty(Family family, Scope scope) { return Draft.from(family, scope, new JSONObject()); }
    private interface Edit { void run() throws Exception; }
    private static void rejects(Code code, Edit edit) throws Exception {
        try { edit.run(); fail("Expected fixed validation failure"); }
        catch (Failure e) { assertEquals(code, e.code); assertEquals("CPA_RULES_" + code.name(), e.getMessage()); assertNull(e.getCause()); }
    }
    @Test public void exactSectionIdentifiersNoFallback() throws Exception {
        String[] sections = {"codex-api-key", "openai-compatibility", "claude-api-key", "gemini-api-key", "interactions-api-key", "vertex-api-key", "xai-api-key", "meta-api-key"};
        assertEquals(sections.length, Family.values().length);
        for (int i = 0; i < sections.length; i++) assertEquals(Family.values()[i], Family.fromSection(sections[i]));
        rejects(Code.INVALID_FAMILY, () -> Family.fromSection("CPA_SYNTHETIC_UNKNOWN_SECTION"));
        rejects(Code.INVALID_FAMILY, () -> Family.fromSection(null));
    }
    @Test public void modelApplicabilityGoldenEveryFamily() {
        for (Family family : Family.values()) {
            Set<String> expected = new HashSet<>(Arrays.asList("display-name", "force-mapping", "thinking"));
            if (family != Family.VERTEX) expected.addAll(Arrays.asList("max-context-length", "is-compat"));
            if (family == Family.CODEX || family == Family.XAI || family == Family.META) expected.add("support-configuration-update");
            if (family == Family.OPENAI) expected.addAll(Arrays.asList("image", "input-modalities", "output-modalities", "use-max-completion-tokens"));
            assertEquals(expected, applicable(family, Scope.MODEL));
        }
    }
    @Test public void groupAndKeyApplicabilityGoldenEveryFamily() {
        for (Family family : Family.values()) {
            Set<String> group = new HashSet<>(Collections.singletonList("request-retry"));
            if (family != Family.VERTEX) group.add("request-scoped-errors");
            if (family == Family.OPENAI) group.add("support-prompt-cache-key");
            assertEquals(group, applicable(family, Scope.GROUP));
            Set<String> key = new HashSet<>();
            if (family != Family.VERTEX && family != Family.OPENAI) key.add("request-scoped-errors");
            if (family == Family.CODEX) key.addAll(Arrays.asList("disable-codex-cloaking", "alpha-search"));
            if (family == Family.CLAUDE) key.addAll(Arrays.asList("rebuild-mid-system-message", "fingerprint-profile", "experimental-cch-signing"));
            assertEquals(key, applicable(family, Scope.KEY));
        }
    }
    private static Set<String> applicable(Family family, Scope scope) {
        Set<String> fields = new HashSet<>();
        for (Field field : Field.values()) if (field.applicable(family, scope)) fields.add(field.wire);
        return fields;
    }
    @Test public void unsetFalseZeroAndEmptyAreDifferentGoldens() throws Exception {
        Draft initial = empty(Family.OPENAI, Scope.MODEL);
        Draft explicit = initial.withBoolean(Field.IMAGE, false).withBoolean(Field.IS_COMPAT, true)
                .withInteger(Field.MAX_CONTEXT_LENGTH, 0).withString(Field.DISPLAY_NAME, "").withStrings(Field.INPUT_MODALITIES, Collections.emptyList());
        assertFalse(initial.export().has("image")); assertTrue(explicit.hasOverride(Field.IMAGE));
        JSONObject out = explicit.export();
        assertEquals(Boolean.FALSE, out.get("image")); assertEquals(Boolean.TRUE, out.get("is-compat"));
        assertEquals(0, out.getLong("max-context-length")); assertEquals("", out.getString("display-name")); assertEquals(0, out.getJSONArray("input-modalities").length());
        assertFalse(explicit.unset(Field.IMAGE).export().has("image"));
        assertFalse(explicit.withBoolean(Field.IMAGE, null).export().has("image"));
        assertFalse(explicit.withString(Field.DISPLAY_NAME, null).export().has("display-name"));
        assertFalse(explicit.withStrings(Field.INPUT_MODALITIES, null).export().has("input-modalities"));
    }
    @Test public void contextSafeIntegerBoundariesRejectWithoutMutation() throws Exception {
        Draft draft = empty(Family.CODEX, Scope.MODEL).withInteger(Field.MAX_CONTEXT_LENGTH, MAX_SAFE_INTEGER);
        assertEquals(MAX_SAFE_INTEGER, draft.export().getLong("max-context-length"));
        assertEquals(8, draft.withInteger(Field.MAX_CONTEXT_LENGTH, 8.0).export().getLong("max-context-length"));
        rejects(Code.NEGATIVE_INTEGER, () -> draft.withInteger(Field.MAX_CONTEXT_LENGTH, -1));
        for (Number value : Arrays.<Number>asList(0.5, MAX_SAFE_INTEGER + 1, Double.NaN, Double.POSITIVE_INFINITY,
                new java.math.BigDecimal("9007199254740990.5")))
            rejects(Code.INVALID_INTEGER, () -> draft.withInteger(Field.MAX_CONTEXT_LENGTH, value));
        assertEquals(MAX_SAFE_INTEGER, draft.export().getLong("max-context-length"));
        rejects(Code.INVALID_INTEGER, () -> Draft.from(Family.CODEX, Scope.MODEL, json("{\"max-context-length\":\"8\"}")));
    }
    @Test public void retryAllowsNegativeInheritanceAndExplicitZero() throws Exception {
        Draft group = empty(Family.VERTEX, Scope.GROUP).withInteger(Field.REQUEST_RETRY, -1);
        assertEquals(-1, group.export().getLong("request-retry"));
        assertEquals(0, group.withInteger(Field.REQUEST_RETRY, 0).export().getLong("request-retry"));
        assertFalse(group.unset(Field.REQUEST_RETRY).export().has("request-retry"));
        rejects(Code.INVALID_INTEGER, () -> group.withInteger(Field.REQUEST_RETRY, 1.2));
        rejects(Code.NOT_APPLICABLE, () -> empty(Family.CODEX, Scope.KEY).withInteger(Field.REQUEST_RETRY, 1));
    }
    @Test public void wrongKindAndFamilyAreSafeAndPreservePriorState() throws Exception {
        Draft vertex = empty(Family.VERTEX, Scope.MODEL);
        rejects(Code.NOT_APPLICABLE, () -> vertex.withInteger(Field.MAX_CONTEXT_LENGTH, 1));
        rejects(Code.NOT_APPLICABLE, () -> vertex.withBoolean(Field.IS_COMPAT, false));
        rejects(Code.WRONG_KIND, () -> vertex.withBoolean(Field.DISPLAY_NAME, false));
        rejects(Code.NOT_APPLICABLE, () -> empty(Family.CLAUDE, Scope.MODEL).withBoolean(Field.IMAGE, true));
        rejects(Code.NOT_APPLICABLE, () -> empty(Family.OPENAI, Scope.KEY).configureErrors(Collections.emptyList()));
        rejects(Code.INVALID_BOOLEAN, () -> Draft.from(Family.CODEX, Scope.MODEL, json("{\"is-compat\":\"false\"}")));
        assertEquals(0, vertex.export().length());
    }
    @Test public void imageEndpointFlagDoesNotChangeChatModalitiesOrAlias() throws Exception {
        Draft model = Draft.from(Family.OPENAI, Scope.MODEL, json("{\"name\":\"CPA_SYNTHETIC_UNDISCOVERED\",\"alias\":\"CPA_SYNTHETIC_ALIAS\",\"input-modalities\":[\"text\",\"image\"],\"output-modalities\":[\"text\"]}"));
        JSONObject out = model.withBoolean(Field.IMAGE, false).withBoolean(Field.FORCE_MAPPING, true).withBoolean(Field.USE_MAX_COMPLETION_TOKENS, false).export();
        assertEquals("image", out.getJSONArray("input-modalities").getString(1));
        assertEquals("text", out.getJSONArray("output-modalities").getString(0));
        assertEquals("CPA_SYNTHETIC_ALIAS", out.getString("alias")); assertEquals("CPA_SYNTHETIC_UNDISCOVERED", out.getString("name"));
        assertEquals(Boolean.FALSE, out.get("image")); assertEquals(Boolean.TRUE, out.get("force-mapping"));
        assertFalse(out.has("image-url"));
    }
    @Test public void nonblankModalitiesAndLevelsButRulePatternsMayBeBlank() throws Exception {
        Draft model = empty(Family.OPENAI, Scope.MODEL);
        rejects(Code.INVALID_STRING_LIST, () -> model.withStrings(Field.INPUT_MODALITIES, Arrays.asList("text", " \t")));
        rejects(Code.INVALID_STRING_LIST, () -> model.withStrings(Field.OUTPUT_MODALITIES, Arrays.asList("text", null)));
        rejects(Code.INVALID_STRING_LIST, () -> Thinking.empty().withLevels(Collections.singletonList("")));
        rejects(Code.INVALID_STRING_LIST, () -> model.withStrings(Field.INPUT_MODALITIES, Collections.singletonList(" ﻿")));
        assertEquals(" text ", model.withStrings(Field.INPUT_MODALITIES, Collections.singletonList(" text ")).export().getJSONArray("input-modalities").getString(0));
        ErrorRule rule = ErrorRule.create(400, Action.STOP).withMatch(Arrays.asList("", "CPA_SYNTHETIC_PATTERN")).withRegex(Collections.singletonList("["));
        assertEquals("", rule.export().getJSONArray("match").getString(0));
        assertEquals("[", rule.export().getJSONArray("match-regexr").getString(0)); // no JS/Java/Go regexp execution
        assertFalse(rule.export().has("match-regex"));
    }
    @Test public void thinkingOptionalNestedDefaultsUnknownsAndBoundaries() throws Exception {
        JSONObject input = json("{\"max\":100,\"future-thinking\":{\"enabled\":true}}");
        Thinking thinking = Thinking.from(input).withBudget(ThinkingBudget.MIN, 0)
                .withFlag(ThinkingFlag.ZERO_ALLOWED, false).withFlag(ThinkingFlag.DYNAMIC_ALLOWED, true)
                .withLevels(Arrays.asList("low", "CPA_SYNTHETIC_UNKNOWN_LEVEL"));
        input.getJSONObject("future-thinking").put("enabled", false);
        assertTrue(thinking.export().getJSONObject("future-thinking").getBoolean("enabled"));
        rejects(Code.THINKING_RANGE, () -> thinking.withBudget(ThinkingBudget.MIN, 101));
        rejects(Code.NEGATIVE_INTEGER, () -> thinking.withBudget(ThinkingBudget.MAX, -1));
        rejects(Code.INVALID_INTEGER, () -> thinking.withBudget(ThinkingBudget.MIN, 0.1));
        assertEquals(100, thinking.export().getInt("max"));
        assertFalse(thinking.withBudget(ThinkingBudget.MIN, null).export().has("min"));
        assertFalse(thinking.withFlag(ThinkingFlag.ZERO_ALLOWED, null).export().has("zero-allowed"));
        Draft model = empty(Family.VERTEX, Scope.MODEL).withThinking(thinking);
        assertEquals(Boolean.FALSE, model.export().getJSONObject("thinking").get("zero-allowed"));
        assertFalse(model.withThinking(null).export().has("thinking"));
        assertEquals(0, empty(Family.CODEX, Scope.MODEL).withThinking(Thinking.empty()).export().getJSONObject("thinking").length());
    }
    @Test public void invalidThinkingShapesAndRangeUseFixedCodes() throws Exception {
        rejects(Code.INVALID_THINKING, () -> Draft.from(Family.CODEX, Scope.MODEL, json("{\"thinking\":[]}")));
        rejects(Code.THINKING_RANGE, () -> Thinking.from(json("{\"min\":2,\"max\":1}")));
        rejects(Code.INVALID_BOOLEAN, () -> Thinking.from(json("{\"dynamic-allowed\":0}")));
        rejects(Code.INVALID_STRING_LIST, () -> Thinking.from(json("{\"levels\":[0]}")));
    }
    @Test public void ruleStatusAndFourActionGoldenBoundaries() throws Exception {
        for (Action action : Action.values()) {
            assertEquals(action, Action.fromWire(action.wire));
            assertEquals(action.wire, ErrorRule.create(100, action).export().getString("action"));
            assertEquals(599, ErrorRule.create(599, action).export().getInt("status"));
        }
        for (Number status : Arrays.<Number>asList(99, 600, 400.5, Double.NaN, MAX_SAFE_INTEGER + 1))
            rejects(Code.INVALID_STATUS, () -> ErrorRule.create(status, Action.STOP));
        rejects(Code.INVALID_STATUS, () -> ErrorRule.from(json("{\"status\":\"400\",\"action\":\"stop\"}")));
        rejects(Code.INVALID_ACTION, () -> ErrorRule.from(json("{\"status\":400,\"action\":\"CPA_SYNTHETIC_UNKNOWN_ACTION\"}")));
        rejects(Code.INVALID_ACTION, () -> ErrorRule.create(400, null));
    }
    @Test public void explicitConfigureCopiesInheritanceWithoutMutatingSavedOrInherited() throws Exception {
        ErrorRule inherited = ErrorRule.from(json("{\"status\":429,\"action\":\"continue-and-cooldown\",\"future\":{\"n\":1}}"));
        Draft saved = empty(Family.CLAUDE, Scope.KEY);
        assertFalse(saved.export().has("request-scoped-errors")); assertEquals(0, saved.errors().size());
        Draft configured = saved.configureErrors(Collections.singletonList(inherited));
        assertFalse(saved.export().has("request-scoped-errors")); assertEquals(1, configured.errors().size());
        JSONObject exported = configured.export(); exported.getJSONArray("request-scoped-errors").getJSONObject(0).getJSONObject("future").put("n", 8);
        assertEquals(1, configured.errors().get(0).export().getJSONObject("future").getInt("n"));
        assertEquals(1, inherited.export().getJSONObject("future").getInt("n"));
        Draft cleared = configured.withErrors(Collections.emptyList());
        assertTrue(cleared.hasOverride(Field.REQUEST_SCOPED_ERRORS)); assertEquals(0, cleared.export().getJSONArray("request-scoped-errors").length());
        assertEquals(0, cleared.configureErrors(Collections.singletonList(inherited)).errors().size());
        assertFalse(configured.withErrors(null).export().has("request-scoped-errors"));
    }
    @Test public void orderedRulesAddReplaceMoveRemoveKeepUnknownFields() throws Exception {
        ErrorRule first = ErrorRule.from(json("{\"status\":400,\"action\":\"stop\",\"future-rule\":7}"));
        ErrorRule second = ErrorRule.create(500, Action.CONTINUE);
        Draft draft = empty(Family.CODEX, Scope.KEY).addRule(first).addRule(second);
        Draft moved = draft.moveRule(0, 1);
        assertEquals(500, moved.errors().get(0).export().getInt("status")); assertEquals(7, moved.errors().get(1).export().getInt("future-rule"));
        assertEquals(400, draft.errors().get(0).export().getInt("status"));
        assertEquals("continue", draft.replaceRule(0, first.withAction(Action.CONTINUE)).errors().get(0).export().getString("action"));
        assertEquals(1, moved.removeRule(0).errors().size());
        rejects(Code.INVALID_INDEX, () -> draft.moveRule(0, 2)); rejects(Code.INVALID_INDEX, () -> draft.removeRule(-1));
        assertEquals(2, draft.errors().size());
    }
    @Test public void fingerprintStringStatesUnknownPreservationAndDeprecatedFlag() throws Exception {
        Draft initial = empty(Family.CLAUDE, Scope.KEY);
        for (String profile : Arrays.asList("", "claude-code-cli", "CPA_SYNTHETIC_FUTURE_PROFILE")) {
            Draft next = initial.withString(Field.FINGERPRINT_PROFILE, profile).withBoolean(Field.REBUILD_MID_SYSTEM_MESSAGE, false).withBoolean(Field.EXPERIMENTAL_CCH_SIGNING, true);
            assertEquals(profile, next.export().getString("fingerprint-profile"));
            assertEquals(profile, Draft.from(Family.CLAUDE, Scope.KEY, next.export()).export().getString("fingerprint-profile"));
            assertFalse(next.unset(Field.FINGERPRINT_PROFILE).export().has("fingerprint-profile"));
        }
        assertTrue(Field.EXPERIMENTAL_CCH_SIGNING.deprecated()); assertFalse(Field.FINGERPRINT_PROFILE.deprecated());
        rejects(Code.INVALID_STRING, () -> Draft.from(Family.CLAUDE, Scope.KEY, json("{\"fingerprint-profile\":false}")));
    }
    @Test public void codexFlagsAndOpenAiPromptCacheAreIndependentOverrides() throws Exception {
        Draft codex = empty(Family.CODEX, Scope.KEY).withBoolean(Field.DISABLE_CODEX_CLOAKING, false).withBoolean(Field.ALPHA_SEARCH, true);
        assertEquals(Boolean.FALSE, codex.export().get("disable-codex-cloaking")); assertEquals(Boolean.TRUE, codex.export().get("alpha-search"));
        assertEquals(Boolean.FALSE, empty(Family.OPENAI, Scope.GROUP).withBoolean(Field.SUPPORT_PROMPT_CACHE_KEY, false).export().get("support-prompt-cache-key"));
        rejects(Code.NOT_APPLICABLE, () -> empty(Family.CODEX, Scope.GROUP).withBoolean(Field.SUPPORT_PROMPT_CACHE_KEY, true));
    }
    @Test public void fullInputExportIsolationAndUnknownModelsHeadersRemainOpaque() throws Exception {
        JSONObject raw = json("{\"models\":[{\"name\":\"CPA_SYNTHETIC_UNDISCOVERED\",\"alias\":\"CPA_SYNTHETIC_ALIAS\"}],\"headers\":{\"X-Session\":\"$X-Session\"},\"request_scoped_errors\":[\"CPA_SYNTHETIC_CREDENTIAL_OPAQUE\"],\"unknown\":{\"list\":[1,null,false]}} ");
        Draft draft = Draft.from(Family.CODEX, Scope.GROUP, raw).withInteger(Field.REQUEST_RETRY, 0);
        raw.getJSONObject("headers").put("X-Session", "CPA_SYNTHETIC_CHANGED"); raw.getJSONArray("models").put(0, new JSONObject());
        JSONObject one = draft.export(); one.getJSONObject("unknown").getJSONArray("list").put(0, 99);
        JSONObject two = draft.export(); assertEquals(1, two.getJSONObject("unknown").getJSONArray("list").getInt(0));
        assertEquals("$X-Session", two.getJSONObject("headers").getString("X-Session")); // stored verbatim, never resolved
        assertEquals("CPA_SYNTHETIC_UNDISCOVERED", two.getJSONArray("models").getJSONObject(0).getString("name"));
        assertTrue(two.has("request_scoped_errors")); assertFalse(two.has("request-scoped-errors"));
        assertEquals(JSONObject.NULL, two.getJSONObject("unknown").getJSONArray("list").get(1));
    }
    @Test public void programmaticJavaNullArrayAndParsedNullRemainJsonNullAndIsolated() throws Exception {
        JSONArray array = new JSONArray().put((Object) null).put(new JSONObject().put("nested", new JSONArray().put((Object) null)));
        JSONObject input = new JSONObject().put("future", array);
        Draft draft = Draft.from(Family.CODEX, Scope.GROUP, input).withInteger(Field.REQUEST_RETRY, 0);
        Draft parsed = Draft.from(Family.CODEX, Scope.GROUP, json("{\"future\":[null,{\"nested\":[null]}]}"));
        assertEquals(JSONObject.NULL, draft.export().getJSONArray("future").get(0));
        assertEquals(JSONObject.NULL, parsed.export().getJSONArray("future").get(0));
        assertEquals(parsed.export().getJSONArray("future").toString(), draft.export().getJSONArray("future").toString());
        array.put(0, "CPA_SYNTHETIC_INPUT_CHANGED");
        array.getJSONObject(1).getJSONArray("nested").put(0, false);
        JSONObject exported = draft.export();
        exported.getJSONArray("future").put(0, "CPA_SYNTHETIC_EXPORT_CHANGED");
        exported.getJSONArray("future").getJSONObject(1).getJSONArray("nested").put(0, 9);
        JSONObject fresh = draft.export();
        assertEquals(JSONObject.NULL, fresh.getJSONArray("future").get(0));
        assertEquals(JSONObject.NULL, fresh.getJSONArray("future").getJSONObject(1).getJSONArray("nested").get(0));
        assertEquals(JSONObject.NULL, parsed.export().getJSONArray("future").getJSONObject(1).getJSONArray("nested").get(0));
        JSONObject invalid = new JSONObject().put("future", new JSONArray().put(new Object()));
        rejects(Code.INVALID_JSON, () -> Draft.from(Family.CODEX, Scope.GROUP, invalid));
    }
    @Test public void inapplicableFutureFieldsArePreservedNotInventedAsEditable() throws Exception {
        Draft vertex = Draft.from(Family.VERTEX, Scope.MODEL, json("{\"max-context-length\":\"CPA_SYNTHETIC_OPAQUE\",\"future\":true}"));
        assertEquals("CPA_SYNTHETIC_OPAQUE", vertex.withString(Field.DISPLAY_NAME, "").export().getString("max-context-length"));
        rejects(Code.NOT_APPLICABLE, () -> vertex.unset(Field.MAX_CONTEXT_LENGTH));
    }
    @Test public void secretBearingDraftRepresentationsAndErrorsAreRedacted() throws Exception {
        Draft draft = Draft.from(Family.CLAUDE, Scope.KEY, json("{\"future-secret\":\"CPA_SYNTHETIC_SECRET\"}"));
        for (Object item : Arrays.asList(draft, Thinking.empty(), ErrorRule.create(400, Action.STOP))) assertFalse(item.toString().contains("CPA_SYNTHETIC_SECRET"));
        try { Draft.from(Family.CLAUDE, Scope.KEY, json("{\"fingerprint-profile\":{\"CPA_SYNTHETIC_SECRET\":true}}")); fail(); }
        catch (Failure e) { assertEquals(Code.INVALID_STRING, e.code); assertFalse(e.toString().contains("CPA_SYNTHETIC_SECRET")); assertNull(e.getCause()); }
    }
    @Test public void malformedRulePatternsAndNonJsonValuesFailSafely() throws Exception {
        rejects(Code.INVALID_STRING_LIST, () -> ErrorRule.from(json("{\"status\":400,\"action\":\"stop\",\"match\":[1]}")));
        rejects(Code.INVALID_RULE, () -> Draft.from(Family.CODEX, Scope.GROUP, json("{\"request-scoped-errors\":{}}")));
        JSONObject unsupported = new JSONObject(); unsupported.put("opaque", new Object());
        rejects(Code.INVALID_JSON, () -> Draft.from(Family.CODEX, Scope.GROUP, unsupported));
    }
}
