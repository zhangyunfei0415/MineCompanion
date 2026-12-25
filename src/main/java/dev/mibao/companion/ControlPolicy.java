package dev.mibao.companion;

import java.util.*;

/** Internal game controls only; no OS keyboard, chat typing or unbounded hold. */
public final class ControlPolicy {
  public static final Set<String> MOTION =
      Set.of("forward", "back", "left", "right", "jump", "sneak", "sprint");
  public static final Set<String> FOOD =
      Set.of(
          "minecraft:bread",
          "minecraft:apple",
          "minecraft:carrot",
          "minecraft:baked_potato",
          "minecraft:cooked_beef",
          "minecraft:cooked_porkchop",
          "minecraft:cooked_chicken",
          "minecraft:cooked_mutton",
          "minecraft:cooked_rabbit",
          "minecraft:cooked_cod",
          "minecraft:cooked_salmon",
          "minecraft:dried_kelp",
          "minecraft:cookie",
          "minecraft:melon_slice",
          "minecraft:beetroot");

  public static final Set<String> DANGEROUS_FOOD =
      Set.of(
          "minecraft:rotten_flesh",
          "minecraft:poisonous_potato",
          "minecraft:pufferfish",
          "minecraft:spider_eye",
          "minecraft:chicken",
          "minecraft:chorus_fruit",
          "minecraft:suspicious_stew",
          "minecraft:ominous_bottle");

  public static boolean isSafeFood(
      String itemId, boolean hasFoodProperties, int nutrition, boolean hasHarmfulEffect) {
    if (!hasFoodProperties || nutrition <= 0 || hasHarmfulEffect || itemId == null) return false;
    String norm = itemId.strip().toLowerCase(Locale.ROOT);
    return !norm.isEmpty() && !DANGEROUS_FOOD.contains(norm);
  }

  public static int duration(int ticks) {
    return InputPolicy.ticks(ticks);
  }

  public static boolean needsInputPermission(String tool) {
    return Set.of(
            "swim_out",
            "vehicle_control",
            "boat_to",
            "elytra_land",
            "unstick",
            "look_at",
            "use_hand",
            "use_crosshair",
            "fish",
            "illuminate_area",
            "press_control",
            "press_key",
            "gui_button",
            "gui_text",
            "gui_scroll",
            "gui_point")
        .contains(tool);
  }

  public static boolean approved(String name, String allowlist) {
    return name != null
        && !name.startsWith("key.logistics_companion.")
        && allowlist != null
        && Arrays.stream(allowlist.split("[,，\\s]+")).anyMatch(name::equals);
  }

  public static boolean ate(
      int beforeCount,
      int actualCount,
      int serverCount,
      int beforeFood,
      int actualFood,
      int serverFood,
      boolean freshInventory,
      boolean freshVitals) {
    return freshInventory
        && freshVitals
        && actualCount == beforeCount - 1
        && serverCount == actualCount
        && actualFood > beforeFood
        && actualFood == serverFood;
  }
}
