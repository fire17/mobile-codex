package dev.mobilecodex;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Maps Codex rollout lines ({timestamp, type, payload}) onto the shared conversation model (Simple/Full engines).
 * Plain Java + org.json, no Android calls, so it is unit-tested on the JVM (app/src/test, RolloutParserTest).
 *
 * Codex persists a conversation in one of two history modes (openai/codex @3ce8141):
 *  - legacy: event_msg user_message / agent_message / agent_reasoning (rollout/src/policy.rs:152-163, kept only
 *    when history_mode is Legacy);
 *  - paginated, which the TUI and `codex exec` request for every non-ephemeral thread (tui/src/app_server_session.rs:316,
 *    exec/src/lib.rs:1753): those legacy events are NOT written; the turn's items are written as
 *    event_msg item_completed {item: TurnItem} instead (policy.rs:141 and :260-292, protocol/src/items.rs:60-91).
 * In BOTH modes the raw model output is also written as response_item message {role:"assistant",
 * content:[{type:"output_text",text}]} (policy.rs:86-106, protocol/src/models.rs:1152-1170 and ContentItem::OutputText).
 * So the same assistant text can arrive two or three times (response_item + agent_message|item_completed, and
 * task_complete.last_agent_message): it is rendered from whichever copy comes first and the others are dropped
 * (per turn, by text).
 */
final class RolloutParser {
    volatile long offset;                                            // rollout lines applied so far (a restarted tail resumes after them)
    final List<String> pendingEcho = new ArrayList<>();       // local user bubbles not yet seen in the rollout
    final Map<String, String> callItem = new HashMap<>();     // call_id -> item id
    boolean turnEnded;                                        // set when a turn ends; the engine clears it
    private final Set<String> turnAssistant = new HashSet<>(); // assistant texts already shown in this turn
    private final Set<String> turnReasoning = new HashSet<>();

    boolean apply(CodexService.Conv c, JSONObject line) {
        String type = line.optString("type");
        JSONObject p = line.optJSONObject("payload");
        if (p == null) return false;
        switch (type) {
            case "session_meta": {
                JSONObject meta = p.optJSONObject("meta") != null ? p.optJSONObject("meta") : p;
                String sid = meta.optString("id", "");
                if (sid.isEmpty()) sid = meta.optString("session_id", "");
                if (!sid.isEmpty()) c.sessionId = sid;
                return false;
            }
            case "turn_context": {
                String m = p.optString("model", "");
                if (!m.isEmpty()) c.model = m;
                String eff = p.optString("effort", "");
                if (!eff.isEmpty() && !"null".equals(eff)) c.effort = eff;
                return true;
            }
            case "compacted":
                c.info("info", "Conversation compacted.");
                return true;
            case "event_msg":
                return applyEvent(c, p);
            case "response_item":
                return applyResponseItem(c, p);
            default:
                return false;
        }
    }

    // ------------------------------------------------------------ shared bubbles (one per text and turn)

    private boolean assistant(CodexService.Conv c, String text) {
        text = text == null ? "" : text.trim();
        if (text.isEmpty() || !turnAssistant.add(text)) return false;
        CodexService.Item it = c.item("r-a-" + offset + "-" + c.items.size(), "agentMessage");
        it.text.append(text);
        it.done = true;
        c.preview = CodexService.oneLine(text);
        return true;
    }

    private boolean user(CodexService.Conv c, String msg) {
        msg = msg == null ? "" : msg.trim();
        if (msg.isEmpty()) return false;
        // one persisted copy per history mode (user_message OR item_completed UserMessage; response_item user-role
        // messages are ignored), so no per-turn dedupe here: the same text sent twice must show twice
        if (!pendingEcho.isEmpty() && pendingEcho.get(0).equals(msg)) { pendingEcho.remove(0); return false; } // already shown locally
        CodexService.Item it = c.item("r-u-" + offset + "-" + c.items.size(), "userMessage");
        it.text.append(msg);
        it.done = true;
        if ("New chat".equals(c.title)) c.title = CodexService.oneLine(msg);
        return true;
    }

    private boolean reasoning(CodexService.Conv c, String text) {
        text = text == null ? "" : text.trim();
        if (text.isEmpty() || !turnReasoning.add(text)) return false;
        CodexService.Item it = c.item("r-r-" + offset + "-" + c.items.size(), "reasoning");
        it.text.append(text);
        it.done = true;
        return true;
    }

    private void newTurn() {
        turnAssistant.clear();
        turnReasoning.clear();
    }

    // ------------------------------------------------------------ event_msg

    private boolean applyEvent(CodexService.Conv c, JSONObject p) {
        String et = p.optString("type");
        switch (et) {
            case "task_started":   // EventMsg::TurnStarted, serde rename "task_started" alias "turn_started" (protocol.rs:1605)
            case "turn_started":
                newTurn();
                c.state = "running";
                if (p.has("model_context_window") && !p.isNull("model_context_window")) c.contextWindow = p.optLong("model_context_window", c.contextWindow);
                return true;
            case "task_complete":  // EventMsg::TurnComplete, rename "task_complete" alias "turn_complete" (protocol.rs:1614)
            case "turn_complete": {
                String last = p.isNull("last_agent_message") ? "" : p.optString("last_agent_message", "");
                assistant(c, last); // only if no copy of it was shown in this turn (TurnCompleteEvent.last_agent_message, protocol.rs:2501)
                c.state = "idle";
                turnEnded = true;
                return true;
            }
            case "turn_aborted":
                c.state = "idle";
                turnEnded = true;
                c.info("info", "Stopped.");
                return true;
            case "user_message":   // legacy history (UserMessageEvent.message, protocol.rs:2956)
                return user(c, p.optString("message"));
            case "agent_message":  // legacy history (AgentMessageEvent.message, protocol.rs:2923)
                return assistant(c, p.optString("message"));
            case "agent_reasoning":
                return reasoning(c, p.optString("text"));
            case "token_count": {
                JSONObject info = p.optJSONObject("info");
                if (info != null) {
                    JSONObject tot = info.optJSONObject("total_token_usage");
                    if (tot != null) c.tokensTotal = tot.optLong("total_tokens", c.tokensTotal);
                    if (info.has("model_context_window") && !info.isNull("model_context_window")) c.contextWindow = info.optLong("model_context_window", c.contextWindow);
                }
                return true;
            }
            case "patch_apply_end": {
                String callId = p.optString("call_id");
                String itemId = callItem.get(callId);
                CodexService.Item it = c.item(itemId != null ? itemId : "r-p-" + callId, "fileChange");
                it.status = p.optBoolean("success", true) ? "completed" : "failed";
                it.done = true;
                return true;
            }
            case "entered_review_mode":
            case "exited_review_mode": {
                CodexService.Item it = c.item("r-" + et + "-" + c.items.size(), et.startsWith("entered") ? "enteredReviewMode" : "exitedReviewMode");
                Object rv = p.opt("review_output");
                it.text.append(rv == null || rv == JSONObject.NULL ? "" : rv.toString());
                it.done = true;
                return true;
            }
            case "context_compacted":
                c.info("info", "Conversation compacted.");
                return true;
            case "item_completed":  // paginated history: ItemCompletedEvent {thread_id, turn_id, item: TurnItem} (protocol.rs:2242-2245)
                return applyTurnItem(c, p.optJSONObject("item"));
            default:
                return false;
        }
    }

    /** TurnItem is serde-tagged by its variant name: "UserMessage", "AgentMessage", "Reasoning", "Plan", ... (items.rs:37-91). */
    private boolean applyTurnItem(CodexService.Conv c, JSONObject item) {
        if (item == null) return false;
        switch (item.optString("type")) {
            case "AgentMessage": // AgentMessageItem.content: Vec<AgentMessageContent::Text {text}> (items.rs:144-146, :186-191)
                return assistant(c, joinText(item.optJSONArray("content")));
            case "UserMessage":  // UserMessageItem.content: Vec<UserInput::Text {text, ..}> (items.rs:95-101, user_input.rs:16-20)
                return user(c, joinText(item.optJSONArray("content")));
            case "Reasoning": {  // ReasoningItem.summary_text: Vec<String> (items.rs:230-235)
                JSONArray s = item.optJSONArray("summary_text");
                StringBuilder sb = new StringBuilder();
                for (int i = 0; s != null && i < s.length(); i++) { if (sb.length() > 0) sb.append("\n\n"); sb.append(s.optString(i)); }
                return reasoning(c, sb.toString());
            }
            case "Plan": {
                CodexService.Item it = c.item("r-plan-" + c.items.size(), "plan");
                it.text.append(item.optString("text"));
                it.done = true;
                return true;
            }
            default:
                return false;
        }
    }

    /** Concatenates the text parts of a content array ({type:"output_text"|"Text"|"text"|..., text}). */
    private static String joinText(JSONArray content) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; content != null && i < content.length(); i++) {
            JSONObject part = content.optJSONObject(i);
            if (part == null || !part.has("text")) continue;
            String ty = part.optString("type").toLowerCase();
            if (ty.contains("image") || ty.contains("audio")) continue;
            sb.append(part.optString("text"));
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ response_item

    private boolean applyResponseItem(CodexService.Conv c, JSONObject p) {
        String rt = p.optString("type");
        switch (rt) {
            case "message": // ResponseItem::Message {role, content: Vec<ContentItem>, phase} (models.rs:1152-1170)
                // only the assistant's own output; user-role items also carry instructions/environment context
                if (!"assistant".equals(p.optString("role"))) return false;
                return assistant(c, joinText(p.optJSONArray("content")));
            case "function_call":
            case "local_shell_call": {
                String callId = p.optString("call_id", p.optString("id"));
                String cmd = commandText(p);
                CodexService.Item it = c.item("r-c-" + callId, "commandExecution");
                it.title = cmd;
                it.status = "inProgress";
                callItem.put(callId, it.id);
                return true;
            }
            case "custom_tool_call": {
                String callId = p.optString("call_id");
                String name = p.optString("name");
                String input = p.optString("input");
                if ("apply_patch".equals(name)) {
                    CodexService.Item it = c.item("r-c-" + callId, "fileChange");
                    StringBuilder files = new StringBuilder();
                    int add = 0, del = 0;
                    for (String l : input.split("\n")) {
                        if (l.startsWith("*** Add File: ") || l.startsWith("*** Update File: ") || l.startsWith("*** Delete File: ")) {
                            if (files.length() > 0) files.append('\n');
                            files.append(l.substring(4).replace(" File:", ""));
                        } else if (l.startsWith("+")) add++;
                        else if (l.startsWith("-")) del++;
                    }
                    it.title = files + "  +" + add + " −" + del;
                    it.text.setLength(0);
                    it.text.append(input.length() > 6000 ? input.substring(0, 6000) + "\n…" : input);
                    callItem.put(callId, it.id);
                } else {
                    CodexService.Item it = c.item("r-c-" + callId, "dynamicToolCall");
                    it.title = name;
                    callItem.put(callId, it.id);
                }
                return true;
            }
            case "function_call_output":
            case "custom_tool_call_output": {
                String callId = p.optString("call_id");
                String itemId = callItem.get(callId);
                if (itemId == null) return false;
                CodexService.Item it = c.item(itemId, null);
                String out = outputText(p.opt("output"));
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:Exit code|exit_code\"?)\\D{0,3}(-?\\d+)").matcher(out);
                if (m.find()) { try { it.exitCode = Integer.parseInt(m.group(1)); } catch (Exception ignored) {} }
                if ("commandExecution".equals(it.type) || "dynamicToolCall".equals(it.type)) {
                    it.text.setLength(0);
                    it.text.append(out.length() > 16000 ? out.substring(out.length() - 16000) : out);
                }
                it.status = "completed";
                it.done = true;
                return true;
            }
            case "web_search_call": {
                JSONObject action = p.optJSONObject("action");
                CodexService.Item it = c.item("r-w-" + p.optString("id", String.valueOf(c.items.size())), "webSearch");
                it.title = action == null ? "web search" : action.optString("query", action.optString("url", "web search"));
                it.done = true;
                return true;
            }
            default:
                return false;
        }
    }

    static String commandText(JSONObject p) {
        JSONObject action = p.optJSONObject("action");
        JSONArray cmd = action != null ? action.optJSONArray("command") : null;
        if (cmd == null) {
            try {
                JSONObject args = new JSONObject(p.optString("arguments", "{}"));
                cmd = args.optJSONArray("command");
                if (cmd == null && args.has("cmd")) return args.optString("cmd");
                if (cmd == null) return p.optString("name") + " " + args;
            } catch (Exception e) {
                return p.optString("name") + " " + p.optString("arguments");
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cmd.length(); i++) { if (i > 0) sb.append(' '); sb.append(cmd.optString(i)); }
        String s = sb.toString();
        // ["bash","-lc","real command"] -> real command
        if (cmd.length() == 3 && cmd.optString(1).startsWith("-") && cmd.optString(0).matches(".*(sh|bash|zsh)$")) s = cmd.optString(2);
        return s;
    }

    static String outputText(Object o) {
        if (o == null || o == JSONObject.NULL) return "";
        if (o instanceof JSONObject) {
            JSONObject j = (JSONObject) o;
            if (j.has("content")) return outputText(j.opt("content"));
            if (j.has("output")) return outputText(j.opt("output"));
            return j.toString();
        }
        if (o instanceof JSONArray) {
            JSONArray a = (JSONArray) o;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < a.length(); i++) {
                JSONObject part = a.optJSONObject(i);
                if (part != null) sb.append(part.optString("text"));
            }
            return sb.toString();
        }
        String s = o.toString();
        if (s.startsWith("{")) { try { return outputText(new JSONObject(s)); } catch (Exception ignored) {} }
        return s;
    }
}
