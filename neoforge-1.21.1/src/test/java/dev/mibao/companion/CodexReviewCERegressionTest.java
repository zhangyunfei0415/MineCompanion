package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mibao.companion.neo.receiptmixins.CompatMixinPlugin;
import java.util.ArrayList;
import java.util.List;
import mezz.jei.api.gui.builder.ITooltipBuilder;
import mezz.jei.api.recipe.transfer.IRecipeTransferError;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class CodexReviewCERegressionTest {

  private static HolderLookup.Provider registries;

  @BeforeAll
  static void bootstrapRegistries() {
    SharedConstants.tryDetectVersion();
    Bootstrap.bootStrap();
    registries = VanillaRegistries.createLookup();
  }

  @Test
  void worldSenseAndStackSyncFailClosedWithoutRegistryAndDistinguishComponents() {
    ItemStack a = new ItemStack(Items.DIAMOND_SWORD);
    a.set(DataComponents.CUSTOM_NAME, Component.literal("SwordA"));
    ItemStack b = new ItemStack(Items.DIAMOND_SWORD);
    b.set(DataComponents.CUSTOM_NAME, Component.literal("SwordB"));

    String unverifiable = WorldSense.fingerprint(a, null);
    assertTrue(
        unverifiable.startsWith("unverifiable:"),
        "Tagged item without registry lookup must fail closed: " + unverifiable);

    assertFalse(StackSyncMatcher.syncStable(a, b, registries));
    assertTrue(StackSyncMatcher.syncStable(a, a.copy(), registries));

    ItemStack nbtA = new ItemStack(Items.PAPER);
    CompoundTag tagA = new CompoundTag();
    tagA.putString("quest_id", "q1");
    nbtA.set(DataComponents.CUSTOM_DATA, CustomData.of(tagA));

    ItemStack nbtB = new ItemStack(Items.PAPER);
    CompoundTag tagB = new CompoundTag();
    tagB.putString("quest_id", "q2");
    nbtB.set(DataComponents.CUSTOM_DATA, CustomData.of(tagB));

    assertFalse(StackSyncMatcher.syncStable(nbtA, nbtB, registries));
  }

  @Test
  void sophisticatedMenuReceiptHelpersHandleNullsAndVanillaMenusSafely() {
    assertFalse(ModMenuReceipts.isSophisticatedMenuClass(ChestMenu.class));
    assertFalse(ModMenuReceipts.isSophisticatedMenuClass(null));
    CompatMixinPlugin.sophisticatedApplied();
    ModMenuReceipts.received(null, null);
  }

  @Test
  void giveOutcomeDistinguishesInventoryGroundDropAndVariantMismatch() {
    GiveOutcome.Expected expected =
        GiveOutcome.parse(
            "/give Steve minecraft:diamond_sword[minecraft:custom_name='\"Edge\"'] 1", "Steve");
    assertNotNull(expected);
    assertEquals("minecraft:diamond_sword", expected.itemId());
    assertEquals(1, expected.count());
    assertTrue(expected.hasComponents());

    JsonObject mismatchEvidence = new JsonObject();
    JsonArray inv = new JsonArray();
    JsonObject row = new JsonObject();
    row.addProperty("id", "minecraft:diamond_sword");
    row.addProperty("delta", 1);
    inv.add(row);
    mismatchEvidence.add("inventory", inv);

    assertTrue(
        GiveOutcome.receipt(expected, new JsonObject(), 5, 1, 0, true).startsWith("GIVE_OK"));
    assertTrue(
        GiveOutcome.receipt(expected, new JsonObject(), 0, 0, 1, true)
            .startsWith("GIVE_DROPPED_ON_GROUND"));
    assertTrue(
        GiveOutcome.receipt(expected, mismatchEvidence, 5, 0, 0, true)
            .startsWith("GIVE_VARIANT_MISMATCH"));
    assertTrue(
        GiveOutcome.receipt(expected, new JsonObject(), 5, 0, 0, false)
            .startsWith("GIVE_UNVERIFIED_VARIANT"));
  }

  @Test
  void jeiPluginExtractsModernTooltipBuilderErrorsWhenLegacyListIsEmpty() {
    IRecipeTransferError modernOnly =
        new IRecipeTransferError() {
          @Override
          public Type getType() {
            return Type.USER_FACING;
          }

          @Override
          @SuppressWarnings("removal")
          public List<Component> getTooltip() {
            return List.of();
          }

          @Override
          public void getTooltip(ITooltipBuilder tooltip) {
            tooltip.add(Component.literal("Missing 4x Iron Ingot"));
          }
        };

    List<String> lines = new ArrayList<>(JeiCompanionPlugin.extractTransferErrorTips(modernOnly));
    assertFalse(lines.isEmpty());
    assertTrue(lines.stream().anyMatch(s -> s.contains("Missing 4x Iron Ingot")));
  }
}
