package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** W7 rc4 recipe reload generation invalidates cached verified samples without touching world data. */
class Rc4RecipeGenerationTest {
  @AfterEach
  void reset() {
    RecipeBridge.unavailable();
  }

  @Test
  void recipeReloadIncrementsGenerationAndInvalidatesOptionalProvider() {
    RecipeBridge.unavailable();
    var invalidations = new AtomicInteger();
    RecipeBridge.available(
        new RecipeBridge.Provider() {
          public JsonObject status() {
            var o = new JsonObject();
            o.addProperty("ready", true);
            return o;
          }

          public JsonObject items(String q, int o, int l) {
            return new JsonObject();
          }

          public JsonObject lookup(String i, String r, String c, int o, int l) {
            return new JsonObject();
          }

          public JsonObject details(String t) {
            return new JsonObject();
          }

          public String show(String t) {
            return t;
          }

          public void invalidate() {
            invalidations.incrementAndGet();
          }
        });
    long before = RecipeBridge.generation();
    RecipeBridge.changed();
    assertEquals(before + 1, RecipeBridge.generation());
    assertEquals(1, invalidations.get());
    assertTrue(RecipeBridge.status().get("ready").getAsBoolean());
    RecipeBridge.changed();
    assertEquals(before + 2, RecipeBridge.generation());
    RecipeBridge.unavailable();
    assertTrue(RecipeBridge.generation() > before + 2);
    RecipeBridge.changed();
  }

  @Test
  void sampleCacheIsolatedByGenerationAndScope() {
    var cache = new RecipeDagPlanner.EffectiveRecipeCache();
    var sample =
        new RecipeDagPlanner.SampleResult(
            true, 4, 4, java.util.Map.of("minecraft:oak_log", 1), java.util.Map.of(), "fixture");
    cache.recordSample("world-a", 7L, "minecraft:planks", "minecraft:oak_planks", sample);
    var hit = cache.get("world-a", 7L, "minecraft:planks", "minecraft:oak_planks");
    assertTrue(hit.isPresent());
    assertEquals(4, hit.get().observedYield());
    assertTrue(cache.get("world-a", 8L, "minecraft:planks", "minecraft:oak_planks").isEmpty());
    assertTrue(cache.get("world-b", 7L, "minecraft:planks", "minecraft:oak_planks").isEmpty());
  }
}
