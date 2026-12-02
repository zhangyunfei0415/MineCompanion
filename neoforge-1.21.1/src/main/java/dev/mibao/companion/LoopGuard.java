package dev.mibao.companion;

import com.google.gson.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * Pure structured receipt projector, semantic action loop breaker, consecutive-observe guard, and
 * disconnect/restart recovery evaluator.
 */
public final class LoopGuard {
  public enum Action {
    ALLOW,
    REUSE_OR_WAIT,
    STOP_REPEAT,
    REOBSERVE_REQUIRED,
    RECONCILE_REQUIRED
  }

  public record GuardDecision(
      Action action, String code, String advice, JsonObject minimalExample) {}

  private String lastObservedFingerprint = "";
  private int consecutiveUnchangedObserves = 0;
  /**
   * Failure counting was unbounded: a long task accumulated one key per distinct (tool, args,
   * fingerprint, reason) combination forever, and a success never cleared the entries it proved
   * recoverable. Both are fixed here: the map is a bounded access-ordered LRU, and an explicit
   * success clears that action's counters.
   */
  private static final int MAX_TRACKED_FAILURES = 256;

  private final Map<String, Integer> failureCountsBySemanticReason =
      new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
          return size() > MAX_TRACKED_FAILURES;
        }
      };

  public synchronized void reset() {
    lastObservedFingerprint = "";
    consecutiveUnchangedObserves = 0;
    failureCountsBySemanticReason.clear();
  }

  /**
   * Clears the failure counters for one action after it succeeded, so a later failure of the same
   * action starts from "first failure" instead of tripping {@code LOOP_STOP_SAME_ERROR} instantly.
   *
   * @param taskSessionId task instance the action belonged to
   * @param tool tool name of the succeeded action
   * @param normalizedArgs the succeeded call's normalised arguments
   * @param domainFingerprint domain fingerprint the action ran against
   * @return number of cleared counter entries
   */
  public synchronized int recordActionSuccess(
      String taskSessionId, String tool, JsonObject normalizedArgs, String domainFingerprint) {
    String prefix =
        semanticSignature(taskSessionId, tool, normalizedArgs, domainFingerprint) + "|";
    final int[] cleared = {0};
    failureCountsBySemanticReason.keySet().removeIf(
        key -> {
          if (!key.startsWith(prefix)) return false;
          cleared[0]++;
          return true;
        });
    return cleared[0];
  }

  public synchronized GuardDecision recordObserve(String domainFingerprint) {
    String fp = domainFingerprint == null ? "" : domainFingerprint;
    if (!fp.isBlank() && fp.equals(lastObservedFingerprint)) {
      consecutiveUnchangedObserves++;
      if (consecutiveUnchangedObserves >= 2) {
        return new GuardDecision(
            Action.REUSE_OR_WAIT,
            "UNCHANGED_OBSERVE_LIMIT",
            "现场自上次观察起没有实质变化（同一 domain_fingerprint），本次观察已用缓存的现场代替，"
                + "本次不计入推理轮；不要再重复 observe_compact，直接推进当前步骤，"
                + "或进入有界等待（wait_events）后再看",
            null);
      }
      return new GuardDecision(Action.ALLOW, "", "", null);
    }
    lastObservedFingerprint = fp;
    consecutiveUnchangedObserves = 1;
    return new GuardDecision(Action.ALLOW, "", "", null);
  }

  public synchronized GuardDecision recordActionFailure(
      String taskSessionId,
      String tool,
      JsonObject normalizedArgs,
      String reasonCode,
      String domainFingerprint,
      JsonObject minimalExample) {
    String sig = semanticSignature(taskSessionId, tool, normalizedArgs, domainFingerprint);
    String reason = reasonCode == null ? "" : reasonCode;
    String key = sig + "|" + reason;
    int seen = failureCountsBySemanticReason.getOrDefault(key, 0) + 1;
    failureCountsBySemanticReason.put(key, seen);
    if (seen >= 2) {
      return new GuardDecision(
          Action.STOP_REPEAT,
          "LOOP_STOP_SAME_ERROR",
          "同一动作与参数在相同现场下因相同原因(" + reason + ")连续失败 " + seen + " 次，停止沿原路径重试",
          null);
    }
    return new GuardDecision(
        Action.ALLOW,
        "FIRST_FAILURE_WITH_GUIDANCE",
        minimalExample != null && minimalExample.size() > 0
            ? "首次失败，请按最小合法参数示例或换不同方式调整后重试"
            : "首次失败，请先核对条件或更换可执行路径",
        minimalExample);
  }

  public synchronized boolean isBlockedByRepeat(
      String taskSessionId, String tool, JsonObject normalizedArgs, String domainFingerprint) {
    String prefix =
        semanticSignature(taskSessionId, tool, normalizedArgs, domainFingerprint) + "|";
    for (Map.Entry<String, Integer> e : failureCountsBySemanticReason.entrySet()) {
      if (e.getKey().startsWith(prefix) && e.getValue() >= 2) {
        return true;
      }
    }
    return false;
  }

  public static boolean shouldPauseForLegitWait(
      boolean furnaceOrWaitActive, boolean teamTaskWaiting) {
    return furnaceOrWaitActive || teamTaskWaiting;
  }

  public static JsonObject projectReceipt(String tool, String rawResult, String receiptRef) {
    String cleanTool = tool == null ? "" : tool;
    String raw = rawResult == null ? "" : rawResult;
    JsonObject parsed = null;
    if (raw.startsWith("{")) {
      try {
        parsed = JsonParser.parseString(raw).getAsJsonObject();
      } catch (Exception ignored) {
      }
    }
    JsonObject desc = ActionOutcome.describe(raw);
    String status =
        desc.has("outcome") && desc.get("outcome").isJsonPrimitive()
            ? desc.get("outcome").getAsString()
            : "";
    if (status.isBlank()) status = "unknown";
    String reasonCode =
        desc.has("reason_code") && desc.get("reason_code").isJsonPrimitive()
            ? desc.get("reason_code").getAsString()
            : "";
    ToolResultLedger.ParsedMetrics m = ToolResultLedger.extractMetrics(raw, parsed);

    JsonObject out = new JsonObject();
    out.addProperty("status", status);
    if (!reasonCode.isBlank()) out.addProperty("reason_code", reasonCode);
    if (m.actual() != null) out.addProperty("actual", m.actual());
    if (m.missing() != null) out.addProperty("missing", m.missing());
    if (receiptRef != null && !receiptRef.isBlank()) {
      out.addProperty("receipt_id", receiptRef);
    } else if (!m.jobId().isBlank()) {
      out.addProperty("receipt_id", m.jobId());
    } else {
      out.addProperty("receipt_id", "");
    }
    out.addProperty("next_tool", recommendNextTool(cleanTool, status, parsed));
    out.addProperty("replay_safe", false);
    return out;
  }

  public static String semanticSignature(
      String taskSessionId, String tool, JsonObject normalizedArgs, String domainFingerprint) {
    JsonObject canon = new JsonObject();
    canon.addProperty("session", taskSessionId == null ? "" : taskSessionId);
    canon.addProperty("tool", tool == null ? "" : tool);
    canon.add("args", canonicalElement(normalizedArgs == null ? new JsonObject() : normalizedArgs));
    canon.addProperty("fp", domainFingerprint == null ? "" : domainFingerprint);
    return sha256Hex(canon.toString());
  }

  public static GuardDecision evaluateRecovery(
      JsonObject taskReceipt,
      String currentWorldScope,
      String currentDimension,
      long currentEpoch,
      boolean humanPausedOrStopped) {
    if (humanPausedOrStopped) {
      return new GuardDecision(
          Action.STOP_REPEAT,
          "HUMAN_PRIORITY",
          "人工暂停或急停生效，优先停机并交由玩家决定后续步骤",
          null);
    }
    if (taskReceipt == null || taskReceipt.size() == 0) {
      return new GuardDecision(
          Action.REOBSERVE_REQUIRED,
          "MISSING_RECEIPT",
          "缺少持久回执，先重新观察世界与库存再规划",
          null);
    }
    String savedScope = str(taskReceipt, "scope");
    String savedDim = str(taskReceipt, "dimension");
    long savedEpoch =
        taskReceipt.has("epoch") && taskReceipt.get("epoch").isJsonPrimitive()
            ? taskReceipt.get("epoch").getAsLong()
            : currentEpoch;
    if ((!savedScope.isBlank() && !savedScope.equals(currentWorldScope))
        || (!savedDim.isBlank() && !savedDim.equals(currentDimension))
        || savedEpoch != currentEpoch) {
      return new GuardDecision(
          Action.REOBSERVE_REQUIRED,
          "WORLD_OR_EPOCH_CHANGED",
          "世界、维度或执行纪元已变化，必须先重新观察现场再决定剩余步骤",
          null);
    }
    String status = str(taskReceipt, "status");
    if ("interrupted_unknown_result".equals(status) || "submitted".equals(status)) {
      return new GuardDecision(
          Action.RECONCILE_REQUIRED,
          "RECONCILE_UNKNOWN_RESULT",
          "中断后原动作结果未知：先查原回执并核对容器/背包，外来补给不得充当己方交付证据，禁止直接重放",
          null);
    }
    if ("cancelled".equals(status)) {
      return new GuardDecision(
          Action.REOBSERVE_REQUIRED,
          "CANCELLED_REOBSERVE",
          "原任务已取消，须重新观察现场核对是否仍需后续步骤，禁止重放原调用",
          null);
    }
    if ("verified".equals(status) || "COMPLETE".equals(status)) {
      return new GuardDecision(
          Action.STOP_REPEAT, "ALREADY_SETTLED", "原任务已完成且核实，无需重放", null);
    }
    return new GuardDecision(Action.ALLOW, "RESUME_REMAINING_ONLY", "允许仅对未完成授权差额续接", null);
  }

  static String recommendNextTool(String tool, String status, JsonObject parsed) {
    if ("unknown".equals(status) || "reported_effect_unverified".equals(status)) {
      return "task_result";
    }
    if ("partial".equals(status) || "failed".equals(status)) {
      String domain = ToolResultSummary.domainStatusTool(tool);
      return domain.isBlank() ? "observe_compact" : domain;
    }
    return "observe_compact";
  }

  static JsonElement canonicalElement(JsonElement el) {
    if (el == null || el.isJsonNull() || el.isJsonPrimitive()) return el;
    if (el.isJsonArray()) {
      JsonArray out = new JsonArray();
      for (JsonElement child : el.getAsJsonArray()) out.add(canonicalElement(child));
      return out;
    }
    JsonObject src = el.getAsJsonObject();
    JsonObject out = new JsonObject();
    List<String> keys = new ArrayList<>(src.keySet());
    Collections.sort(keys);
    for (String k : keys) out.add(k, canonicalElement(src.get(k)));
    return out;
  }

  private static String str(JsonObject o, String k) {
    return o != null && o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
  }

  private static String sha256Hex(String input) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (Exception e) {
      return Integer.toHexString(input.hashCode());
    }
  }
}
