package dev.mibao.companion.neo.ui;

import dev.mibao.companion.neo.contract.NeoCapabilityRegistry;
import dev.mibao.companion.neo.contract.NeoSettingsPort;
import dev.mibao.companion.neo.contract.WorkJournalPort;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure display-model builders for Ledger Tab 7 ({@link NeoMemoryView}): tolerant/redacted
 * dialogue history, WorkJournal rows, and honest M3 capability statuses. Zero Minecraft imports.
 */
public final class NeoMemoryModels {
  public record DialogueEntry(long at, String speaker, String dimension, String text) {}

  public record DialogueViewModel(
      List<DialogueEntry> entries, int skippedMalformed, String error, boolean empty) {}

  public record WorkOrderRow(
      String workId,
      String senderName,
      String state,
      String claimOwner,
      String text,
      String note,
      int target,
      int verifiedDelivered,
      boolean uncertain) {}

  public record IntegrationRow(
      String id,
      String displayName,
      String statusLabel,
      boolean available,
      boolean verified,
      String version,
      String detail) {}

  private NeoMemoryModels() {}

  public static DialogueViewModel buildDialogueView(
      NeoSettingsPort.HistoryView history, String botName, String secretToMask) {
    String resolvedBot = botName == null || botName.isBlank() ? "小勤" : botName.strip();
    if (history == null) {
      return new DialogueViewModel(List.of(), 0, "", true);
    }
    var lines = history.lines() == null ? List.<NeoSettingsPort.DialogueLine>of() : history.lines();
    var out = new ArrayList<DialogueEntry>(lines.size());
    for (int i = lines.size() - 1; i >= 0; i--) {
      var line = lines.get(i);
      if (line == null) continue;
      String kind = line.kind() == null ? "" : line.kind();
      String speaker =
          switch (kind) {
            case "user" -> "你";
            case "assistant" -> resolvedBot;
            case "halt" -> "中断";
            default -> "任务回执";
          };
      String dim = line.dimension() == null ? "" : line.dimension().strip();
      String safeText = NeoUiText.clean(NeoUiText.redactSecrets(line.text(), secretToMask), 220);
      out.add(new DialogueEntry(line.at(), speaker, dim, safeText));
    }
    String err = history.error() == null ? "" : NeoUiText.clean(history.error(), 120);
    return new DialogueViewModel(List.copyOf(out), Math.max(0, history.skippedMalformed()), err, out.isEmpty());
  }

  public static List<WorkOrderRow> buildWorkOrderRows(
      List<WorkJournalPort.WorkOrder> orders, WorkJournalPort journalPort) {
    if (orders == null || orders.isEmpty()) return List.of();
    var out = new ArrayList<WorkOrderRow>(orders.size());
    for (var order : orders) {
      if (order == null) continue;
      var progress = journalPort == null ? null : journalPort.progressOf(order);
      int target = progress != null ? progress.target() : Math.max(0, order.targetCount());
      int delivered =
          progress != null ? progress.verifiedDelivered() : Math.max(0, order.deliveredCount());
      boolean uncertain = progress != null && progress.uncertain();
      out.add(
          new WorkOrderRow(
              safe(order.workId()),
              safe(order.senderName()),
              safe(order.state()),
              safe(order.claimOwner()),
              NeoUiText.clean(order.text(), 140),
              NeoUiText.clean(order.note(), 120),
              target,
              delivered,
              uncertain));
    }
    return List.copyOf(out);
  }

  public static List<IntegrationRow> buildIntegrationRows(NeoCapabilityRegistry registry) {
    if (registry == null) return List.of();
    var out = new ArrayList<IntegrationRow>();
    for (var cap : registry.all()) {
      String status =
          cap.verified() && cap.available()
              ? "已核验可用"
              : cap.available() ? "已检测待核验" : "未核验/未就绪";
      out.add(
          new IntegrationRow(
              cap.id(),
              cap.displayName(),
              status,
              cap.available(),
              cap.verified(),
              safe(cap.version()),
              safe(cap.detail())));
    }
    return List.copyOf(out);
  }

  private static String safe(String s) {
    return s == null ? "" : s;
  }
}
