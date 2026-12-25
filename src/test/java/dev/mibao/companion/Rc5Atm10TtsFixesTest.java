package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import dev.mibao.companion.neo.nav.client.NeoNavController;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class Rc5Atm10TtsFixesTest {

  @Test
  void keyConflictIgnoredForGuiOnlyKeysAndWhitelistInWorld() {
    assertTrue(
        PlayerControls.shouldIgnoreConflict(
            "key.ftbultimine", "key.invtweaks_sort_inventory.desc", true, false, List.of()));
    assertTrue(
        PlayerControls.shouldIgnoreConflict(
            "key.ftbultimine", "key.ftbquests.gui.move_up", true, false, List.of()));
    assertTrue(
        PlayerControls.shouldIgnoreConflict(
            "key.ftbultimine", "some.mod.gui_key", true, true, List.of()));
    assertFalse(
        PlayerControls.shouldIgnoreConflict(
            "key.ftbultimine", "key.invtweaks_sort_inventory.desc", false, false, List.of()));
    assertFalse(
        PlayerControls.shouldIgnoreConflict(
            "key.ftbultimine", "key.other.gameplay", true, false, List.of()));
    assertTrue(
        PlayerControls.shouldIgnoreConflict(
            "key.ftbultimine", "key.other.gameplay", true, false, List.of("key.ftbultimine")));

    assertEquals(
        "key.ftbultimine", WhitelistPolicy.validate("ignore_key_conflict", "KEY.FTBULTIMINE"));
    assertThrows(
        IllegalArgumentException.class,
        () -> WhitelistPolicy.validate("ignore_key_conflict", "key.attack"));
    assertThrows(
        IllegalArgumentException.class,
        () -> WhitelistPolicy.validate("ignore_key_conflict", "key.*"));
  }

  @Test
  void sneakPulseModeParseAndPlantCompletion() {
    assertEquals(
        GeneratorPolicy.AutoMode.SNEAK_PULSE, GeneratorPolicy.AutoMode.parse("SNEAK_PULSE"));
    assertEquals(GeneratorPolicy.AutoMode.SNEAK_PULSE, GeneratorPolicy.AutoMode.parse("催熟"));
    assertTrue(
        GeneratorPolicy.isPlantTargetComplete("minecraft:oak_sapling", "minecraft:oak_log", -1, -1));
    assertFalse(
        GeneratorPolicy.isPlantTargetComplete(
            "minecraft:oak_sapling", "minecraft:oak_sapling", -1, -1));
    assertTrue(
        GeneratorPolicy.isPlantTargetComplete("minecraft:wheat", "minecraft:wheat", 7, 7));
    assertFalse(
        GeneratorPolicy.isPlantTargetComplete("minecraft:wheat", "minecraft:wheat", 4, 7));
  }

  @Test
  void sieveDrainAndAutoEatThresholds() {
    assertTrue(GeneratorPolicy.shouldDrainBlockEntity(false, true, 0, 25));
    assertTrue(GeneratorPolicy.shouldDrainBlockEntity(false, true, 24, 25));
    assertFalse(GeneratorPolicy.shouldDrainBlockEntity(false, true, 25, 25));
    assertFalse(GeneratorPolicy.shouldDrainBlockEntity(true, true, 0, 25));
    assertFalse(GeneratorPolicy.shouldDrainBlockEntity(false, false, 0, 25));
    assertTrue(GeneratorPolicy.hasAutoActionFoodNeed(12, 12));
    assertFalse(GeneratorPolicy.hasAutoActionFoodNeed(13, 12));
  }

  @Test
  void safeFoodAllowsModdedFoodAndBlocksDangerousOrHarmful() {
    assertTrue(ControlPolicy.isSafeFood("exdeorum:cooked_silkworm", true, 2, false));
    assertTrue(ControlPolicy.isSafeFood("farmersdelight:bacon_sandwich", true, 10, false));
    assertTrue(ControlPolicy.isSafeFood("allthemodium:allthemodium_carrot", true, 12, false));
    assertFalse(ControlPolicy.isSafeFood("minecraft:rotten_flesh", true, 4, false));
    assertFalse(ControlPolicy.isSafeFood("minecraft:pufferfish", true, 1, false));
    assertFalse(ControlPolicy.isSafeFood("exdeorum:raw_silkworm", true, 1, true));
    assertFalse(ControlPolicy.isSafeFood("minecraft:stick", false, 0, false));
  }

  @Test
  void machineObservationPriorityKeysAndTransientFilter() {
    for (String k : List.of("progress", "mesh", "contents", "tank", "fluid", "amount", "energy")) {
      assertTrue(MachineObservation.isSignificantNbtKey(k), k);
      assertFalse(MachineObservation.isTransientNbtKey(k), k);
    }
    for (String t : List.of("tick", "worldTime", "animOffset", "lastUpdate", "cooldown", "render")) {
      assertTrue(MachineObservation.isTransientNbtKey(t), t);
    }
  }

  @Test
  void dismantleCatalogSafeNodesLeavesAndGeoreHardProtection(@TempDir Path tempDir)
      throws Exception {
    Path file = tempDir.resolve(DismantleCatalog.FILE);
    Files.writeString(
        file,
        """
        {
          "entries": [
            {"id":"geore:budding_iron","risk":"SAFE_NON_INVENTORY","drops_verified":true},
            {"id":"minecraft:budding_amethyst","risk":"SAFE_NON_INVENTORY","drops_verified":true}
          ]
        }
        """);
    DismantleCatalog.bind(null);
    DismantleCatalog.reload(file);
    try {
      assertTrue(DismantleCatalog.allows("exdeorum:infested_leaves"));
      assertTrue(DismantleCatalog.allows("pipez:item_pipe"));
      assertTrue(DismantleCatalog.allows("ae2:growth_accelerator"));
      assertTrue(DismantleCatalog.allows("growthacceleratortiers:crank"));
      assertTrue(DismantleCatalog.allows("fluxnetworks:flux_plug"));
      assertTrue(DismantleCatalog.allows("laserio:laser_node"));

      // Bulk mine_batch allows safe leaves block entities, still refuses non-leaves BEs.
      assertEquals(
          "",
          BreakPolicy.denial("exdeorum:infested_leaves", true, false, false, false, false, true));
      assertTrue(
          BreakPolicy.denial("pipez:item_pipe", true, false, false, false, false, false)
              .startsWith("[BLOCK_ENTITY_PROTECTED]"));

      // Permanent GeOre / amethyst budding protection cannot be overridden by JSON.
      assertTrue(DismantleCatalog.isHardRefused("geore:budding_iron"));
      assertTrue(DismantleCatalog.isHardRefused("geore:budding_diamond"));
      assertTrue(DismantleCatalog.isHardRefused("minecraft:budding_amethyst"));
      assertFalse(DismantleCatalog.allows("geore:budding_iron"));
      assertFalse(DismantleCatalog.allows("minecraft:budding_amethyst"));
      assertTrue(
          BreakPolicy.denial("geore:budding_iron", true, true, true, true, true, false)
              .startsWith("[BLOCK_PROTECTED]"));
    } finally {
      DismantleCatalog.reload(null);
    }
  }

  @Test
  void guiContextExtractsFluidsAndEnergyFromNbt() {
    String snbt =
        "{Tank:{id:\"minecraft:lava\",amount:4000},EnergyStored:125000,MaxEnergy:500000}";
    JsonObject parsed = GuiContext.extractNbtFluidsAndEnergy(snbt);
    assertTrue(parsed.has("fluids"));
    var f0 = parsed.getAsJsonArray("fluids").get(0).getAsJsonObject();
    assertEquals("minecraft:lava", f0.get("fluid").getAsString());
    assertEquals(4000L, f0.get("amount_mb").getAsLong());
    assertTrue(parsed.has("energy"));
    var en = parsed.getAsJsonObject("energy");
    assertEquals(125000L, en.get("stored_fe").getAsLong());
    assertEquals(500000L, en.get("max_fe").getAsLong());
  }

  @Test
  void staleAeFetchRecoveryUnlocksOnlyWithConfirmedBagOrZeroWrite() {
    // Player holds expected increment -> unlocks without replay.
    var bagConfirmed =
        TransferAttribution.evaluateStaleAeFetchRecovery(
            "AE", false, true, true, true, true, 8, 10, 18, 18, 500, 520, true);
    assertTrue(bagConfirmed.canUnlock());
    assertEquals("settled_dynamic_unattributed", bagConfirmed.targetPhase());

    // Zero-write confirmed -> neither side moved.
    var zeroWrite =
        TransferAttribution.evaluateStaleAeFetchRecovery(
            "AE", false, true, true, true, true, 8, 10, 10, 10, 500, 500, true);
    assertTrue(zeroWrite.canUnlock());
    assertEquals("auto_reconciled", zeroWrite.targetPhase());

    // Ambiguous state stays hard-locked.
    var ambiguous =
        TransferAttribution.evaluateStaleAeFetchRecovery(
            "AE", false, true, true, true, true, 8, 10, 10, 10, 500, 492, true);
    assertFalse(ambiguous.canUnlock());

    // Deposit must never use stale ae_fetch unlock.
    var depositRefused =
        TransferAttribution.evaluateStaleAeFetchRecovery(
            "AE", true, true, true, true, true, 8, 10, 18, 18, 500, 520, true);
    assertFalse(depositRefused.canUnlock());
  }

  @Test
  void faceHitMathEdgeSubSlotsAllSixFaces() {
    Map<String, List<String>> validEdges =
        Map.of(
            "north", List.of("west", "east", "up", "down"),
            "south", List.of("west", "east", "up", "down"),
            "east", List.of("north", "south", "up", "down"),
            "west", List.of("north", "south", "up", "down"),
            "up", List.of("north", "south", "west", "east"),
            "down", List.of("north", "south", "west", "east"));
    for (var entry : validEdges.entrySet()) {
      String face = entry.getKey();
      for (String edge : entry.getValue()) {
        var uv = FaceHitMath.resolveUVForFace(face, null, null, "edge_" + edge);
        var pt = FaceHitMath.toLocal(face, uv.u(), uv.v(), 0, 0, 0, 1, 1, 1);
        switch (edge) {
          case "west" -> assertTrue(pt.dx() < 0.15, face + " edge_west dx=" + pt.dx());
          case "east" -> assertTrue(pt.dx() > 0.85, face + " edge_east dx=" + pt.dx());
          case "down" -> assertTrue(pt.dy() < 0.15, face + " edge_down dy=" + pt.dy());
          case "up" -> assertTrue(pt.dy() > 0.85, face + " edge_up dy=" + pt.dy());
          case "north" -> assertTrue(pt.dz() < 0.15, face + " edge_north dz=" + pt.dz());
          case "south" -> assertTrue(pt.dz() > 0.85, face + " edge_south dz=" + pt.dz());
        }
      }
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> FaceHitMath.resolveUVForFace("north", null, null, "edge_north"));
    assertThrows(
        IllegalArgumentException.class,
        () -> FaceHitMath.resolveUVForFace("up", null, null, "edge_up"));
  }

  @Test
  void recipePlannerDirectFastPathAndCyclePruningWithinBudget() {
    List<RecipePlanner.Recipe> recipes = new ArrayList<>();
    recipes.add(
        new RecipePlanner.Recipe(
            "minecraft:crafting_table",
            "minecraft:crafting_table",
            1,
            List.of(
                Set.of("minecraft:oak_planks"),
                Set.of("minecraft:oak_planks"),
                Set.of("minecraft:oak_planks"),
                Set.of("minecraft:oak_planks")),
            false));
    for (int i = 0; i < 500; i++) {
      recipes.add(
          new RecipePlanner.Recipe(
              "allthecompressed:decompress/oak_planks_" + i,
              "minecraft:oak_planks",
              9,
              List.of(Set.of("allthecompressed:oak_planks_" + i)),
              false));
      recipes.add(
          new RecipePlanner.Recipe(
              "utilitarian:item_" + i + "_to_block",
              "minecraft:crafting_table",
              1,
              List.of(Set.of("utilitarian:dummy_" + i)),
              false));
    }
    var planner = new RecipePlanner(recipes);
    long startMs = System.currentTimeMillis();
    var res =
        planner.planDetailed(
            "minecraft:crafting_table",
            1,
            Map.of("minecraft:oak_planks", 4),
            false,
            RecipePlanner.Objective.FEWEST_BATCHES,
            RecipePlanner.Limits.defaults());
    long elapsed = System.currentTimeMillis() - startMs;
    assertEquals(RecipePlanner.Status.OPTIMAL, res.status());
    assertTrue(res.plan().isPresent());
    assertEquals(List.of("minecraft:crafting_table"), res.plan().get().batches());
    assertTrue(elapsed < 500L, "Direct fast path took too long: " + elapsed + "ms");
  }

  @Test
  void skillCatalogBoundedFloorAcceptsDecimals() {
    JsonObject a = new JsonObject();
    a.addProperty("x", 4866.5);
    a.addProperty("z", -10.2);
    assertEquals(4866, SkillCatalog.boundedFloor(a, "x", 0, -30_000_000, 30_000_000));
    assertEquals(-11, SkillCatalog.boundedFloor(a, "z", 0, -30_000_000, 30_000_000));
    JsonObject bad = new JsonObject();
    bad.addProperty("x", "not_a_number");
    assertThrows(
        IllegalArgumentException.class,
        () -> SkillCatalog.boundedFloor(bad, "x", 0, -100, 100));
  }

  @Test
  void neoNavSanitizeGroundFlightPreventsDoubleTapSkyrocket() {
    var midAir =
        NeoNavController.sanitizeGroundFlightInput(false, true, true, false, true, true, false, 20);
    assertFalse(midAir.jump());
    assertTrue(midAir.descend());
    assertFalse(midAir.clearFlyingFlag());

    var landed =
        NeoNavController.sanitizeGroundFlightInput(false, true, true, true, true, false, false, 20);
    assertFalse(landed.jump());
    assertTrue(landed.clearFlyingFlag());

    var rapidTap =
        NeoNavController.sanitizeGroundFlightInput(false, false, true, true, true, false, false, 3);
    assertFalse(rapidTap.jump());

    var spacedJump =
        NeoNavController.sanitizeGroundFlightInput(false, false, true, true, true, false, false, 10);
    assertTrue(spacedJump.jump());

    var intentionalFly =
        NeoNavController.sanitizeGroundFlightInput(true, true, true, false, false, true, false, 0);
    assertTrue(intentionalFly.jump());
  }

  @Test
  void modsTomlTargetsNeoForge262() throws Exception {
    String toml;
    try (InputStream in =
        Rc5Atm10TtsFixesTest.class.getResourceAsStream("/META-INF/neoforge.mods.toml")) {
      assertNotNull(in);
      toml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    assertTrue(toml.contains("versionRange=\"[26.2,)\""));
    assertTrue(toml.contains("versionRange=\"[26.2,26.3)\""));
  }
}
