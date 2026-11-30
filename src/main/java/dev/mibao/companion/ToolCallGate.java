package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.util.*;

/**
 * Pre-dispatch idempotency gate keyed to (taskSessionId, providerBindingKey, epoch, call_id).
 * Prevents duplicate executor dispatch across overlapping responses, retries, cancellations, or
 * conflicting argument mutations under the same tool_call_id before execute() is ever invoked.
 */
public final class ToolCallGate {
  public enum DecisionKind {
    PROCEED,
    REUSE_SETTLED,
    PENDING_QUERY_RECEIPT,
    CONFLICT,
    CANCELLED_NO_REPLAY
  }

  public enum CallState {
    DISPATCHED,
    SETTLED,
    CANCELLED
  }

  public record Decision(
      DecisionKind kind,
      String code,
      String message,
      String cachedResult,
      String receiptRef) {}

  private static final class Entry {
    final String tool;
    final String canonicalArgs;
    final long dispatchedEpoch;
    CallState state;
    String settledResult = "";
    String receiptRef = "";

    Entry(String tool, String canonicalArgs, long dispatchedEpoch) {
      this.tool = tool;
      this.canonicalArgs = canonicalArgs;
      this.dispatchedEpoch = dispatchedEpoch;
      this.state = CallState.DISPATCHED;
    }
  }

  private String sessionId = "";
  private String bindingKey = "";
  private long epoch = 0L;
  private final Map<String, Entry> entries = new LinkedHashMap<>();

  public synchronized long currentEpoch() {
    return epoch;
  }

  public synchronized void advanceEpoch(long newEpoch) {
    cancelAllPending();
    this.epoch = newEpoch;
  }

  public synchronized void reset(String taskSessionId, String providerBindingKey, long currentEpoch) {
    this.sessionId = taskSessionId == null ? "" : taskSessionId;
    this.bindingKey = providerBindingKey == null ? "" : providerBindingKey;
    this.epoch = currentEpoch;
    entries.clear();
  }

  public synchronized Decision beforeDispatch(
      String callId, String tool, JsonObject args, long currentEpoch) {
    if (currentEpoch != this.epoch && this.epoch != 0L) {
      // Stale epoch tick cannot dispatch new writes under old session binding.
      return new Decision(
          DecisionKind.CANCELLED_NO_REPLAY,
          "STALE_EPOCH_CALL",
          "执行纪元已变更，拒绝旧回合调用，请重新观察后计划",
          "",
          "");
    }
    if (this.epoch == 0L && currentEpoch != 0L) {
      this.epoch = currentEpoch;
    }
    String id = callId == null ? "" : callId.trim();
    String cleanTool = tool == null ? "" : tool.trim();
    String canonArgs =
        LoopGuard.canonicalElement(args == null ? new JsonObject() : args).toString();
    if (id.isEmpty()) {
      return new Decision(DecisionKind.PROCEED, "", "", "", "");
    }
    Entry existing = entries.get(id);
    if (existing == null) {
      if (entries.size() >= 256) {
        String oldest = entries.keySet().iterator().next();
        entries.remove(oldest);
      }
      entries.put(id, new Entry(cleanTool, canonArgs, currentEpoch));
      return new Decision(DecisionKind.PROCEED, "", "", "", "");
    }
    if (!existing.tool.equals(cleanTool) || !existing.canonicalArgs.equals(canonArgs)) {
      return new Decision(
          DecisionKind.CONFLICT,
          "CALL_ID_CONFLICT",
          "调用ID `" + id + "` 已绑定不同工具或参数，拒绝重复或篡改派发",
          "",
          existing.receiptRef);
    }
    return switch (existing.state) {
      case SETTLED ->
          new Decision(
              DecisionKind.REUSE_SETTLED,
              "ALREADY_SETTLED",
              "调用ID `" + id + "` 已结算，直接返回原缓存回执，不重放动作",
              existing.settledResult,
              existing.receiptRef);
      case DISPATCHED ->
          new Decision(
              DecisionKind.PENDING_QUERY_RECEIPT,
              "CALL_IN_FLIGHT",
              "调用ID `" + id + "` 已提交执行中，请先查询原回执，禁止重放",
              "",
              existing.receiptRef);
      case CANCELLED ->
          new Decision(
              DecisionKind.CANCELLED_NO_REPLAY,
              "CALL_CANCELLED_NO_REPLAY",
              "调用ID `" + id + "` 已取消或中断且结果未知，请重新观察核对后再计划，禁止重放",
              "",
              existing.receiptRef);
    };
  }

  public synchronized boolean onSettled(
      String callId, long callbackEpoch, String result, String receiptRef) {
    if (this.epoch != 0L && callbackEpoch != this.epoch) {
      return false;
    }
    String id = callId == null ? "" : callId.trim();
    Entry e = entries.get(id);
    if (e == null || e.dispatchedEpoch != callbackEpoch || e.state != CallState.DISPATCHED) {
      return false;
    }
    e.state = CallState.SETTLED;
    e.settledResult = result == null ? "" : result;
    e.receiptRef = receiptRef == null ? "" : receiptRef;
    return true;
  }

  public synchronized void cancelPending(String callId) {
    if (callId == null) return;
    Entry e = entries.get(callId.trim());
    if (e != null && e.state == CallState.DISPATCHED) {
      e.state = CallState.CANCELLED;
    }
  }

  public synchronized void cancelAllPending() {
    for (Entry e : entries.values()) {
      if (e.state == CallState.DISPATCHED) {
        e.state = CallState.CANCELLED;
      }
    }
  }

  public synchronized String sessionKey() {
    return sessionId + "|" + bindingKey + "|" + epoch;
  }
}
