package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.AbstractContainerMenu;

/**
 * Preserves issued quantities across controller handoff, aliased material sources, and settled
 * dynamic-source audit records. Indexes writes by {@code operationId} while reading legacy
 * {@code material_transfer:<fingerprint>} checkpoints cleanly.
 */
final class MaterialTransferOperation {
  private static final String PREFIX = "material_transfer:";
  private record LiveOperation(
      String reference,
      String scope,
      long epoch,
      long revision,
      long playerRevision,
      AbstractContainerMenu menu,
      long sourcePosLong,
      long started,
      String fingerprint,
      boolean deposit) {}

  // Passive verification only. An open GUI by itself never identifies a previous network.
  static boolean verifiedStorageAt(BlockPos pos) {
    var mc = Minecraft.getInstance();
    if (pos == null || mc.level == null || !mc.level.hasChunkAt(pos)
        || !MenuContext.matches(pos) || !"storage".equals(MenuContext.kind())) return false;
    String block = net.minecraft.core.registries.BuiltInRegistries.BLOCK
        .getKey(mc.level.getBlockState(pos).getBlock()).toString();
    return Rules.standardStorage(block) || MenuContext.isSafeGenericStorageMenu();
  }

  static int observePending(JsonObject record) {
    var mc = Minecraft.getInstance();
    if (mc.player == null || mc.level == null || Actions.job != null || record == null) return 0;
    var menu = mc.player.containerMenu;
    if (menu == null || !menu.getCarried().isEmpty()) return 0;
    String id = Agent.str(record, "operation", "");
    if (id.isBlank()) return 0;
    var active = liveOperations.get(menu);
    var op = active != null ? active.get(id) : null;
    if (op == null) op = pendingByOperation.get(id);
    if (op == null
        || op.epoch() != Agent.epoch
        || !Store.scope().equals(op.scope())
        || System.nanoTime() - op.started() > 120_000_000_000L
        || !mc.level.dimension().identifier().toString().equals(Agent.str(record, "dimension", ""))
        || !op.fingerprint().equals(Agent.str(record, "fingerprint", ""))
        || !record.has("deposit")
        || !record.get("deposit").isJsonPrimitive()
        || op.deposit() != record.get("deposit").getAsBoolean()
        || !MenuContext.synchronizedNow()) return 0;
    boolean sameMenu = op.menu() == menu;
    if (sameMenu && MenuContext.revision() <= op.revision()) return 0;
    if (!sameMenu && PlayerEvidence.revision < op.playerRevision()) return 0;
    var pos = MenuContext.source();
    long recSource =
        record.has("source") && record.get("source").isJsonPrimitive() && record.get("source").getAsJsonPrimitive().isNumber()
            ? record.get("source").getAsLong()
            : Long.MIN_VALUE;
    if (record.has("source") && (pos == null || recSource == Long.MIN_VALUE || pos.asLong() != recSource)) {
      return 0;
    }
    if (!sameMenu && op.sourcePosLong() != Long.MIN_VALUE && (pos == null || pos.asLong() != op.sourcePosLong())) {
      return 0;
    }
    String fp = op.fingerprint();
    long after = 0;
    String adapter = Agent.str(record, "adapter", "");
    if ("AE".equals(adapter) && AeTerminalBridge.available()) {
      String expectedNet = Agent.str(record, "network_identity", "");
      String liveNet = AeTerminalBridge.networkIdentityHint();
      if (expectedNet.isBlank() || "unknown".equals(expectedNet)
          || liveNet == null || liveNet.isBlank() || "unknown".equals(liveNet)
          || !expectedNet.equals(liveNet)) return 0;
      after = AeTerminalBridge.amount(fp);
    } else if ("CONTAINER".equals(adapter) && record.has("source") && verifiedStorageAt(pos)) {
      for (var slot : menu.slots)
        if (!PlayerSlots.isPlayer(slot, mc.player.getInventory()) && !slot.getItem().isEmpty()
            && fp.equals(WorldSense.fingerprint(slot.getItem()))) after += slot.getItem().getCount();
    } else return 0;
    int stepCount = intField(record, "step_count", 0);
    int heldBefore = intField(record, "held_before", -1);
    long sourceBefore = longField(record, "source_before", -1L);
    if (stepCount <= 0 || heldBefore < 0 || sourceBefore < 0) return 0;
    int held = PlayerEvidence.total(PlayerEvidence.actual(fp));
    if (PlayerEvidence.revision <= 0 || held != PlayerEvidence.total(PlayerEvidence.confirmed(fp))) return 0;
    return MaterialTransferProof.verifiedTransfer(
        stepCount, heldBefore, held, sourceBefore, after, op.deposit());
  }

  private static int intField(JsonObject record, String key, int fallback) {
    return record != null && record.has(key) && record.get(key).isJsonPrimitive() && record.get(key).getAsJsonPrimitive().isNumber()
        ? record.get(key).getAsInt()
        : fallback;
  }

  private static long longField(JsonObject record, String key, long fallback) {
    return record != null && record.has(key) && record.get(key).isJsonPrimitive() && record.get(key).getAsJsonPrimitive().isNumber()
        ? record.get(key).getAsLong()
        : fallback;
  }

  private static final Map<AbstractContainerMenu, Map<String, LiveOperation>> liveOperations =
      new WeakHashMap<>();
  private static final Map<String, LiveOperation> pendingByOperation =
      Collections.synchronizedMap(
          new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, LiveOperation> eldest) {
              return size() > 64;
            }
          });

  private final String dimension;
  private final String fingerprint;
  private final String adapter;
  private final BlockPos source;
  private final boolean deposit;
  private final String networkIdentity;
  private String currentKey = "";
  private String currentOpId = "";

  MaterialTransferOperation(
      String dimension, String fingerprint, String adapter, BlockPos source, boolean deposit) {
    this(dimension, fingerprint, adapter, source, deposit, "");
  }

  MaterialTransferOperation(
      String dimension,
      String fingerprint,
      String adapter,
      BlockPos source,
      boolean deposit,
      String networkIdentity) {
    this.dimension = dimension;
    this.fingerprint = fingerprint;
    this.adapter = adapter;
    this.source = source;
    this.deposit = deposit;
    this.networkIdentity = networkIdentity == null ? "" : networkIdentity;
  }

  static void requireSourceClear(String dimension, String fingerprint) {
    requireSourceClear(dimension, fingerprint, false, "", false);
  }

  static void requireSourceClear(String dimension, String fingerprint, boolean ownBlueprint) {
    requireSourceClear(dimension, fingerprint, ownBlueprint, "", false);
  }

  static void requireSourceClear(
      String dimension,
      String fingerprint,
      boolean ownBlueprint,
      String networkIdentity,
      boolean deposit) {
    var conflict =
        TransferAttribution.findHardConflict(
            Store.data == null ? null : Store.data.checkpoints,
            dimension,
            fingerprint,
            networkIdentity,
            deposit,
            ownBlueprint);
    if (conflict.blocked()) throw new IllegalArgumentException(conflict.reason());
  }

  JsonObject pending() {
    if (Store.data == null || Store.data.checkpoints == null) return null;
    if (!currentKey.isEmpty()) {
      var direct = Store.data.checkpoints.get(dimension + "|" + currentKey);
      if (direct != null && TransferAttribution.isHardLock(direct)) return direct;
    }
    var found =
        TransferAttribution.findHardConflict(
            Store.data.checkpoints, dimension, fingerprint, networkIdentity, deposit, true);
    if (found.blocked() && found.record() != null) {
      int pipe = found.conflictKey().indexOf('|');
      currentKey = pipe >= 0 ? found.conflictKey().substring(pipe + 1) : found.conflictKey();
      currentOpId = found.operation();
      return found.record();
    }
    return null;
  }

  boolean canReconcile(JsonObject pending) {
    if (!adapter.equals(Agent.str(pending, "adapter", ""))
        || !pending.has("deposit")
        || pending.get("deposit").getAsBoolean() != deposit
        || !TransferAttribution.isHardLock(pending)) return false;
    var menu = Minecraft.getInstance().player.containerMenu;
    var live = liveOperations.get(menu);
    if (live == null) return false;
    String op = Agent.str(pending, "operation", "");
    LiveOperation original = live.get(op);
    if (original == null) original = live.get(PREFIX + fingerprint);
    return (source == null || !pending.has("source") || pending.get("source").getAsLong() == source.asLong())
        && original != null
        && MaterialTransferProof.sameSession(
            original.reference(), original.scope(), original.epoch(), op, Store.scope(), Agent.epoch);
  }

  void begin(int step, int completed, int inventory, long stored) {
    var record = new JsonObject();
    String reference = UUID.randomUUID().toString();
    currentOpId = reference;
    currentKey = PREFIX + reference;
    record.addProperty("operation", reference);
    record.addProperty("adapter", adapter);
    record.addProperty("fingerprint", fingerprint);
    record.addProperty("resource_id", TransferAttribution.normalizeResourceId(fingerprint));
    if (source != null) record.addProperty("source", source.asLong());
    if (!networkIdentity.isBlank()) record.addProperty("network_identity", networkIdentity);
    record.addProperty("deposit", deposit);
    record.addProperty("step_count", step);
    record.addProperty("confirmed_count", completed);
    record.addProperty("held_before", inventory);
    record.addProperty("source_before", stored);
    record.addProperty("possession_state", TransferAttribution.PossessionState.IN_FLIGHT_OR_UNCONFIRMED.name());
    record.addProperty("source_attribution", TransferAttribution.SourceAttribution.UNKNOWN_IN_FLIGHT.name());
    record.addProperty("action_lock_released", false);
    record.addProperty("original_write_replay_allowed", false);
    if ("CONTAINER".equals(adapter)) MaterialPrepJob.linkTransfer(record, source, fingerprint, deposit);
    RecoveryLedger.putBeforeWrite(currentKey, "transfer_started", record, dimension);
    var menu = Minecraft.getInstance().player.containerMenu;
    var liveOp =
        new LiveOperation(
            reference,
            Store.scope(),
            Agent.epoch,
            MenuContext.revision(),
            PlayerEvidence.revision,
            menu,
            source == null ? Long.MIN_VALUE : source.asLong(),
            System.nanoTime(),
            fingerprint,
            deposit);
    liveOperations.computeIfAbsent(menu, unused -> new HashMap<>()).put(reference, liveOp);
    pendingByOperation.put(reference, liveOp);
  }

  void extend(int cumulativeIssued) {
    var record = pending();
    if (record == null) throw new IllegalStateException("缺少本次实际转移记录");
    var update = record.deepCopy();
    update.addProperty("step_count", cumulativeIssued);
    RecoveryLedger.putBeforeWrite(kind(), "transfer_started", update, dimension);
  }

  boolean settleDynamicUnattributed(
      int confirmedDelta, int sourceVerifiedTotal, int playerConfirmedTotal, JsonObject receiptJson) {
    var existing = pending();
    if (existing == null) return false;
    String fullKey = dimension + "|" + kind();
    var updated = existing.deepCopy();
    updated.addProperty("phase", "settled_dynamic_unattributed");
    updated.addProperty("uncertain", true);
    updated.addProperty("action_lock_released", true);
    updated.addProperty("original_write_replay_allowed", false);
    updated.addProperty("possession_state", TransferAttribution.PossessionState.SETTLED_IN_HAND.name());
    updated.addProperty("source_attribution", TransferAttribution.SourceAttribution.DYNAMIC_UNATTRIBUTED.name());
    updated.addProperty("player_confirmed_delta", confirmedDelta);
    updated.addProperty("source_verified_total", sourceVerifiedTotal);
    updated.addProperty("player_confirmed_total", playerConfirmedTotal);
    updated.addProperty("confirmed_count", sourceVerifiedTotal);
    if (receiptJson != null) updated.add("receipt", receiptJson.deepCopy());
    updated.addProperty("updated", java.time.Instant.now().toString());
    var previous = Store.data.checkpoints.put(fullKey, updated);
    if (!Store.saveWorld()) {
      if (previous == null) Store.data.checkpoints.remove(fullKey);
      else Store.data.checkpoints.put(fullKey, previous);
      return false;
    }
    var live = liveOperations.get(Minecraft.getInstance().player.containerMenu);
    String opId = Agent.str(existing, "operation", "");
    pendingByOperation.remove(opId);
    if (live != null) {
      live.remove(opId);
      live.remove(PREFIX + fingerprint);
    }
    return true;
  }

  boolean settleStaleRecovery(String phase, String note) {
    var existing = pending();
    if (existing == null) return false;
    String fullKey = dimension + "|" + kind();
    var updated = existing.deepCopy();
    updated.addProperty("phase", phase);
    updated.addProperty("uncertain", !"auto_reconciled".equals(phase));
    updated.addProperty("action_lock_released", true);
    updated.addProperty("original_write_replay_allowed", false);
    if ("settled_dynamic_unattributed".equals(phase)) {
      updated.addProperty(
          "possession_state", TransferAttribution.PossessionState.SETTLED_IN_HAND.name());
      updated.addProperty(
          "source_attribution", TransferAttribution.SourceAttribution.DYNAMIC_UNATTRIBUTED.name());
    }
    updated.addProperty("recovery_note", note == null ? "" : note);
    updated.addProperty("updated", java.time.Instant.now().toString());
    var previous = Store.data.checkpoints.put(fullKey, updated);
    if (!Store.saveWorld()) {
      if (previous == null) Store.data.checkpoints.remove(fullKey);
      else Store.data.checkpoints.put(fullKey, previous);
      return false;
    }
    var live = liveOperations.get(Minecraft.getInstance().player.containerMenu);
    String opId = Agent.str(existing, "operation", "");
    pendingByOperation.remove(opId);
    if (live != null) {
      live.remove(opId);
      live.remove(PREFIX + fingerprint);
    }
    return true;
  }

  void confirm() {
    if (Store.data.checkpoints != null) {
      String key = kind();
      var own = Store.data.checkpoints.get(dimension + "|" + key);
      if (own != null && !currentOpId.isBlank() && currentOpId.equals(Agent.str(own,"operation","")))
        Store.data.checkpoints.remove(dimension + "|" + key, own);
      Store.save();
    }
    var live = liveOperations.get(Minecraft.getInstance().player.containerMenu);
    pendingByOperation.remove(currentOpId);
    if (live != null) {
      live.remove(currentOpId);
      live.remove(PREFIX + fingerprint);
    }
  }

  private String kind() {
    return currentKey.isEmpty() ? PREFIX + fingerprint : currentKey;
  }

  String reference() {
    if (!currentOpId.isEmpty()) return currentOpId;
    var record = pending();
    return record == null ? "" : Agent.str(record, "operation", "");
  }
}
