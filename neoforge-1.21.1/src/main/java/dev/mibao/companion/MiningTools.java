package dev.mibao.companion;

import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.block.state.BlockState;

final class MiningTools {
  private static int enchantLevel(ItemStack stack, ResourceKey<Enchantment> key) {
    return NeoItemCompat.registryAccess()
        .lookup(Registries.ENCHANTMENT)
        .flatMap(reg -> reg.get(key))
        .map(holder -> EnchantmentHelper.getItemEnchantmentLevel(holder, stack))
        .orElse(0);
  }

  static boolean matchesPolicy(ItemStack stack, String policy) {
    return switch (policy) {
      case "silk" -> enchantLevel(stack, Enchantments.SILK_TOUCH) > 0;
      case "fortune" -> enchantLevel(stack, Enchantments.FORTUNE) > 0;
      case "auto" -> enchantLevel(stack, Enchantments.SILK_TOUCH) == 0;
      default -> true;
    };
  }

  static int choose(BlockState state, String policy, int reserve) {
    var inventory = Minecraft.getInstance().player.getInventory();
    int selected = -1;
    float speed = -1;
    for (int i = 0; i < 36; i++) {
      var stack = inventory.getItem(i);
      if (stack.isEmpty()
          || !matchesPolicy(stack, policy)
          || stack.isDamageableItem() && stack.getMaxDamage() - stack.getDamageValue() <= reserve
          || state.requiresCorrectToolForDrops() && !stack.isCorrectToolForDrops(state)) continue;
      if (stack.getDestroySpeed(state) > speed) {
        speed = stack.getDestroySpeed(state);
        selected = i;
      }
    }
    return selected;
  }

  static String craft(BlockState state, int reserve) {
    for (var tool :
        new net.minecraft.world.item.Item[] {
          Items.STONE_PICKAXE, Items.WOODEN_PICKAXE, Items.IRON_PICKAXE, Items.DIAMOND_PICKAXE
        }) {
      var stack = tool.getDefaultInstance();
      if (stack.isDamageableItem() && stack.getMaxDamage() <= reserve) continue;
      if (!state.requiresCorrectToolForDrops() || stack.isCorrectToolForDrops(state))
        return net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(tool).toString();
    }
    return "";
  }

  private MiningTools() {}
}
