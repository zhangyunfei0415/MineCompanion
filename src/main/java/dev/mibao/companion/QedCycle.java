package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.registries.ForgeRegistries;

/**
 * Forge 1.20.1 legacy-QED boundary. The model-free generic machine engine (and its catalog data)
 * owns new machine runs; the NeoForge-only 1.21.1 legacy cycle is intentionally not executable
 * here. This stub keeps the shared planner's log-tag classification available and fails closed if
 * the legacy branch is explicitly enabled.
 */
final class QedCycle {
  QedCycle(BlockPos station, List<String> keys, JsonObject spec) {
    throw new IllegalStateException("[STATION_UNSUPPORTED] Forge 1.20.1 旧版 QED 执行器不可用，请使用通用机器引擎");
  }

  static boolean log(String id) {
    var key = ResourceLocation.tryParse(id);
    if (key == null) return false;
    var item = ForgeRegistries.ITEMS.getValue(key);
    return item != null && new ItemStack(item).is(ItemTags.LOGS);
  }

  static void checkRecipe() {
    throw new IllegalStateException("[STATION_UNSUPPORTED] Forge 1.20.1 旧版 QED 执行器不可用，请使用通用机器引擎");
  }

  boolean tick() {
    return false;
  }
}
