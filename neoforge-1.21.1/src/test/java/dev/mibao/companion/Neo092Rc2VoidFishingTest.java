package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class Neo092Rc2VoidFishingTest {

  @Test
  void voidFishingCompatRecognizesBaseAndAllTieredRodsAndDurabilityRules() {
    assertTrue(VoidFishingCompat.isVoidFishingRodId("ftbskies2aerocompanion:void_fishing_rod"));
    for (String tier :
        List.of(
            "inferium",
            "prudentium",
            "tertium",
            "imperium",
            "supremium",
            "awakened_supremium")) {
      assertTrue(
          VoidFishingCompat.isVoidFishingRodId("ftbskies2aerocompanion:" + tier + "_void_fishing_rod"),
          tier);
    }
    assertFalse(VoidFishingCompat.isVoidFishingRodId("minecraft:fishing_rod"));
    assertFalse(VoidFishingCompat.isVoidFishingRodId("minecraft:carrot_on_a_stick"));

    // Supremium/Awakened void rods have durability=1 + UNBREAKABLE, which previously failed > 3
    assertTrue(VoidFishingCompat.isUsableDurability(false, false, true, 1, 0));
    assertTrue(VoidFishingCompat.isUsableDurability(false, true, true, 1, 0));
    assertTrue(VoidFishingCompat.isUsableDurability(false, true, false, 64, 0));
    assertFalse(VoidFishingCompat.isUsableDurability(false, true, false, 64, 61));
    assertTrue(VoidFishingCompat.isUsableDurability(true, true, false, 64, 63));
  }

  @Test
  void useHandFishingConfirmationAllowsZeroCostVoidCastAndReel() {
    // Void cast spawns hook without immediate durability consumption
    assertTrue(UseHandJob.fishingUseConfirmed(true, false, -1, 42, false, false));
    assertTrue(UseHandJob.fishingUseConfirmed(true, false, -1, -1, true, false));
    // Reeling unbreakable void rod clears player.fishing hook without durability change
    assertTrue(UseHandJob.fishingUseConfirmed(true, true, 42, -1, false, false));
    // Vanilla rod losing durability also confirms
    assertTrue(UseHandJob.fishingUseConfirmed(true, true, 42, 42, false, true));
    // Neither hook transition nor projectile nor durability change -> unconfirmed
    assertFalse(UseHandJob.fishingUseConfirmed(true, false, -1, -1, false, false));
    assertFalse(UseHandJob.fishingUseConfirmed(false, false, -1, 42, true, true));
  }

  @Test
  void fieldProofCaughtDirectAcceptsVoidDirectAddWhileExcludingRodNbtShift() {
    Map<String, Integer> before =
        Map.of(
            "ftbskies2aerocompanion:void_fishing_rod{damage:0}", 1,
            "minecraft:cod", 2);
    Map<String, Integer> after =
        Map.of(
            "ftbskies2aerocompanion:void_fishing_rod{damage:1}", 1,
            "minecraft:cod", 3,
            "minecraft:salmon", 1);

    // Non-void mode keeps strict pickup intersection
    assertTrue(FieldProof.caughtDirect(before, after, Map.of(), false, "ftbskies2aerocompanion:void_fishing_rod").isEmpty());

    // Void mode credits direct inventory gains (1 cod, 1 salmon) and ignores the held rod durability key change
    Map<String, Integer> voidProven =
        FieldProof.caughtDirect(
            before, after, Map.of(), true, "ftbskies2aerocompanion:void_fishing_rod");
    assertEquals(1, voidProven.get("minecraft:cod"));
    assertEquals(1, voidProven.get("minecraft:salmon"));
    assertEquals(2, voidProven.size());
  }

  @Test
  void gatheringToolMenuIncludesFishAndUseHandAndCatalogFindsVoidRod() {
    JsonArray tools = ToolMenu.select(ToolSchemas.all(), "", "用虚空钓鱼竿钓鱼", "", Set.of(), false);
    assertTrue(hasTool(tools, "fish"));
    assertTrue(hasTool(tools, "use_hand"));

    JsonObject cat = CapabilityCatalog.describe("虚空鱼竿", Set.of());
    assertTrue(cat.get("total_matches").getAsInt() >= 2);
    assertTrue(hasCatalogTool(cat.getAsJsonArray("capabilities"), "fish"));
    assertTrue(hasCatalogTool(cat.getAsJsonArray("capabilities"), "use_hand"));
  }

  private static boolean hasTool(JsonArray tools, String name) {
    for (JsonElement el : tools) {
      if (el.isJsonObject()
          && el.getAsJsonObject().has("function")
          && name.equals(el.getAsJsonObject().getAsJsonObject("function").get("name").getAsString())) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasCatalogTool(JsonArray arr, String name) {
    for (JsonElement el : arr) {
      if (el.isJsonObject() && name.equals(el.getAsJsonObject().get("tool").getAsString())) {
        return true;
      }
    }
    return false;
  }
}
