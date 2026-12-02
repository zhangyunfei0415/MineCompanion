package dev.mibao.companion;

import dev.mibao.companion.neo.identity.ItemIdentity;
import java.util.Optional;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.StringUtil;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.alchemy.Potion;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.block.entity.BlockEntity;

/** Shared 1.21.1 DataComponents, reach, potion, enchantment, and ResourceLocation compatibility helpers. */
public final class NeoItemCompat {
  private NeoItemCompat() {}

  public static boolean hasTag(ItemStack stack) {
    return stack != null && !stack.isEmpty() && !stack.getComponentsPatch().isEmpty();
  }

  public static Optional<RegistryAccess> liveRegistryAccess() {
    var mc = Minecraft.getInstance();
    if (mc != null && mc.level != null) {
      return Optional.of(mc.level.registryAccess());
    }
    return Optional.empty();
  }

  public static Optional<CompoundTag> encodePatchStrict(ItemStack stack) {
    return encodePatchStrict(stack, liveRegistryAccess().orElse(null));
  }

  public static Optional<CompoundTag> encodePatchStrict(
      ItemStack stack, net.minecraft.core.HolderLookup.Provider registries) {
    if (stack == null || stack.isEmpty()) return Optional.of(new CompoundTag());
    if (!hasTag(stack)) return Optional.of(new CompoundTag());
    return ItemIdentity.encodedPatch(stack, registries, false);
  }

  public static CompoundTag tagOf(ItemStack stack) {
    if (!hasTag(stack)) return null;
    return encodePatchStrict(stack).orElse(null);
  }

  public static String tagString(ItemStack stack, int maxLen) {
    CompoundTag tag = tagOf(stack);
    return tag == null ? "" : Rules.clean(tag.toString(), maxLen);
  }

  public static void applyTagOrPatch(ItemStack stack, CompoundTag tag) {
    if (stack == null || stack.isEmpty() || tag == null) return;
    RegistryAccess registries = registryAccess();
    var ops = registries.createSerializationContext(NbtOps.INSTANCE);
    Optional<DataComponentPatch> parsed = DataComponentPatch.CODEC.parse(ops, tag).result();
    if (parsed.isPresent() && !parsed.get().isEmpty()) {
      stack.applyComponents(parsed.get());
      return;
    }
    stack.set(DataComponents.CUSTOM_DATA, CustomData.of(tag.copy()));
  }

  public static Optional<ItemIdentity.Key> strictIdentity(ItemStack stack) {
    return ItemIdentity.strict(stack, registryAccess());
  }

  public static boolean isSameItemSameTags(ItemStack a, ItemStack b) {
    if (a == null || b == null) return a == b;
    return ItemStack.isSameItemSameComponents(a, b);
  }

  public static boolean hasCustomHoverName(ItemStack stack) {
    return stack != null && !stack.isEmpty() && stack.has(DataComponents.CUSTOM_NAME);
  }

  public static boolean isEdible(ItemStack stack) {
    return stack != null && !stack.isEmpty() && stack.has(DataComponents.FOOD);
  }

  public static boolean hasFireworks(ItemStack stack) {
    return stack != null && !stack.isEmpty() && stack.has(DataComponents.FIREWORKS);
  }

  public static PotionContents potionContents(ItemStack stack) {
    return stack == null || stack.isEmpty()
        ? PotionContents.EMPTY
        : stack.getOrDefault(DataComponents.POTION_CONTENTS, PotionContents.EMPTY);
  }

  public static boolean hasPotion(ItemStack stack, Holder<Potion> expected) {
    return expected != null && potionContents(stack).is(expected);
  }

  public static ItemEnchantments enchantments(ItemStack stack) {
    return stack == null || stack.isEmpty()
        ? ItemEnchantments.EMPTY
        : EnchantmentHelper.getEnchantmentsForCrafting(stack);
  }

  public static CompoundTag blockEntityTag(BlockEntity be) {
    if (be == null) return new CompoundTag();
    return be.saveWithoutMetadata(registryAccess());
  }

  public static double blockReach() {
    var mc = Minecraft.getInstance();
    return mc != null && mc.player != null ? mc.player.blockInteractionRange() : 4.5;
  }

  public static double entityReach() {
    var mc = Minecraft.getInstance();
    return mc != null && mc.player != null ? mc.player.entityInteractionRange() : 3.0;
  }

  public static ResourceLocation rl(String namespace, String path) {
    return ResourceLocation.fromNamespaceAndPath(namespace, path);
  }

  public static ResourceLocation rl(String value) {
    return ResourceLocation.parse(value);
  }

  public static boolean isAllowedChatChar(char c) {
    return StringUtil.isAllowedChatCharacter(c);
  }

  public static RegistryAccess registryAccess() {
    var mc = Minecraft.getInstance();
    if (mc != null && mc.level != null) {
      return mc.level.registryAccess();
    }
    return RegistryAccess.EMPTY;
  }
}
