package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;
import java.util.function.Function;

/**
 * Pure, stateful per-session dispatch coordinator unifying ToolCallGate, LoopGuard, unresolved
 * logistics order reconciliation, and cross-call_id semantic write deduplication before Agent.execute.
 */
public final class ToolDispatchPipeline {
  public record DispatchOutcome(
      boolean shouldExecute, String blockedPayload, boolean reuseSettled, String code) {}

  private static final class UnresolvedWriteRecord {
    final String firstCallId;
    final String tool;
    String activeCallId;
    String lastSettledCallId;
    String status;
    String receiptRef;
    long deliveredCount;
    long targetCount;
    boolean reconciled;

    UnresolvedWriteRecord(
        String firstCallId,
        String tool,
        String status,
        String receiptRef,
        long deliveredCount,
        long targetCount) {
      this.firstCallId = firstCallId;
      this.tool = tool;
      this.activeCallId = firstCallId;
      this.lastSettledCallId = "";
      this.status = status;
      this.receiptRef = receiptRef;
      this.deliveredCount = deliveredCount;
      this.targetCount = targetCount;
      this.reconciled = false;
    }
  }

  private final ToolCallGate gate = new ToolCallGate();
  private final LoopGuard loopGuard = new LoopGuard();
  private final Map<String, UnresolvedWriteRecord> unresolvedWrites = new LinkedHashMap<>();
  private String sessionId = "";

  public synchronized void reset(String sessionId, String bindingKey, long epoch) {
    this.sessionId = sessionId == null ? "" : sessionId;
    gate.reset(this.sessionId, bindingKey, epoch);
    loopGuard.reset();
    unresolvedWrites.clear();
  }

  public synchronized void advanceEpoch(long newEpoch) {
    gate.advanceEpoch(newEpoch);
    loopGuard.reset();
  }

  public synchronized void syncEpochOnResume(long currentEpoch) {
    if (gate.currentEpoch() != currentEpoch) {
      advanceEpoch(currentEpoch);
    }
  }

  public synchronized void cancelAllPending() {
    gate.cancelAllPending();
    for (UnresolvedWriteRecord rec : unresolvedWrites.values()) {
      if ("dispatched".equals(rec.status)) {
        rec.status = "cancelled_unknown_result";
      }
    }
  }

  public synchronized long currentGateEpoch() {
    return gate.currentEpoch();
  }

  public synchronized void markReconciled(String tool, JsonObject args, String currentDimension) {
    markReconciled(tool, args, currentDimension, null);
  }

  public synchronized void markReconciled(
      String tool,
      JsonObject args,
      String currentDimension,
      Function<JsonObject, String> targetResolver) {
    String key = unresolvedWriteKey(sessionId, currentDimension, tool, args, targetResolver);
    unresolvedWrites.remove(key);
  }

  public static JsonObject resolveEffectiveOrderArgs(
      String tool, JsonObject args, String defaultDelivery) {
    JsonObject safeArgs = args == null ? new JsonObject() : args;
    if (!"run_order".equals(tool == null ? "" : tool.trim())) {
      return safeArgs;
    }
    if (!str(safeArgs, "destination").isBlank()) {
      return safeArgs;
    }
    String fallback = defaultDelivery == null ? "" : defaultDelivery.trim();
    if (fallback.isBlank()) {
      return safeArgs;
    }
    JsonObject copy = safeArgs.deepCopy();
    copy.addProperty("destination", fallback);
    return copy;
  }

  public synchronized boolean onReceiptQueried(
      String refOrId, ToolResultLedger.Receipt receipt) {
    if (receipt == null || !receipt.verifiedMutated() || receipt.actual() == null
        || receipt.actual() <= 0) return false;
    String cleanRef = refOrId == null ? "" : refOrId.trim();
    String recRef = receipt.ref() == null ? "" : receipt.ref().trim();
    String recCallId = receipt.callId() == null ? "" : receipt.callId().trim();
    boolean matched = false;
    for (UnresolvedWriteRecord rec : unresolvedWrites.values()) {
      boolean latest = !rec.lastSettledCallId.isBlank() && rec.lastSettledCallId.equals(recCallId);
      boolean sameReference = rec.receiptRef.isBlank() || rec.receiptRef.equals(recRef);
      if ("partial".equals(rec.status) && latest && sameReference
          && (cleanRef.equals(recRef) || cleanRef.equals(recCallId))) {
        rec.reconciled = true;
        matched = true;
      }
    }
    return matched;
  }

  public synchronized DispatchOutcome beforeDispatch(
      String callId,
      String tool,
      JsonObject args,
      long currentEpoch,
      String domainFingerprint,
      Collection<LogisticsRecord> existingOrders) {
    return beforeDispatch(
        callId, tool, args, currentEpoch, "", domainFingerprint, existingOrders, null);
  }

  public synchronized DispatchOutcome beforeDispatch(
      String callId,
      String tool,
      JsonObject args,
      long currentEpoch,
      String currentDimension,
      String domainFingerprint,
      Collection<LogisticsRecord> existingOrders) {
    return beforeDispatch(
        callId, tool, args, currentEpoch, currentDimension, domainFingerprint, existingOrders, null);
  }

  public synchronized DispatchOutcome beforeDispatch(
      String callId,
      String tool,
      JsonObject args,
      long currentEpoch,
      String currentDimension,
      String domainFingerprint,
      Collection<LogisticsRecord> existingOrders,
      Function<JsonObject, String> targetResolver) {
    String cleanTool = tool == null ? "" : tool.trim();
    JsonObject safeArgs = args == null ? new JsonObject() : args;
    String cleanCallId = callId == null ? "" : callId.trim();
    String dim = currentDimension == null ? "" : currentDimension.trim();

    ToolCallGate.Decision gateDecision =
        gate.beforeDispatch(cleanCallId, cleanTool, safeArgs, currentEpoch);
    if (gateDecision.kind() != ToolCallGate.DecisionKind.PROCEED) {
      if (gateDecision.kind() == ToolCallGate.DecisionKind.REUSE_SETTLED) {
        return new DispatchOutcome(
            false, gateDecision.cachedResult(), true, gateDecision.code());
      }
      JsonObject blocked = new JsonObject();
      blocked.addProperty("source", "tool_call_gate");
      blocked.addProperty("status", "rejected");
      blocked.addProperty("code", gateDecision.code());
      blocked.addProperty("message", gateDecision.message());
      if (!gateDecision.receiptRef().isBlank()) {
        blocked.addProperty("receipt_id", gateDecision.receiptRef());
      }
      blocked.addProperty("replay_safe", false);
      return new DispatchOutcome(false, blocked.toString(), false, gateDecision.code());
    }

    if ("observe_compact".equals(cleanTool)) {
      var obsDecision = loopGuard.recordObserve(domainFingerprint);
      if (obsDecision.action() == LoopGuard.Action.REUSE_OR_WAIT) {
        JsonObject reuse = new JsonObject();
        reuse.addProperty("source", "loop_guard");
        reuse.addProperty("status", "reused");
        reuse.addProperty("code", obsDecision.code());
        reuse.addProperty("message", obsDecision.advice());
        reuse.addProperty("replay_safe", false);
        gate.onSettled(cleanCallId, currentEpoch, reuse.toString(), "");
        return new DispatchOutcome(false, reuse.toString(), false, obsDecision.code());
      }
    }

    if (loopGuard.isBlockedByRepeat(sessionId, cleanTool, safeArgs, domainFingerprint)) {
      JsonObject stopped = new JsonObject();
      stopped.addProperty("source", "loop_guard");
      stopped.addProperty("status", "rejected");
      stopped.addProperty("code", "LOOP_STOP_SAME_ERROR");
      stopped.addProperty("message", "相同语义动作在同一现场下已因同一原因重复失败，停止沿原路径重试");
      stopped.addProperty("replay_safe", false);
      gate.onSettled(cleanCallId, currentEpoch, stopped.toString(), "");
      return new DispatchOutcome(false, stopped.toString(), false, "LOOP_STOP_SAME_ERROR");
    }

    if (CapabilityCatalog.mutates(cleanTool, safeArgs)) {
      LogisticsRecord unresolved =
          findMatchingUnresolvedOrder(
              cleanTool, safeArgs, dim, existingOrders, targetResolver);
      if (unresolved != null) {
        int remaining = Math.max(0, unresolved.target - unresolved.delivered);
        JsonObject reconcile = new JsonObject();
        reconcile.addProperty("source", "tool_dispatch_pipeline");
        reconcile.addProperty("status", "rejected");
        reconcile.addProperty("code", "EXISTING_ORDER_RECONCILE");
        reconcile.addProperty("record_id", unresolved.id == null ? "" : unresolved.id);
        reconcile.addProperty("job_id", unresolved.id == null ? "" : unresolved.id);
        reconcile.addProperty("order_state", unresolved.state == null ? "" : unresolved.state);
        reconcile.addProperty("delivered", unresolved.delivered);
        reconcile.addProperty("target", unresolved.target);
        reconcile.addProperty("missing", remaining);
        boolean canResume =
            !"RUNNING".equals(unresolved.state) && !unresolved.uncertain && remaining > 0;
        reconcile.addProperty("recommended_tool", canResume ? "resume_order" : "logistics_status");
        reconcile.addProperty(
            "message",
            canResume
                ? "存在同维度同目标未完成委托("
                    + unresolved.id
                    + "，已交付 "
                    + unresolved.delivered
                    + "/"
                    + unresolved.target
                    + ")，禁止重复下单；请先调用 logistics_status/resume_order 仅续交剩余 "
                    + remaining
                    + " 件"
                : "存在同维度同目标未决/未核实委托("
                    + unresolved.id
                    + ")，禁止换 ID 重复写入；请先调用 logistics_status 核对原回执");
        reconcile.addProperty("replay_safe", false);
        gate.onSettled(cleanCallId, currentEpoch, reconcile.toString(), unresolved.id);
        return new DispatchOutcome(
            false, reconcile.toString(), false, "EXISTING_ORDER_RECONCILE");
      }

      String writeKey =
          unresolvedWriteKey(sessionId, dim, cleanTool, safeArgs, targetResolver);
      UnresolvedWriteRecord prev = unresolvedWrites.get(writeKey);
      if (prev != null && !prev.activeCallId.equals(cleanCallId)) {
        long remaining = Math.max(0L, prev.targetCount - prev.deliveredCount);
        boolean isPartial = "partial".equals(prev.status) && remaining > 0;
        long requestedCount =
            safeArgs.has("count") && safeArgs.get("count").isJsonPrimitive()
                ? Math.max(0L, safeArgs.get("count").getAsLong())
                : 0L;
        if (isPartial
            && prev.reconciled
            && prev.activeCallId.isEmpty()
            && requestedCount > 0
            && requestedCount <= remaining) {
          prev.activeCallId = cleanCallId;
          prev.status = "dispatched";
          prev.reconciled = false;
          return new DispatchOutcome(true, "", false, "");
        }
        String errCode = isPartial ? "PARTIAL_WRITE_RECONCILE" : "UNRESOLVED_WRITE_RECONCILE";
        JsonObject dup = new JsonObject();
        dup.addProperty("source", "tool_dispatch_pipeline");
        dup.addProperty("status", "rejected");
        dup.addProperty("code", errCode);
        dup.addProperty("original_call_id", prev.firstCallId);
        if (!prev.receiptRef.isBlank()) dup.addProperty("receipt_id", prev.receiptRef);
        dup.addProperty("previous_status", prev.status);
        if (isPartial) {
          dup.addProperty("delivered", prev.deliveredCount);
          dup.addProperty("target", prev.targetCount);
          dup.addProperty("missing", remaining);
        }
        dup.addProperty("recommended_tool", "task_result");
        dup.addProperty(
            "message",
            isPartial
                ? (prev.reconciled
                    ? "同维度同目标上次写入仅剩 "
                        + remaining
                        + " 件待补交（已交付 "
                        + prev.deliveredCount
                        + "/"
                        + prev.targetCount
                        + "），禁止超额请求 "
                        + requestedCount
                        + " 件；请仅针对剩余 "
                        + remaining
                        + " 件发起续接"
                    : "同维度同目标上次写入已部分交付("
                        + prev.deliveredCount
                        + "/"
                        + prev.targetCount
                        + ")，换 call_id 禁止按原总量重放；请先调用 task_result 核对原回执并仅针对剩余 "
                        + remaining
                        + " 件续接")
                : "同维度同目标写操作尚有未核清记录("
                    + prev.firstCallId
                    + "，状态="
                    + prev.status
                    + ")，即使现场/坐标变化后换 call_id 也禁止直接重放；请先调用 task_result 核对原回执");
        dup.addProperty("replay_safe", false);
        gate.onSettled(cleanCallId, currentEpoch, dup.toString(), prev.receiptRef);
        return new DispatchOutcome(false, dup.toString(), false, errCode);
      }

      if (unresolvedWrites.size() >= 256 && !unresolvedWrites.containsKey(writeKey)) {
        String blocked = "失败：[UNRESOLVED_WRITE_CAPACITY] 未决写入达到上限，请先核对原回执";
        gate.onSettled(cleanCallId, currentEpoch, blocked, "");
        return new DispatchOutcome(false, blocked, false, "UNRESOLVED_WRITE_CAPACITY");
      }
      long plannedTarget =
          safeArgs.has("count") && safeArgs.get("count").isJsonPrimitive()
              ? Math.max(0L, safeArgs.get("count").getAsLong())
              : 0L;
      unresolvedWrites.put(
          writeKey,
          new UnresolvedWriteRecord(cleanCallId, cleanTool, "dispatched", "", 0L, plannedTarget));
    }

    return new DispatchOutcome(true, "", false, "");
  }

  public synchronized boolean onSettled(
      String callId,
      long callbackEpoch,
      String tool,
      JsonObject args,
      String domainFingerprint,
      String result,
      String receiptRef) {
    return onSettled(
        callId, callbackEpoch, tool, args, "", domainFingerprint, result, receiptRef, null);
  }

  public synchronized boolean onSettled(
      String callId,
      long callbackEpoch,
      String tool,
      JsonObject args,
      String currentDimension,
      String domainFingerprint,
      String result,
      String receiptRef) {
    return onSettled(
        callId,
        callbackEpoch,
        tool,
        args,
        currentDimension,
        domainFingerprint,
        result,
        receiptRef,
        null);
  }

  public synchronized boolean onSettled(
      String callId,
      long callbackEpoch,
      String tool,
      JsonObject args,
      String currentDimension,
      String domainFingerprint,
      String result,
      String receiptRef,
      Function<JsonObject, String> targetResolver) {
    if (!gate.onSettled(callId, callbackEpoch, result, receiptRef)) {
      return false;
    }
    String cleanCallId = callId == null ? "" : callId.trim();
    String cleanTool = tool == null ? "" : tool.trim();
    JsonObject safeArgs = args == null ? new JsonObject() : args;
    String dim = currentDimension == null ? "" : currentDimension.trim();
    String writeKey = unresolvedWriteKey(sessionId, dim, cleanTool, safeArgs, targetResolver);
    UnresolvedWriteRecord prev = unresolvedWrites.get(writeKey);
    if (prev != null && prev.activeCallId.equals(cleanCallId)) {
      prev.lastSettledCallId = cleanCallId;
      prev.activeCallId = "";
      JsonObject parsed = ToolResultLedger.parseToolReceipt(cleanTool, result);
      ToolResultLedger.ParsedMetrics m = ToolResultLedger.extractMetrics(result, parsed);
      JsonObject desc = ActionOutcome.describe(result);
      String outcome = desc.has("outcome") ? desc.get("outcome").getAsString() : "unknown";
      boolean explicitUnverified =
          parsed != null
              && ((parsed.has("verified")
                      && parsed.get("verified").isJsonPrimitive()
                      && !parsed.get("verified").getAsBoolean())
                  || (parsed.has("status")
                      && parsed.get("status").isJsonPrimitive()
                      && ("unverified".equalsIgnoreCase(parsed.get("status").getAsString().trim())
                          || "pending".equalsIgnoreCase(parsed.get("status").getAsString().trim())
                          || "interrupted_unknown_result"
                              .equalsIgnoreCase(parsed.get("status").getAsString().trim()))));
      boolean blueprintCleanSettled =
          isCleanBlueprintSettlement(cleanTool, result, parsed, explicitUnverified);
      boolean verifiedMutation =
          blueprintCleanSettled
              || (!explicitUnverified
                  && ToolResultLedger.isVerifiedMutated(true, outcome, parsed, m.actual()));
      boolean failed = (Rules.actionFailed(result) && !blueprintCleanSettled) || explicitUnverified;
      if (receiptRef != null && !receiptRef.isBlank()) prev.receiptRef = receiptRef;
      if (!failed && verifiedMutation && (m.missing() == null || m.missing() <= 0)) {
        if (m.actual() != null && m.actual() > 0 && verifiedMutation) {
          prev.deliveredCount += m.actual();
        }
        if (prev.targetCount <= 0
            || prev.deliveredCount >= prev.targetCount) {
          // Fully verified completion clears the unresolved write guard for this target.
          unresolvedWrites.remove(writeKey);
        } else {
          prev.status = "partial";
          prev.reconciled = false;
        }
      } else {
        if (verifiedMutation
            && m.actual() != null
            && m.actual() > 0
            && m.missing() != null
            && m.missing() > 0) {
          prev.deliveredCount += m.actual();
          prev.targetCount = Math.max(prev.targetCount, prev.deliveredCount + m.missing());
          prev.reconciled = false;
          if (prev.deliveredCount >= prev.targetCount) {
            unresolvedWrites.remove(writeKey);
          } else {
            prev.status = "partial";
          }
        } else {
          prev.status = explicitUnverified ? "unverified" : "failed_unknown";
          prev.reconciled = false;
        }
      }
    }
    if (Rules.actionFailed(result)) {
      JsonObject desc = ActionOutcome.describe(result);
      String reason =
          desc.has("reason_code") && desc.get("reason_code").isJsonPrimitive()
              ? desc.get("reason_code").getAsString()
              : "";
      if (reason.isBlank()
          && desc.has("reason")
          && desc.get("reason").isJsonPrimitive()) {
        reason = desc.get("reason").getAsString();
      }
      loopGuard.recordActionFailure(
          sessionId,
          cleanTool,
          safeArgs,
          reason,
          domainFingerprint,
          ToolContractValidator.minimalExample(cleanTool));
    } else {
      // A settled success proves this exact action works here; counters from earlier failures of
      // the same action must not keep vetoing it on the next attempt.
      loopGuard.recordActionSuccess(sessionId, cleanTool, safeArgs, domainFingerprint);
    }
    return true;
  }

  private static boolean isCleanBlueprintSettlement(
      String cleanTool, String result, JsonObject parsed, boolean explicitUnverified) {
    if (explicitUnverified || parsed == null) return false;
    if (result != null && (result.startsWith("失败") || result.startsWith("错误"))) return false;
    if ("blueprint_prepare".equals(cleanTool)) {
      String status =
          parsed.has("status") && parsed.get("status").isJsonPrimitive()
              ? parsed.get("status").getAsString().trim()
              : "";
      boolean bizOk =
          parsed.has("business_success")
              && parsed.get("business_success").isJsonPrimitive()
              && parsed.get("business_success").getAsBoolean();
      return bizOk
          && ("prepared".equals(status) || "reconciled".equals(status))
          && !parsed.has("pending")
          && !parsed.has("network_pending");
    }
    if ("blueprint_status".equals(cleanTool)) {
      boolean cleanControl =
          (parsed.has("paused") && parsed.get("paused").getAsBoolean())
              || (parsed.has("aborted") && parsed.get("aborted").getAsBoolean());
      if (cleanControl) return true;
    }
    if ("blueprint_build".equals(cleanTool) || "blueprint_status".equals(cleanTool)) {
      boolean noUnresolved =
          !parsed.has("unresolved_writes")
              || (parsed.get("unresolved_writes").isJsonArray()
                  && parsed.getAsJsonArray("unresolved_writes").isEmpty());
      boolean verifiedOk =
          !parsed.has("verified_mutated")
              || (parsed.get("verified_mutated").isJsonPrimitive()
                  && parsed.get("verified_mutated").getAsBoolean());
      return parsed.has("checkpoint_schema") && noUnresolved && verifiedOk;
    }
    return false;
  }

  private static String unresolvedWriteKey(
      String sessionId,
      String currentDimension,
      String tool,
      JsonObject args,
      Function<JsonObject, String> targetResolver) {
    String cleanSession = sessionId == null ? "" : sessionId;
    String cleanDim = currentDimension == null ? "" : currentDimension.trim();
    String cleanTool = tool == null ? "" : tool.trim();
    if ("deposit".equals(cleanTool) || "fetch".equals(cleanTool) || "run_order".equals(cleanTool)) {
      String item = str(args, "item");
      String family = "fetch".equals(cleanTool) ? "fetch" : "deliver";
      String target = canonicalContainerTarget(cleanTool, args, targetResolver);
      return cleanSession + "|" + cleanDim + "|" + family + "|" + target + "|" + item;
    }
    return cleanSession
        + "|"
        + cleanDim
        + "|"
        + cleanTool
        + "|"
        + LoopGuard.canonicalElement(args == null ? new JsonObject() : args);
  }

  private static LogisticsRecord findMatchingUnresolvedOrder(
      String tool,
      JsonObject args,
      String currentDimension,
      Collection<LogisticsRecord> existingOrders,
      Function<JsonObject, String> targetResolver) {
    if (existingOrders == null || existingOrders.isEmpty()) return null;
    if (!"run_order".equals(tool) && !"deposit".equals(tool)) return null;
    String item = str(args, "item");
    if (item.isBlank()) return null;
    String dest = canonicalContainerTarget(tool, args, targetResolver);
    String source = str(args, "source");

    LogisticsRecord matched = null;
    for (LogisticsRecord r : existingOrders) {
      if (r == null || r.plan == null) continue;
      if ("COMPLETE".equals(r.state)) continue;
      if (r.continuedBy != null && !r.continuedBy.isBlank()) continue;
      if (!currentDimension.isBlank()
          && r.dimension != null
          && !r.dimension.isBlank()
          && !currentDimension.equals(r.dimension)) continue;
      String rItem = str(r.plan, "item");
      if (!item.equals(rItem)) continue;
      String rDest = canonicalContainerTarget("run_order", r.plan, targetResolver);
      if (!dest.isBlank() && !rDest.isBlank() && !dest.equals(rDest)) continue;
      String rSrc = str(r.plan, "source");
      if (!source.isBlank() && !rSrc.isBlank() && !source.equals(rSrc)) continue;
      matched = r;
    }
    return matched;
  }

  private static String canonicalContainerTarget(
      String tool, JsonObject args, Function<JsonObject, String> targetResolver) {
    if (args != null && targetResolver != null) {
      try {
        String resolved = targetResolver.apply(args);
        if (resolved != null && !resolved.isBlank()) {
          return resolved.trim();
        }
      } catch (RuntimeException ignored) {
      }
    }
    if ("run_order".equals(tool)) {
      String dest = str(args, "destination");
      if (!dest.isBlank()) return dest;
    }
    String place = str(args, "place");
    if (!place.isBlank()) return place;
    String obj = str(args, "object");
    if (!obj.isBlank()) return obj;
    String dest = str(args, "destination");
    if (!dest.isBlank()) return dest;
    if (args != null && args.has("x") && args.has("z")) {
      return "xyz:" + str(args, "x") + "," + str(args, "y") + "," + str(args, "z");
    }
    return "";
  }

  private static String str(JsonObject o, String key) {
    return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString().trim() : "";
  }
}
