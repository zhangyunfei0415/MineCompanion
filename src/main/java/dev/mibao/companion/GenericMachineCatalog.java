package dev.mibao.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * Pure declarative station data catalog. Keeps mod-specific profiles (such as Excessive Utilities
 * QED) isolated from the zero-hardcoded generic machine core. Zero MC runtime dependencies.
 */
final class GenericMachineCatalog {
  static final String QED_PROFILE_ID = "eu_qed_3x3";
  static final String QED_MAGNUM_TORCH_SKILL_ID = "eu_qed_magnum_torch";

  private GenericMachineCatalog() {}

  static GenericMachineSpec.MachineProfile qedProfile() {
    var root = new JsonObject();
    root.addProperty("schema_version", 1);
    root.addProperty("profile_id", QED_PROFILE_ID);
    root.addProperty("display_name", "EU QED 3x3 Infusion Station");

    var match = new JsonObject();
    var blocks = new JsonArray();
    blocks.add("excessive_utilities:qed");
    blocks.add("eu:qed");
    match.add("block_ids", blocks);
    var menus = new JsonArray();
    menus.add("excessive_utilities.QedMenu");
    menus.add("com.rwtema.extrautils2.gui.backend.DynamicContainerTile");
    match.add("menu_classes", menus);
    root.add("match", match);

    root.addProperty("grid_order", "column_major");
    var slots = new JsonArray();
    slots.add(slot("output", "output_primary", 124, 41, 9, 36, 64, false, true, 0, 0));
    int containerSlot = 0;
    for (int row = 0; row < 3; row++) {
      for (int col = 0; col < 3; col++) {
        int menuHint = 37 + col * 3 + row;
        slots.add(
            slot(
                "grid_" + row + "_" + col,
                "input_grid",
                30 + col * 18,
                23 + row * 18,
                containerSlot++,
                menuHint,
                64,
                true,
                true,
                row,
                col));
      }
    }
    root.add("slots", slots);

    var trigger = new JsonObject();
    trigger.addProperty("kind", "auto_on_fill");
    trigger.addProperty("delay_ticks", 0);
    root.add("trigger", trigger);

    root.addProperty("consumption_timing", "on_complete");

    var progress = new JsonObject();
    progress.addProperty("kind", "container_data");
    progress.addProperty("progress_data_index", 0);
    progress.addProperty("max_progress_data_index", 1);
    progress.addProperty("readiness_data_index", 2);
    progress.addProperty("min_readiness_value", 1);
    progress.addProperty("max_stall_ticks", 160);
    progress.addProperty("max_process_ticks", 600);
    progress.addProperty("expect_input_remaining_until_complete", true);
    root.add("progress", progress);

    root.addProperty("extraction_mode", "quick_move_with_pickup_fallback");
    return GenericMachineSpec.parseProfile(root);
  }

  static GenericMachineSpec.ProcessRecipe qedMagnumTorchRecipe(String regenPotion, String healPotion) {
    var root = new JsonObject();
    root.addProperty("recipe_id", "excessive_utilities:qed/magnum_torch");
    var pat = new JsonArray();
    pat.add("RCH");
    pat.add("CLC");
    pat.add("CLC");
    root.add("grid_pattern", pat);
    var km = new JsonObject();
    km.addProperty("R", regenPotion);
    km.addProperty("H", healPotion);
    km.addProperty("C", "excessive_utilities:chandelier");
    km.addProperty("L", "tag:minecraft:logs");
    root.add("key_matchers", km);
    var outs = new JsonArray();
    var out = new JsonObject();
    out.addProperty("item", "excessive_utilities:magnum_torch");
    out.addProperty("count", 1);
    out.addProperty("target_role", "output");
    out.addProperty("byproduct", false);
    outs.add(out);
    root.add("outputs", outs);
    root.addProperty("max_batches_per_visit", 8);
    root.addProperty("process_ticks_hint", 300);
    return GenericMachineSpec.parseRecipe(root);
  }

  private static JsonObject slot(
      String roleId,
      String kind,
      int x,
      int y,
      int containerSlot,
      int menuHint,
      int maxStack,
      boolean draggable,
      boolean required,
      int row,
      int col) {
    var o = new JsonObject();
    o.addProperty("role_id", roleId);
    o.addProperty("role_kind", kind);
    o.addProperty("x", x);
    o.addProperty("y", y);
    o.addProperty("container_slot", containerSlot);
    o.addProperty("menu_slot_hint", menuHint);
    o.addProperty("max_stack", maxStack);
    o.addProperty("draggable", draggable);
    o.addProperty("required", required);
    o.addProperty("row", row);
    o.addProperty("col", col);
    return o;
  }
}
