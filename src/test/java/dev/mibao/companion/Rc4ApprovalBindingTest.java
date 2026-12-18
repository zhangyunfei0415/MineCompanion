package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

/** W7 rc4 pending approvals are bound to exact arguments, scope/epoch and a short validity window. */
class Rc4ApprovalBindingTest {
  private static JsonObject args(String target) {
    return JsonParser.parseString(
            "{\"action\":\"start\",\"items\":[{\"item\":\"minecraft:torch\",\"target\":"
                + target
                + "}],\"destination\":{\"x\":10,\"y\":64,\"z\":-4},\"plan_hash\":\"abc123\"}")
        .getAsJsonObject();
  }

  @Test
  void sameCanonicalArgumentsPassWithinValidityWindow() {
    var binding =
        ApprovalBindingPolicy.bind("world|srv", "minecraft:overworld", 7L, "material_prep", args("4"), 1000L);
    assertEquals("minecraft:torch", binding.material());
    assertEquals("4", binding.count());
    assertEquals("abc123", binding.planVersion());
    assertEquals("", ApprovalBindingPolicy.check(
        binding, "world|srv", "minecraft:overworld", 7L, "material_prep", args("4"), 1000L));
    // An equivalent tree with reordered keys has the same canonical hash.
    var reordered =
        JsonParser.parseString(
                "{\"plan_hash\":\"abc123\",\"destination\":{\"z\":-4,\"y\":64,\"x\":10},\"items\":[{\"target\":4,\"item\":\"minecraft:torch\"}],\"action\":\"start\"}")
            .getAsJsonObject();
    assertEquals("", ApprovalBindingPolicy.check(
        binding, "world|srv", "minecraft:overworld", 7L, "material_prep", reordered, 60_000L));
  }

  @Test
  void changingMaterialCountOrPositionInvalidatesApproval() {
    var binding =
        ApprovalBindingPolicy.bind("world|srv", "minecraft:overworld", 7L, "material_prep", args("4"), 1000L);
    assertEquals("APPROVAL_ARGS_CHANGED", ApprovalBindingPolicy.check(
        binding, "world|srv", "minecraft:overworld", 7L, "material_prep", args("5"), 2000L));
    var moved = args("4");
    moved.getAsJsonObject("destination").addProperty("x", 11);
    assertEquals("APPROVAL_ARGS_CHANGED", ApprovalBindingPolicy.check(
        binding, "world|srv", "minecraft:overworld", 7L, "material_prep", moved, 2000L));
    var itemChanged = args("4");
    itemChanged.getAsJsonArray("items").get(0).getAsJsonObject().addProperty("item", "minecraft:redstone");
    assertEquals("APPROVAL_ARGS_CHANGED", ApprovalBindingPolicy.check(
        binding, "world|srv", "minecraft:overworld", 7L, "material_prep", itemChanged, 2000L));
  }

  @Test
  void expiryScopeDimensionEpochAndToolAreChecked() {
    var binding =
        ApprovalBindingPolicy.bind("world|srv", "minecraft:overworld", 7L, "material_prep", args("4"), 1000L);
    assertEquals("APPROVAL_EXPIRED", ApprovalBindingPolicy.check(
        binding, "world|srv", "minecraft:overworld", 7L, "material_prep", args("4"),
        1000L + ApprovalBindingPolicy.TTL_MS));
    assertEquals("APPROVAL_SCOPE_CHANGED", ApprovalBindingPolicy.check(
        binding, "world|other", "minecraft:overworld", 7L, "material_prep", args("4"), 2000L));
    assertEquals("APPROVAL_DIMENSION_CHANGED", ApprovalBindingPolicy.check(
        binding, "world|srv", "minecraft:the_nether", 7L, "material_prep", args("4"), 2000L));
    assertEquals("APPROVAL_EPOCH_CHANGED", ApprovalBindingPolicy.check(
        binding, "world|srv", "minecraft:overworld", 8L, "material_prep", args("4"), 2000L));
    assertEquals("APPROVAL_TOOL_CHANGED", ApprovalBindingPolicy.check(
        binding, "world|srv", "minecraft:overworld", 7L, "brew_batch", args("4"), 2000L));
    assertEquals("APPROVAL_BINDING_MISSING", ApprovalBindingPolicy.check(
        null, "world|srv", "minecraft:overworld", 7L, "material_prep", args("4"), 2000L));
  }
}
