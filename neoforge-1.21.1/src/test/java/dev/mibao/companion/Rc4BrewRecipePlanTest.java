package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/** W6 rc4 staged brewing table: normal healing/regeneration and both strong variants. */
class Rc4BrewRecipePlanTest {
  @Test
  void stationArgumentsReachPublicValidator() {
    var args = com.google.gson.JsonParser.parseString("""
        {"action":"start","items":[{"item":"minecraft:potion","potion":"strong_healing","target":16}],
         "destination":{"x":1,"y":2,"z":3},"stations":[{"kind":"brewing_stand","x":0,"y":1,"z":3}]}
        """).getAsJsonObject();
    assertEquals("", MaterialPrepArgs.validate(args));
    var stations = args.getAsJsonArray("stations");
    stations.add(stations.get(0).deepCopy());
    assertFalse(MaterialPrepArgs.validate(args).isEmpty());
    stations.remove(1);
    args.getAsJsonArray("items").get(0).getAsJsonObject().remove("potion");
    assertFalse(MaterialPrepArgs.validate(args).isEmpty());
  }

  @Test
  void fireAndHealingKeepLegacyTwoStageOrder() {
    var fire = BrewRecipePlan.of("fire_resistance");
    assertEquals("minecraft:fire_resistance", fire.result());
    assertEquals(2, fire.stages().size());
    assertEquals("minecraft:magma_cream", fire.stages().get(1).ingredient());

    var healing = BrewRecipePlan.of("healing");
    assertEquals(2, healing.stages().size());
    assertEquals("minecraft:glistering_melon_slice", healing.stages().get(1).ingredient());
  }

  @Test
  void strongHealingIsThreeStagesWithExactPotionBoundaries() {
    var plan = BrewRecipePlan.of("strong_healing");
    assertEquals("minecraft:strong_healing", plan.result());
    assertEquals(3, plan.stages().size());
    assertEquals("minecraft:water", plan.stages().get(0).before());
    assertEquals("minecraft:awkward", plan.stages().get(0).after());
    assertEquals("minecraft:awkward", plan.stages().get(1).before());
    assertEquals("minecraft:healing", plan.stages().get(1).after());
    assertEquals("minecraft:healing", plan.stages().get(2).before());
    assertEquals("minecraft:strong_healing", plan.stages().get(2).after());
    assertEquals(
        "minecraft:glistering_melon_slice", plan.stages().get(1).ingredient());
    assertEquals(
        "minecraft:glowstone_dust", plan.stages().get(2).ingredient());
  }

  @Test
  void onlyProduceRemainderWithExactTailBatch() {
    var forecast = BrewRecipePlan.estimate("strong_healing", 16);
    assertEquals(6, forecast.get("batches").getAsInt());
    assertEquals(1, forecast.get("tail").getAsInt());
    assertEquals(18, forecast.get("fuel_steps").getAsInt());
    assertEquals(6, forecast.getAsJsonObject("ingredients").get("minecraft:glowstone_dust").getAsInt());
    assertEquals(6, forecast.getAsJsonObject("ingredients").get("minecraft:glistering_melon_slice").getAsInt());
    for (int available : new int[]{0,3,6,18}) {
      int received = 0, batches = 0;
      for (int n; (n = BrewRecipePlan.nextBatch(16, received, available)) > 0;) {
        assertTrue(n <= 3);
        received += n;
        batches++;
      }
      assertEquals(Math.max(0, 16 - available), received);
      assertEquals((received + 2) / 3, batches);
    }
  }

  @Test
  void strongRegenerationUsesGhastTearThenGlowstoneAndNeverNormalAsResult() {
    var plan = BrewRecipePlan.of("strong_regeneration");
    assertEquals("minecraft:strong_regeneration", plan.result());
    assertEquals(3, plan.stages().size());
    assertEquals("minecraft:ghast_tear", plan.stages().get(1).ingredient());
    assertEquals("minecraft:regeneration", plan.stages().get(1).after());
    assertEquals("minecraft:glowstone_dust", plan.stages().get(2).ingredient());
    assertEquals("minecraft:regeneration", plan.stages().get(2).before());
    assertEquals("minecraft:strong_regeneration", plan.stages().get(2).after());
    for (int i = 1; i < plan.stages().size(); i++) {
      assertEquals(plan.stages().get(i - 1).after(), plan.stages().get(i).before());
      assertNotEquals("minecraft:water", plan.stages().get(i).after());
    }
  }

  @Test
  void unsupportedRecipesFailBeforeAnyClick() {
    for (String bad : new String[] {"", "strength", "splash_healing", "strong_poison", null}) {
      assertThrows(IllegalArgumentException.class, () -> BrewRecipePlan.of(bad), String.valueOf(bad));
    }
  }
}
