package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * Verifies the zero-hardcoded generic machine executor across Type 1 variable grids (QED data),
 * frozen-core heterogeneous Type 2 multi-slot/button/delayed/byproduct/pickup machines (Alloy Kiln),
 * layout permutation & corruption guards, 5/8 hot resume, mid-run permission revocation, and
 * cross-model CANDIDATE -> VERIFIED portable skill reuse.
 */
class Rc4GenericMachineExecutorTest {

  static final String ALLOY_KILN_PROFILE_JSON =
      """
      {
        "schema_version": 1,
        "profile_id": "acme_alloy_kiln_v1",
        "display_name": "Acme Alloy Kiln",
        "match": {
          "block_ids": ["acme:alloy_kiln"],
          "menu_classes": ["com.acme.kiln.AlloyKilnMenu"],
          "portable_signatures": ["layout:acme_kiln_v1"]
        },
        "grid_order": "explicit",
        "slots": [
          {"role_id": "primary_metal", "role_kind": "input_primary", "x": 26, "y": 26, "container_slot": 0, "menu_slot_hint": 0, "max_stack": 64, "draggable": false, "required": true},
          {"role_id": "secondary_flux", "role_kind": "input_secondary", "x": 48, "y": 26, "container_slot": 1, "menu_slot_hint": 1, "max_stack": 64, "draggable": false, "required": true},
          {"role_id": "kiln_fuel", "role_kind": "input_fuel", "x": 37, "y": 62, "container_slot": 2, "menu_slot_hint": 2, "max_stack": 64, "draggable": false, "required": true},
          {"role_id": "primary_out", "role_kind": "output_primary", "x": 116, "y": 35, "container_slot": 3, "menu_slot_hint": 3, "max_stack": 64, "draggable": false, "required": true},
          {"role_id": "slag_out", "role_kind": "output_byproduct", "x": 138, "y": 35, "container_slot": 4, "menu_slot_hint": 4, "max_stack": 64, "draggable": false, "required": true}
        ],
        "controls": [
          {"id": "start_btn", "text": "Ignite", "widget_class": "net.minecraft.client.gui.components.Button", "x": 78, "y": 52, "width": 24, "height": 16, "button": 0}
        ],
        "trigger": {"kind": "button_click", "control_id": "start_btn", "delay_ticks": 2},
        "consumption_timing": "immediate_on_insert",
        "progress": {
          "kind": "container_data",
          "progress_data_index": 0,
          "max_progress_data_index": 1,
          "readiness_data_index": 2,
          "min_readiness_value": 1,
          "max_stall_ticks": 120,
          "max_process_ticks": 400,
          "expect_input_remaining_until_complete": false
        },
        "extraction_mode": "quick_move_with_pickup_fallback"
      }
      """;

  static final String ALLOY_KILN_RECIPE_JSON =
      """
      {
        "recipe_id": "acme:alloy/bronze_ingot",
        "inputs": [
          {"matcher": "minecraft:copper_ingot", "count": 3, "target_role": "primary_metal", "reusable": false},
          {"matcher": "minecraft:tin_ingot", "count": 1, "target_role": "secondary_flux", "reusable": false},
          {"matcher": "minecraft:coal", "count": 1, "target_role": "kiln_fuel", "reusable": false}
        ],
        "outputs": [
          {"item": "acme:bronze_ingot", "count": 4, "target_role": "primary_out", "byproduct": false},
          {"item": "acme:slag_dust", "count": 1, "target_role": "slag_out", "byproduct": true}
        ],
        "max_batches_per_visit": 8,
        "process_ticks_hint": 6
      }
      """;

  /** Independent deterministic state machine simulating modded server menus, drags, syncs, and drops. */
  static final class GenericMachineSimulator implements GenericMachineEngine.Host {
    static final class SimSlot {
      int menuSlot;
      int containerSlot;
      int x;
      int y;
      boolean playerInventory;
      int playerSlotIndex;
      String itemId = "";
      String fingerprint = "";
      int count;
      int maxStack = 64;
      Set<String> tags = Set.of();
      boolean mayPickup = true;
      boolean mayPlace = true;
      boolean ghostOrLocked = false;
      boolean draggable = true;

      SimSlot(
          int menuSlot,
          int containerSlot,
          int x,
          int y,
          boolean playerInventory,
          int playerSlotIndex,
          boolean mayPickup,
          boolean mayPlace,
          boolean ghostOrLocked,
          boolean draggable) {
        this.menuSlot = menuSlot;
        this.containerSlot = containerSlot;
        this.x = x;
        this.y = y;
        this.playerInventory = playerInventory;
        this.playerSlotIndex = playerSlotIndex;
        this.mayPickup = mayPickup;
        this.mayPlace = mayPlace;
        this.ghostOrLocked = ghostOrLocked;
        this.draggable = draggable;
      }

      void setItem(String itemId, int count, Set<String> tags) {
        this.itemId = itemId;
        this.fingerprint = itemId == null || itemId.isEmpty() ? "" : itemId + "#";
        this.count = count;
        this.tags = tags == null ? Set.of() : Set.copyOf(tags);
      }

      void clear() {
        this.itemId = "";
        this.fingerprint = "";
        this.count = 0;
        this.tags = Set.of();
      }

      GenericMachineLayoutResolver.LiveMenuSlot toLive() {
        return new GenericMachineLayoutResolver.LiveMenuSlot(
            menuSlot,
            containerSlot,
            x,
            y,
            playerInventory,
            playerSlotIndex,
            itemId,
            fingerprint,
            count,
            maxStack,
            tags,
            mayPickup,
            mayPlace,
            ghostOrLocked,
            draggable);
      }
    }

    String dimension = "minecraft:overworld";
    String blockId;
    String menuClass;
    String portableSignature = "";
    String layoutSignature = "";
    int containerId = 7;
    long revision = 1;
    boolean authorized = true;
    boolean dragAllowed = true;
    boolean blockQuickMoveOnOutputs = false;

    final Map<Integer, Integer> containerData = new LinkedHashMap<>();
    final List<SimSlot> slots = new ArrayList<>();
    final List<GenericMachineLayoutResolver.LiveControl> controls = new ArrayList<>();

    String cursorItemId = "";
    String cursorFp = "";
    int cursorCount = 0;
    Set<String> cursorTags = Set.of();

    // Drag tracking state (MC vanilla QUICK_CRAFT semantics)
    int dragMode = -1; // -1 none, 0 left even, 1 right one
    final List<Integer> dragSlots = new ArrayList<>();

    // Machine process hooks
    Runnable tickBehavior;
    Runnable triggerBehavior;

    int hostClickCount = 0;
    int hostSyncRequests = 0;

    static GenericMachineSimulator forProfile(
        GenericMachineSpec.MachineProfile profile, int slotOffset, int leadingGhosts) {
      var sim = new GenericMachineSimulator();
      sim.blockId = profile.match().blockIds().isEmpty() ? "test:machine" : profile.match().blockIds().get(0);
      sim.menuClass =
          profile.match().menuClasses().isEmpty() ? "test.MachineMenu" : profile.match().menuClasses().get(0);
      if (!profile.match().portableSignatures().isEmpty()) {
        sim.portableSignature = profile.match().portableSignatures().get(0);
      }

      int nextMenu = slotOffset;
      for (int g = 0; g < leadingGhosts; g++) {
        sim.slots.add(new SimSlot(nextMenu++, 900 + g, 4, 4 + g * 18, false, -1, false, false, true, false));
      }

      // Order container slots intentionally shifted when slotOffset > 0
      List<GenericMachineSpec.SlotSpec> ordered = new ArrayList<>(profile.slots());
      for (var s : ordered) {
        int assignedMenu = slotOffset > 0 ? nextMenu++ : (s.menuSlotHint() >= 0 ? s.menuSlotHint() : nextMenu++);
        while (sim.find(assignedMenu) != null) assignedMenu++;
        boolean isOutput = s.kind().isOutput();
        sim.slots.add(
            new SimSlot(
                assignedMenu,
                s.containerSlot(),
                s.x(),
                s.y(),
                false,
                -1,
                true,
                !isOutput,
                s.kind() == GenericMachineSpec.RoleKind.GHOST_OR_LOCKED,
                s.draggable()));
      }

      int baseBagMenu = Math.max(nextMenu, 100);
      for (int bag = 0; bag < 36; bag++) {
        sim.slots.add(
            new SimSlot(
                baseBagMenu + bag,
                bag,
                8 + (bag % 9) * 18,
                100 + (bag / 9) * 18,
                true,
                bag,
                true,
                true,
                false,
                true));
      }

      for (var c : profile.controls()) {
        sim.controls.add(
            new GenericMachineLayoutResolver.LiveControl(
                c.id(), c.text(), c.widgetClass(), c.x(), c.y(), c.width(), c.height(), true, true));
      }
      return sim;
    }

    SimSlot find(int menuSlot) {
      for (var s : slots) if (s.menuSlot == menuSlot) return s;
      return null;
    }

    SimSlot findByContainer(int containerSlot) {
      for (var s : slots) if (!s.playerInventory && s.containerSlot == containerSlot) return s;
      return null;
    }

    SimSlot playerSlot(int index) {
      for (var s : slots) if (s.playerInventory && s.playerSlotIndex == index) return s;
      return null;
    }

    int bagTotal(String itemId) {
      int sum = 0;
      for (var s : slots) if (s.playerInventory && itemId.equals(s.itemId)) sum += s.count;
      return sum;
    }

    void stepTick() {
      if (tickBehavior != null) tickBehavior.run();
      revision++;
    }

    @Override
    public GenericMachineLayoutResolver.LiveMenuObservation observe() {
      int emptyBag = 0;
      List<GenericMachineLayoutResolver.LiveMenuSlot> liveSlots = new ArrayList<>(slots.size());
      for (var s : slots) {
        if (s.playerInventory && s.count <= 0) emptyBag++;
        liveSlots.add(s.toLive());
      }
      return new GenericMachineLayoutResolver.LiveMenuObservation(
          dimension,
          blockId,
          menuClass,
          portableSignature,
          layoutSignature,
          containerId,
          revision,
          revision,
          new LinkedHashMap<>(containerData),
          liveSlots,
          controls,
          emptyBag,
          cursorItemId,
          cursorFp,
          cursorCount);
    }

    @Override
    public boolean writeAuthorized() {
      return authorized;
    }

    @Override
    public boolean allowDrag() {
      return dragAllowed;
    }

    @Override
    public boolean requestSync() {
      hostSyncRequests++;
      revision++;
      return true;
    }

    @Override
    public boolean clickControl(GenericMachineLayoutResolver.LiveControl control) {
      hostClickCount++;
      if (triggerBehavior != null) triggerBehavior.run();
      return true;
    }

    @Override
    public boolean clickSlot(int menuSlot, int button, String clickType) {
      hostClickCount++;
      if ("QUICK_CRAFT".equals(clickType)) {
        return handleDragClick(menuSlot, button);
      }
      SimSlot slot = find(menuSlot);
      if (slot == null) return false;
      if ("QUICK_MOVE".equals(clickType)) {
        if (!slot.playerInventory && blockQuickMoveOnOutputs) {
          return true; // Intentionally no-op on broken modded QUICK_MOVE so PICKUP fallback triggers
        }
        return quickMove(slot);
      }
      if ("PICKUP".equals(clickType)) {
        return pickupClick(slot, button);
      }
      return false;
    }

    private boolean handleDragClick(int menuSlot, int button) {
      if (button == 0 || button == 4) {
        dragMode = button == 0 ? 0 : 1;
        dragSlots.clear();
        return true;
      }
      if (button == 1 || button == 5) {
        SimSlot s = find(menuSlot);
        if (s != null && s.mayPlace && !s.ghostOrLocked && !dragSlots.contains(menuSlot)) {
          dragSlots.add(menuSlot);
        }
        return true;
      }
      if (button == 2 || button == 6) {
        if (dragMode < 0 || dragSlots.isEmpty() || cursorCount <= 0) {
          dragMode = -1;
          dragSlots.clear();
          return true;
        }
        int perSlot = dragMode == 0 ? Math.max(1, cursorCount / dragSlots.size()) : 1;
        for (int ms : dragSlots) {
          if (cursorCount <= 0) break;
          SimSlot target = find(ms);
          if (target == null || !target.mayPlace || target.ghostOrLocked) continue;
          int give = Math.min(perSlot, cursorCount);
          if (target.count == 0) {
            target.setItem(cursorItemId, give, cursorTags);
            cursorCount -= give;
          } else if (cursorFp.equals(target.fingerprint)) {
            int add = Math.min(give, target.maxStack - target.count);
            target.count += add;
            cursorCount -= add;
          }
        }
        if (cursorCount <= 0) {
          cursorItemId = "";
          cursorFp = "";
          cursorCount = 0;
          cursorTags = Set.of();
        }
        dragMode = -1;
        dragSlots.clear();
        return true;
      }
      return false;
    }

    private boolean quickMove(SimSlot from) {
      if (from.count <= 0) return true;
      if (from.playerInventory) return false;
      int remaining = from.count;
      for (var s : slots) {
        if (!s.playerInventory || s.count <= 0 || !from.fingerprint.equals(s.fingerprint)) continue;
        int add = Math.min(remaining, s.maxStack - s.count);
        s.count += add;
        remaining -= add;
      }
      for (var s : slots) {
        if (remaining <= 0) break;
        if (!s.playerInventory || s.count > 0) continue;
        int put = Math.min(remaining, s.maxStack);
        s.setItem(from.itemId, put, from.tags);
        remaining -= put;
      }
      if (remaining <= 0) from.clear();
      else from.count = remaining;
      return true;
    }

    private boolean pickupClick(SimSlot slot, int button) {
      if (button == 1 && cursorCount > 0 && slot.mayPlace) {
        if (slot.count == 0) {
          slot.setItem(cursorItemId, 1, cursorTags);
          cursorCount--;
        } else if (cursorFp.equals(slot.fingerprint) && slot.count < slot.maxStack) {
          slot.count++;
          cursorCount--;
        }
        if (cursorCount <= 0) clearCursor();
        return true;
      }
      if (cursorCount == 0 && slot.count > 0 && slot.mayPickup) {
        int take = button == 1 ? (slot.count + 1) / 2 : slot.count;
        cursorItemId = slot.itemId;
        cursorFp = slot.fingerprint;
        cursorCount = take;
        cursorTags = slot.tags;
        slot.count -= take;
        if (slot.count <= 0) slot.clear();
        return true;
      }
      if (cursorCount > 0 && slot.mayPlace) {
        if (slot.count == 0) {
          int put = Math.min(cursorCount, slot.maxStack);
          slot.setItem(cursorItemId, put, cursorTags);
          cursorCount -= put;
          if (cursorCount <= 0) clearCursor();
          return true;
        }
        if (cursorFp.equals(slot.fingerprint)) {
          int add = Math.min(cursorCount, slot.maxStack - slot.count);
          slot.count += add;
          cursorCount -= add;
          if (cursorCount <= 0) clearCursor();
          return true;
        }
      }
      return false;
    }

    private void clearCursor() {
      cursorItemId = "";
      cursorFp = "";
      cursorCount = 0;
      cursorTags = Set.of();
    }
  }

  private static GenericMachineEngine.RunResult driveToCompletion(
      GenericMachineEngine engine, GenericMachineSimulator sim, int maxSteps) {
    for (int i = 0; i < maxSteps && !engine.finished(); i++) {
      engine.tick(sim);
      if (!engine.finished()) sim.stepTick();
    }
    assertTrue(engine.finished(), "Engine failed to finish within " + maxSteps + " ticks; phase=" + engine.phase());
    return engine.result();
  }

  @Test
  void qedRunsViaGenericEngineWithoutQedHardcodingInCore() {
    var profile = GenericMachineCatalog.qedProfile();
    var recipe =
        GenericMachineCatalog.qedMagnumTorchRecipe(
            "minecraft:potion#regen", "minecraft:potion#heal");
    var sim = GenericMachineSimulator.forProfile(profile, 0, 0);
    sim.containerData.put(0, 0);
    sim.containerData.put(1, 5);
    sim.containerData.put(2, 1);

    sim.playerSlot(0).setItem("minecraft:potion", 2, Set.of());
    sim.playerSlot(0).fingerprint = "minecraft:potion#regen";
    sim.playerSlot(1).setItem("minecraft:potion", 2, Set.of());
    sim.playerSlot(1).fingerprint = "minecraft:potion#heal";
    sim.playerSlot(2).setItem("excessive_utilities:chandelier", 10, Set.of());
    sim.playerSlot(3).setItem("minecraft:oak_log", 6, Set.of("minecraft:logs"));

    int[] timer = {0};
    sim.tickBehavior =
        () -> {
          // Verify all 9 QED container slots match expected pattern before progressing
          boolean fullBatch = true;
          for (int cs = 0; cs < 9; cs++) {
            var s = sim.findByContainer(cs);
            if (s == null || s.count <= 0) {
              fullBatch = false;
              break;
            }
          }
          if (!fullBatch) {
            timer[0] = 0;
            sim.containerData.put(0, 0);
            return;
          }
          timer[0]++;
          sim.containerData.put(0, timer[0]);
          if (timer[0] >= 5) {
            timer[0] = 0;
            sim.containerData.put(0, 0);
            for (int cs = 0; cs < 9; cs++) {
              var s = sim.findByContainer(cs);
              s.count--;
              if (s.count <= 0) s.clear();
            }
            var out = sim.findByContainer(9);
            if (out.count == 0) out.setItem("excessive_utilities:magnum_torch", 1, Set.of());
            else out.count++;
          }
        };

    var engine = new GenericMachineEngine(profile, recipe, 2);
    var res = driveToCompletion(engine, sim, 120);
    assertTrue(res.success(), res.detail());
    assertEquals("VERIFIED", res.reasonCode());
    assertEquals(2, res.batchesCompleted());
    assertEquals(2, sim.bagTotal("excessive_utilities:magnum_torch"));
    assertEquals(0, sim.bagTotal("excessive_utilities:chandelier"));
    assertEquals(2, sim.bagTotal("minecraft:oak_log"));
    assertEquals(0, sim.cursorCount);
    assertFalse(res.triggerUsed());
    assertFalse(res.extractionFallbackUsed());
  }

  @Test
  void frozenCoreHeterogeneousAlloyKilnAcceptanceWithButtonImmediateAndPickupFallback() {
    var profile = GenericMachineSpec.parseProfile(JsonParser.parseString(ALLOY_KILN_PROFILE_JSON).getAsJsonObject());
    var recipe = GenericMachineSpec.parseRecipe(JsonParser.parseString(ALLOY_KILN_RECIPE_JSON).getAsJsonObject());

    var sim = GenericMachineSimulator.forProfile(profile, 0, 0);
    sim.blockQuickMoveOnOutputs = true; // Force QUICK_MOVE_WITH_PICKUP_FALLBACK
    sim.containerData.put(0, 0);
    sim.containerData.put(1, 6);
    sim.containerData.put(2, 1);

    sim.playerSlot(0).setItem("minecraft:copper_ingot", 9, Set.of());
    sim.playerSlot(1).setItem("minecraft:tin_ingot", 3, Set.of());
    sim.playerSlot(2).setItem("minecraft:coal", 4, Set.of());

    int[] activeProgress = {0};
    boolean[] running = {false};
    int[] pendingBatches = {0};

    sim.triggerBehavior =
        () -> {
          var m = sim.findByContainer(0);
          var f = sim.findByContainer(1);
          var fuel = sim.findByContainer(2);
          int b = Math.min(m.count / 3, Math.min(f.count, fuel.count));
          if (b > 0) {
            m.count -= b * 3;
            if (m.count <= 0) m.clear();
            f.count -= b;
            if (f.count <= 0) f.clear();
            fuel.count -= b;
            if (fuel.count <= 0) fuel.clear();
            pendingBatches[0] = b;
            running[0] = true;
            activeProgress[0] = 0;
          }
        };

    sim.tickBehavior =
        () -> {
          if (!running[0]) return;
          activeProgress[0]++;
          sim.containerData.put(0, activeProgress[0]);
          if (activeProgress[0] >= 6) {
            activeProgress[0] = 0;
            sim.containerData.put(0, 0);
            int b = pendingBatches[0];
            pendingBatches[0] = 0;
            running[0] = false;
            var primary = sim.findByContainer(3);
            primary.setItem("acme:bronze_ingot", 4 * b, Set.of());
            var slag = sim.findByContainer(4);
            slag.setItem("acme:slag_dust", b, Set.of());
          }
        };

    var engine = new GenericMachineEngine(profile, recipe, 2);
    var res = driveToCompletion(engine, sim, 120);
    assertTrue(res.success(), res.detail());
    assertEquals("VERIFIED", res.reasonCode());
    assertEquals(2, res.batchesCompleted());
    assertTrue(res.triggerUsed(), "button_click trigger must fire");
    assertTrue(res.extractionFallbackUsed(), "failed QUICK_MOVE must fall back to PICKUP+stow");
    assertEquals(8, sim.bagTotal("acme:bronze_ingot"));
    assertEquals(2, sim.bagTotal("acme:slag_dust"));
    assertEquals(3, sim.bagTotal("minecraft:copper_ingot"));
    assertEquals(1, sim.bagTotal("minecraft:tin_ingot"));
    assertEquals(2, sim.bagTotal("minecraft:coal"));
    assertEquals(0, sim.cursorCount);
  }

  @Test
  void layoutPermutationReservesSemanticBindingsWhileCorruptedCoordsFailClosed() {
    var profile = GenericMachineSpec.parseProfile(JsonParser.parseString(ALLOY_KILN_PROFILE_JSON).getAsJsonObject());
    var recipe = GenericMachineSpec.parseRecipe(JsonParser.parseString(ALLOY_KILN_RECIPE_JSON).getAsJsonObject());

    // Shift menu indices by +12 and inject 4 leading ghost/locked slots: resolution succeeds by coords/containerSlot
    var shiftedSim = GenericMachineSimulator.forProfile(profile, 12, 4);
    shiftedSim.containerData.put(0, 0);
    shiftedSim.containerData.put(1, 4);
    shiftedSim.containerData.put(2, 1);
    shiftedSim.playerSlot(0).setItem("minecraft:copper_ingot", 3, Set.of());
    shiftedSim.playerSlot(1).setItem("minecraft:tin_ingot", 1, Set.of());
    shiftedSim.playerSlot(2).setItem("minecraft:coal", 1, Set.of());

    boolean[] running = {false};
    int[] progress = {0};
    shiftedSim.triggerBehavior =
        () -> {
          shiftedSim.findByContainer(0).clear();
          shiftedSim.findByContainer(1).clear();
          shiftedSim.findByContainer(2).clear();
          running[0] = true;
        };
    shiftedSim.tickBehavior =
        () -> {
          if (!running[0]) return;
          progress[0]++;
          shiftedSim.containerData.put(0, progress[0]);
          if (progress[0] >= 4) {
            running[0] = false;
            shiftedSim.findByContainer(3).setItem("acme:bronze_ingot", 4, Set.of());
          }
        };

    var okEngine = new GenericMachineEngine(profile, recipe, 1);
    var okRes = driveToCompletion(okEngine, shiftedSim, 80);
    assertTrue(okRes.success(), okRes.detail());
    assertEquals(4, shiftedSim.bagTotal("acme:bronze_ingot"));

    // Corrupt both coordinate and container_slot mappings -> fails closed with zero clicks
    var corruptedSim = GenericMachineSimulator.forProfile(profile, 12, 0);
    for (var s : corruptedSim.slots) {
      if (!s.playerInventory) {
        s.x += 500;
        s.y += 500;
        s.containerSlot += 99;
      }
    }
    var failEngine = new GenericMachineEngine(profile, recipe, 1);
    failEngine.tick(corruptedSim);
    assertTrue(failEngine.finished());
    assertFalse(failEngine.result().success());
    assertEquals("LAYOUT_UNVERIFIED", failEngine.result().reasonCode());
    assertEquals(0, corruptedSim.hostClickCount);
  }

  @Test
  void midFlightHotResumeCompletesWithoutDuplicateInputAndMidRunRevocationStopsCleanly() {
    var profile = GenericMachineSpec.parseProfile(JsonParser.parseString(ALLOY_KILN_PROFILE_JSON).getAsJsonObject());
    var recipe = GenericMachineSpec.parseRecipe(JsonParser.parseString(ALLOY_KILN_RECIPE_JSON).getAsJsonObject());

    // 5/8 interruption: inputs already consumed by trigger, progress == 3 of 6 ticks running in flight
    var sim = GenericMachineSimulator.forProfile(profile, 0, 0);
    sim.containerData.put(0, 3);
    sim.containerData.put(1, 6);
    sim.containerData.put(2, 1);
    int[] progress = {3};
    sim.tickBehavior =
        () -> {
          if (progress[0] < 6) {
            progress[0]++;
            sim.containerData.put(0, progress[0]);
            if (progress[0] == 6) {
              sim.findByContainer(3).setItem("acme:bronze_ingot", 4, Set.of());
              sim.findByContainer(4).setItem("acme:slag_dust", 1, Set.of());
            }
          }
        };

    var resumedEngine = new GenericMachineEngine(profile, recipe, 2);
    var resumedRes = driveToCompletion(resumedEngine, sim, 40);
    assertTrue(resumedRes.success(), resumedRes.detail());
    assertEquals(1, resumedRes.batchesCompleted());
    assertEquals(4, sim.bagTotal("acme:bronze_ingot"));
    assertEquals(1, sim.bagTotal("acme:slag_dust"));
    assertFalse(resumedRes.triggerUsed(), "in-flight resumed batch must not re-click trigger");

    // Permission revocation during execution aborts immediately
    var revokedSim = GenericMachineSimulator.forProfile(profile, 0, 0);
    revokedSim.containerData.put(0, 0);
    revokedSim.containerData.put(1, 4);
    revokedSim.containerData.put(2, 1);
    revokedSim.playerSlot(0).setItem("minecraft:copper_ingot", 3, Set.of());
    revokedSim.playerSlot(1).setItem("minecraft:tin_ingot", 1, Set.of());
    revokedSim.playerSlot(2).setItem("minecraft:coal", 1, Set.of());

    var permEngine = new GenericMachineEngine(profile, recipe, 1);
    permEngine.tick(revokedSim); // INSPECT passes and enters LOAD_INPUTS
    revokedSim.authorized = false;
    permEngine.tick(revokedSim); // LOAD_INPUTS checks authorization and aborts
    assertTrue(permEngine.finished());
    assertFalse(permEngine.result().success());
    assertEquals("PERMISSION_CHANGED", permEngine.result().reasonCode());
    assertEquals(0, revokedSim.hostClickCount);
  }

  @Test
  void crossModelSkillLifecyclePromotesExportsImportsReusesAndInvalidates() {
    var profile = GenericMachineSpec.parseProfile(JsonParser.parseString(ALLOY_KILN_PROFILE_JSON).getAsJsonObject());
    var recipe = GenericMachineSpec.parseRecipe(JsonParser.parseString(ALLOY_KILN_RECIPE_JSON).getAsJsonObject());
    String skillId = "skill_acme_bronze";
    Instant t0 = Instant.parse("2026-12-17T04:00:00Z");

    Map<String, JsonObject> storeA = new LinkedHashMap<>();
    var candidate =
        MachineSkillStore.saveCandidate(storeA, skillId, "strong_architect_model", profile, recipe, t0);
    assertEquals(MachineSkillStore.Status.CANDIDATE, candidate.status());

    // Simulate strong model successful verified execution
    var okSim = GenericMachineSimulator.forProfile(profile, 0, 0);
    okSim.containerData.put(0, 0);
    okSim.containerData.put(1, 4);
    okSim.containerData.put(2, 1);
    okSim.playerSlot(0).setItem("minecraft:copper_ingot", 3, Set.of());
    okSim.playerSlot(1).setItem("minecraft:tin_ingot", 1, Set.of());
    okSim.playerSlot(2).setItem("minecraft:coal", 1, Set.of());
    boolean[] ran = {false};
    okSim.triggerBehavior =
        () -> {
          okSim.findByContainer(0).clear();
          okSim.findByContainer(1).clear();
          okSim.findByContainer(2).clear();
          ran[0] = true;
        };
    okSim.tickBehavior =
        () -> {
          if (ran[0]) {
            ran[0] = false;
            okSim.containerData.put(0, 4);
            okSim.findByContainer(3).setItem("acme:bronze_ingot", 4, Set.of());
          }
        };
    var verifiedRun = driveToCompletion(new GenericMachineEngine(profile, recipe, 1), okSim, 40);
    assertTrue(verifiedRun.success());

    var promoted =
        MachineSkillStore.recordRunOutcome(
            storeA, skillId, verifiedRun.layoutHash(), verifiedRun, t0.plusSeconds(10));
    assertEquals(MachineSkillStore.Status.VERIFIED, promoted.status());
    assertEquals(1, promoted.verifiedRuns());
    assertTrue(promoted.totalClicks() > 0);

    // Export portable bundle (asserts no player/world/session/coords leakage) and import for lightweight model
    JsonObject portable = MachineSkillStore.exportPortableJson(storeA, skillId);
    assertTrue(portable.get("portable").getAsBoolean());

    Map<String, JsonObject> storeB = new LinkedHashMap<>();
    var imported =
        MachineSkillStore.importPortableJson(
            storeB, portable, "deepseek_flash_worker", t0.plusSeconds(20));
    assertEquals(
        MachineSkillStore.Status.VERIFIED,
        imported.status(),
        "verified portable export with matching layout_hash carries verified status");

    JsonObject candidateOnlyExport = portable.deepCopy();
    candidateOnlyExport.addProperty("status", "candidate");
    candidateOnlyExport.addProperty("verified_runs", 0);
    Map<String, JsonObject> storeUnverified = new LinkedHashMap<>();
    var importedCandidate =
        MachineSkillStore.importPortableJson(
            storeUnverified, candidateOnlyExport, "deepseek_flash_worker", t0.plusSeconds(21));
    assertEquals(
        MachineSkillStore.Status.CANDIDATE,
        importedCandidate.status(),
        "unverified export stays CANDIDATE until locally proven");

    var reusedSkill =
        MachineSkillStore.findReusableSkill(storeB, null, "acme:alloy_kiln", "acme:bronze_ingot");
    assertNotNull(reusedSkill);
    assertEquals(skillId, reusedSkill.skillId());

    // Lightweight model (Model B) executes the imported skill cleanly across 2 batches without exploration.
    var simB = GenericMachineSimulator.forProfile(reusedSkill.profile(), 0, 0);
    simB.containerData.put(0, 0);
    simB.containerData.put(1, 6);
    simB.containerData.put(2, 1);
    simB.playerSlot(0).setItem("minecraft:copper_ingot", 6, Set.of());
    simB.playerSlot(1).setItem("minecraft:tin_ingot", 2, Set.of());
    simB.playerSlot(2).setItem("minecraft:coal", 2, Set.of());
    int[] ticksB = {0};
    boolean[] runB = {false};
    simB.triggerBehavior =
        () -> {
          simB.findByContainer(0).clear();
          simB.findByContainer(1).clear();
          simB.findByContainer(2).clear();
          runB[0] = true;
          ticksB[0] = 0;
        };
    simB.tickBehavior =
        () -> {
          if (!runB[0]) return;
          ticksB[0]++;
          simB.containerData.put(0, ticksB[0]);
          if (ticksB[0] >= 6) {
            runB[0] = false;
            simB.findByContainer(3).setItem("acme:bronze_ingot", 8, Set.of());
            simB.findByContainer(4).setItem("acme:slag_dust", 2, Set.of());
          }
        };
    var runResultB =
        driveToCompletion(new GenericMachineEngine(reusedSkill.profile(), reusedSkill.recipe(), 2), simB, 80);
    assertTrue(runResultB.success(), runResultB.detail());
    assertEquals(2, runResultB.batchesCompleted());
    assertEquals(8, simB.bagTotal("acme:bronze_ingot"));
    var promotedB =
        MachineSkillStore.recordRunOutcome(
            storeB, skillId, runResultB.layoutHash(), runResultB, t0.plusSeconds(25));
    assertEquals(MachineSkillStore.Status.VERIFIED, promotedB.status());
    assertEquals(2, promotedB.verifiedRuns());
    assertTrue(promotedB.avgClicks() > 0 && promotedB.avgTicks() > 0);

    // Layout drift/failure invalidates reusable skill on failure
    var driftedRun =
        new GenericMachineEngine.RunResult(
            false,
            "LAYOUT_UNVERIFIED",
            "drifted layout",
            1,
            0,
            Map.of(),
            Map.of(),
            0,
            0,
            false,
            false,
            1,
            "different_hash",
            profile.profileId(),
            recipe.recipeId());
    var invalidated =
        MachineSkillStore.recordRunOutcome(storeB, skillId, "different_hash", driftedRun, t0.plusSeconds(30));
    assertEquals(MachineSkillStore.Status.INVALIDATED, invalidated.status());
    assertNull(MachineSkillStore.findReusableSkill(storeB, null, "acme:alloy_kiln", "acme:bronze_ingot"));
  }
}
