package dev.mibao.companion;

import com.google.gson.JsonObject;

/**
 * Verifies outbound completion claims against active logistics orders, TaskGateway state, and
 * verified ledger receipts so unverified claims never masquerade as completed deliveries.
 */
public final class CompletionVerifier {
  public enum ReportState {
    QA_NATURAL,
    VERIFIED_COMPLETE,
    PARTIAL,
    WAITING_OR_RUNNING,
    BUDGET_EXHAUSTED,
    UNVERIFIED
  }

  public record VerifiedReport(
      ReportState state, String outboundText, Long actual, Long target, Long missing) {}

  private CompletionVerifier() {}

  public static VerifiedReport verify(
      String taskText,
      String claimedText,
      boolean turnBudgetExhausted,
      boolean activeJobRunning,
      LogisticsRecord activeOrder,
      ToolResultLedger.Receipt latestMutatingReceipt,
      JsonObject activeTaskGatewayReceipt) {
    String cleanClaim = claimedText == null ? "" : claimedText.trim();
    boolean gatewayRunning =
        activeTaskGatewayReceipt != null
            && (("submitted".equals(str(activeTaskGatewayReceipt, "status")))
                || (activeTaskGatewayReceipt.has("active")
                    && activeTaskGatewayReceipt.get("active").isJsonPrimitive()
                    && activeTaskGatewayReceipt.get("active").getAsBoolean()));
    boolean orderRunning = activeOrder != null && "RUNNING".equals(activeOrder.state);
    boolean deliveryTask =
        activeOrder != null
            || latestMutatingReceipt != null
            || activeTaskGatewayReceipt != null
            || isQuantitativeDeliveryTask(taskText);

    if (!deliveryTask && !activeJobRunning && !turnBudgetExhausted) {
      return new VerifiedReport(ReportState.QA_NATURAL, cleanClaim, null, null, null);
    }

    if (activeJobRunning || gatewayRunning || orderRunning) {
      Long act =
          activeOrder != null
              ? Long.valueOf(activeOrder.delivered)
              : (latestMutatingReceipt != null ? latestMutatingReceipt.actual() : null);
      Long tgt = activeOrder != null ? Long.valueOf(activeOrder.target) : null;
      Long miss =
          (act != null && tgt != null)
              ? Long.valueOf(Math.max(0L, tgt.longValue() - act.longValue()))
              : (latestMutatingReceipt != null ? latestMutatingReceipt.missing() : null);
      String progress =
          "进度同步：当前仍有作业/回执执行中，尚未确认最终交付"
              + formatCounts(act, tgt, miss)
              + "；完成后将以工具/账本回执为准回报。";
      return new VerifiedReport(ReportState.WAITING_OR_RUNNING, progress, act, tgt, miss);
    }

    if (turnBudgetExhausted) {
      Long act =
          activeOrder != null
              ? Long.valueOf(activeOrder.delivered)
              : (latestMutatingReceipt != null ? latestMutatingReceipt.actual() : null);
      Long tgt = activeOrder != null ? Long.valueOf(activeOrder.target) : null;
      Long miss =
          (act != null && tgt != null)
              ? Long.valueOf(Math.max(0L, tgt.longValue() - act.longValue()))
              : null;
      return new VerifiedReport(
          ReportState.BUDGET_EXHAUSTED,
          "推理轮数预算耗尽，已停机并保留账本证据" + formatCounts(act, tgt, miss),
          act,
          tgt,
          miss);
    }

    if (activeOrder != null) {
      long act = activeOrder.delivered;
      long tgt = activeOrder.target;
      long miss = Math.max(0L, tgt - act);
      if (activeOrder.uncertain) {
        return new VerifiedReport(
            ReportState.UNVERIFIED,
            "状态待核实：存在未确认操作" + formatCounts(act, tgt, miss) + "，请先核对实际容器后再续接。",
            act,
            tgt,
            miss);
      }
      if ("COMPLETE".equals(activeOrder.state) && miss == 0 && act > 0) {
        return new VerifiedReport(
            ReportState.VERIFIED_COMPLETE,
            cleanClaim.isBlank() ? "已完成交付" + formatCounts(act, tgt, 0L) : cleanClaim,
            act,
            tgt,
            0L);
      }
      if (act > 0 && miss > 0) {
        return new VerifiedReport(
            ReportState.PARTIAL,
            "部分完成" + formatCounts(act, tgt, miss) + "；剩余部分需确认后继续。",
            act,
            tgt,
            miss);
      }
      return new VerifiedReport(
          ReportState.UNVERIFIED,
          "尚未完成交付" + formatCounts(act, tgt, miss) + "，实际核实交付为 0。",
          act,
          tgt,
          miss);
    }

    if (latestMutatingReceipt != null) {
      Long act = latestMutatingReceipt.actual();
      Long miss = latestMutatingReceipt.missing();
      if (!latestMutatingReceipt.verifiedMutated()) {
        return new VerifiedReport(
            ReportState.UNVERIFIED,
            "工具回执(" + latestMutatingReceipt.ref() + ")尚未核实实际数量变化，不能报告已完成。",
            act,
            null,
            miss);
      }
      if (miss != null && miss > 0) {
        return new VerifiedReport(
            ReportState.PARTIAL,
            "部分完成：回执 "
                + latestMutatingReceipt.ref()
                + formatCounts(act, act != null ? act + miss : null, miss),
            act,
            act != null ? act + miss : null,
            miss);
      }
      return new VerifiedReport(
          ReportState.VERIFIED_COMPLETE,
          cleanClaim.isBlank() ? "已完成（回执 " + latestMutatingReceipt.ref() + "）" : cleanClaim,
          act,
          null,
          miss);
    }

    return new VerifiedReport(
        ReportState.UNVERIFIED,
        "任务尚未取得账本交付实证，请先核对实际库存与回执后再宣布完成。",
        null,
        null,
        null);
  }

  public static VerifiedReport verifyProgressOrAck(
      String taskText,
      String claimedText,
      boolean activeJobRunning,
      LogisticsRecord activeOrder,
      ToolResultLedger.Receipt latestMutatingReceipt,
      JsonObject activeTaskGatewayReceipt) {
    return verify(
        taskText,
        claimedText,
        false,
        activeJobRunning,
        activeOrder,
        latestMutatingReceipt,
        activeTaskGatewayReceipt);
  }

  private static boolean isQuantitativeDeliveryTask(String taskText) {
    if (taskText == null || taskText.isBlank()) return false;
    boolean informationalQuestion =
        taskText.matches(
                "(?s).*(能做什么|可以做什么|有什么用|怎么做|怎么合成|怎么烧|用什么|是什么|为什么|多少钱|怎么得|哪里找|如何合成|配方是什么).*")
            && !taskText.matches(
                "(?s).*(帮我|请去|去交付|交付|搬运|送去|送到|运到|给我做|帮我做|制作并|熔炼并|去挖|去采).*");
    if (informationalQuestion) return false;
    return taskText.matches("(?s).*(交付|搬运|熔炼|制作|采矿|collect|deliver|smelt|craft|order).*\\d+.*")
        || taskText.matches("(?s).*\\d+.*(交付|搬运|熔炼|制作|铁锭|矿|个|组|块).*");
  }

  private static String formatCounts(Long actual, Long target, Long missing) {
    if (actual == null && target == null && missing == null) return "";
    StringBuilder b = new StringBuilder("（实际=");
    b.append(actual == null ? "未知" : actual);
    if (target != null) b.append("/").append(target);
    if (missing != null) b.append("，缺口=").append(missing);
    b.append("）");
    return b.toString();
  }

  private static String str(JsonObject o, String k) {
    return o != null && o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
  }
}
