package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

/** Covers R09, R12, R13, R14, PERF-5, PERF-6, and rollback switches. */
class Rc3AdaptersWorkstationSafetyTelemetryTest {
  @Test
  void r09WirelessSlotProbeDoesNotHardcodeOrFakePickupAndDetectsOverstack() {
    List<ContainerCapabilityProbe.SlotDescriptor> slots = new ArrayList<>();
    slots.add(new ContainerCapabilityProbe.SlotDescriptor(0, "appeng.menu.slot.AppEngSlot", "VIEW_CELL", false, 0, false, false, 0, 1));
    slots.add(new ContainerCapabilityProbe.SlotDescriptor(43, "appeng.menu.slot.CraftingMatrixSlot", "CRAFTING_GRID", false, 0, true, true, 0, 64));
    // Output slot marked cannot pickup in wireless unknown layout -> must NEVER be forced true
    slots.add(new ContainerCapabilityProbe.SlotDescriptor(52, "appeng.menu.slot.FakeSlot", "UNKNOWN", false, 0, false, false, 0, 64));
    slots.add(new ContainerCapabilityProbe.SlotDescriptor(55, "sophisticatedstorage.StorageSlot", "STORAGE", false, 0, true, true, 1024, 4096));
    slots.add(new ContainerCapabilityProbe.SlotDescriptor(60, "Slot", "", true, 12, true, true, 32, 64));

    var caps =
        ContainerCapabilityProbe.probe("de.mari_023.ae2wtlib.wct.WCTMenu", true, true, true, slots);
    assertEquals(ContainerCapabilityProbe.SlotRole.UPGRADE, caps.roles().get(0));
    assertEquals(ContainerCapabilityProbe.SlotRole.CRAFT_INPUT, caps.roles().get(43));
    assertEquals(ContainerCapabilityProbe.SlotRole.FILTER_OR_GHOST, caps.roles().get(52));
    assertEquals(ContainerCapabilityProbe.SlotRole.STORAGE, caps.roles().get(55));
    assertEquals(ContainerCapabilityProbe.SlotRole.PLAYER_MAIN, caps.roles().get(60));
    assertTrue(caps.overstackDetected());
    assertTrue(caps.canObserveNetwork());
    assertFalse(caps.canTakeResult(), "Unverified wireless crafting result must advise wired fallback");
    assertTrue(caps.fallbackAdvice().contains("回落"));

    var disconnected =
        ContainerCapabilityProbe.probe("de.mari_023.ae2wtlib.wct.WCTMenu", true, true, false, slots);
    assertFalse(disconnected.canObserveNetwork());
    assertFalse(disconnected.canFetch());
    assertFalse(disconnected.canDeposit());
    assertEquals(ContainerCapabilityProbe.SlotRole.NETWORK_VIEW,
        ContainerCapabilityProbe.classifySlot(new ContainerCapabilityProbe.SlotDescriptor(
            55, "appeng.menu.slot.AppEngSlot", "STORAGE", false, 0, true, true, 1, 64)));
  }

  @Test
  void r12PermissionsAndRollbackFlagsStayConservativeAndRecoverable() {
    Store.Config defaults = new Store.Config();
    assertTrue(defaults.multiBatchCrafting);
    assertTrue(defaults.aeBulkFetch);
    assertTrue(defaults.wirelessTerminalAdapt);
    assertTrue(defaults.workstationFastConfirm);

    // material_prep plan/status read-only permitted even in LIMITED without container perms; write blocked!
    Store.Config limitedNoContainers = new Store.Config();
    limitedNoContainers.permission = "LIMITED";
    limitedNoContainers.allowContainers = false;
    limitedNoContainers.allowGui = true;
    PreDispatchGate.Env env =
        new PreDispatchGate.Env() {
          @Override public boolean enabled() { return true; }
          @Override public boolean recovering() { return false; }
          @Override public Store.Config config() { return limitedNoContainers; }
          @Override public CommandProfile commands() { return new CommandProfile(); }
          @Override public boolean recoveryAllows(String tool) { return false; }
          @Override public boolean needsInputPermission(String tool) { return false; }
          @Override public boolean playerCommand(String command, CommandProfile profile) { return false; }
          @Override public boolean askApproved() { return false; }
        };
    var planArgs = com.google.gson.JsonParser.parseString(
        "{\"action\":\"plan\",\"items\":[{\"item\":\"minecraft:spruce_planks\",\"target\":8}],\"destination\":{\"ref\":\"建筑箱\"}}").getAsJsonObject();
    assertEquals(PreDispatchGate.Kind.PASS, PreDispatchGate.check("material_prep", planArgs, env).kind());

    var startArgs = com.google.gson.JsonParser.parseString(
        "{\"action\":\"start\",\"plan_id\":\"p1\",\"destination\":{\"ref\":\"建筑箱\"}}").getAsJsonObject();
    var denied = PreDispatchGate.check("material_prep", startArgs, env);
    assertEquals(PreDispatchGate.Kind.REFUSED, denied.kind());
    assertTrue(denied.message().contains("[PERMISSION_REQUIRED]"));
  }

  @Test
  void r13Perf5WorkstationDetectsDropsAvoidsRecuttingAndRejectsAnimationOnly() {
    var before =
        new WorkstationEvidence.WorkstationSnapshot(
            "minecraft:bamboo_block#", 1, "minecraft:iron_axe#", 1, 10, Map.of("farmersdelight:straw#", 0), List.of());

    // Animation/ticks elapsed with NO change in board, drops, or bag -> UNCONFIRMED
    var animOnly =
        WorkstationEvidence.evaluate(before, before, false);
    assertFalse(animOnly.earlyConfirmAllowed());
    assertEquals(WorkstationEvidence.Status.UNCONFIRMED, animOnly.status());

    // Cut produced straw at east +1 block drop NOT yet picked up -> PROCESSED_DROP_UNCOLLECTED (must collect, NOT recut!)
    var afterDropUncollected =
        new WorkstationEvidence.WorkstationSnapshot(
            "",
            0,
            "minecraft:iron_axe#",
            1,
            11,
            Map.of("farmersdelight:straw#", 0),
            List.of(new WorkstationEvidence.DropLocation("farmersdelight:straw", 2, 10.5, 65.0, 20.5, "drop-1")));
    var dropVerdict = WorkstationEvidence.evaluate(before, afterDropUncollected, true);
    assertTrue(dropVerdict.earlyConfirmAllowed());
    assertEquals(WorkstationEvidence.Status.PROCESSED_DROP_UNCOLLECTED, dropVerdict.status());
    assertEquals(1, dropVerdict.uncollectedDrops().size());
    assertFalse(
        WorkstationEvidence.shouldFailUncollectedDrop(dropVerdict, 1),
        "Must respect vanilla 10-tick pickup delay before failing as DROP_UNCOLLECTED");
    assertTrue(
        WorkstationEvidence.shouldFailUncollectedDrop(dropVerdict, WorkstationEvidence.PICKUP_GRACE_TICKS),
        "Must still fail fast once pickup grace ticks elapse");

    // Tool with unbreaking (0 durability damage) still succeeds when board clears and bag gains straw!
    var afterBagCollectedNoDamage =
        new WorkstationEvidence.WorkstationSnapshot(
            "", 0, "minecraft:iron_axe#", 1, 10, Map.of("farmersdelight:straw#", 2), List.of());
    var collected = WorkstationEvidence.evaluate(before, afterBagCollectedNoDamage, true);
    assertTrue(collected.earlyConfirmAllowed());
    assertEquals(WorkstationEvidence.Status.PROCESSED_AND_COLLECTED, collected.status());
    assertFalse(WorkstationEvidence.shouldFailUncollectedDrop(collected, 25));

    // Environment hazard & field safety checks
    var unsafeWater = FieldSafetyPolicy.verifyConcreteHardeningWorkspace(false, true, true, false, false);
    assertFalse(unsafeWater.safe());
    assertTrue(unsafeWater.code().contains("ENCLOSURE_OPEN"));
    var safeAerialUnknown = FieldSafetyPolicy.assessAerialReadiness(true, true, true, null, 15);
    assertFalse(safeAerialUnknown.flightAssumedSafe());
    var handoff = FieldSafetyPolicy.handoffSummary("t1", "s", "overworld", Map.of(), Map.of(), true, true, false);
    assertFalse(handoff.get("auto_takeover").getAsBoolean());
  }

  @Test
  void r14Perf6TelemetryDeduplicatesAcrossRestartsAndSanitizesRequestIds() {
    var telemetry = new PrepTelemetry();
    String secretTokenReq = "req-secret-token-playerXYZ";
    telemetry.recordOp("run1", "seg1", "t1", "op1", "1", secretTokenReq, 120L, 4L, 13, 1, 0, 0);
    // Restart/retry with exact same composite ID updates rather than double-counting!
    telemetry.recordOp("run1", "seg1", "t1", "op1", "1", secretTokenReq, 120L, 4L, 13, 1, 0, 0);
    telemetry.recordOp("run1", "seg2", "t1", "op2", "1", "req-2", 80L, 2L, 1, 1, 0, 0);

    var summary = telemetry.summarize();
    assertEquals(2, summary.uniqueSegments());
    assertEquals(14, summary.menuClicks());
    assertEquals(200L, summary.wallMs());
    String jsonText = telemetry.exportSegments(10).toString();
    assertFalse(jsonText.contains(secretTokenReq), "Raw request ID/token must never leak in telemetry");
  }
}
