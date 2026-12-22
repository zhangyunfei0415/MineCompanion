package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;

/** Optional client block-entity observations. No server world/capability access. */
public final class MachineObservation {
  private record Receipt(long revision, String state) {}

  private record Sample(long tick, long revision, String state) {}

  private static final Map<BlockPos, Receipt> receipts = new LinkedHashMap<>();
  private static final Map<BlockPos, Sample> samples = new HashMap<>();
  /** Block-entity classes whose client observation threw; skipped after repeated failures. */
  private static final Map<String, Integer> failures = new HashMap<>();
  private static long revision;

  public static void reset() {
    receipts.clear();
    samples.clear();
    failures.clear();
    revision = 0;
  }

  public static void received(BlockPos pos) {
    var state = state(pos);
    if (state == null) return;
    if (receipts.size() >= 256) receipts.remove(receipts.keySet().iterator().next());
    receipts.put(pos.immutable(), new Receipt(++revision, state));
  }

  public static long revision(BlockPos pos) {
    var r = receipts.get(pos);
    return r == null ? 0 : r.revision;
  }

  public static String state(BlockPos pos) {
    var o = observe(pos);
    return o == null ? null : o.toString();
  }

  public static boolean isCustomPacketSyncedDrawer(BlockPos pos) {
    var mc = Minecraft.getInstance();
    if (mc.level == null || !mc.level.hasChunkAt(pos)) return false;
    var be = mc.level.getBlockEntity(pos);
    if (be == null) return false;
    String type = be.getClass().getName();
    return type.startsWith("com.jaquadro.minecraft.storagedrawers.block.tile.")
        || type.startsWith("com.buuz135.functionalstorage.");
  }

  public static boolean isCustomPacketSyncedWorkstation(BlockPos pos) {
    var mc = Minecraft.getInstance();
    if (mc.level == null || !mc.level.hasChunkAt(pos)) return false;
    var be = mc.level.getBlockEntity(pos);
    if (be == null) return false;
    String type = be.getClass().getName();
    if (type.equals("vectorwing.farmersdelight.common.block.entity.CuttingBoardBlockEntity")) {
      return true;
    }
    try {
      be.getClass().getMethod("getStoredItem");
      return true;
    } catch (NoSuchMethodException ignored) {
      return false;
    }
  }

  static final Set<String> PRIORITY_NBT_KEYS =
      Set.of(
          "progress",
          "mesh",
          "contents",
          "tank",
          "tanks",
          "fluid",
          "fluids",
          "fluidname",
          "amount",
          "fluidamount",
          "volume",
          "item",
          "items",
          "inventory",
          "stored",
          "energy",
          "burn",
          "heat",
          "solid",
          "liquid",
          "compost");

  static boolean isSignificantNbtKey(String key) {
    if (key == null || key.isBlank()) return false;
    return PRIORITY_NBT_KEYS.contains(key.strip().toLowerCase(Locale.ROOT));
  }

  static boolean isTransientNbtKey(String key) {
    if (key == null || key.isBlank()) return true;
    String lower = key.strip().toLowerCase(Locale.ROOT);
    return Set.of("x", "y", "z", "id", "forgecaps").contains(lower)
        || lower.contains("tick")
        || lower.contains("time")
        || lower.contains("anim")
        || lower.contains("uuid")
        || lower.contains("owner")
        || lower.contains("seed")
        || lower.contains("last")
        || lower.contains("cooldown")
        || lower.contains("bob")
        || lower.contains("render")
        || lower.equals("age");
  }

  public static boolean changed(BlockPos pos, String before, long since) {
    if (before == null) return false;
    var r = receipts.get(pos);
    // Standard vanilla ClientboundBlockEntityDataPacket path
    if (r != null && r.revision > since && !before.equals(r.state)) {
      var now = sampled(pos, r.revision);
      if (Objects.equals(r.state, now) && !before.equals(now)) return true;
    }
    // Custom packet-synced workstations/drawers/sieves/barrels/crucibles/tanks update client BE
    // fields directly (transient keys like tick/time/anim/render are already filtered in observe).
    String now = sampled(pos, r == null ? since : r.revision);
    return now != null && !before.equals(now);
  }

  /** {@link #state} cached per position, receipt revision and client game tick. */
  private static String sampled(BlockPos pos, long rev) {
    var mc = Minecraft.getInstance();
    long tick = mc.level == null ? -1 : mc.level.getGameTime();
    var cached = samples.get(pos);
    if (cached != null && cached.tick == tick && cached.revision == rev) return cached.state;
    var now = state(pos);
    if (samples.size() >= 64) samples.clear();
    samples.put(pos.immutable(), new Sample(tick, rev, now));
    return now;
  }

  public static JsonObject observe(BlockPos pos) {
    var mc = Minecraft.getInstance();
    if (mc.level == null || !mc.level.hasChunkAt(pos)) return null;
    var be = mc.level.getBlockEntity(pos);
    if (be == null) return null;
    String type = be.getClass().getName();
    if (failures.getOrDefault(type, 0) >= 3) return null;
    try {
      var out = new JsonObject();
      if (type.equals("vectorwing.farmersdelight.common.block.entity.CuttingBoardBlockEntity")) {
        var stack = ((ItemStack) be.getClass().getMethod("getStoredItem").invoke(be)).copy();
        var item = new JsonObject();
        item.addProperty(
            "item",
            net.minecraft.core.registries.BuiltInRegistries.ITEM
                .getKey(stack.getItem())
                .toString());
        item.addProperty("count", stack.getCount());
        item.addProperty("fingerprint", WorldSense.fingerprint(stack));
        out.add("board_item", item);
        out.addProperty("kind", "farmersdelight_cutting_board");
      } else if (type.equals(
          "vectorwing.farmersdelight.common.block.entity.CookingPotBlockEntity")) {
        out.addProperty("kind", "farmersdelight_cooking_pot");
        out.addProperty("heated", (Boolean) be.getClass().getMethod("isHeated").invoke(be));
        out.addProperty(
            "inventory_rule",
            "Open synchronized menu to inspect ingredients, serving containers and output");
      } else if (type.equals(
              "com.github.ysbbbbbb.kaleidoscopecookery.blockentity.kitchen.PotBlockEntity")
          || type.equals(
              "com.github.ysbbbbbb.kaleidoscopecookery.blockentity.kitchen.StockpotBlockEntity")) {
        // Serialize the already-synchronized client object only. Exclude animation seed and
        // ticking clocks: time passing alone must never prove that our action succeeded.
        var tag = NeoItemCompat.blockEntityTag(be);
        out.addProperty(
            "kind", type.endsWith(".PotBlockEntity") ? "kaleido_pot" : "kaleido_stockpot");
        for (String key :
            List.of(
                "Inputs",
                "Status",
                "StirFryCount",
                "Result",
                "SoupBaseId",
                "TakeoutCount",
                "LidItem")) if (tag.contains(key)) out.addProperty(key, tag.get(key).toString());
        out.addProperty(
            "inventory_rule",
            "Client-synchronized block entity; verify consumed input and actual product"
                + " separately");
      } else if (type.startsWith("appeng.")) {
        var parts = BlockOrientation.parts(pos);
        if (parts == null) return null;
        out.addProperty("kind", "ae2_client_part_host");
        out.add("parts", parts);
      } else if (type.startsWith("com.jaquadro.minecraft.storagedrawers.block.tile.")) {
        out.addProperty("kind", "storagedrawers_drawer");
        out.addProperty(
            "block_id",
            net.minecraft.core.registries.BuiltInRegistries.BLOCK
                .getKey(mc.level.getBlockState(pos).getBlock())
                .toString());
        var tag = NeoItemCompat.blockEntityTag(be);
        if (tag.contains("Drawers"))
          out.addProperty("Drawers", Rules.clean(tag.get("Drawers").toString(), 6000));
        if (tag.contains("Upgrades"))
          out.addProperty("Upgrades", Rules.clean(tag.get("Upgrades").toString(), 1500));
        out.addProperty("inventory_authoritative", false);
        out.addProperty("availability", "client_synced_drawer_nbt");
      } else if (type.startsWith("com.simibubi.create.")
          || type.startsWith("mekanism.common.tile.")
          || type.startsWith("com.buuz135.functionalstorage.")) {
        out.addProperty("kind", type);
        var tag = NeoItemCompat.blockEntityTag(be);
        // Only stable fields from the client object, never server capability access.
        for (String key :
            List.of(
                "Speed",
                "Source",
                "InputInventory",
                "OutputInventory",
                "Inventory",
                "Items",
                "storage",
                "Storage"))
          if (tag.contains(key)) out.addProperty(key, Rules.clean(tag.get(key).toString(), 6000));
        if (type.startsWith("com.simibubi.create."))
          try {
            out.addProperty(
                "rotation_speed_client",
                ((Number) be.getClass().getMethod("getSpeed").invoke(be)).doubleValue());
          } catch (NoSuchMethodException ignored) {
          }
        if (type.startsWith("mekanism.common.tile."))
          try {
            var energy = be.getClass().getMethod("getEnergyContainer").invoke(be);
            out.addProperty(
                "energy_client",
                energy.getClass().getMethod("getEnergy").invoke(energy).toString());
          } catch (NoSuchMethodException ignored) {
          }
        out.addProperty("inventory_authoritative", false);
        out.addProperty(
            "availability",
            "client fields only; absent fields unknown, synchronized GUI/inventory receipts needed"
                + " for quantities");
      } else {
        var tag = NeoItemCompat.blockEntityTag(be);
        out.addProperty("kind", "generic_client_block_entity");
        out.addProperty("class_name", type);
        out.addProperty(
            "block_id",
            net.minecraft.core.registries.BuiltInRegistries.BLOCK
                .getKey(mc.level.getBlockState(pos).getBlock())
                .toString());
        JsonArray keys = new JsonArray();
        JsonObject fields = new JsonObject();
        int totalChars = 0;
        List<String> priorityKeys = new ArrayList<>();
        List<String> otherKeys = new ArrayList<>();
        for (String key : tag.getAllKeys()) {
          if (isTransientNbtKey(key)) continue;
          if (isSignificantNbtKey(key)) priorityKeys.add(key);
          else otherKeys.add(key);
        }
        Collections.sort(priorityKeys);
        Collections.sort(otherKeys);
        List<String> orderedKeys = new ArrayList<>(priorityKeys.size() + otherKeys.size());
        orderedKeys.addAll(priorityKeys);
        orderedKeys.addAll(otherKeys);
        for (String key : orderedKeys) {
          if (keys.size() >= 24) break;
          String cleaned = Rules.clean(tag.get(key).toString(), 400);
          if (totalChars + cleaned.length() > 4500) break;
          keys.add(key);
          fields.addProperty(key, cleaned);
          totalChars += cleaned.length();
        }
        out.add("keys", keys);
        out.add("fields", fields);
        out.addProperty("inventory_authoritative", false);
        out.addProperty("availability", "generic_client_nbt_summary_only");
      }
      out.addProperty("source", "loaded_client_block_entity");
      return out;
    } catch (RuntimeException | ReflectiveOperationException | LinkageError e) {
      // Modded client block entities may throw on save/cast; report unknown, never fail the job.
      if (failures.size() >= 256) failures.clear();
      failures.merge(type, 1, Integer::sum);
      return null;
    }
  }

  public static String role(String menu, int slot) {
    if (menu.equals("vectorwing.farmersdelight.common.block.entity.container.CookingPotMenu"))
      return slot < 6
          ? "cooking_input"
          : slot == 6
              ? "meal_display"
              : slot == 7 ? "serving_container" : slot == 8 ? "cooking_output" : "unclassified";
    return "unclassified";
  }
}
