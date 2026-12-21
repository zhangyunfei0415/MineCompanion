package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import net.minecraft.nbt.ListTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.player.Inventory;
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
            .startsWith("GIVE_OBSERVED_NEARBY_DROP"));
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
          public void getTooltip(ITooltipBuilder tooltip) {
            tooltip.add(Component.literal("Missing 4x Iron Ingot"));
          }
        };

    List<String> lines = new ArrayList<>(JeiCompanionPlugin.extractTransferErrorTips(modernOnly));
    assertFalse(lines.isEmpty());
    assertTrue(lines.stream().anyMatch(s -> s.contains("Missing 4x Iron Ingot")));
  }

  // ---- C2: Mekanism substance identity vs volatile quantities -------------------------------

  private static CompoundTag mekanismTankPatch(
      String component, String listKey, String substanceId, int amount, long[] energy) {
    CompoundTag tank = new CompoundTag();
    tank.putString("id", substanceId);
    tank.putInt("amount", amount);
    ListTag tanks = new ListTag();
    tanks.add(tank);
    CompoundTag payload = new CompoundTag();
    payload.put(listKey, tanks);
    CompoundTag patch = new CompoundTag();
    patch.put(component, payload);
    if (energy != null) {
      CompoundTag e = new CompoundTag();
      e.putLongArray("energy_containers", energy);
      patch.put("mekanism:energy", e);
    }
    return patch;
  }

  @Test
  void stackSyncKeepsMekanismFluidIdentityButToleratesAmountAndEnergy() {
    CompoundTag water10 =
        mekanismTankPatch("mekanism:fluids", "fluid_tanks", "minecraft:water", 10, new long[] {5L});
    CompoundTag water900 =
        mekanismTankPatch("mekanism:fluids", "fluid_tanks", "minecraft:water", 900, new long[] {99L});
    CompoundTag lava10 =
        mekanismTankPatch("mekanism:fluids", "fluid_tanks", "minecraft:lava", 10, new long[] {5L});

    assertEquals(
        StackSyncMatcher.stripVolatileComponents(water10),
        StackSyncMatcher.stripVolatileComponents(water900));
    assertNotEquals(
        StackSyncMatcher.stripVolatileComponents(water10),
        StackSyncMatcher.stripVolatileComponents(lava10));
    // An empty tank (no fluid component at all) must differ from a tank holding any fluid.
    CompoundTag empty = new CompoundTag();
    empty.put("mekanism:energy", water10.get("mekanism:energy").copy());
    assertNotEquals(
        StackSyncMatcher.stripVolatileComponents(water10),
        StackSyncMatcher.stripVolatileComponents(empty));
    // The input patches must not be mutated by normalisation.
    assertEquals(
        10,
        water10.getCompound("mekanism:fluids").orElseThrow().getList("fluid_tanks").orElseThrow().getCompound(0).orElseThrow().getInt("amount").orElse(-1));
  }

  @Test
  void stackSyncKeepsMekanismChemicalIdentity() {
    for (String component :
        new String[] {
          "mekanism:chemicals",
          "mekanism:gases",
          "mekanism:infuse_types",
          "mekanism:pigments",
          "mekanism:slurries"
        }) {
      assertTrue(StackSyncMatcher.isSubstanceComponentKey(component));
      assertFalse(StackSyncMatcher.isVolatileComponentKey(component));
      CompoundTag oxygen =
          mekanismTankPatch(component, "chemical_tanks", "mekanism:oxygen", 100, null);
      CompoundTag oxygenLess =
          mekanismTankPatch(component, "chemical_tanks", "mekanism:oxygen", 7, null);
      CompoundTag hydrogen =
          mekanismTankPatch(component, "chemical_tanks", "mekanism:hydrogen", 100, null);
      assertEquals(
          StackSyncMatcher.stripVolatileComponents(oxygen),
          StackSyncMatcher.stripVolatileComponents(oxygenLess),
          component);
      assertNotEquals(
          StackSyncMatcher.stripVolatileComponents(oxygen),
          StackSyncMatcher.stripVolatileComponents(hydrogen),
          component);
    }
    assertTrue(StackSyncMatcher.isVolatileComponentKey("mekanism:energy"));
    assertTrue(StackSyncMatcher.isVolatileComponentKey("!ae2:stored_energy"));
  }

  private static ItemStack tank(String fluidName, int amount) {
    CompoundTag be = new CompoundTag();
    be.putString("FluidName", fluidName);
    be.putInt("Amount", amount);
    CompoundTag data = new CompoundTag();
    data.put("BlockEntityTag", be);
    ItemStack stack = new ItemStack(Items.STONE);
    stack.set(DataComponents.CUSTOM_DATA, CustomData.of(data));
    return stack;
  }

  @Test
  void stackSyncCustomDataFluidNameIsIdentityAmountIsVolatile() {
    assertTrue(StackSyncMatcher.syncStable(tank("minecraft:water", 100), tank("minecraft:water", 800), registries));
    assertFalse(StackSyncMatcher.syncStable(tank("minecraft:water", 100), tank("minecraft:lava", 100), registries));
  }

  @Test
  void appliedMatchesRequiresSameItemComponentsAndCount() {
    ItemStack sword = new ItemStack(Items.DIAMOND_SWORD, 1);
    assertTrue(StackSyncMatcher.appliedMatches(sword, sword.copy()));
    assertTrue(StackSyncMatcher.appliedMatches(null, ItemStack.EMPTY));
    assertTrue(StackSyncMatcher.appliedMatches(ItemStack.EMPTY, null));
    assertFalse(StackSyncMatcher.appliedMatches(ItemStack.EMPTY, sword));
    assertFalse(StackSyncMatcher.appliedMatches(sword, ItemStack.EMPTY));
    assertFalse(StackSyncMatcher.appliedMatches(new ItemStack(Items.STONE, 1), new ItemStack(Items.STONE, 2)));
    assertFalse(StackSyncMatcher.appliedMatches(new ItemStack(Items.STONE), new ItemStack(Items.DIRT)));
    ItemStack named = sword.copy();
    named.set(DataComponents.CUSTOM_NAME, Component.literal("X"));
    assertFalse(StackSyncMatcher.appliedMatches(sword, named));
  }

  @Test
  void tagFilterAndReplaceHelpersAreNullSafeWhenComponentsCannotBeEncoded() {
    // Short-circuits must never reach tagOf(...) for stacks without encodable components; the
    // live-registry path (tagOf == null for a tagged stack) needs a running client and is covered
    // by the null guard in Actions.tagContains.
    ItemStack tagged = tank("minecraft:water", 1);
    assertTrue(NeoItemCompat.hasTag(tagged));
    assertFalse(Actions.tagContains(ItemStack.EMPTY, "water"));
    assertFalse(Actions.tagContains(new ItemStack(Items.STONE), "water"));
    assertFalse(Actions.tagContains(tagged, null));
    assertTrue(Actions.match(tagged, "minecraft:stone"));
    assertFalse(NeoItemCompat.hasTag(ItemStack.EMPTY));
    assertEquals(null, NeoItemCompat.tagOf(new ItemStack(Items.STONE)));
    assertEquals(null, NeoItemCompat.tagOf(null));
  }

  // ---- D5: mining modes follow the configured engine -----------------------------------------

  @Test
  void miningModesAdvertiseBaritoneOnlyForBaritoneEngine() {
    assertEquals(List.of("surface", "vein", "baritone"), ToolSchemas.miningModes("baritone"));
    assertEquals(List.of("surface", "vein"), ToolSchemas.miningModes("neonav"));
    assertEquals(List.of("surface", "vein"), ToolSchemas.miningModes(null));

    JsonObject mining = null;
    for (var el : ToolSchemas.all()) {
      JsonObject o = el.getAsJsonObject();
      JsonObject fn = o.has("function") ? o.getAsJsonObject("function") : o;
      if ("mine_expedition".equals(fn.get("name").getAsString())) mining = fn;
    }
    assertNotNull(mining);
    var modeSchema = mining.getAsJsonObject("parameters").getAsJsonObject("properties").getAsJsonObject("mode");
    List<String> advertised = new ArrayList<>();
    modeSchema.getAsJsonArray("enum").forEach(e -> advertised.add(e.getAsString()));
    assertEquals(ToolSchemas.miningModes(), advertised);
    assertEquals(
        advertised.contains("baritone"),
        mining.get("description").getAsString().contains("mode=surface/vein/baritone"));
  }

  // ---- E2: JEI COSMETIC errors do not block ---------------------------------------------------

  private static IRecipeTransferError jeiError(IRecipeTransferError.Type type) {
    return new IRecipeTransferError() {
      @Override
      public Type getType() {
        return type;
      }

      @Override
      public void getTooltip(ITooltipBuilder tooltip) {}
    };
  }

  @Test
  void jeiCosmeticTransferErrorDoesNotBlockButOtherErrorsDo() {
    assertFalse(JeiCompanionPlugin.blocksTransfer(null));
    assertFalse(JeiCompanionPlugin.blocksTransfer(jeiError(IRecipeTransferError.Type.COSMETIC)));
    assertTrue(JeiCompanionPlugin.blocksTransfer(jeiError(IRecipeTransferError.Type.USER_FACING)));
    assertTrue(JeiCompanionPlugin.blocksTransfer(jeiError(IRecipeTransferError.Type.INTERNAL)));
  }

  // ---- C3: CompatMixinPlugin dual-target & ModMenuReceipts guards ---------------------------

  @Test
  void compatMixinPluginRequiresBothSophisticatedTargets() {
    CompatMixinPlugin.resetSophisticatedAppliedForTest();
    try {
      assertFalse(CompatMixinPlugin.sophisticatedStacksApplied());
      assertFalse(CompatMixinPlugin.sophisticatedSlotApplied());
      assertFalse(CompatMixinPlugin.sophisticatedApplied());

      CompatMixinPlugin.recordSophisticatedApply(
          "net.p3pp3rf1y.sophisticatedcore.network.SyncContainerStacksPayload");
      assertTrue(CompatMixinPlugin.sophisticatedStacksApplied());
      assertFalse(CompatMixinPlugin.sophisticatedSlotApplied());
      assertFalse(CompatMixinPlugin.sophisticatedApplied());

      CompatMixinPlugin.recordSophisticatedApply(
          "net.p3pp3rf1y.sophisticatedcore.network.SyncSlotStackPayload");
      assertTrue(CompatMixinPlugin.sophisticatedSlotApplied());
      assertTrue(CompatMixinPlugin.sophisticatedApplied());
    } finally {
      CompatMixinPlugin.resetSophisticatedAppliedForTest();
    }
  }

  @Test
  void modMenuReceiptsRejectsMenuSwitchAndIgnoredNoOpSlotPackets() {
    ChestMenu menuA = ChestMenu.threeRows(7, new Inventory(null, new net.minecraft.world.entity.EntityEquipment()));
    ChestMenu menuB = ChestMenu.threeRows(7, new Inventory(null, new net.minecraft.world.entity.EntityEquipment()));
    ItemStack apple = new ItemStack(Items.APPLE, 3);
    menuA.setItem(0, 10, apple);
    menuB.setItem(0, 10, apple.copy());

    List<ItemStack> visible = new ArrayList<>(menuA.slots.size());
    for (int i = 0; i < menuA.slots.size(); i++) {
      visible.add(menuA.getSlot(i).getItem().copy());
    }
    assertTrue(
        ModMenuReceipts.confirmContentUpdate(
            menuA, menuA, 7, 10, visible, ItemStack.EMPTY));
    // Switching to another menu instance with the same id/state/contents must fail.
    assertFalse(
        ModMenuReceipts.confirmContentUpdate(
            menuA, menuB, 7, 10, visible, ItemStack.EMPTY));
    // Carried cursor mismatch or visible slot mismatch must fail.
    assertFalse(
        ModMenuReceipts.confirmContentUpdate(
            menuA, menuA, 7, 10, visible, new ItemStack(Items.STICK)));
    List<ItemStack> wrongVisible = new ArrayList<>(visible);
    wrongVisible.set(1, new ItemStack(Items.STICK));
    assertFalse(
        ModMenuReceipts.confirmContentUpdate(
            menuA, menuA, 7, 10, wrongVisible, ItemStack.EMPTY));

    // Ignored no-op slot packet: same menu, same stateId, same stack ref & value => rejected.
    ItemStack preCopy = apple.copy();
    assertFalse(
        ModMenuReceipts.confirmSlotUpdate(
            menuA, 10, 0, apple, preCopy, menuA, 7, 10, 0, apple.copy()));
    // Menu switch => rejected even if stateId/value look valid.
    assertFalse(
        ModMenuReceipts.confirmSlotUpdate(
            menuA, 10, 0, apple, preCopy, menuB, 7, 11, 0, apple.copy()));
    // Actual slot replacement with identical value => accepted.
    menuA.setItem(0, 10, apple.copy());
    assertTrue(
        ModMenuReceipts.confirmSlotUpdate(
            menuA, 10, 0, apple, preCopy, menuA, 7, 10, 0, apple.copy()));
    // StateId increment => accepted.
    menuA.setItem(0, 11, apple.copy());
    assertTrue(
        ModMenuReceipts.confirmSlotUpdate(
            menuA, 10, 0, apple, preCopy, menuA, 7, 11, 0, apple.copy()));
  }

  // ---- C4: BrewJob heterogeneous output grouping ---------------------------------------------

  @Test
  void brewJobGroupsOutputsByExactComponentIdentityAndOmitsTopFingerprintWhenHeterogeneous() {
    ItemStack variantA = new ItemStack(Items.POTION, 1);
    variantA.set(DataComponents.CUSTOM_NAME, Component.literal("Brew A"));
    ItemStack variantB = new ItemStack(Items.POTION, 1);
    variantB.set(DataComponents.CUSTOM_NAME, Component.literal("Brew B"));

    // Homogeneous across multiple slots + incremental merge in existing slot: single fingerprint.
    ItemStack[] beforeHomo = new ItemStack[] {variantA.copy(), ItemStack.EMPTY, ItemStack.EMPTY};
    ItemStack[] afterHomo =
        new ItemStack[] {variantA.copyWithCount(2), variantA.copyWithCount(1), ItemStack.EMPTY};
    BrewJob.OutputSummary homo = BrewJob.summarizeAddedOutputs(beforeHomo, afterHomo, 0, registries);
    JsonObject homoJson = new JsonObject();
    homo.applyTo(homoJson);
    assertEquals(1, homoJson.getAsJsonArray("output_groups").size());
    assertEquals(2, homoJson.getAsJsonArray("output_groups").get(0).getAsJsonObject().get("count").getAsInt());
    assertTrue(homoJson.has("item_fingerprint"));
    assertFalse(homoJson.has("heterogeneous_outputs"));

    // Heterogeneous component variants: separate groups, heterogeneous_outputs=true, no top-level fingerprint.
    ItemStack[] beforeHetero = new ItemStack[] {ItemStack.EMPTY, ItemStack.EMPTY, ItemStack.EMPTY};
    ItemStack[] afterHetero =
        new ItemStack[] {variantA.copy(), variantB.copy(), variantB.copy()};
    BrewJob.OutputSummary hetero =
        BrewJob.summarizeAddedOutputs(beforeHetero, afterHetero, 0, registries);
    JsonObject heteroJson = new JsonObject();
    hetero.applyTo(heteroJson);
    JsonArray groups = heteroJson.getAsJsonArray("output_groups");
    assertEquals(2, groups.size());
    assertEquals(1, groups.get(0).getAsJsonObject().get("count").getAsInt());
    assertTrue(groups.get(0).getAsJsonObject().get("identity_verified").getAsBoolean());
    assertTrue(groups.get(0).getAsJsonObject().has("item_fingerprint"));
    assertEquals(2, groups.get(1).getAsJsonObject().get("count").getAsInt());
    assertTrue(groups.get(1).getAsJsonObject().get("identity_verified").getAsBoolean());
    assertTrue(groups.get(1).getAsJsonObject().has("item_fingerprint"));
    assertNotEquals(
        groups.get(0).getAsJsonObject().get("item_fingerprint").getAsString(),
        groups.get(1).getAsJsonObject().get("item_fingerprint").getAsString());
    assertTrue(heteroJson.get("heterogeneous_outputs").getAsBoolean());
    assertFalse(heteroJson.has("item_fingerprint"));

    // Missing registry lookup => unverifiable group, top-level item_fingerprint omitted.
    BrewJob.OutputSummary unverified =
        BrewJob.summarizeAddedOutputs(beforeHetero, afterHetero, 0, null);
    JsonObject unverifiedJson = new JsonObject();
    unverified.applyTo(unverifiedJson);
    assertFalse(unverifiedJson.has("item_fingerprint"));
    assertFalse(
        unverifiedJson
            .getAsJsonArray("output_groups")
            .get(0)
            .getAsJsonObject()
            .get("identity_verified")
            .getAsBoolean());
  }

  // ---- E1: GiveOutcome multi-stack bounds, out-of-range & drop causality ---------------------

  @Test
  void giveOutcomeSupportsVanillaMultiStackBoundsReportsOutOfRangeAndSeparatesDropCausality() {
    GiveOutcome.Expected multi128 = GiveOutcome.parse("/give Steve minecraft:stone 128", "Steve");
    assertNotNull(multi128);
    assertEquals(128, multi128.count());
    assertFalse(multi128.outOfRange());

    GiveOutcome.Expected max6400 = GiveOutcome.parse("/give Steve minecraft:stone 6400", "Steve");
    assertNotNull(max6400);
    assertEquals(6400, max6400.count());
    assertFalse(max6400.outOfRange());

    GiveOutcome.Expected over6400 = GiveOutcome.parse("/give Steve minecraft:stone 6401", "Steve");
    assertNotNull(over6400);
    assertEquals(6401, over6400.count());
    assertTrue(over6400.outOfRange());
    assertEquals(6400, over6400.maxAllowed());
    assertTrue(GiveOutcome.receipt(over6400, new JsonObject(), 5).startsWith("GIVE_COUNT_OUT_OF_RANGE"));

    GiveOutcome.Expected singleStackOk =
        GiveOutcome.parse("/give Steve minecraft:diamond_sword 100", "Steve", 1);
    assertNotNull(singleStackOk);
    assertFalse(singleStackOk.outOfRange());

    GiveOutcome.Expected singleStackOver =
        GiveOutcome.parse("/give Steve minecraft:diamond_sword 101", "Steve", 1);
    assertNotNull(singleStackOver);
    assertTrue(singleStackOver.outOfRange());
    assertEquals(100, singleStackOver.maxAllowed());
    assertTrue(
        GiveOutcome.receipt(singleStackOver, new JsonObject(), 5)
            .startsWith("GIVE_COUNT_OUT_OF_RANGE"));

    // Nearby drop without inventory gain must state there is no causal proof.
    JsonObject onlyDropped = new JsonObject();
    JsonArray dropped = new JsonArray();
    JsonObject dropRow = new JsonObject();
    dropRow.addProperty("id", "minecraft:stone");
    dropRow.addProperty("count", 128);
    dropped.add(dropRow);
    onlyDropped.add("dropped", dropped);
    String dropReceipt = GiveOutcome.receipt(multi128, onlyDropped, 0);
    assertTrue(dropReceipt.startsWith("GIVE_OBSERVED_NEARBY_DROP"), dropReceipt);
    assertTrue(dropReceipt.contains("无因果证明"), dropReceipt);

    // When inventory gain already meets expected.count(), nearby drops must not turn into a drop verdict.
    JsonObject invAndDrop = new JsonObject();
    JsonArray inv = new JsonArray();
    JsonObject invRow = new JsonObject();
    invRow.addProperty("id", "minecraft:stone");
    invRow.addProperty("delta", 128);
    inv.add(invRow);
    invAndDrop.add("inventory", inv);
    invAndDrop.add("dropped", dropped);
    String okReceipt = GiveOutcome.receipt(multi128, invAndDrop, 5);
    assertTrue(okReceipt.startsWith("GIVE_OK(+128)"), okReceipt);
  }
  @Test
  void sneakHoldWaitsForTheExactSampleAndFailsClosedIfDeniedOrTimedOut() {
    List<Long> released = new ArrayList<>();
    SneakHold sneak = new SneakHold(released::add);
    assertFalse(sneak.holdReady(true, () -> 23, token -> false));
    assertFalse(sneak.failed());
    assertTrue(sneak.holdReady(true, () -> 99, token -> token == 23));
    assertFalse(sneak.holdReady(false, () -> 99, token -> true));
    assertTrue(sneak.failed());
    assertEquals(List.of(23L), released);
    assertFalse(sneak.holdReady(true, () -> 99, token -> true));
    sneak.release();
    assertFalse(sneak.holdReady(true, () -> 0, token -> true));
    assertTrue(sneak.failed());
    assertEquals(List.of(23L), released);
    sneak.release();
    for (int i = 0; i < 8; i++) assertFalse(sneak.holdReady(true, () -> 31, token -> false));
    assertTrue(sneak.failed());
    assertEquals(List.of(23L, 31L), released);
  }

  @Test
  void noSneakScaffoldingAndRawWorldInputRefuseConflictingInputs() {
    assertTrue(PlaceJob.blocksScaffoldingStack(true, true));
    assertFalse(PlaceJob.blocksScaffoldingStack(true, false));
    assertFalse(PlaceJob.blocksScaffoldingStack(false, true));
    assertEquals("INPUT_BLOCKED", ControlJob.inputRefusal(true, true));
    assertEquals("INPUT_BLOCKED", ControlJob.inputRefusal(false, false));
    assertEquals("", ControlJob.inputRefusal(false, true));
    assertEquals(java.util.Set.of(340, 342), GameInputPolicy.modifierKeys(5));
    assertEquals(java.util.Set.of(), GameInputPolicy.modifierKeys(0));
    assertEquals("UNSUPPORTED_MODIFIER_HOLD", GameInputPolicy.worldKeyRefusal(344, 0, false));
    assertEquals("UNSUPPORTED_MODIFIER_HOLD", GameInputPolicy.worldKeyRefusal(65, 2, false));
    assertEquals("UNSUPPORTED_MODIFIER_HOLD", GameInputPolicy.worldKeyRefusal(65, 0, true));
    assertEquals("", GameInputPolicy.worldKeyRefusal(65, 0, false));
  }
}
