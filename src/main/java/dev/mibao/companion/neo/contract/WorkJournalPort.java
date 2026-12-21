package dev.mibao.companion.neo.contract;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Shared contract between logistics/storage, driver coordination, and UI memory/ledger views. */
public interface WorkJournalPort {
  Set<String> TERMINAL_STATES =
      Set.of("COMPLETED", "COMPLETE", "DONE", "ENDED", "FAILED", "CANCELLED");

  static boolean isTerminal(String state) {
    return state != null && TERMINAL_STATES.contains(state.strip().toUpperCase(Locale.ROOT));
  }

  record Progress(
      int target,
      int verifiedDelivered,
      int remaining,
      boolean uncertain,
      int missingOrderCount,
      boolean allStockCompleted) {}

  record WorkOrder(
      String workId,
      String worldScope,
      String senderUuid,
      String senderName,
      String role,
      String text,
      String targetItem,
      int targetCount,
      int deliveredCount,
      String state,
      String claimOwner,
      long claimGeneration,
      String driver,
      String note,
      long updatedAt,
      String requestedOutcome,
      List<String> linkedOrderIds) {}

  WorkOrder createOrder(
      String worldScope,
      String senderUuid,
      String senderName,
      String role,
      String text,
      String targetItem,
      int targetCount,
      String driver);

  WorkOrder claim(String workId, String worldScope, String claimOwner, String driver);

  WorkOrder recordVerifiedDelivery(
      String workId, String worldScope, String driver, int deltaDelivered, String evidenceNote);

  WorkOrder complete(
      String workId,
      String callerOwner,
      long claimGeneration,
      String requestedOutcome,
      String summary);

  WorkOrder cancel(String workId, String actorUuid, boolean admin, String reason);

  List<WorkOrder> list(String worldScope, String player, String status, int offset, int limit);

  WorkOrder byId(String workId);

  WorkOrder active(String worldScope);

  Progress progressOf(WorkOrder order);
}
