package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;

/**
 * Enforces the provider contract that every {@code assistant.tool_calls[i].id} is answered by
 * exactly one {@code role:"tool"} message carrying that {@code tool_call_id}, before the next
 * assistant turn.
 *
 * <p>DeepSeek Chat Completions rejects a request with HTTP 400 as soon as one id is unanswered or
 * one tool message has no matching call. Because the history is kept across turns, a single
 * malformed batch poisons every later request in the session, so the invariant is enforced at two
 * points: when a batch is answered (refusal, interruption, stop) and again on the assembled
 * conversation right before a request is serialized.
 */
public final class ToolCallPairing {
  /** Prefix of every receipt that proves a call was never dispatched. */
  public static final String NOT_EXECUTED = "未执行：";

  /**
   * Prefix for a receipt this class had to synthesize because the turn lost its answer. A missing
   * receipt does not prove the call never ran: it may have been dispatched and interrupted. The
   * wording therefore stays in the three-valued {@code UNKNOWN} state and never claims the world is
   * unchanged.
   */
  public static final String UNKNOWN_STATE = "状态未知：";

  public static final String REPAIR_REASON =
      "[PAIRING_REPAIRED_UNKNOWN] 该调用上一轮缺失回执（可能已执行或中断），无法确认是否产生世界副作用；"
          + "禁止直接重放写动作，请先重新观察并用 task_result 核对原回执与库存现状";

  /** One repair pass outcome. {@code changed} is false when the conversation was already paired. */
  public record RepairResult(
      List<JsonObject> messages, int answeredMissing, int droppedOrphan, boolean changed) {}

  static int groupEnd(List<JsonObject> messages, int start) {
    int end = start + 1;
    while (end < messages.size() && "tool".equals(str(messages.get(end), "role"))) end++;
    return end;
  }

  static String callId(JsonElement value) {
    if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) return "";
    String id = value.getAsString();
    return id.isBlank() || id.length() > 256 || !id.equals(id.trim()) ? "" : id;
  }

  private static List<String> declaredIds(JsonObject assistant) {
    if (!assistant.has("tool_calls")) return List.of();
    if (!assistant.get("tool_calls").isJsonArray()) return null;
    Set<String> ids = new LinkedHashSet<>();
    for (JsonElement call : assistant.getAsJsonArray("tool_calls")) {
      if (!call.isJsonObject()) return null;
      String id = callId(call.getAsJsonObject().get("id"));
      if (id.isEmpty() || !ids.add(id)) return null;
    }
    return List.copyOf(ids);
  }

  static boolean declarationsValid(List<JsonObject> messages) {
    return messages == null || messages.stream()
        .noneMatch(msg -> "assistant".equals(str(msg, "role")) && declaredIds(msg) == null);
  }

  static boolean completeGroup(List<JsonObject> messages, int start, int end) {
    List<String> ids = declaredIds(messages.get(start));
    if (ids == null || end - start - 1 != ids.size()) return false;
    Set<String> missing = new HashSet<>(ids);
    for (int i = start + 1; i < end; i++) {
      if (!missing.remove(callId(messages.get(i).get("tool_call_id")))) return false;
    }
    return missing.isEmpty();
  }

  /**
   * Appends one tool result message per call, in call order, so a batch answered here is always
   * complete.
   *
   * <p>The {@code fallback} text is used for a call the caller did not classify; it must describe
   * only what the caller can prove. Callers that know a call was never dispatched pass a
   * {@link #NOT_EXECUTED} receipt; everything else is {@link #UNKNOWN_STATE}.
   *
   * @param calls the assistant turn's tool_calls
   * @param contentsByCallId receipt text per call id; ids absent from the map get {@code fallback}
   * @param target the list the tool messages are appended to
   * @param fallback receipt text for calls without an explicit entry
   * @return how many tool messages were appended
   */
  public static int answerBatch(
      JsonArray calls,
      Map<String, String> contentsByCallId,
      List<JsonObject> target,
      String fallback) {
    if (calls == null || target == null) return 0;
    Map<String, String> contents = contentsByCallId == null ? Map.of() : contentsByCallId;
    String defaultContent =
        fallback == null || fallback.isBlank() ? UNKNOWN_STATE + REPAIR_REASON : fallback;
    int written = 0;
    for (JsonElement el : calls) {
      if (el == null || !el.isJsonObject()) continue;
      String id = callId(el.getAsJsonObject().get("id"));
      if (id.isBlank()) continue;
      String content = contents.get(id);
      target.add(toolMessage(id, content == null || content.isBlank() ? defaultContent : content));
      written++;
    }
    return written;
  }

  /**
   * Returns a copy of the conversation with pairing repaired.
   *
   * <p>Missing receipts are appended as {@link #UNKNOWN_STATE} receipts — never as "not executed",
   * because a lost answer means the result is unknown, not that nothing happened. Tool messages with
   * a blank id, a duplicate id, an id no call declared, or no enclosing assistant turn are dropped.
   * Tool messages of one turn stay contiguous directly after that turn, which is what the provider
   * requires. Message references are reused, so callers may adopt the returned list as their new
   * history.
   *
   * <p>This pass closes groups only for provider-shape reasons. Callers must run any semantic gate
   * that depends on an <em>unclosed</em> group (reasoning replay integrity, unresolved-write
   * reconciliation) on the original conversation before calling this.
   *
   * @param messages the conversation to check
   * @return the repaired conversation plus what changed
   */
  public static RepairResult repair(List<JsonObject> messages) {
    if (messages == null || messages.isEmpty() || !declarationsValid(messages)) {
      return new RepairResult(messages == null ? List.of() : messages, 0, 0, false);
    }
    List<JsonObject> out = new ArrayList<>(messages.size() + 4);
    int answered = 0;
    int dropped = 0;
    int i = 0;
    while (i < messages.size()) {
      JsonObject m = messages.get(i);
      String role = str(m, "role");
      if ("assistant".equals(role) && hasCalls(m)) {
        List<String> expected = declaredIds(m);
        int groupEnd = groupEnd(messages, i);
        LinkedHashMap<String, JsonObject> kept = new LinkedHashMap<>();
        for (int j = i + 1; j < groupEnd; j++) {
          JsonObject t = messages.get(j);
          String id = callId(t.get("tool_call_id"));
          if (id.isBlank() || !expected.contains(id) || kept.containsKey(id)) {
            dropped++;
            continue;
          }
          kept.put(id, t);
        }
        out.add(m);
        if (kept.size() == expected.size()) {
          out.addAll(kept.values());
          i = groupEnd;
          continue;
        }
        for (String id : expected) {
          JsonObject result = kept.get(id);
          if (result == null) {
            result = toolMessage(id, UNKNOWN_STATE + REPAIR_REASON);
            answered++;
          }
          out.add(result);
        }
        i = groupEnd;
        continue;
      }
      if ("tool".equals(role)) {
        // A tool message that no assistant turn of this conversation owns is unanswerable.
        dropped++;
        i++;
        continue;
      }
      out.add(m);
      i++;
    }
    return new RepairResult(out, answered, dropped, answered > 0 || dropped > 0);
  }

  /**
   * Lists pairing violations without repairing them, for diagnostics and tests.
   *
   * @param messages the conversation to inspect
   * @return one human-readable line per violation, empty when the conversation is paired
   */
  public static List<String> violations(List<JsonObject> messages) {
    List<String> out = new ArrayList<>();
    if (messages == null) return out;
    int i = 0;
    while (i < messages.size()) {
      JsonObject m = messages.get(i);
      String role = str(m, "role");
      if ("tool".equals(role)) {
        out.add("line " + i + ": tool message outside an assistant turn");
        i++;
        continue;
      }
      if (!"assistant".equals(role)) {
        i++;
        continue;
      }
      List<String> expected = declaredIds(m);
      if (expected == null) {
        out.add("line " + i + ": invalid or duplicate tool call id");
        i++;
        continue;
      }
      if (expected.isEmpty()) {
        i++;
        continue;
      }
      Set<String> answered = new HashSet<>();
      int j = i + 1;
      while (j < messages.size() && "tool".equals(str(messages.get(j), "role"))) {
        String id = callId(messages.get(j).get("tool_call_id"));
        if (id.isBlank()) out.add("line " + j + ": tool message with blank tool_call_id");
        else if (!expected.contains(id)) out.add("line " + j + ": tool message for undeclared id " + id);
        else if (!answered.add(id)) out.add("line " + j + ": duplicate receipt for " + id);
        j++;
      }
      for (String id : expected) {
        if (!answered.contains(id)) out.add("line " + i + ": call " + id + " has no receipt");
      }
      i = j;
    }
    return out;
  }

  /**
   * True when every assistant tool call of the conversation has exactly one receipt and no receipt
   * is orphaned or duplicated.
   *
   * @param messages the conversation to check
   * @return true when the history is safe to send
   */
  public static boolean paired(List<JsonObject> messages) {
    return violations(messages).isEmpty();
  }

  private static JsonObject toolMessage(String callId, String content) {
    JsonObject m = new JsonObject();
    m.addProperty("role", "tool");
    m.addProperty("tool_call_id", callId);
    m.addProperty("content", content);
    return m;
  }

  private static boolean hasCalls(JsonObject m) {
    return m != null
        && m.has("tool_calls")
        && m.get("tool_calls").isJsonArray()
        && !m.getAsJsonArray("tool_calls").isEmpty();
  }

  private static String str(JsonObject o, String k) {
    return o != null && o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
  }

  private ToolCallPairing() {}
}
