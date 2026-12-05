package dev.mobilecodex;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * RolloutParser against rollout lines shaped exactly like Codex writes them (openai/codex @3ce8141):
 *  - line: RolloutLine {timestamp, type, payload} (rollout/src/recorder.rs, protocol RolloutItem serde tag "type"/"payload")
 *  - response_item message: ResponseItem::Message {type:"message", role, content:[ContentItem], phase}
 *    (protocol/src/models.rs:1152-1170; ContentItem tag "type" snake_case: input_text / output_text)
 *  - event_msg: EventMsg serde tag "type" snake_case (protocol.rs:1551-1555); TurnStarted = "task_started",
 *    TurnComplete = "task_complete" {turn_id, last_agent_message} (protocol.rs:1605, :1614, :2491-2501)
 *  - legacy history: user_message {message}, agent_message {message, phase} (protocol.rs:2918-2956)
 *  - paginated history (TUI + exec default): item_completed {thread_id, turn_id, item: TurnItem} with TurnItem tag
 *    "type" = variant name; AgentMessage.content [{type:"Text", text}], UserMessage.content [{type:"text", text,
 *    text_elements}] (protocol/src/items.rs:37-101, :144-146, :186-191; user_input.rs:13-20); persistence rules in
 *    rollout/src/policy.rs:133-163 and :239-292.
 */
public class RolloutParserTest {
    private static final String SID = "01a2463b-610d-77a2-80d8-7a34510bbcb7";
    private static final String TS = "\"timestamp\":\"2026-12-05T13:03:01.000Z\"";

    private static String line(String type, String payload) { return "{" + TS + ",\"type\":\"" + type + "\",\"payload\":" + payload + "}"; }
    private static String ev(String payload) { return line("event_msg", payload); }
    private static String ri(String payload) { return line("response_item", payload); }

    private static String sessionMeta(String mode) {
        return line("session_meta", "{\"id\":\"" + SID + "\",\"session_id\":\"" + SID + "\",\"timestamp\":\"2026-12-05T13:03:00.000Z\","
                + "\"cwd\":\"/home/codex1/work\",\"originator\":\"codex-tui\",\"cli_version\":\"0.174.0\",\"history_mode\":\"" + mode + "\"}");
    }
    private static String turnContext() {
        return line("turn_context", "{\"turn_id\":\"t1\",\"cwd\":\"/home/codex1/work\",\"approval_policy\":\"never\","
                + "\"sandbox_policy\":{\"type\":\"danger-full-access\"},\"model\":\"gpt-5.5-codex\",\"effort\":\"medium\",\"summary\":\"auto\"}");
    }
    private static String taskStarted(String turn) { return ev("{\"type\":\"task_started\",\"turn_id\":\"" + turn + "\",\"model_context_window\":258400}"); }
    private static String taskComplete(String turn, String last) {
        return ev("{\"type\":\"task_complete\",\"turn_id\":\"" + turn + "\",\"last_agent_message\":" + (last == null ? "null" : JSONObject.quote(last)) + "}");
    }
    private static String userResponseItem(String text) {
        return ri("{\"type\":\"message\",\"role\":\"user\",\"content\":[{\"type\":\"input_text\",\"text\":" + JSONObject.quote(text) + "}]}");
    }
    private static String envContextItem() {
        return ri("{\"type\":\"message\",\"role\":\"user\",\"content\":[{\"type\":\"input_text\",\"text\":\"<environment_context>\\n  <cwd>/home/codex1/work</cwd>\\n</environment_context>\"}]}");
    }
    private static String developerItem() {
        return ri("{\"type\":\"message\",\"role\":\"developer\",\"content\":[{\"type\":\"input_text\",\"text\":\"<permissions instructions>...\"}]}");
    }
    private static String assistantResponseItem(String text, String phase) {
        return ri("{\"type\":\"message\",\"id\":\"msg_1\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":" + JSONObject.quote(text)
                + ",\"annotations\":[]}]" + (phase == null ? "" : ",\"phase\":\"" + phase + "\"") + "}");
    }
    private static String reasoningItem() {
        return ri("{\"type\":\"reasoning\",\"id\":\"rs_1\",\"summary\":[],\"encrypted_content\":\"gAAAA\"}");
    }
    private static String legacyUser(String text) { return ev("{\"type\":\"user_message\",\"message\":" + JSONObject.quote(text) + ",\"images\":[],\"local_images\":[],\"text_elements\":[]}"); }
    private static String legacyAgent(String text, String phase) {
        return ev("{\"type\":\"agent_message\",\"message\":" + JSONObject.quote(text) + ",\"phase\":" + (phase == null ? "null" : "\"" + phase + "\"") + ",\"memory_citation\":null}");
    }
    private static String pagedUser(String text) {
        return ev("{\"type\":\"item_completed\",\"thread_id\":\"" + SID + "\",\"turn_id\":\"t1\",\"item\":{\"type\":\"UserMessage\",\"id\":\"u1\","
                + "\"content\":[{\"type\":\"text\",\"text\":" + JSONObject.quote(text) + ",\"text_elements\":[]}]},\"completed_at_ms\":0}");
    }
    private static String pagedAgent(String text, String phase) {
        return ev("{\"type\":\"item_completed\",\"thread_id\":\"" + SID + "\",\"turn_id\":\"t1\",\"item\":{\"type\":\"AgentMessage\",\"id\":\"m1\","
                + "\"content\":[{\"type\":\"Text\",\"text\":" + JSONObject.quote(text) + "}]" + (phase == null ? "" : ",\"phase\":\"" + phase + "\"") + "},\"completed_at_ms\":0}");
    }
    private static String tokenCount(long total) {
        String u = "{\"input_tokens\":31000,\"cached_input_tokens\":0,\"output_tokens\":443,\"reasoning_output_tokens\":0,\"total_tokens\":" + total + "}";
        return ev("{\"type\":\"token_count\",\"info\":{\"total_token_usage\":" + u + ",\"last_token_usage\":" + u + ",\"model_context_window\":258400},\"rate_limits\":null}");
    }

    private static CodexService.Conv conv() {
        CodexService.Conv c = new CodexService.Conv("t");
        c.engine = "simple";
        return c;
    }

    /** What TmuxEngine.send() does: a local user bubble + pending echo. */
    private static void sendLocally(CodexService.Conv c, RolloutParser p, String text) {
        CodexService.Item u = c.item("local-u-" + System.nanoTime(), "userMessage");
        u.text.append(text);
        u.done = true;
        p.pendingEcho.add(text.trim());
    }

    private static void feed(CodexService.Conv c, RolloutParser p, String... lines) throws Exception {
        for (String l : lines) { p.offset++; p.apply(c, new JSONObject(l)); }
    }

    private static List<String> texts(CodexService.Conv c, String type) {
        List<String> out = new ArrayList<>();
        for (CodexService.Item it : c.items) if (type.equals(it.type)) out.add(it.text.toString());
        return out;
    }

    private static void report(String name, CodexService.Conv c) {
        System.out.println("[" + name + "] user=" + texts(c, "userMessage") + " assistant=" + texts(c, "agentMessage")
                + " tokens=" + c.tokensTotal + " ctx=" + c.contextWindow + " state=" + c.state + " sid=" + c.sessionId);
    }

    /** Paginated history: what Simple/Full write today (the device case: user bubbles + tokens, no assistant). */
    @Test public void paginatedTurnRendersAssistantOnce() throws Exception {
        CodexService.Conv c = conv();
        RolloutParser p = new RolloutParser();
        sendLocally(c, p, "Yo yo");
        feed(c, p, sessionMeta("paginated"), taskStarted("t1"), turnContext(), developerItem(), envContextItem(),
                userResponseItem("Yo yo"), pagedUser("Yo yo"), reasoningItem(),
                assistantResponseItem("Yo! What's up?", "final_answer"), pagedAgent("Yo! What's up?", "final_answer"),
                tokenCount(31443), taskComplete("t1", "Yo! What's up?"));
        report("paginated", c);
        assertEquals(java.util.Arrays.asList("Yo yo"), texts(c, "userMessage"));
        assertEquals(java.util.Arrays.asList("Yo! What's up?"), texts(c, "agentMessage"));
        assertEquals(31443, c.tokensTotal);
        assertEquals(258400, c.contextWindow);
        assertEquals("idle", c.state);
        assertEquals(SID, c.sessionId);
        assertTrue(p.turnEnded);
    }

    /** Legacy history: response_item + agent_message + last_agent_message, still exactly one bubble. */
    @Test public void legacyTurnRendersAssistantOnce() throws Exception {
        CodexService.Conv c = conv();
        RolloutParser p = new RolloutParser();
        sendLocally(c, p, "Hello");
        feed(c, p, sessionMeta("legacy"), taskStarted("t1"), turnContext(), userResponseItem("Hello"), legacyUser("Hello"),
                assistantResponseItem("Hi! How can I help?", null), legacyAgent("Hi! How can I help?", null),
                tokenCount(12000), taskComplete("t1", "Hi! How can I help?"));
        report("legacy", c);
        assertEquals(java.util.Arrays.asList("Hello"), texts(c, "userMessage"));
        assertEquals(java.util.Arrays.asList("Hi! How can I help?"), texts(c, "agentMessage"));
        assertEquals("idle", c.state);
    }

    /** The assistant copy arrives only as the raw response_item (no item_completed yet): shown immediately. */
    @Test public void responseItemAloneRendersBeforeTurnEnds() throws Exception {
        CodexService.Conv c = conv();
        RolloutParser p = new RolloutParser();
        feed(c, p, taskStarted("t1"), userResponseItem("x"), assistantResponseItem("streamed early", "commentary"));
        assertEquals(java.util.Arrays.asList("streamed early"), texts(c, "agentMessage"));
        assertEquals("running", c.state);
    }

    /** Only task_complete.last_agent_message carries the text: still one bubble. */
    @Test public void lastAgentMessageFallback() throws Exception {
        CodexService.Conv c = conv();
        RolloutParser p = new RolloutParser();
        feed(c, p, taskStarted("t1"), taskComplete("t1", "only here"));
        assertEquals(java.util.Arrays.asList("only here"), texts(c, "agentMessage"));
    }

    /** Commentary then final answer in one turn: both, in order, each once. */
    @Test public void commentaryAndFinalAnswer() throws Exception {
        CodexService.Conv c = conv();
        RolloutParser p = new RolloutParser();
        feed(c, p, taskStarted("t1"),
                assistantResponseItem("Let me look.", "commentary"), pagedAgent("Let me look.", "commentary"),
                assistantResponseItem("Done: 3 files.", "final_answer"), pagedAgent("Done: 3 files.", "final_answer"),
                taskComplete("t1", "Done: 3 files."));
        assertEquals(java.util.Arrays.asList("Let me look.", "Done: 3 files."), texts(c, "agentMessage"));
    }

    /** The same answer in two different turns is shown twice (dedupe is per turn). */
    @Test public void sameTextInTwoTurns() throws Exception {
        CodexService.Conv c = conv();
        RolloutParser p = new RolloutParser();
        feed(c, p, taskStarted("t1"), assistantResponseItem("OK", null), pagedAgent("OK", null), taskComplete("t1", "OK"),
                taskStarted("t2"), assistantResponseItem("OK", null), pagedAgent("OK", null), taskComplete("t2", "OK"));
        assertEquals(java.util.Arrays.asList("OK", "OK"), texts(c, "agentMessage"));
    }

    /** Cold history (resume, nothing sent from the app): user bubbles come from the rollout, instructions are not shown. */
    @Test public void coldHistoryShowsUserFromRollout() throws Exception {
        CodexService.Conv c = conv();
        RolloutParser p = new RolloutParser();
        feed(c, p, sessionMeta("paginated"), taskStarted("t1"), developerItem(), envContextItem(), userResponseItem("Yo yo"),
                pagedUser("Yo yo"), assistantResponseItem("Yo!", "final_answer"), pagedAgent("Yo!", "final_answer"), taskComplete("t1", "Yo!"));
        report("cold", c);
        assertEquals(java.util.Arrays.asList("Yo yo"), texts(c, "userMessage"));
        assertEquals(java.util.Arrays.asList("Yo!"), texts(c, "agentMessage"));
        assertEquals("Yo yo", c.title);
    }
}
