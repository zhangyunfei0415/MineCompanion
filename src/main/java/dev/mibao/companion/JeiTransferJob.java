package dev.mibao.companion;

import com.google.gson.*;
import java.util.Map;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingRecipe;

/** Native JEI handler once, then a fresh observation; never claims encoding from a preview. */
final class JeiTransferJob extends Actions.Job {
  private final String token;
  private final boolean execute, max;
  private JsonObject result;
  private AbstractContainerMenu menu;
  private Object screen;
  private int gridSize;
  private long revision;
  private Map<String, Integer> before;
  private Map<Integer, String> beforeContainerFp = Map.of();
  private Map<Integer, Integer> beforeContainerCount = Map.of();
  private boolean beganEmpty;
  private CraftingRecipe expectedRecipe;
  private boolean ordinaryRecipe;

  JeiTransferJob(String token, boolean execute, boolean max, Consumer<String> done) {
    super(done);
    this.token = token;
    this.execute = execute;
    this.max = max;
  }

  @Override
  void tick() {
    var mc = Minecraft.getInstance();
    if (result == null) {
      menu = mc.player.containerMenu;
      screen = mc.screen;
      var provider = RecipeBridge.require();
      if (execute) {
        if (menu.getClass() == CraftingMenu.class || menu.getClass() == InventoryMenu.class) {
          gridSize = menu.getClass() == CraftingMenu.class ? 9 : 4;
          var rawDetail = provider.details(token).get("client_recipe");
          var detail = rawDetail != null && rawDetail.isJsonObject() ? rawDetail.getAsJsonObject() : null;
          if (detail != null && detail.has("recipe_id") && detail.get("recipe_id").isJsonPrimitive()) {
            String id = detail.get("recipe_id").getAsString();
            var rl = ResourceLocation.tryParse(id);
            var recipe = rl == null ? null : mc.level.getRecipeManager().byKey(rl).orElse(null);
            if (recipe instanceof CraftingRecipe crafting) {
              expectedRecipe = crafting;
              ordinaryRecipe = RecipeKnowledge.ordinary(crafting);
            }
          }
          beganEmpty = MenuContext.synchronizedNow() && menu.getCarried().isEmpty()
              && menu.getSlot(0).getItem().isEmpty() && filledCells() == 0;
        } else {
          beforeContainerFp = new java.util.LinkedHashMap<>();
          beforeContainerCount = new java.util.LinkedHashMap<>();
          for (int i = 0; i < menu.slots.size(); i++) {
            var sl = menu.getSlot(i);
            if (!PlayerSlots.isPlayer(sl, mc.player.getInventory()) && !sl.getItem().isEmpty()) {
              beforeContainerFp.put(i, WorldSense.fingerprint(sl.getItem()));
              beforeContainerCount.put(i, sl.getItem().getCount());
            }
          }
        }
        before = CraftBatchJob.inventory();
      }
      result = provider.transfer(token, execute, max);
      if (!result.has("dispatched") || !result.get("dispatched").isJsonPrimitive() || !result.get("dispatched").getAsBoolean()) {
        finish(result.toString());
        return;
      }
    }
    if (mc.player.containerMenu != menu || mc.screen != screen || !menu.getCarried().isEmpty()) {
      result.addProperty("verification", "menu_or_cursor_changed");
      result.addProperty("next", "鼠标或界面改变，保留现场，不重复转移");
      finish(result.toString());
      return;
    }
    if (++ticks < 12) return;
    if (execute) {
      if (ticks == 12) {
        revision = MenuContext.revision();
        MenuRefresh.request();
        return;
      }
      if ((MenuContext.revision() <= revision || !MenuContext.synchronizedNow()) && ticks < 132) {
        return;
      }
      boolean synced = MenuContext.revision() > revision && MenuContext.synchronizedNow();
      result.addProperty("synchronized_after_transfer", synced);
      if (gridSize > 0) {
        if (!synced) {
          result.addProperty("verification", "server_sync_timeout");
          result.addProperty("next", "服务器槽位结果未确认，不重复转移或摆料");
          finish(result.toString());
          return;
        }
        verifyCraftingGrid(mc);
      } else {
        verifyGenericContainerTransfer(mc, synced);
      }
    }
    try {
      result.add("after", GuiContext.observe());
    } catch (IllegalArgumentException e) {
      result.addProperty("after_unavailable", e.getMessage());
    }
    finish(result.toString());
  }

  private int filledCells() {
    int filled = 0;
    for (int i = 1; i <= gridSize; i++) if (menu.getSlot(i).hasItem()) filled++;
    return filled;
  }

  private void verifyCraftingGrid(Minecraft mc) {
    var output = menu.getSlot(0).getItem();
    int filled = filledCells();
    result.addProperty("craft_grid_filled_slots", filled);
    result.addProperty("craft_output_count", output.getCount());
    result.addProperty("crafted_count", 0);
    if (output.isEmpty()) {
      result.addProperty("verification", "no_craft_output");
      boolean clean = gridSize == 9 && beganEmpty && filled == 0
          && ordinaryRecipe && before.equals(CraftBatchJob.inventory())
          && !result.has("dispatch_result_unknown") && !result.has("transfer_error");
      result.addProperty("ordinary_fallback_candidate", clean);
      result.addProperty("next", clean
          ? "已核对服务器空网格、空鼠标与原背包；若仍需制作，用已确认的普通配方对剩余数量执行 craft_item"
          : "产物为空；网格、背包或配方未证实可安全重新摆料，请核对现场");
      return;
    }
    int width = gridSize == 9 ? 3 : 2;
    var grid = CraftBatchJob.detachedGrid(width);
    for (int i = 1; i <= gridSize; i++) grid.setItem(i - 1, menu.getSlot(i).getItem().copy());
    var input = grid;
    boolean matches = filled > 0 && expectedRecipe != null && expectedRecipe.matches(input, mc.level)
        && ItemStack.matches(expectedRecipe.assemble(input, mc.level.registryAccess()), output);
    result.addProperty("verification", matches ? "craft_output_ready" : "craft_output_unverified");
    result.addProperty("business_success", matches);
    if (matches) result.addProperty("status", "verified");
    result.addProperty("next", matches
        ? "服务器已同步合成输出，产物仍在输出槽；用当前视图决定是否取出"
        : "网格或输出未与目标配方吻合，保留现场");
  }

  private void verifyGenericContainerTransfer(Minecraft mc, boolean synced) {
    var afterBag = CraftBatchJob.inventory();
    var bagDelta = new JsonObject();
    var keys = new java.util.TreeSet<String>(before.keySet());
    keys.addAll(afterBag.keySet());
    for (String k : keys) {
      int diff = afterBag.getOrDefault(k, 0) - before.getOrDefault(k, 0);
      if (diff != 0) bagDelta.addProperty(k, diff);
    }
    var slotChanges = new JsonArray();
    for (int i = 0; i < menu.slots.size(); i++) {
      var sl = menu.getSlot(i);
      if (PlayerSlots.isPlayer(sl, mc.player.getInventory())) continue;
      String afterFp = sl.getItem().isEmpty() ? "" : WorldSense.fingerprint(sl.getItem());
      int afterCount = sl.getItem().getCount();
      String prevFp = beforeContainerFp.getOrDefault(i, "");
      int prevCount = beforeContainerCount.getOrDefault(i, 0);
      if (!prevFp.equals(afterFp) || prevCount != afterCount) {
        var row = new JsonObject();
        row.addProperty("slot", i);
        if (!prevFp.isEmpty()) row.addProperty("before_item", prevFp);
        row.addProperty("before_count", prevCount);
        if (!afterFp.isEmpty()) row.addProperty("after_item", afterFp);
        row.addProperty("after_count", afterCount);
        slotChanges.add(row);
      }
    }
    result.add("bag_delta", bagDelta);
    result.add("container_slot_deltas", slotChanges);
    result.addProperty(
        "verification",
        !synced
            ? "modded_transfer_unconfirmed"
            : (!slotChanges.isEmpty() || bagDelta.size() > 0)
                ? "modded_transfer_observed"
                : "modded_transfer_no_change");
  }
}
