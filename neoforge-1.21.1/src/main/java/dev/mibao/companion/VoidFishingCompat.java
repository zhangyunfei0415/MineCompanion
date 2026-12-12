package dev.mibao.companion;

import java.lang.reflect.Method;
import java.util.Locale;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.projectile.FishingHook;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

/** Optional compatibility helpers for FTB Skies 2 void fishing rods and fishing minigames. */
final class VoidFishingCompat {
  private static final String VOID_HOOK_CLASS =
      "dev.ftb.mods.ftbskies2aerocompanion.loot.VoidFishingHook";
  private static volatile boolean hookMethodResolved;
  private static volatile Method isVoidFishingMethod;

  static boolean isVoidFishingRodId(String itemId) {
    if (itemId == null || itemId.isBlank()) return false;
    String low = itemId.trim().toLowerCase(Locale.ROOT);
    if (low.equals("ftbskies2aerocompanion:void_fishing_rod")) return true;
    if (low.startsWith("ftbskies2aerocompanion:") && low.endsWith("_void_fishing_rod")) return true;
    return low.endsWith(":void_fishing_rod");
  }

  static boolean isVoidFishingRod(ItemStack stack) {
    if (stack == null || stack.isEmpty()) return false;
    String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    return isVoidFishingRodId(id);
  }

  static boolean isUsableDurability(
      boolean creative, boolean damageable, boolean unbreakable, int maxDamage, int damageValue) {
    if (creative || !damageable || unbreakable || maxDamage <= 0) return true;
    return (maxDamage - damageValue) > 3;
  }

  static boolean isUsableFishingRod(ItemStack stack, boolean creative) {
    if (stack == null || stack.isEmpty() || !(stack.getItem() instanceof FishingRodItem)) {
      return false;
    }
    return isUsableDurability(
        creative,
        stack.isDamageableItem(),
        stack.has(DataComponents.UNBREAKABLE),
        stack.getMaxDamage(),
        stack.getDamageValue());
  }

  static boolean isHookLockedOnVoid(FishingHook hook) {
    if (hook == null) return false;
    Method m = resolveVoidHookMethod();
    if (m == null || !m.getDeclaringClass().isInstance(hook)) return false;
    try {
      return Boolean.TRUE.equals(m.invoke(hook));
    } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
      return false;
    }
  }

  static boolean columnClearToVoid(Level level, BlockPos pos) {
    if (level == null || pos == null || !level.hasChunkAt(pos)) return false;
    int x = pos.getX();
    int z = pos.getZ();
    int minY = level.getMinBuildHeight();
    var cursor = new BlockPos.MutableBlockPos();
    for (int y = pos.getY(); y >= minY; y--) {
      if (!level.getBlockState(cursor.set(x, y, z)).isAir()) {
        return false;
      }
    }
    return true;
  }

  static boolean isValidFishingMedium(FishingHook hook, boolean voidRod) {
    if (hook == null || hook.level() == null) return false;
    var level = hook.level();
    var pos = hook.blockPosition();
    if (level.getFluidState(pos).is(FluidTags.WATER)) return true;
    if (!voidRod) return false;
    return isHookLockedOnVoid(hook) || columnClearToVoid(level, pos);
  }

  static boolean isFishingMinigameScreen(Screen screen) {
    if (screen == null) return false;
    String cls = screen.getClass().getName().toLowerCase(Locale.ROOT);
    return cls.contains("fishingoverhaul");
  }

  static boolean isSameItemKey(String inventoryKey, String itemId) {
    if (inventoryKey == null || inventoryKey.isBlank() || itemId == null || itemId.isBlank()) {
      return false;
    }
    if (inventoryKey.equals(itemId)) return true;
    if (!inventoryKey.startsWith(itemId)) return false;
    char next = inventoryKey.charAt(itemId.length());
    return next == '{' || next == '[' || next == '|';
  }

  private static Method resolveVoidHookMethod() {
    if (hookMethodResolved) return isVoidFishingMethod;
    synchronized (VoidFishingCompat.class) {
      if (!hookMethodResolved) {
        try {
          Class<?> api = Class.forName(VOID_HOOK_CLASS);
          isVoidFishingMethod = api.getMethod("ftbskies2aero$isVoidFishing");
        } catch (ClassNotFoundException | NoSuchMethodException | LinkageError ignored) {
          isVoidFishingMethod = null;
        }
        hookMethodResolved = true;
      }
      return isVoidFishingMethod;
    }
  }

  private VoidFishingCompat() {}
}
