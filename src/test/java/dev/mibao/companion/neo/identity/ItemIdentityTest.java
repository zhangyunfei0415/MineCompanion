package dev.mibao.companion.neo.identity;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.stream.Stream;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.BundleContents;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.enchantment.Enchantments;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ItemIdentityTest {
  private static HolderLookup.Provider registries;

  @BeforeAll
  static void bootstrap() {
    SharedConstants.tryDetectVersion();
    Bootstrap.bootStrap();
    registries = VanillaRegistries.createLookup();
    try {
      Items.STONE.components();
    } catch (NullPointerException unbound) {
      boolean prevIde = SharedConstants.IS_RUNNING_IN_IDE;
      SharedConstants.IS_RUNNING_IN_IDE = false;
      try {
        net.minecraft.core.registries.BuiltInRegistries.DATA_COMPONENT_INITIALIZERS
            .build(registries)
            .forEach(net.minecraft.core.component.DataComponentInitializers.PendingComponents::apply);
      } finally {
        SharedConstants.IS_RUNNING_IN_IDE = prevIde;
      }
    }
  }

  @Test
  void verifiesIdAndIdentityIndependentlyOfCount() {
    ItemStack first = new ItemStack(Items.STONE, 3);
    ItemStack second = new ItemStack(Items.STONE, 12);
    assertEquals("minecraft:stone", ItemIdentity.itemId(first).toString());
    assertEquals(ItemIdentity.strict(first, registries).orElseThrow(),
        ItemIdentity.strict(second, registries).orElseThrow());
    assertNotEquals(ItemIdentity.strict(first, registries).orElseThrow(),
        ItemIdentity.strict(new ItemStack(Items.COBBLESTONE), registries).orElseThrow());
    assertFalse(StackSyncMatcher.syncStable(first, second, registries));
    assertTrue(StackSyncMatcher.syncStable(ItemStack.EMPTY, ItemStack.EMPTY, registries));
  }

  @Test
  void onlyInventoryIgnoresDurability() {
    ItemStack pristine = new ItemStack(Items.DIAMOND_PICKAXE);
    ItemStack worn = pristine.copy();
    worn.setDamageValue(100);
    assertNotEquals(strict(pristine), strict(worn));
    assertEquals(ItemIdentity.inventory(pristine, registries).orElseThrow(),
        ItemIdentity.inventory(worn, registries).orElseThrow());
    assertFalse(StackSyncMatcher.syncStable(pristine, worn, registries));
    worn.set(DataComponents.MAX_DAMAGE, 200);
    assertNotEquals(ItemIdentity.inventory(pristine, registries).orElseThrow(),
        ItemIdentity.inventory(worn, registries).orElseThrow());
  }

  @Test
  void exactIdentityKeepsNamesEnchantmentsAndComponentRemovals() {
    ItemStack pick = new ItemStack(Items.DIAMOND_PICKAXE);
    ItemStack enchanted = pick.copy();
    var efficiency = registries.lookupOrThrow(Registries.ENCHANTMENT)
        .getOrThrow(Enchantments.EFFICIENCY);
    enchanted.enchant(efficiency, 4);
    assertNotEquals(strict(pick), strict(enchanted));
    assertFalse(StackSyncMatcher.syncStable(pick, enchanted, registries));
    ItemStack renamed = enchanted.copy();
    renamed.set(DataComponents.CUSTOM_NAME, Component.literal("Work pick"));
    assertNotEquals(strict(enchanted), strict(renamed));
    ItemStack removedDefault = pick.copy();
    removedDefault.remove(DataComponents.DAMAGE);
    assertNotEquals(strict(pick), strict(removedDefault));
    assertEquals(ItemIdentity.inventory(pick, registries).orElseThrow(),
        ItemIdentity.inventory(removedDefault, registries).orElseThrow());
  }

  @Test
  void missingRegistryContextAndUnencodableComponentsAreUnverified() {
    ItemStack first = new ItemStack(Items.STONE);
    assertTrue(ItemIdentity.strict(first, null).isEmpty());
    assertTrue(ItemIdentity.inventory(first, null).isEmpty());
    assertFalse(StackSyncMatcher.syncStable(first, first, null));
    assertTrue(ItemIdentity.strict(ItemStack.EMPTY, registries).isEmpty());
    DataComponentType<Integer> transientType =
        DataComponentType.<Integer>builder().networkSynchronized(ByteBufCodecs.VAR_INT).build();
    first.set(transientType, 1);
    assertTrue(ItemIdentity.strict(first, registries).isEmpty());
    assertFalse(StackSyncMatcher.syncStable(first, first, registries));
    ItemStack bundle = new ItemStack(Items.BUNDLE);
    bundle.set(DataComponents.BUNDLE_CONTENTS, new BundleContents(List.of(net.minecraft.world.item.ItemStackTemplate.fromNonEmptyStack(first))));
    assertTrue(ItemIdentity.strict(bundle, registries).isEmpty());
    ItemStack enchanted = new ItemStack(Items.DIAMOND_PICKAXE);
    enchanted.enchant(registries.lookupOrThrow(Registries.ENCHANTMENT)
        .getOrThrow(Enchantments.EFFICIENCY), 1);
    assertTrue(ItemIdentity.strict(enchanted, HolderLookup.Provider.create(Stream.empty()))
        .isEmpty());
  }

  @Test
  void onlySyncIgnoresExplicitCustomDataCounters() {
    ItemStack lowCharge = battery(3, 25, 100);
    ItemStack highCharge = battery(3, 85, 100);
    assertNotEquals(strict(lowCharge), strict(highCharge));
    assertNotEquals(ItemIdentity.inventory(lowCharge, registries).orElseThrow(),
        ItemIdentity.inventory(highCharge, registries).orElseThrow());
    assertTrue(StackSyncMatcher.syncStable(lowCharge, highCharge, registries));
    assertFalse(StackSyncMatcher.syncStable(lowCharge, battery(3, 25, 200), registries));
    assertFalse(StackSyncMatcher.syncStable(lowCharge, battery(4, 25, 100), registries));
  }

  @Test
  void canonicalIdentitySortsCompoundsAndKeepsListOrder() {
    CompoundTag original = new CompoundTag();
    original.putInt("a", 1);
    original.putInt("b", 2);
    original.putIntArray("list", new int[] {1, 2});
    CompoundTag reordered = new CompoundTag();
    reordered.putInt("b", 2);
    reordered.putIntArray("list", new int[] {1, 2});
    reordered.putInt("a", 1);
    assertEquals(strict(withCustomData(original)), strict(withCustomData(reordered)));
    reordered.putIntArray("list", new int[] {2, 1});
    assertNotEquals(strict(withCustomData(original)), strict(withCustomData(reordered)));
  }

  @Test
  void typedMekanismAllowlistPreservesTankContentsAndEnergyContainerShape() {
    CompoundTag first = mekanismPatch("minecraft:water", 10, new long[] {10L, 20L});
    CompoundTag second = mekanismPatch("minecraft:water", 30, new long[] {30L, 40L});
    assertNotEquals(first, second);
    assertEquals(VolatileComponentPolicy.normalize(first), VolatileComponentPolicy.normalize(second));
    assertNotEquals(VolatileComponentPolicy.normalize(first),
        VolatileComponentPolicy.normalize(mekanismPatch("minecraft:lava", 10, new long[] {10L, 20L})));
    assertNotEquals(VolatileComponentPolicy.normalize(first),
        VolatileComponentPolicy.normalize(mekanismPatch("minecraft:water", 10, new long[] {10L})));
    assertEquals(first, mekanismPatch("minecraft:water", 10, new long[] {10L, 20L}));
  }

  private static ItemStack battery(int count, int charge, int capacity) {
    CompoundTag fields = new CompoundTag();
    fields.putInt("EnergyStored", charge);
    fields.putInt("MaxEnergy", capacity);
    CompoundTag customData = new CompoundTag();
    customData.put("BlockEntityTag", fields);
    ItemStack stack = withCustomData(customData);
    stack.setCount(count);
    return stack;
  }

  private static ItemStack withCustomData(CompoundTag tag) {
    ItemStack stack = new ItemStack(Items.STONE);
    stack.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
    return stack;
  }

  private static ItemIdentity.Key strict(ItemStack stack) {
    return ItemIdentity.strict(stack, registries).orElseThrow();
  }

  private static CompoundTag mekanismPatch(String fluidId, int amount, long[] charges) {
    CompoundTag energy = new CompoundTag();
    energy.putLongArray("energy_containers", charges);
    CompoundTag fluid = new CompoundTag();
    fluid.putString("id", fluidId);
    fluid.putInt("amount", amount);
    ListTag tanks = new ListTag();
    tanks.addAll(List.of(fluid));
    CompoundTag fluids = new CompoundTag();
    fluids.put("fluid_tanks", tanks);
    CompoundTag patch = new CompoundTag();
    patch.put("mekanism:energy", energy);
    patch.put("mekanism:fluids", fluids);
    return patch;
  }
}
