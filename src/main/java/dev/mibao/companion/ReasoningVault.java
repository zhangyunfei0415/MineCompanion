package dev.mibao.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.*;

/**
 * In-memory private replay vault for DeepSeek assistant turns. Never persisted to disk and never
 * exposed to HUD, chat, timeline, logs, or exports.
 */
public final class ReasoningVault {
  public static final int MAX_REASONING_CHARS = 200_000;
  public static final int MAX_ENTRIES = 128;
  public static final String TURN_REF_KEY = "_turn_ref";

  public record ReplayCall(
      String id, String name, String rawArguments, String normalizedArguments) {}

  public record ReplayPayload(
      boolean reasoningPresent, String reasoningContent, List<ReplayCall> calls) {}

  public record Entry(
      String sessionId,
      String bindingKey,
      long epoch,
      long assistantSeq,
      ReplayPayload payload,
      boolean reasoningRequired) {}

  public enum IntegrityStatus {
    OK,
    REBUILD_CHECKPOINT_REQUIRED,
    UNCLOSED_MISSING_REPLAY
  }

  public record IntegrityReport(
      IntegrityStatus status, String reasonCode, List<String> unresolvedToolIds) {}

  private final Map<String, Entry> entries = new LinkedHashMap<>();
  private long seq = 0;

  public synchronized String store(
      String sessionId, ProviderCapabilities.Profile profile, long epoch, ReplayPayload payload) {
    return store(sessionId, profile, epoch, payload, false);
  }

  public synchronized String store(
      String sessionId,
      ProviderCapabilities.Profile profile,
      long epoch,
      ReplayPayload payload,
      boolean reasoningRequired) {
    if (payload == null) throw new IllegalArgumentException("回传载荷不能为空");
    if (reasoningRequired && !payload.reasoningPresent()) {
      throw new IllegalArgumentException("[MISSING_REASONING_CONTENT] 思考模式要求返回reasoning_content但字段缺失，整批未执行");
    }
    if (payload.reasoningPresent()
        && payload.reasoningContent() != null
        && payload.reasoningContent().length() > MAX_REASONING_CHARS) {
      throw new IllegalArgumentException("[REASONING_OVER_LIMIT] 推理缓存超过传输上限，整批未执行");
    }
    String ref = "t_" + (++seq);
    while (entries.size() >= MAX_ENTRIES) {
      entries.remove(entries.keySet().iterator().next());
    }
    entries.put(
        ref,
        new Entry(sessionId, profile.bindingKey(), epoch, seq, payload, reasoningRequired));
    return ref;
  }

  public synchronized Entry lookup(
      String sessionId, ProviderCapabilities.Profile profile, String turnRef) {
    if (sessionId == null || profile == null || turnRef == null || turnRef.isBlank()) return null;
    Entry entry = entries.get(turnRef);
    if (entry == null) return null;
    if (!entry.sessionId().equals(sessionId) || !entry.bindingKey().equals(profile.bindingKey())) {
      return null;
    }
    return entry;
  }

  public synchronized void clear() {
    entries.clear();
  }

  public synchronized void clearSession(String sessionId) {
    if (sessionId == null) return;
    entries.values().removeIf(e -> sessionId.equals(e.sessionId()));
  }

  public synchronized int size() {
    return entries.size();
  }

  public synchronized IntegrityReport verifyHistory(
      String sessionId,
      ProviderCapabilities.Profile profile,
      JsonArray messages,
      boolean hasTools) {
    if (!hasTools || profile == null || !profile.replayReasoningInTools() || messages == null) {
      return new IntegrityReport(IntegrityStatus.OK, "", List.of());
    }
    List<JsonObject> history = new ArrayList<>(messages.size());
    for (var value : messages) history.add(value.isJsonObject() ? value.getAsJsonObject() : null);
    boolean missingClosed = false;
    for (int i = 0; i < history.size(); i++) {
      JsonObject m = history.get(i);
      if (m == null) continue;
      if (!"assistant".equals(str(m, "role"))) continue;

      String turnRef = str(m, TURN_REF_KEY);
      Entry entry = lookup(sessionId, profile, turnRef);
      boolean validEntry =
          entry != null && (!entry.reasoningRequired() || entry.payload().reasoningPresent());
      if (validEntry) continue;

      List<String> unresolved = unresolvedToolIds(history, i);
      if (!unresolved.isEmpty()) {
        return new IntegrityReport(
            IntegrityStatus.UNCLOSED_MISSING_REPLAY,
            "REASONING_HISTORY_INCOMPLETE_UNCLOSED",
            unresolved);
      }
      missingClosed = true;
    }
    if (missingClosed) {
      return new IntegrityReport(
          IntegrityStatus.REBUILD_CHECKPOINT_REQUIRED,
          "REASONING_HISTORY_INCOMPLETE",
          List.of());
    }
    return new IntegrityReport(IntegrityStatus.OK, "", List.of());
  }

  public static JsonObject semanticCheckpointMessage(
      String goal, String verifiedSummary, List<String> pendingReceiptIds, String nextStep) {
    return semanticCheckpointMessage(goal, verifiedSummary, "", pendingReceiptIds, nextStep);
  }

  public static JsonObject semanticCheckpointMessage(
      String goal,
      String verifiedReceiptEvidence,
      String declaredPlanAdvisory,
      List<String> pendingReceiptIds,
      String nextStep) {
    StringBuilder b = new StringBuilder();
    b.append("[CHECKPOINT] 新语义会话检查点（仅保留业务状态与可查回执引用，不含历史私有推理）：\n");
    b.append("目标：").append(goal == null || goal.isBlank() ? "未指定" : goal).append('\n');
    b.append("已核实执行回执证据（来自本世界工具账本）：")
        .append(
            verifiedReceiptEvidence == null || verifiedReceiptEvidence.isBlank()
                ? "暂无已核实工具回执"
                : verifiedReceiptEvidence)
        .append('\n');
    if (declaredPlanAdvisory != null && !declaredPlanAdvisory.isBlank()) {
      b.append("模型声明计划（仅供参考，非执行证明）：").append(declaredPlanAdvisory).append('\n');
    }
    if (pendingReceiptIds != null && !pendingReceiptIds.isEmpty()) {
      b.append("可查询/未决回执ID（调用 task_result(task_id=...) 获取完整原始回执，禁止重放写动作）：")
          .append(String.join(", ", pendingReceiptIds))
          .append('\n');
    }
    b.append("下一步：").append(nextStep == null || nextStep.isBlank() ? "先重新观察现场" : nextStep);
    JsonObject msg = new JsonObject();
    msg.addProperty("role", "user");
    msg.addProperty("content", b.toString());
    return msg;
  }

  private static List<String> unresolvedToolIds(List<JsonObject> messages, int assistantIdx) {
    JsonObject assistant = messages.get(assistantIdx);
    if (!assistant.has("tool_calls") || !assistant.get("tool_calls").isJsonArray()) return List.of();
    Set<String> expected = new LinkedHashSet<>();
    for (var el : assistant.getAsJsonArray("tool_calls")) {
      if (!el.isJsonObject()) continue;
      String id = str(el.getAsJsonObject(), "id");
      if (!id.isBlank()) expected.add(id);
    }
    if (expected.isEmpty()) return List.of();
    Set<String> answered = new HashSet<>();
    int end = ToolCallPairing.groupEnd(messages, assistantIdx);
    for (int j = assistantIdx + 1; j < end; j++) {
      JsonObject next = messages.get(j);
      String id = ToolCallPairing.callId(next.get("tool_call_id"));
      if (!id.isEmpty() && !str(next, "content").startsWith(ToolCallPairing.UNKNOWN_STATE)) {
        answered.add(id);
      }
    }
    List<String> missing = new ArrayList<>();
    for (String id : expected) {
      if (!answered.contains(id)) missing.add(id);
    }
    return missing;
  }

  private static String str(JsonObject o, String k) {
    return o != null && o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
  }
}
