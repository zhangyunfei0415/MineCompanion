package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import dev.mibao.companion.neo.receiptmixins.CompatMixinPlugin;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Inventory;
import net.neoforged.neoforge.items.ItemStackHandler;
import net.neoforged.neoforge.items.SlotItemHandler;
import net.neoforged.neoforge.items.wrapper.CombinedInvWrapper;
import net.neoforged.neoforge.items.wrapper.InvWrapper;
import net.neoforged.neoforge.items.wrapper.PlayerArmorInvWrapper;
import net.neoforged.neoforge.items.wrapper.PlayerInvWrapper;
import net.neoforged.neoforge.items.wrapper.PlayerMainInvWrapper;
import net.neoforged.neoforge.items.wrapper.PlayerOffhandInvWrapper;
import net.neoforged.neoforge.items.wrapper.RangedWrapper;
import org.junit.jupiter.api.Test;

class Rc8CraftingAndSortingTest {

  @Test
  void fastBenchNoOpResultSlotAndSyncEvidencePlacingAndClearing() {
    assertTrue(
        ModMenuReceipts.isFastBenchNoOpResultSlot(
            "dev.shadowsoffire.fastbench.util.CraftResultSlotExt", true));
    assertFalse(
        ModMenuReceipts.isFastBenchNoOpResultSlot(
            "dev.shadowsoffire.fastbench.util.CraftResultSlotExt", false));
    assertFalse(
        ModMenuReceipts.isFastBenchNoOpResultSlot(
            "net.minecraft.world.inventory.ResultSlot", true));

    // Simulate FastBench placing 2nd plank (slot 0 held oak_button before deferred RecipePayload).
    Object menu = new Object();
    MenuSyncEvidence<String> ev = new MenuSyncEvidence<>(Objects::equals);
    ev.bind(menu, 7);
    List<String> initial = List.of("oak_button", "oak_planks", "", "oak_planks");
    ev.content(menu, 7, 1, initial, "oak_planksx1", 10L);
    long cRev1 = ev.contentRevision();

    // SetContent arrives with slot 0 EMPTY (because CraftResultSlotExt.set is NO-OP).
    List<String> afterPlaceContent = List.of("", "oak_planks", "oak_planks", "oak_planks");
    ev.content(menu, 7, 2, afterPlaceContent, "", 20L);
    assertEquals(cRev1 + 1, ev.contentRevision());
    long slot2RevAfterContent = ev.slotRevision(2);
    // Client slot 0 still holds oak_button until RecipePayload arrives -> not ready yet.
    assertFalse(ev.ready(menu, 7, List.of("oak_button", "oak_planks", "oak_planks", "oak_planks"), "", 21L, 0L));

    // Deferred FastBench RecipePayload updates only slot 0 (must not bump contentRevision or slot 2).
    ev.slot(menu, 7, 2, 0, "oak_pressure_plate", 22L);
    assertEquals(cRev1 + 1, ev.contentRevision());
    assertEquals(slot2RevAfterContent, ev.slotRevision(2));
    assertTrue(
        ev.ready(menu, 7, List.of("oak_pressure_plate", "oak_planks", "oak_planks", "oak_planks"), "", 22L, 0L));

    // Clearing leftover plank from slot 2 -> SetContent accepted, then RecipePayload clears slot 0.
    ev.content(menu, 7, 3, List.of("", "oak_planks", "", "oak_planks"), "oak_planksx1", 30L);
    ev.slot(menu, 7, 3, 0, "", 31L);
    assertTrue(ev.ready(menu, 7, List.of("", "oak_planks", "", "oak_planks"), "oak_planksx1", 31L, 0L));
  }

  @Test
  void boundedResyncRetryAndFastBenchMixinConfigGating() throws Exception {
    assertTrue(MenuClickJob.shouldRetryRefresh(4, true, false));
    assertTrue(MenuClickJob.shouldRetryRefresh(15, true, false));
    assertTrue(MenuClickJob.shouldRetryRefresh(40, true, false));
    assertTrue(MenuClickJob.shouldRetryRefresh(75, true, false));
    assertFalse(MenuClickJob.shouldRetryRefresh(5, true, false));
    assertFalse(MenuClickJob.shouldRetryRefresh(15, true, true));

    assertFalse(MenuClickJob.shouldRetryRefresh(4, false, false));
    assertTrue(MenuClickJob.shouldRetryRefresh(15, false, false));
    assertTrue(MenuClickJob.shouldRetryRefresh(45, false, false));
    assertTrue(MenuClickJob.shouldRetryRefresh(75, false, false));

    String cfg;
    try (InputStream in =
        Rc8CraftingAndSortingTest.class.getResourceAsStream("/minecompanion.compat.mixins.json")) {
      assertNotNull(in);
      cfg = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    assertTrue(cfg.contains("\"FastBenchRecipeMixin\""));

    // FastWorkbench is not on the unit-test classpath, so plugin must cleanly gate it off.
    CompatMixinPlugin plugin = new CompatMixinPlugin();
    assertFalse(
        plugin.shouldApplyMixin(
            "dev.shadowsoffire.fastbench.net.RecipePayload$Provider",
            "dev.mibao.companion.neo.receiptmixins.FastBenchRecipeMixin"));
  }

  private static RecipePlanner buildLargeModpackPlanner() {
    List<RecipePlanner.Recipe> recipes = new ArrayList<>();
    Set<String> planks = new TreeSet<>();
    Set<String> logs = new TreeSet<>();
    Set<String> rods = new TreeSet<>();

    for (int i = 0; i < 300; i++) {
      planks.add(i == 0 ? "minecraft:oak_planks" : "modpack:planks_" + i);
    }
    for (int i = 0; i < 80; i++) {
      String log = i == 0 ? "minecraft:oak_log" : "modpack:log_" + i;
      String plank = i == 0 ? "minecraft:oak_planks" : "modpack:planks_" + i;
      logs.add(log);
      recipes.add(
          new RecipePlanner.Recipe(
              i == 0 ? "minecraft:oak_planks" : "modpack:planks_from_log_" + i,
              plank,
              4,
              List.of(Set.of(log)),
              false));
    }
    // 60 Chipped-style 1:1 oak_planks <-> decorative planks conversions (same tag!).
    for (int i = 1; i <= 60; i++) {
      String dec = "chipped:oak_planks_" + i;
      planks.add(dec);
      recipes.add(
          new RecipePlanner.Recipe(
              "chipped:to_" + i, dec, 1, List.of(Set.of("minecraft:oak_planks")), false));
      recipes.add(
          new RecipePlanner.Recipe(
              "chipped:from_" + i, "minecraft:oak_planks", 1, List.of(Set.of(dec)), false));
    }
    for (int i = 0; i < 40; i++) {
      rods.add(i == 0 ? "minecraft:stick" : "modpack:rod_" + i);
    }
    // 100 compressed/essence distractions.
    for (int i = 0; i < 100; i++) {
      recipes.add(
          new RecipePlanner.Recipe(
              "allthecompressed:decompress/oak_planks_" + i,
              "minecraft:oak_planks",
              9,
              List.of(Set.of("allthecompressed:oak_planks_" + i)),
              false));
      recipes.add(
          new RecipePlanner.Recipe(
              "mysticalagriculture:essence_planks_" + i,
              "modpack:planks_" + (i % 10),
              4,
              List.of(Set.of("mysticalagriculture:wood_essence_" + i)),
              true));
    }

    recipes.add(
        new RecipePlanner.Recipe(
            "minecraft:crafting_table",
            "minecraft:crafting_table",
            1,
            Collections.nCopies(4, planks),
            false));
    recipes.add(
        new RecipePlanner.Recipe(
            "minecraft:stick", "minecraft:stick", 4, List.of(planks, planks), false));
    recipes.add(
        new RecipePlanner.Recipe(
            "minecraft:chest", "minecraft:chest", 1, Collections.nCopies(8, planks), true));
    recipes.add(
        new RecipePlanner.Recipe(
            "exdeorum:diamond_hammer",
            "exdeorum:diamond_hammer",
            1,
            List.of(
                Set.of("minecraft:diamond"),
                Set.of("minecraft:diamond"),
                rods,
                rods),
            true));
    return new RecipePlanner(recipes);
  }

  @Test
  void recipePlannerHandlesLargeTagRecipesWithoutHitting4096Limit() {
    RecipePlanner planner = buildLargeModpackPlanner();
    RecipePlanner.Limits limits = RecipePlanner.Limits.defaults();

    // 1. minecraft:stick x4 direct from planks.
    long t0 = System.nanoTime();
    var stickDirect =
        planner.planDetailed(
            "minecraft:stick",
            4,
            Map.of("minecraft:oak_planks", 2),
            false,
            RecipePlanner.Objective.FEWEST_BATCHES,
            limits);
    assertTrue(stickDirect.plan().isPresent());
    assertEquals(RecipePlanner.Status.OPTIMAL, stickDirect.status());
    assertEquals(List.of("minecraft:stick"), stickDirect.plan().get().batches());
    assertTrue((System.nanoTime() - t0) < 200_000_000L);

    // 2. minecraft:stick x4 from oak_log.
    var stickFromLog =
        planner.planDetailed(
            "minecraft:stick",
            4,
            Map.of("minecraft:oak_log", 1),
            false,
            RecipePlanner.Objective.FEWEST_BATCHES,
            limits);
    assertTrue(stickFromLog.plan().isPresent(), "stick from log status=" + stickFromLog.status());
    assertNotEquals(RecipePlanner.Status.SEARCH_LIMIT, stickFromLog.status());

    // 3. minecraft:chest x1 direct with placed table.
    var chestDirect =
        planner.planDetailed(
            "minecraft:chest",
            1,
            Map.of("minecraft:oak_planks", 8),
            true,
            RecipePlanner.Objective.FEWEST_BATCHES,
            limits);
    assertEquals(RecipePlanner.Status.OPTIMAL, chestDirect.status());
    assertEquals(List.of("minecraft:chest"), chestDirect.plan().get().batches());

    // 4. minecraft:chest x1 direct with table already in stock.
    var chestStockTable =
        planner.planDetailed(
            "minecraft:chest",
            1,
            Map.of("minecraft:oak_planks", 8, "minecraft:crafting_table", 1),
            false,
            RecipePlanner.Objective.FEWEST_BATCHES,
            limits);
    assertEquals(RecipePlanner.Status.OPTIMAL, chestStockTable.status());
    assertTrue(chestStockTable.plan().get().needsTable());
    assertEquals(1, chestStockTable.plan().get().consumedStock().get("minecraft:crafting_table"));

    // 5. minecraft:chest x1 from 2 oak_log with table.
    var chestFromLog =
        planner.planDetailed(
            "minecraft:chest",
            1,
            Map.of("minecraft:oak_log", 2),
            true,
            RecipePlanner.Objective.FEWEST_BATCHES,
            limits);
    assertTrue(chestFromLog.plan().isPresent(), "chest from log status=" + chestFromLog.status());
    assertNotEquals(RecipePlanner.Status.SEARCH_LIMIT, chestFromLog.status());

    // 6. minecraft:chest x1 from 3 oak_log without table (crafts crafting table + planks + chest).
    var chestCraftTable =
        planner.planDetailed(
            "minecraft:chest",
            1,
            Map.of("minecraft:oak_log", 3),
            false,
            RecipePlanner.Objective.FEWEST_BATCHES,
            limits);
    assertTrue(chestCraftTable.plan().isPresent(), "chest craft table status=" + chestCraftTable.status());
    assertTrue(chestCraftTable.plan().get().needsTable());

    // 7. exdeorum:diamond_hammer x1 from diamonds + planks (crafts sticks).
    var hammerPlanks =
        planner.planDetailed(
            "exdeorum:diamond_hammer",
            1,
            Map.of("minecraft:diamond", 2, "minecraft:oak_planks", 2),
            true,
            RecipePlanner.Objective.FEWEST_BATCHES,
            limits);
    assertTrue(hammerPlanks.plan().isPresent(), "hammer planks status=" + hammerPlanks.status());
    assertNotEquals(RecipePlanner.Status.SEARCH_LIMIT, hammerPlanks.status());

    // 8. exdeorum:diamond_hammer x1 from diamonds + oak_log.
    var hammerLog =
        planner.planDetailed(
            "exdeorum:diamond_hammer",
            1,
            Map.of("minecraft:diamond", 2, "minecraft:oak_log", 1),
            true,
            RecipePlanner.Objective.FEWEST_BATCHES,
            limits);
    assertTrue(hammerLog.plan().isPresent(), "hammer log status=" + hammerLog.status());
    assertNotEquals(RecipePlanner.Status.SEARCH_LIMIT, hammerLog.status());

    // 9. firstBatchPicksDetailed with 4 mixed plank variants for 2 chests avoids permutation blowup.
    var picks =
        planner.firstBatchPicksDetailed(
            List.of("minecraft:chest", "minecraft:chest"),
            Map.of(
                "minecraft:oak_planks", 4,
                "modpack:planks_1", 4,
                "modpack:planks_2", 4,
                "modpack:planks_3", 4));
    assertEquals(RecipePlanner.PickStatus.FEASIBLE, picks.status());
    assertEquals(8, picks.picks().size());

    // 10. Genuine missing material still returns IMPOSSIBLE.
    var missing =
        planner.planDetailed(
            "exdeorum:diamond_hammer",
            1,
            Map.of("minecraft:diamond", 1, "minecraft:oak_planks", 8),
            true,
            RecipePlanner.Objective.FEWEST_BATCHES,
            limits);
    assertEquals(RecipePlanner.Status.IMPOSSIBLE, missing.status());
    assertTrue(missing.plan().isEmpty());
  }

  @Test
  void playerSlotsRecognizesModdedWrappersAndBlocksMachineMenus() {
    Inventory playerInv = new Inventory(null, new net.minecraft.world.entity.EntityEquipment());
    SimpleContainer otherBox = new SimpleContainer(36);
    ItemStackHandler machineHandler = new ItemStackHandler(11);

    SlotItemHandler wrappedMain = new SlotItemHandler(new InvWrapper(playerInv), 12, 0, 0);
    SlotItemHandler wrappedHotbar = new SlotItemHandler(new InvWrapper(playerInv), 0, 0, 0);
    SlotItemHandler mainInvSlot = new SlotItemHandler(new PlayerMainInvWrapper(playerInv), 5, 0, 0);
    SlotItemHandler armorSlot = new SlotItemHandler(new PlayerArmorInvWrapper(playerInv), 0, 0, 0);
    SlotItemHandler offhandSlot = new SlotItemHandler(new PlayerOffhandInvWrapper(playerInv), 0, 0, 0);
    SlotItemHandler combinedPlayerSlot = new SlotItemHandler(new PlayerInvWrapper(playerInv), 2, 0, 0);
    SlotItemHandler rangedCustom = new SlotItemHandler(new RangedWrapper(new InvWrapper(playerInv), 9, 36), 3, 0, 0);

    SlotItemHandler machineSlot = new SlotItemHandler(machineHandler, 0, 0, 0);
    SlotItemHandler otherBoxSlot = new SlotItemHandler(new InvWrapper(otherBox), 0, 0, 0);
    SlotItemHandler mixedCombined =
        new SlotItemHandler(new CombinedInvWrapper(new InvWrapper(playerInv), machineHandler), 0, 0, 0);

    assertTrue(PlayerSlots.isPlayer(wrappedMain, playerInv));
    assertEquals(12, PlayerSlots.slotIndex(wrappedMain, playerInv));
    assertTrue(PlayerSlots.isPlayerMainOrHotbar(wrappedHotbar, playerInv));

    assertTrue(PlayerSlots.isPlayer(mainInvSlot, playerInv));
    assertEquals(5, PlayerSlots.slotIndex(mainInvSlot, playerInv));

    assertTrue(PlayerSlots.isPlayer(armorSlot, playerInv));
    assertEquals(36, PlayerSlots.slotIndex(armorSlot, playerInv));
    assertFalse(PlayerSlots.isPlayerMainOrHotbar(armorSlot, playerInv));

    assertTrue(PlayerSlots.isPlayer(offhandSlot, playerInv));
    assertEquals(40, PlayerSlots.slotIndex(offhandSlot, playerInv));
    assertFalse(PlayerSlots.isPlayerMainOrHotbar(offhandSlot, playerInv));

    assertTrue(PlayerSlots.isPlayer(combinedPlayerSlot, playerInv));
    assertTrue(PlayerSlots.isPlayer(rangedCustom, playerInv));
    assertEquals(12, PlayerSlots.slotIndex(rangedCustom, playerInv));

    assertFalse(PlayerSlots.isPlayer(machineSlot, playerInv));
    assertFalse(PlayerSlots.isPlayer(otherBoxSlot, playerInv));
    assertFalse(PlayerSlots.isPlayer(mixedCombined, playerInv));

    assertFalse(
        StorageMenuPolicy.isSafeGenericStorageMenu(
            "net.permutated.exmachinis.machines.sieve.FluxSieveMenu", false, 9, 36, false, false));
    assertFalse(
        StorageMenuPolicy.isSafeGenericStorageMenu(
            "net.permutated.exmachinis.machines.hammer.FluxHammerMenu", false, 9, 36, false, false));
    assertFalse(
        StorageMenuPolicy.isSafeGenericStorageMenu(
            "net.permutated.exmachinis.machines.compactor.FluxCompactorMenu", false, 18, 36, false, false));
  }

  @Test
  void middleClickGuardAndBedTranslationClassification() {
    assertTrue(ScreenMouseDispatch.allowMiddleClick(false, true, true));
    assertTrue(ScreenMouseDispatch.allowMiddleClick(false, false, true));
    assertFalse(ScreenMouseDispatch.allowMiddleClick(false, true, false));
    assertFalse(ScreenMouseDispatch.allowMiddleClick(true, true, true));
    assertTrue(ScreenMouseDispatch.allowMiddleClick(true, false, true));

    assertEquals("set_spawn", TargetedInteractionJob.classifyBedTranslationKey("block.minecraft.set_spawn"));
    assertEquals("bed_status", TargetedInteractionJob.classifyBedTranslationKey("block.minecraft.bed.no_sleep"));
    assertEquals("bed_status", TargetedInteractionJob.classifyBedTranslationKey("block.minecraft.bed.too_far_away"));
    assertEquals("", TargetedInteractionJob.classifyBedTranslationKey("chat.type.text"));
    assertEquals("", TargetedInteractionJob.classifyBedTranslationKey(null));
  }
}
