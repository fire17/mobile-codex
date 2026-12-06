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
    private String turnId = "t";                              // current turn (token card per turn)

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
        it.finish();
        return true;
    }

    private void newTurn() {
        turnAssistant.clear();
        turnReasoning.clear();
    }

    /** The card of a tool call (created by function_call / custom_tool_call; item ids equal call ids). */
    private CodexService.Item callCard(CodexService.Conv c, String callId, String type) {
        String id = callItem.get(callId);
        CodexService.Item it = c.item(id != null ? id : "r-c-" + callId, type);
        callItem.put(callId, it.id);
        return it;
    }

    // ------------------------------------------------------------ event_msg

    private boolean applyEvent(CodexService.Conv c, JSONObject p) {
        String et = p.optString("type");
        switch (et) {
            case "task_started":   // EventMsg::TurnStarted, serde rename "task_started" alias "turn_started" (protocol.rs:1605)
            case "turn_started":
                newTurn();
                if (!p.optString("turn_id").isEmpty()) turnId = p.optString("turn_id");
                c.state = "running";
                if (p.has("model_context_window") && !p.isNull("model_context_window")) c.contextWindow = p.optLong("model_context_window", c.contextWindow);
                return true;
            case "task_complete":  // EventMsg::TurnComplete, rename "task_complete" alias "turn_complete" (protocol.rs:1614)
            case "turn_complete": {
                String last = p.isNull("last_agent_message") ? "" : p.optString("last_agent_message", "");
                assistant(c, last); // only if no copy of it was shown in this turn (TurnCompleteEvent.last_agent_message, protocol.rs:2501)
                LiveMapper.closeOpen(c);
                c.state = "idle";
                turnEnded = true;
                return true;
            }
            case "turn_aborted": {  // TurnAbortedEvent {turn_id, reason: interrupted|replaced|review_ended|budget_limited, error?}
                LiveMapper.closeOpen(c);
                c.state = "idle";
                turnEnded = true;
                String reason = p.optString("reason", "interrupted");
                JSONObject err = p.optJSONObject("error");
                LiveMapper.interrupt(c, "interrupted".equals(reason) ? "interrupted" : "turn ended: " + reason.replace('_', ' '),
                        "interrupted".equals(reason) ? "Stopped by you (or from the Terminal)." : "Codex ended the turn (" + reason + ")."
                                + (err == null ? "" : "\n" + err.optString("message")));
                return true;
            }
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
                    LiveMapper.tokens(c, turnId, tot, info.optJSONObject("last_token_usage"), "total_tokens", "input_tokens", "output_tokens", "cached_input_tokens", "reasoning_output_tokens");
                }
                return true;
            }
            case "patch_apply_end": {
                String callId = p.optString("call_id");
                String itemId = callItem.get(callId);
                CodexService.Item it = c.item(itemId != null ? itemId : "r-p-" + callId, "fileChange");
                it.status = p.optBoolean("success", true) ? "completed" : "failed";
                String[] fc = Cards.fileChanges(p.opt("changes"));
                if (!fc[0].isEmpty()) it.title = fc[0];
                if (!fc[1].isEmpty()) it.args = fc[1];
                String out = (p.optString("stdout") + "\n" + p.optString("stderr")).trim();
                if (!out.isEmpty()) { it.text.setLength(0); it.text.append(out); }
                it.finish();
                return true;
            }
            case "mcp_tool_call_end": {  // legacy: {call_id, invocation:{server,tool,arguments}, result: {Ok:CallToolResult}|{Err:msg}}
                JSONObject inv = p.optJSONObject("invocation");
                CodexService.Item it = callCard(c, p.optString("call_id"), "mcpToolCall");
                if (inv != null) { it.title = inv.optString("server") + " · " + inv.optString("tool"); it.args = LiveMapper.argsText(inv.opt("arguments")); }
                JSONObject r = p.optJSONObject("result");
                it.text.setLength(0);
                if (r != null && r.has("Err")) { it.status = "failed"; it.text.append("error: ").append(r.optString("Err")); }
                else { it.status = "completed"; it.text.append(Cards.resultText(r != null && r.has("Ok") ? r.opt("Ok") : r)); }
                it.finish();
                return true;
            }
            case "web_search_end": {     // legacy: {call_id, query, action}
                CodexService.Item it = callCard(c, p.optString("call_id"), "webSearch");
                it.title = p.optString("query", "web search");
                JSONObject a = p.optJSONObject("action");
                if (a != null) { it.text.setLength(0); it.text.append(LiveMapper.webAction(a)); }
                it.finish();
                return true;
            }
            case "entered_review_mode":
            case "exited_review_mode": {
                CodexService.Item it = c.item("r-" + et + "-" + c.items.size(), et.startsWith("entered") ? "enteredReviewMode" : "exitedReviewMode");
                Object rv = p.opt("review_output");
                it.text.append(rv == null || rv == JSONObject.NULL ? "" : rv.toString());
                it.finish();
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
                it.finish();
                return true;
            }
            case "CommandExecution": {  // CommandExecutionItem (snake_case): id == call_id, command [argv], status, aggregated_output, exit_code
                CodexService.Item it = callCard(c, item.optString("id"), "commandExecution");
                it.title = LiveMapper.command(item.opt("command"), it.title);
                it.status = item.optString("status", "completed");
                if (item.has("exit_code") && !item.isNull("exit_code")) it.exitCode = item.optInt("exit_code");
                if (item.has("aggregated_output") && !item.isNull("aggregated_output")) {
                    String o = item.optString("aggregated_output");
                    it.text.setLength(0);
                    it.text.append(o.length() > 20000 ? o.substring(o.length() - 20000) : o);
                }
                it.finish();
                return true;
            }
            case "FileChange": {        // FileChangeItem: id == call_id, changes {path: {type: add|delete|update, content|unified_diff}}, status
                CodexService.Item it = callCard(c, item.optString("id"), "fileChange");
                String[] fc = Cards.fileChanges(item.opt("changes"));
                if (!fc[0].isEmpty()) it.title = fc[0];
                if (!fc[1].isEmpty()) it.args = fc[1];
                it.status = item.isNull("status") ? "completed" : item.optString("status", "completed");
                String out = ((item.isNull("stdout") ? "" : item.optString("stdout")) + "\n" + (item.isNull("stderr") ? "" : item.optString("stderr"))).trim();
                if (!out.isEmpty()) { it.text.setLength(0); it.text.append(out); }
                it.finish();
                return true;
            }
            case "McpToolCall": {       // McpToolCallItem (camelCase): server, tool, arguments, status, result, error
                CodexService.Item it = callCard(c, item.optString("id"), "mcpToolCall");
                it.title = item.optString("server") + " · " + item.optString("tool");
                it.args = LiveMapper.argsText(item.opt("arguments"));
                it.status = item.optString("status", "completed");
                Object err = item.opt("error"), res = item.opt("result");
                it.text.setLength(0);
                if (err != null && err != JSONObject.NULL) { it.status = "failed"; it.text.append("error: ").append(err instanceof JSONObject ? ((JSONObject) err).optString("message", err.toString()) : err.toString()); }
                else if (res != null && res != JSONObject.NULL) it.text.append(Cards.resultText(res));
                it.finish();
                return true;
            }
            case "DynamicToolCall": {   // DynamicToolCallItem: namespace, tool, arguments, status, content_items, success, error
                CodexService.Item it = callCard(c, item.optString("id"), "dynamicToolCall");
                String ns = item.isNull("namespace") ? "" : item.optString("namespace");
                it.title = (ns.isEmpty() ? "" : ns + " · ") + item.optString("tool");
                it.args = LiveMapper.argsText(item.opt("arguments"));
                it.status = item.optString("status", "completed");
                if (item.has("success") && !item.isNull("success") && !item.optBoolean("success")) it.status = "failed";
                if (item.has("content_items") && !item.isNull("content_items")) { it.text.setLength(0); it.text.append(Cards.resultText(item.opt("content_items"))); }
                if (item.has("error") && !item.isNull("error")) { it.text.setLength(0); it.text.append("error: ").append(item.optString("error")); }
                it.finish();
                return true;
            }
            case "WebSearch": {         // WebSearchItem: id, query, action
                CodexService.Item it = callCard(c, item.optString("id"), "webSearch");
                it.title = item.optString("query", "web search");
                JSONObject a = item.optJSONObject("action");
                if (a != null) { it.text.setLength(0); it.text.append(LiveMapper.webAction(a)); }
                it.finish();
                return true;
            }
            case "ImageView": {
                CodexService.Item it = callCard(c, item.optString("id"), "imageView");
                it.title = item.optString("path");
                it.finish();
                return true;
            }
            case "ContextCompaction":
                c.info("info", "Conversation compacted.");
                return true;
            case "EnteredReviewMode":
            case "ExitedReviewMode": {
                CodexService.Item it = c.item("r-rv-" + item.optString("id", String.valueOf(c.items.size())), item.optString("type").startsWith("Entered") ? "enteredReviewMode" : "exitedReviewMode");
                it.text.setLength(0);
                it.text.append(item.optString("review"));
                it.finish();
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
                String name = p.optString("name");
                JSONObject args = null;
                try { args = new JSONObject(p.optString("arguments", "{}")); } catch (Exception ignored) {}
                if ("update_plan".equals(name) && args != null) {   // UpdatePlanArgs {explanation?, plan:[{step,status}]}
                    CodexService.Item it = c.item("r-plan-" + turnId, "plan");
                    it.text.setLength(0);
                    it.text.append(Cards.planText(args.optJSONArray("plan"), args.isNull("explanation") ? null : args.optString("explanation", null)));
                    it.finish();
                    callItem.put(callId, it.id);
                    return true;
                }
                if ("apply_patch".equals(name) && args != null && args.has("input")) return patch(c, callId, args.optString("input"));
                boolean shell = "local_shell_call".equals(rt) || name.isEmpty() || name.contains("shell") || name.contains("exec")
                        || (args != null && (args.has("command") || args.has("cmd")));
                if ("write_stdin".equals(name) && args != null) {
                    CodexService.Item it = c.item("r-c-" + callId, "commandExecution");
                    it.title = "stdin → session " + args.optString("session_id", "?") + (args.optString("chars").isEmpty() ? "" : ": " + Cards.oneLine(args.optString("chars")));
                    it.status = "inProgress";
                    callItem.put(callId, it.id);
                    return true;
                }
                CodexService.Item it = c.item("r-c-" + callId, shell ? "commandExecution" : name.startsWith("mcp__") ? "mcpToolCall" : "dynamicToolCall");
                if (shell) {
                    it.title = commandText(p);
                    String wd = args == null ? "" : args.optString("workdir", args.optString("cwd", ""));
                    if (!wd.isEmpty()) it.args = "cwd: " + wd;
                } else {
                    it.title = name.startsWith("mcp__") ? name.substring(5).replaceFirst("__", " · ") : name;
                    it.args = LiveMapper.argsText(args != null ? args : p.opt("arguments"));
                }
                it.status = "inProgress";
                callItem.put(callId, it.id);
                return true;
            }
            case "custom_tool_call": {
                String callId = p.optString("call_id");
                String name = p.optString("name");
                String input = p.optString("input");
                if ("apply_patch".equals(name)) return patch(c, callId, input);
                CodexService.Item it = c.item("r-c-" + callId, "dynamicToolCall");
                it.title = name;
                it.args = LiveMapper.argsText(input);
                it.status = "inProgress";
                callItem.put(callId, it.id);
                return true;
            }
            case "function_call_output":
            case "custom_tool_call_output": {
                String callId = p.optString("call_id");
                String itemId = callItem.get(callId);
                if (itemId == null) return false;
                CodexService.Item it = c.item(itemId, null);
                String out = outputText(p.opt("output"));
                if ("plan".equals(it.type)) return true;
                java.util.regex.Pattern ec = java.util.regex.Pattern.compile("(?:Exit code|exit_code\"?|exited with code)\\D{0,3}(-?\\d+)");
                java.util.regex.Matcher m = ec.matcher(out);
                if (!m.find()) { m = ec.matcher(String.valueOf(p.opt("output"))); if (!m.find()) m = null; }  // shell tool: {output, metadata:{exit_code}}
                if (m != null && "commandExecution".equals(it.type)) { try { it.exitCode = Integer.parseInt(m.group(1)); } catch (Exception ignored) {} }
                if (!"fileChange".equals(it.type)) {
                    it.text.setLength(0);
                    it.text.append(out.length() > 16000 ? out.substring(out.length() - 16000) : out);
                } else if (!out.isEmpty() && !out.equals(it.text.toString())) {
                    it.text.setLength(0);
                    it.text.append(out);
                }
                boolean running = "commandExecution".equals(it.type) && it.exitCode == null && out.matches("(?s).*Process running with session ID.*");
                if (!running) { it.status = it.exitCode != null && it.exitCode != 0 ? "failed" : "completed"; it.finish(); }
                return true;
            }
            case "reasoning": {  // ResponseItem::Reasoning {summary:[{type:summary_text, text}]} (deduped against Reasoning / agent_reasoning)
                JSONArray sum = p.optJSONArray("summary");
                return sum != null && sum.length() > 0 && reasoning(c, LiveMapper.joinStrings(sum));
            }
            case "web_search_call": {
                JSONObject action = p.optJSONObject("action");
                CodexService.Item it = c.item("r-w-" + p.optString("id", String.valueOf(c.items.size())), "webSearch");
                it.title = action == null ? "web search" : action.optString("query", action.optString("url", "web search"));
                if (action != null) { it.text.setLength(0); it.text.append(LiveMapper.webAction(action)); }
                it.finish();
                return true;
            }
            default:
                return false;
        }
    }

    /** apply_patch input ("*** Begin Patch … *** Update File: x …") -> file change card with the patch as diff. */
    private boolean patch(CodexService.Conv c, String callId, String input) {
        CodexService.Item it = c.item("r-c-" + callId, "fileChange");
        StringBuilder files = new StringBuilder();
        int add = 0, del = 0;
        for (String l : input.split("\n")) {
            if (l.startsWith("*** Add File: ") || l.startsWith("*** Update File: ") || l.startsWith("*** Delete File: ")) {
                if (files.length() > 0) files.append('\n');
                String kind = l.startsWith("*** Add") ? "add" : l.startsWith("*** Delete") ? "delete" : "edit";
                files.append(kind).append(' ').append(l.substring(l.indexOf(": ") + 2).trim());
            } else if (l.startsWith("+")) add++;
            else if (l.startsWith("-")) del++;
        }
        it.title = files.length() == 0 ? "apply patch" : files + (files.indexOf("\n") < 0 ? "  +" + add + " −" + del : "");
        it.args = input.length() > 12000 ? input.substring(0, 12000) + "\n…" : input;
        it.status = "inProgress";
        callItem.put(callId, it.id);
        return true;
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
        if (s.startsWith("[{")) { try { String t = outputText(new JSONArray(s)); if (!t.isEmpty()) return t; } catch (Exception ignored) {} }
        return s;
    }
}
