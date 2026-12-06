package dev.mobilecodex;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/**
 * App-server v2 notifications -> cards, with payloads shaped exactly like codex 0.174.0 serializes them
 * (app-server-protocol/src/protocol/v2/item.rs: ThreadItem = #[serde(tag="type", rename_all="camelCase")] payload
 * flattened with startedAtMs/completedAtMs; CommandExecution {command: String, cwd, status, aggregatedOutput,
 * exitCode, durationMs}; FileChange {changes: [{path, kind:{type: add|delete|update}, diff}], status};
 * McpToolCall {server, tool, status, arguments, result, error, durationMs}; Reasoning {summary: [String], content};
 * Plan {text}; notifications item/started, item/completed, item/<kind>/delta|outputDelta, turn/plan/updated,
 * thread/tokenUsage/updated, error, turn/completed).
 */
public class LiveMapperTest {
    private static final String TID = "01a24a37-da9f-7f53-a62b-0be878b57ef8";

    private static CodexService.Conv conv() {
        CodexService.Conv c = new CodexService.Conv(TID);
        c.engine = "simple";
        return c;
    }

    private static JSONObject j(String s) throws Exception { return new JSONObject(s); }

    private static int note(CodexService.Conv c, String method, String params) throws Exception {
        return c.mapper.apply(c, method, j(params));
    }

    private static String item(String body, boolean done) {
        return "{\"threadId\":\"" + TID + "\",\"turnId\":\"turn1\",\"item\":" + body + "}";
    }

    private static Cards.Card card(CodexService.Conv c, String id) {
        CodexService.Item it = c.byId.get(id);
        assertNotNull("item " + id, it);
        return Cards.of(it);
    }

    /** Assistant text grows delta by delta in ONE bubble; completed text replaces it once. */
    @Test public void agentMessageDeltasAccumulate() throws Exception {
        CodexService.Conv c = conv();
        note(c, "turn/started", "{\"threadId\":\"" + TID + "\",\"turn\":{\"id\":\"turn1\",\"status\":\"inProgress\",\"items\":[]}}");
        assertEquals("running", c.state);
        note(c, "item/started", item("{\"type\":\"agentMessage\",\"id\":\"msg_1\",\"text\":\"\"}", false));
        String[] deltas = {"Hel", "lo from ", "the mock"};
        int[] lens = new int[3];
        for (int i = 0; i < 3; i++) {
            note(c, "item/agentMessage/delta", "{\"threadId\":\"" + TID + "\",\"turnId\":\"turn1\",\"itemId\":\"msg_1\",\"delta\":\"" + deltas[i] + "\"}");
            lens[i] = c.byId.get("msg_1").text.length();
        }
        assertEquals(3, lens[0]);
        assertEquals(11, lens[1]);
        assertEquals(19, lens[2]);
        assertEquals("Hello from the mock", c.byId.get("msg_1").text.toString());
        assertFalse(c.byId.get("msg_1").done);
        note(c, "item/completed", item("{\"type\":\"agentMessage\",\"id\":\"msg_1\",\"text\":\"Hello from the mock\",\"completedAtMs\":1}", true));
        assertEquals("Hello from the mock", c.byId.get("msg_1").text.toString());
        int bubbles = 0;
        for (CodexService.Item it : c.items) if ("agentMessage".equals(it.type)) bubbles++;
        assertEquals(1, bubbles);
        assertTrue(Cards.isBubble("agentMessage"));
    }

    /** Reasoning: summary deltas stream into a 💭 card that shows "thinking…" while open. */
    @Test public void reasoningCard() throws Exception {
        CodexService.Conv c = conv();
        note(c, "item/started", item("{\"type\":\"reasoning\",\"id\":\"rs_1\",\"summary\":[],\"content\":[]}", false));
        note(c, "item/reasoning/summaryTextDelta", "{\"threadId\":\"" + TID + "\",\"itemId\":\"rs_1\",\"delta\":\"**Planning the fix**\",\"summaryIndex\":0}");
        Cards.Card k = card(c, "rs_1");
        assertEquals("💭", k.icon);
        assertEquals(Cards.RUNNING, k.state);
        assertTrue(k.head, k.head.startsWith("thinking…"));
        assertTrue(k.head, k.head.contains("Planning the fix"));
        note(c, "item/reasoning/summaryPartAdded", "{\"threadId\":\"" + TID + "\",\"itemId\":\"rs_1\",\"summaryIndex\":1}");
        note(c, "item/reasoning/summaryTextDelta", "{\"threadId\":\"" + TID + "\",\"itemId\":\"rs_1\",\"delta\":\"Second part\",\"summaryIndex\":1}");
        assertEquals("**Planning the fix**\n\nSecond part", c.byId.get("rs_1").text.toString());
        note(c, "item/completed", item("{\"type\":\"reasoning\",\"id\":\"rs_1\",\"summary\":[\"**Planning the fix**\",\"Second part\"],\"content\":[]}", true));
        k = card(c, "rs_1");
        assertEquals(Cards.DONE, k.state);
        assertEquals("💭 Planning the fix", k.header());
    }

    /** Command: header `$ npm test  [exit 0]`, live output deltas, final aggregated output, exit code, duration. */
    @Test public void commandCardLiveOutputAndExit() throws Exception {
        CodexService.Conv c = conv();
        note(c, "item/started", item("{\"type\":\"commandExecution\",\"id\":\"call_9\",\"command\":\"/bin/bash -lc 'npm test'\",\"cwd\":\"/home/codex1/work\","
                + "\"processId\":null,\"source\":\"agent\",\"status\":\"inProgress\",\"commandActions\":[],\"aggregatedOutput\":null,\"exitCode\":null,\"durationMs\":null,\"startedAtMs\":1}", false));
        Cards.Card k = card(c, "call_9");
        assertEquals("$ npm test", k.header());
        assertEquals(Cards.RUNNING, k.state);
        note(c, "item/commandExecution/outputDelta", "{\"threadId\":\"" + TID + "\",\"itemId\":\"call_9\",\"delta\":\"PASS a.test.js\\n\"}");
        note(c, "item/commandExecution/outputDelta", "{\"threadId\":\"" + TID + "\",\"itemId\":\"call_9\",\"delta\":\"PASS b.test.js\\n\"}");
        k = card(c, "call_9");
        assertTrue(k.body, k.body.contains("PASS a.test.js\nPASS b.test.js"));
        assertTrue(k.body.startsWith("$ npm test"));
        note(c, "item/completed", item("{\"type\":\"commandExecution\",\"id\":\"call_9\",\"command\":\"/bin/bash -lc 'npm test'\",\"cwd\":\"/home/codex1/work\","
                + "\"status\":\"completed\",\"commandActions\":[],\"aggregatedOutput\":\"PASS a.test.js\\nPASS b.test.js\\nTests: 2 passed\\n\",\"exitCode\":0,\"durationMs\":2300}", true));
        k = card(c, "call_9");
        assertEquals("$ npm test  [exit 0]", k.header());
        assertEquals(Cards.DONE, k.state);
        assertTrue(k.body.contains("Tests: 2 passed"));
        assertTrue(k.body.endsWith("[exit 0]"));
        CodexService.Item it = c.byId.get("call_9");
        assertEquals(2300, it.ended - it.started);
        assertEquals("2.3s", Cards.duration(it, Cards.DONE, 0));
    }

    @Test public void failingCommandIsError() throws Exception {
        CodexService.Conv c = conv();
        note(c, "item/completed", item("{\"type\":\"commandExecution\",\"id\":\"call_1\",\"command\":\"cargo build\",\"cwd\":\"/w\",\"status\":\"failed\","
                + "\"commandActions\":[],\"aggregatedOutput\":\"error[E0425]\",\"exitCode\":101}", true));
        Cards.Card k = card(c, "call_1");
        assertEquals("$ cargo build  [exit 101]", k.header());
        assertEquals(Cards.ERROR, k.state);
    }

    /** File change: `✎ edit src/app.ts  +1 −1`, tap shows the unified diff. */
    @Test public void fileChangeCardWithDiff() throws Exception {
        CodexService.Conv c = conv();
        String diff = "@@ -1,2 +1,2 @@\\n-const a = 1;\\n+const a = 2;\\n console.log(a);";
        note(c, "item/started", item("{\"type\":\"fileChange\",\"id\":\"call_p\",\"changes\":[{\"path\":\"src/app.ts\",\"kind\":{\"type\":\"update\",\"move_path\":null},\"diff\":\"" + diff + "\"}],\"status\":\"inProgress\"}", false));
        Cards.Card k = card(c, "call_p");
        assertEquals("✎ edit src/app.ts  +1 −1", k.header());
        assertEquals(Cards.RUNNING, k.state);
        assertTrue(k.body, k.body.contains("+const a = 2;"));
        assertTrue(k.body.contains("-const a = 1;"));
        note(c, "item/completed", item("{\"type\":\"fileChange\",\"id\":\"call_p\",\"changes\":[{\"path\":\"src/app.ts\",\"kind\":{\"type\":\"update\",\"move_path\":null},\"diff\":\"" + diff + "\"},"
                + "{\"path\":\"README.md\",\"kind\":{\"type\":\"add\"},\"diff\":\"+# hi\"}],\"status\":\"completed\"}", true));
        k = card(c, "call_p");
        assertEquals(Cards.DONE, k.state);
        assertEquals("✎ edit src/app.ts  +1 −1  +1 more", k.header());
        assertTrue(k.body.contains("add README.md  +1 −0"));
    }

    /** MCP tool: `⚙ tool: server · name`, tap shows arguments + result. */
    @Test public void mcpToolCard() throws Exception {
        CodexService.Conv c = conv();
        note(c, "item/started", item("{\"type\":\"mcpToolCall\",\"id\":\"call_m\",\"server\":\"github\",\"tool\":\"search_issues\",\"status\":\"inProgress\","
                + "\"arguments\":{\"q\":\"is:open label:bug\"},\"result\":null,\"error\":null}", false));
        Cards.Card k = card(c, "call_m");
        assertEquals("⚙ tool: github · search_issues", k.header());
        assertEquals(Cards.RUNNING, k.state);
        assertTrue(k.body, k.body.contains("\"q\": \"is:open label:bug\""));
        note(c, "item/completed", item("{\"type\":\"mcpToolCall\",\"id\":\"call_m\",\"server\":\"github\",\"tool\":\"search_issues\",\"status\":\"completed\","
                + "\"arguments\":{\"q\":\"is:open label:bug\"},\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"3 issues found\"}],\"structuredContent\":null},\"error\":null,\"durationMs\":800}", true));
        k = card(c, "call_m");
        assertEquals(Cards.DONE, k.state);
        assertTrue(k.body, k.body.contains("arguments:"));
        assertTrue(k.body, k.body.contains("result:\n3 issues found"));
    }

    @Test public void mcpToolErrorIsError() throws Exception {
        CodexService.Conv c = conv();
        note(c, "item/completed", item("{\"type\":\"mcpToolCall\",\"id\":\"call_e\",\"server\":\"fs\",\"tool\":\"read\",\"status\":\"failed\","
                + "\"arguments\":{},\"result\":null,\"error\":{\"message\":\"permission denied\"}}", true));
        Cards.Card k = card(c, "call_e");
        assertEquals(Cards.ERROR, k.state);
        assertEquals("⚙ tool: fs · read  [failed]", k.header());
        assertTrue(k.body.contains("error: permission denied"));
    }

    @Test public void webSearchCard() throws Exception {
        CodexService.Conv c = conv();
        note(c, "item/completed", item("{\"type\":\"webSearch\",\"id\":\"ws_1\",\"query\":\"codex app-server unix socket\",\"action\":{\"type\":\"search\",\"query\":\"codex app-server unix socket\"}}", true));
        Cards.Card k = card(c, "ws_1");
        assertEquals("🔎 search: codex app-server unix socket", k.header());
        assertEquals(Cards.DONE, k.state);
    }

    /** turn/plan/updated: ☰ plan 1/3 with ☑ / ▶ / ☐ steps, updated in place. */
    @Test public void planUpdates() throws Exception {
        CodexService.Conv c = conv();
        note(c, "turn/plan/updated", "{\"threadId\":\"" + TID + "\",\"turnId\":\"turn1\",\"explanation\":null,\"plan\":["
                + "{\"step\":\"Read the code\",\"status\":\"completed\"},{\"step\":\"Fix the bug\",\"status\":\"inProgress\"},{\"step\":\"Run tests\",\"status\":\"pending\"}]}");
        Cards.Card k = card(c, "plan-turn1");
        assertEquals("☰ plan  1/3", k.header());
        assertEquals("☑ Read the code\n▶ Fix the bug\n☐ Run tests", k.body);
        note(c, "turn/plan/updated", "{\"threadId\":\"" + TID + "\",\"turnId\":\"turn1\",\"explanation\":\"done\",\"plan\":["
                + "{\"step\":\"Read the code\",\"status\":\"completed\"},{\"step\":\"Fix the bug\",\"status\":\"completed\"},{\"step\":\"Run tests\",\"status\":\"completed\"}]}");
        assertEquals("☰ plan  3/3", card(c, "plan-turn1").header());
        int plans = 0;
        for (CodexService.Item it : c.items) if ("plan".equals(it.type)) plans++;
        assertEquals(1, plans);
    }

    @Test public void tokenUsageCard() throws Exception {
        CodexService.Conv c = conv();
        note(c, "thread/tokenUsage/updated", "{\"threadId\":\"" + TID + "\",\"turnId\":\"turn1\",\"tokenUsage\":{"
                + "\"total\":{\"totalTokens\":31443,\"inputTokens\":31000,\"cachedInputTokens\":12000,\"outputTokens\":443,\"reasoningOutputTokens\":64},"
                + "\"last\":{\"totalTokens\":31443,\"inputTokens\":31000,\"cachedInputTokens\":12000,\"outputTokens\":443,\"reasoningOutputTokens\":64},\"modelContextWindow\":258400}}");
        assertEquals(31443, c.tokensTotal);
        assertEquals(258400, c.contextWindow);
        Cards.Card k = card(c, "tok-turn1");
        assertEquals("Σ 31,443 tokens · 12% ctx (in 31,000 · out 443)", k.header());
        assertTrue(k.body, k.body.contains("12,000 cached"));
    }

    /** Errors: one human line in the header, the raw JSON behind the tap; a 401 becomes the sign-in line. */
    @Test public void errorIsOneHumanLine() throws Exception {
        CodexService.Conv c = conv();
        note(c, "error", "{\"threadId\":\"" + TID + "\",\"turnId\":\"turn1\",\"willRetry\":false,\"error\":{\"message\":"
                + JSONObject.quote("unexpected status 401 Unauthorized: {\"error\":{\"message\":\"Missing bearer or basic authentication in header\",\"type\":\"invalid_request_error\"}}")
                + ",\"codexErrorInfo\":null}}");
        CodexService.Item e = null;
        for (CodexService.Item it : c.items) if ("error".equals(it.type)) e = it;
        assertNotNull(e);
        Cards.Card k = Cards.of(e);
        assertEquals(Cards.ERROR, k.state);
        assertEquals("⚠", k.icon);
        assertEquals("Request failed: Missing bearer or basic authentication in header (401 Unauthorized)", k.head);
        assertTrue(k.body, k.body.contains("invalid_request_error"));
        // turn/completed failed right after: no second error card
        note(c, "turn/completed", "{\"threadId\":\"" + TID + "\",\"turn\":{\"id\":\"turn1\",\"status\":\"failed\",\"error\":{\"message\":\"x\"},\"items\":[]}}");
        int errs = 0;
        for (CodexService.Item it : c.items) if ("error".equals(it.type)) errs++;
        assertEquals(1, errs);
        assertEquals("error", c.state);
    }

    @Test public void retryingErrorIsStatusOnly() throws Exception {
        CodexService.Conv c = conv();
        note(c, "error", "{\"threadId\":\"" + TID + "\",\"willRetry\":true,\"error\":{\"message\":\"stream disconnected\"}}");
        assertTrue(c.items.isEmpty());
        assertTrue(c.activity.startsWith("retrying"));
    }

    @Test public void humanErrorRules() {
        assertEquals("Not signed in or the sign-in expired (401 Unauthorized).", Cards.humanError("HTTP 401 Unauthorized")[0]);
        assertEquals("Usage limit reached — try again later.", Cards.humanError("429 Too Many Requests")[0]);
        assertEquals("boom", Cards.humanError("WARNING: x\nboom\nmore")[0]);
        assertEquals("", Cards.humanError("boom")[1]);
    }

    /** Interrupt: ■ card, running items closed, state idle. */
    @Test public void interruptClosesRunningCards() throws Exception {
        CodexService.Conv c = conv();
        note(c, "turn/started", "{\"threadId\":\"" + TID + "\",\"turn\":{\"id\":\"turn1\"}}");
        note(c, "item/started", item("{\"type\":\"commandExecution\",\"id\":\"call_s\",\"command\":\"sleep 100\",\"cwd\":\"/w\",\"status\":\"inProgress\",\"commandActions\":[]}", false));
        assertEquals(Cards.RUNNING, card(c, "call_s").state);
        note(c, "turn/completed", "{\"threadId\":\"" + TID + "\",\"turn\":{\"id\":\"turn1\",\"status\":\"interrupted\",\"items\":[]}}");
        assertEquals("idle", c.state);
        assertTrue(c.byId.get("call_s").done);
        CodexService.Item stop = null;
        for (CodexService.Item it : c.items) if ("interrupt".equals(it.type)) stop = it;
        assertNotNull(stop);
        assertEquals("■ interrupted", Cards.of(stop).header());
    }

    /** A turn typed in the Terminal (TUI) shows its user message; our own sent text is not doubled. */
    @Test public void userMessagesFromTerminalAppearOnce() throws Exception {
        CodexService.Conv c = conv();
        CodexService.Item local = c.item("local-u-1", "userMessage");
        local.text.append("from the phone");
        c.mapper.pendingEcho.add("from the phone");
        note(c, "item/started", item("{\"type\":\"userMessage\",\"id\":\"u1\",\"content\":[{\"type\":\"text\",\"text\":\"from the phone\",\"text_elements\":[]}]}", false));
        note(c, "item/completed", item("{\"type\":\"userMessage\",\"id\":\"u1\",\"content\":[{\"type\":\"text\",\"text\":\"from the phone\",\"text_elements\":[]}]}", true));
        note(c, "item/started", item("{\"type\":\"userMessage\",\"id\":\"u2\",\"content\":[{\"type\":\"text\",\"text\":\"typed in the terminal\",\"text_elements\":[]}]}", false));
        int n = 0;
        StringBuilder all = new StringBuilder();
        for (CodexService.Item it : c.items) if ("userMessage".equals(it.type)) { n++; all.append(it.text).append('|'); }
        assertEquals("from the phone|typed in the terminal|", all.toString());
        assertEquals(2, n);
    }

    @Test public void commandUnwrapsShell() {
        assertEquals("npm test", LiveMapper.command("/bin/bash -lc 'npm test'", ""));
        assertEquals("ls -la", LiveMapper.command(new org.json.JSONArray().put("bash").put("-lc").put("ls -la"), ""));
        assertEquals("git status", LiveMapper.command("git status", ""));
    }

    /**
     * A whole turn as the live socket delivers it to the chat (the order codex 0.174.0 emits: turn/started, user item,
     * reasoning, plan, command with output, file change, agent deltas, tokens, turn/completed), typed in the Terminal:
     * the chat ends with exactly the user bubble, every card in order, one assistant bubble, idle.
     */
    @Test public void fullLiveTurnFromTerminal() throws Exception {
        CodexService.Conv c = conv();
        String T = "{\"threadId\":\"" + TID + "\",";
        note(c, "turn/started", T + "\"turn\":{\"id\":\"turn7\",\"status\":\"inProgress\",\"items\":[]}}");
        note(c, "item/started", item("{\"type\":\"userMessage\",\"id\":\"u7\",\"content\":[{\"type\":\"text\",\"text\":\"run the tests\"}]}", false));
        note(c, "item/completed", item("{\"type\":\"userMessage\",\"id\":\"u7\",\"content\":[{\"type\":\"text\",\"text\":\"run the tests\"}]}", true));
        note(c, "item/started", item("{\"type\":\"reasoning\",\"id\":\"r7\",\"summary\":[],\"content\":[]}", false));
        note(c, "item/reasoning/summaryTextDelta", T + "\"itemId\":\"r7\",\"delta\":\"**Running tests**\"}");
        note(c, "item/completed", item("{\"type\":\"reasoning\",\"id\":\"r7\",\"summary\":[\"**Running tests**\"],\"content\":[]}", true));
        note(c, "turn/plan/updated", T + "\"turnId\":\"turn7\",\"explanation\":null,\"plan\":[{\"step\":\"Run tests\",\"status\":\"inProgress\"}]}");
        note(c, "item/started", item("{\"type\":\"commandExecution\",\"id\":\"c7\",\"command\":\"npm test\",\"cwd\":\"/w\",\"status\":\"inProgress\",\"commandActions\":[]}", false));
        note(c, "item/commandExecution/outputDelta", T + "\"itemId\":\"c7\",\"delta\":\"ok 1\\n\"}");
        note(c, "item/completed", item("{\"type\":\"commandExecution\",\"id\":\"c7\",\"command\":\"npm test\",\"cwd\":\"/w\",\"status\":\"completed\",\"commandActions\":[],\"aggregatedOutput\":\"ok 1\\n\",\"exitCode\":0}", true));
        note(c, "item/started", item("{\"type\":\"agentMessage\",\"id\":\"m7\",\"text\":\"\"}", false));
        for (String d : new String[]{"All ", "tests ", "pass."}) note(c, "item/agentMessage/delta", T + "\"itemId\":\"m7\",\"delta\":\"" + d + "\"}");
        assertEquals("running", c.state);
        assertEquals("All tests pass.", c.byId.get("m7").text.toString());
        note(c, "item/completed", item("{\"type\":\"agentMessage\",\"id\":\"m7\",\"text\":\"All tests pass.\"}", true));
        note(c, "thread/tokenUsage/updated", T + "\"turnId\":\"turn7\",\"tokenUsage\":{\"total\":{\"totalTokens\":900,\"inputTokens\":800,\"cachedInputTokens\":0,\"outputTokens\":100,\"reasoningOutputTokens\":0},\"last\":{\"totalTokens\":900,\"inputTokens\":800,\"cachedInputTokens\":0,\"outputTokens\":100,\"reasoningOutputTokens\":0},\"modelContextWindow\":null}}");
        note(c, "turn/completed", T + "\"turn\":{\"id\":\"turn7\",\"status\":\"completed\",\"items\":[]}}");
        StringBuilder order = new StringBuilder();
        for (CodexService.Item it : c.items) order.append(Cards.isBubble(it.type) ? it.type : Cards.of(it).icon).append(' ');
        assertEquals("userMessage 💭 ☰ $ agentMessage Σ ", order.toString());
        assertEquals("idle", c.state);
        for (CodexService.Item it : c.items) assertTrue(it.type + " done", it.done);
        assertEquals("All tests pass.", c.preview);
    }
}
