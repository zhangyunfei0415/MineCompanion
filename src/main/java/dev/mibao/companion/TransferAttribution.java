package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.util.*;

/**
 * Splits in-hand possession settlement from source attribution reconciliation and provides an
 * operation-indexed conflict ledger for static/dynamic networks and container aliases. Zero {@code
 * net.minecraft.*} dependencies.
 */
public final class TransferAttribution {
  public enum PossessionState {
    SETTLED_IN_HAND,
    IN_FLIGHT_OR_UNCONFIRMED
  }

  public enum SourceAttribution {
    VERIFIED_EXACT,
    DYNAMIC_UNATTRIBUTED,
    UNKNOWN_IN_FLIGHT
  }

  public record StepVerdict(
      PossessionState possession,
      SourceAttribution attribution,
      boolean actionLockReleased,
      boolean replayAllowed,
      int confirmedSourceDelta,
      int confirmedPlayerDelta,
      int unattributedDelta,
      String state,
      String nextAction) {}

  public record TransferReceipt(
      String state,
      int requested,
      int sourceVerifiedTotal,
      int playerConfirmedTotal,
      int sourceUnattributed,
      int remainingToAcquire,
      int allowedToUse,
      int confirmedDelivered,
      boolean businessSuccess,
      boolean originalWriteReplayAllowed,
      boolean actionLockReleased,
      String nextAction,
      String operationRef) {
    public JsonObject toJson() {
      var o = new JsonObject();
      o.addProperty("state", state);
      o.addProperty("requested", requested);
      o.addProperty("source_verified_total", sourceVerifiedTotal);
      o.addProperty("player_confirmed_total", playerConfirmedTotal);
      o.addProperty("source_unattributed", sourceUnattributed);
      o.addProperty("remaining_to_acquire", remainingToAcquire);
      o.addProperty("allowed_to_use", allowedToUse);
      o.addProperty("confirmed_delivered", confirmedDelivered);
      o.addProperty("business_success", businessSuccess);
      o.addProperty("original_write_replay_allowed", originalWriteReplayAllowed);
      o.addProperty("action_lock_released", actionLockReleased);
      o.addProperty("next_action", nextAction);
      if (operationRef != null && !operationRef.isBlank()) {
        o.addProperty("operation", operationRef);
      }
      return o;
    }
  }

  public record ConflictMatch(
      boolean blocked, String conflictKey, String operation, String reason, JsonObject record) {}

  /**
   * Distinguishes the expected step gain from unrelated pickup or a second increase of the target.
   * Any unrelated positive delta makes the whole observation ambiguous.
   */
  static boolean hasUnexpectedConcurrentGain(
      Map<String, Integer> before, Map<String, Integer> after, String targetFp, int expectedStep) {
    if (after == null || after.isEmpty()) return false;
    Map<String, Integer> prev = before == null ? Map.of() : before;
    for (var e : after.entrySet()) {
      String fp = e.getKey();
      int gain = e.getValue() - prev.getOrDefault(fp, 0);
      if (gain <= 0) continue;
      if (fp.equals(targetFp)) {
        if (gain > Math.max(0, expectedStep)) return true;
      } else {
        return true;
      }
    }
    return false;
  }

  public record StaleRecoveryVerdict(
      boolean canUnlock, String targetPhase, String state, String message) {}

  /**
   * Read-only recovery decision for a stale {@code ae_fetch} checkpoint whose original terminal
   * menu session ended (e.g. reconnect or dynamic influx). Never authorizes write replay.
   */
  public static StaleRecoveryVerdict evaluateStaleAeFetchRecovery(
      String adapter,
      boolean deposit,
      boolean terminalAvailable,
      boolean cursorEmpty,
      boolean menuSynced,
      boolean hasFreshPlayerReceipt,
      int stepCount,
      int heldBefore,
      int actualPlayer,
      int serverPlayer,
      long sourceBefore,
      long currentNetwork,
      boolean networkMatchesOrSameDim) {
    if (!"AE".equals(adapter)
        || deposit
        || !terminalAvailable
        || !cursorEmpty
        || !menuSynced
        || !hasFreshPlayerReceipt
        || !networkMatchesOrSameDim
        || actualPlayer != serverPlayer
        || stepCount < 1) {
      return new StaleRecoveryVerdict(false, "", "blocked", "缺少安全只读核验条件");
    }
    if (actualPlayer >= heldBefore + stepCount) {
      return new StaleRecoveryVerdict(
          true,
          "settled_dynamic_unattributed",
          "settled_in_hand",
          "服务端背包已确认保有目标增量，解除旧会话硬锁");
    }
    if (sourceBefore >= 0 && currentNetwork == sourceBefore && actualPlayer == heldBefore) {
      return new StaleRecoveryVerdict(
          true, "auto_reconciled", "zero_write_confirmed", "当前AE库存与背包均未变动，确认零写入结案");
    }
    return new StaleRecoveryVerdict(false, "", "blocked", "背包与网络数量均存在未决差异，保持待核实");
  }

  private TransferAttribution() {}

  public static String normalizeResourceId(String fingerprintOrItem) {
    if (fingerprintOrItem == null) return "";
    return fingerprintOrItem.split("#", 2)[0].trim();
  }

  public static StepVerdict evaluateExtractionStep(
      boolean hasFreshReceipt,
      boolean sameValidSession,
      boolean sameValidMenu,
      boolean clickCompletedAndStowed,
      boolean cursorEmpty,
      boolean cursorConfirmed,
      int stepCount,
      int beforePlayer,
      int actualPlayer,
      int serverPlayer,
      long beforeNetwork,
      long afterNetwork,
      boolean concurrentExternalPickupOrMutation) {
    boolean dualConfirmed =
        hasFreshReceipt
            && sameValidSession
            && sameValidMenu
            && clickCompletedAndStowed
            && cursorEmpty
            && AeTransferProof.confirmed(
                true, false, stepCount, beforePlayer, actualPlayer, serverPlayer, beforeNetwork, afterNetwork);
    if (dualConfirmed) {
      return new StepVerdict(
          PossessionState.SETTLED_IN_HAND,
          SourceAttribution.VERIFIED_EXACT,
          true,
          false,
          stepCount,
          stepCount,
          0,
          "verified",
          "");
    }

    boolean settledDynamic =
        hasFreshReceipt
            && sameValidSession
            && sameValidMenu
            && clickCompletedAndStowed
            && cursorEmpty
            && cursorConfirmed
            && !concurrentExternalPickupOrMutation
            && stepCount >= 1
            && stepCount <= 64
            && actualPlayer - beforePlayer == stepCount
            && serverPlayer == actualPlayer;
    if (settledDynamic) {
      return new StepVerdict(
          PossessionState.SETTLED_IN_HAND,
          SourceAttribution.DYNAMIC_UNATTRIBUTED,
          true,
          false,
          0,
          stepCount,
          stepCount,
          "partial",
          "use_confirmed_stock_then_replan");
    }

    return new StepVerdict(
        PossessionState.IN_FLIGHT_OR_UNCONFIRMED,
        SourceAttribution.UNKNOWN_IN_FLIGHT,
        false,
        false,
        0,
        0,
        0,
        "blocked",
        "reobserve_before_new_operation");
  }

  public static StepVerdict evaluateDepositStep(
      boolean hasFreshReceipt,
      boolean sameValidSession,
      boolean sameValidMenu,
      boolean cursorEmpty,
      int stepCount,
      int beforePlayer,
      int actualPlayer,
      int serverPlayer,
      long beforeNetwork,
      long afterNetwork) {
    boolean dualConfirmed =
        hasFreshReceipt
            && sameValidSession
            && sameValidMenu
            && cursorEmpty
            && AeTransferProof.confirmed(
                true, true, stepCount, beforePlayer, actualPlayer, serverPlayer, beforeNetwork, afterNetwork);
    if (dualConfirmed) {
      return new StepVerdict(
          PossessionState.SETTLED_IN_HAND,
          SourceAttribution.VERIFIED_EXACT,
          true,
          false,
          stepCount,
          stepCount,
          0,
          "verified",
          "");
    }
    return new StepVerdict(
        PossessionState.IN_FLIGHT_OR_UNCONFIRMED,
        SourceAttribution.UNKNOWN_IN_FLIGHT,
        false,
        false,
        0,
        0,
        0,
        "blocked",
        "reconcile_deposit_destination");
  }

  /**
   * Builds cumulative receipt ensuring {@code playerConfirmedTotal} cleanly includes {@code
   * sourceVerifiedTotal} + settled unattributed stock without double counting.
   */
  public static TransferReceipt buildAggregateReceipt(
      int requested,
      int priorSourceVerified,
      int stepSourceVerified,
      int stepPlayerDelta,
      boolean deposit,
      boolean actionLockReleased,
      String operationRef) {
    int sourceVerifiedTotal = priorSourceVerified + Math.max(0, stepSourceVerified);
    int playerConfirmedTotal =
        deposit ? priorSourceVerified + Math.max(0, stepSourceVerified)
            : priorSourceVerified + Math.max(stepSourceVerified, stepPlayerDelta);
    int unattributed = Math.max(0, playerConfirmedTotal - sourceVerifiedTotal);
    int remaining = Math.max(0, requested - playerConfirmedTotal);
    boolean exactComplete = sourceVerifiedTotal == requested;
    String state =
        exactComplete ? "verified" : (playerConfirmedTotal > 0 && actionLockReleased ? "partial" : "blocked");
    String nextAction =
        exactComplete
            ? ""
            : (actionLockReleased && !deposit && playerConfirmedTotal > 0
                ? "use_confirmed_stock_then_replan"
                : "reobserve_before_new_operation");
    return new TransferReceipt(
        state,
        requested,
        sourceVerifiedTotal,
        playerConfirmedTotal,
        unattributed,
        remaining,
        deposit ? 0 : playerConfirmedTotal,
        deposit ? sourceVerifiedTotal : 0,
        exactComplete,
        false,
        actionLockReleased,
        nextAction,
        operationRef);
  }

  public static boolean isHardLock(JsonObject record) {
    if (record == null) return false;
    if ("player_reviewed".equals(str(record, "phase"))) return false;
    if (!bool(record, "uncertain")) return false;
    return !bool(record, "action_lock_released");
  }

  public static boolean isDynamicAuditOnly(JsonObject record) {
    if (record == null) return false;
    return bool(record, "uncertain")
        && bool(record, "action_lock_released")
        && "DYNAMIC_UNATTRIBUTED".equals(str(record, "source_attribution"));
  }

  public static ConflictMatch findHardConflict(
      Map<String, JsonObject> checkpoints,
      String dimension,
      String fingerprint,
      String networkIdentity,
      boolean deposit,
      boolean ownBlueprint) {
    if (checkpoints == null || checkpoints.isEmpty()) {
      return new ConflictMatch(false, "", "", "", null);
    }
    String targetNorm = normalizeResourceId(fingerprint);
    String cleanNet = networkIdentity == null ? "" : networkIdentity.trim();
    for (var entry : checkpoints.entrySet()) {
      String key = entry.getKey();
      JsonObject rec = entry.getValue();
      if (key == null || rec == null || !isHardLock(rec)) continue;
      int pipe = key.indexOf('|');
      if (pipe < 0) continue;
      String recDim = key.substring(0, pipe);
      String kind = key.substring(pipe + 1);
      String recNet = str(rec, "network_identity");
      String adapter = str(rec, "adapter");
      boolean sharedModTerminal = "AE".equals(adapter) || "RS".equals(adapter);
      boolean unknownCrossDimNet =
          sharedModTerminal
              && (cleanNet.isBlank()
                  || "unknown".equals(cleanNet)
                  || recNet.isBlank()
                  || "unknown".equals(recNet));
      boolean sameScope =
          recDim.equals(dimension)
              || (!cleanNet.isBlank() && !"unknown".equals(cleanNet) && cleanNet.equals(recNet))
              || unknownCrossDimNet;
      if (!sameScope) continue;

      if (kind.startsWith("material_transfer:")) {
        String recFp = str(rec, "fingerprint");
        String recNorm = normalizeResourceId(recFp);
        boolean fpMatch =
            !recFp.isEmpty()
                && (recFp.equals(fingerprint) || (!targetNorm.isEmpty() && targetNorm.equals(recNorm)));
        boolean sameDimUnknownNet =
            recDim.equals(dimension)
                && ("unknown".equals(cleanNet) || "unknown".equals(recNet))
                && (recNorm.equals(targetNorm) || recNorm.isEmpty());
        if (fpMatch || sameDimUnknownNet) {
          String op = str(rec, "operation");
          return new ConflictMatch(
              true,
              key,
              op,
              "[MATERIAL_TRANSFER_PENDING] 原操作 " + op + " 仍在途/未结清；先核实原来源，不换容器或改方向重复派发。",
              rec);
        }
      } else if (!ownBlueprint && "blueprint_prepare".equals(kind)) {
        if (blueprintMentions(rec, targetNorm)) {
          String op = str(rec, "operation");
          return new ConflictMatch(
              true,
              key,
              op,
              "[MATERIAL_TRANSFER_PENDING] 原蓝图备料操作 " + op + " 未结清；先核实原来源，不重复派发。",
              rec);
        }
      }
    }
    return new ConflictMatch(false, "", "", "", null);
  }

  public static boolean canReplayOperation(
      Map<String, JsonObject> checkpoints, String dimension, String operationId) {
    if (checkpoints == null || operationId == null || operationId.isBlank()) return false;
    for (var entry : checkpoints.entrySet()) {
      String key = entry.getKey();
      JsonObject rec = entry.getValue();
      if (key == null || rec == null) continue;
      if (operationId.equals(str(rec, "operation"))) {
        if (rec.has("original_write_replay_allowed")
            && !bool(rec, "original_write_replay_allowed")) {
          return false;
        }
        if (bool(rec, "action_lock_released") || "player_reviewed".equals(str(rec, "phase"))) {
          return false;
        }
      }
    }
    return true;
  }

  private static boolean blueprintMentions(JsonObject blueprint, String bareId) {
    if (bareId == null || bareId.isBlank()) return false;
    if (bareId.equals(str(blueprint, "item"))
        || bareId.equals(str(blueprint, "output"))
        || bareId.equals(str(blueprint, "fuel"))) return true;
    if (blueprint.has("picks") && blueprint.get("picks").isJsonArray()) {
      for (var el : blueprint.getAsJsonArray("picks")) {
        if (el != null && el.isJsonPrimitive() && bareId.equals(normalizeResourceId(el.getAsString())))
          return true;
      }
    }
    return false;
  }

  private static String str(JsonObject o, String key) {
    return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
  }

  private static boolean bool(JsonObject o, String key) {
    return o != null
        && o.has(key)
        && o.get(key).isJsonPrimitive()
        && o.get(key).getAsBoolean();
  }
}
