package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import net.minecraft.SharedConstants;
import net.minecraft.client.gui.screens.recipebook.RecipeCollection;
import net.minecraft.core.HolderLookup;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.metadata.pack.PackMetadataSection;
import net.minecraft.server.packs.repository.PackCompatibility;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.*;
import net.minecraft.world.item.crafting.display.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ClientRecipesFallbackTest {

  private static HolderLookup.Provider registries;
  private static ContextMap displayContext;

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
    displayContext =
        new ContextMap.Builder()
            .withOptionalParameter(SlotDisplayContext.REGISTRIES, registries)
            .create(SlotDisplayContext.CONTEXT);
  }

  private static List<RecipeCollection> sampleCollections() {
    SlotDisplay planksDisplay =
        new SlotDisplay.Composite(
            List.of(
                new SlotDisplay.ItemSlotDisplay(Items.OAK_PLANKS),
                new SlotDisplay.ItemSlotDisplay(Items.SPRUCE_PLANKS)));
    RecipeDisplayEntry shapedTable =
        new RecipeDisplayEntry(
            new RecipeDisplayId(10),
            new ShapedCraftingRecipeDisplay(
                2,
                2,
                List.of(planksDisplay, planksDisplay, planksDisplay, planksDisplay),
                new SlotDisplay.ItemStackSlotDisplay(new ItemStackTemplate(Items.CRAFTING_TABLE, 1)),
                new SlotDisplay.ItemSlotDisplay(Items.CRAFTING_TABLE)),
            OptionalInt.empty(),
            RecipeBookCategories.CRAFTING_MISC,
            Optional.empty());

    // Unbound tag in headless test environment must be skipped cleanly instead of throwing.
    RecipeDisplayEntry unboundTagRecipe =
        new RecipeDisplayEntry(
            new RecipeDisplayId(16),
            new ShapedCraftingRecipeDisplay(
                1,
                1,
                List.of(new SlotDisplay.TagSlotDisplay(ItemTags.PLANKS)),
                new SlotDisplay.ItemStackSlotDisplay(new ItemStackTemplate(Items.OAK_BUTTON, 1)),
                new SlotDisplay.ItemSlotDisplay(Items.CRAFTING_TABLE)),
            OptionalInt.empty(),
            RecipeBookCategories.CRAFTING_REDSTONE,
            Optional.empty());

    RecipeDisplayEntry shapelessPlanks =
        new RecipeDisplayEntry(
            new RecipeDisplayId(11),
            new ShapelessCraftingRecipeDisplay(
                List.of(new SlotDisplay.ItemSlotDisplay(Items.OAK_LOG)),
                new SlotDisplay.ItemStackSlotDisplay(new ItemStackTemplate(Items.OAK_PLANKS, 4)),
                new SlotDisplay.ItemSlotDisplay(Items.CRAFTING_TABLE)),
            OptionalInt.empty(),
            RecipeBookCategories.CRAFTING_BUILDING_BLOCKS,
            Optional.of(List.of(Ingredient.of(Items.OAK_LOG))));

    RecipeDisplayEntry furnaceIron =
        new RecipeDisplayEntry(
            new RecipeDisplayId(12),
            new FurnaceRecipeDisplay(
                new SlotDisplay.ItemSlotDisplay(Items.RAW_IRON),
                SlotDisplay.AnyFuel.INSTANCE,
                new SlotDisplay.ItemStackSlotDisplay(new ItemStackTemplate(Items.IRON_INGOT, 1)),
                new SlotDisplay.ItemSlotDisplay(Items.FURNACE),
                200,
                0.7f),
            OptionalInt.empty(),
            RecipeBookCategories.FURNACE_MISC,
            Optional.empty());

    RecipeDisplayEntry blastingIron =
        new RecipeDisplayEntry(
            new RecipeDisplayId(13),
            new FurnaceRecipeDisplay(
                new SlotDisplay.ItemSlotDisplay(Items.RAW_IRON),
                SlotDisplay.AnyFuel.INSTANCE,
                new SlotDisplay.ItemStackSlotDisplay(new ItemStackTemplate(Items.IRON_INGOT, 1)),
                new SlotDisplay.ItemSlotDisplay(Items.BLAST_FURNACE),
                100,
                0.7f),
            OptionalInt.empty(),
            RecipeBookCategories.BLAST_FURNACE_MISC,
            Optional.empty());

    RecipeDisplayEntry smokingBeef =
        new RecipeDisplayEntry(
            new RecipeDisplayId(14),
            new FurnaceRecipeDisplay(
                new SlotDisplay.ItemSlotDisplay(Items.BEEF),
                SlotDisplay.AnyFuel.INSTANCE,
                new SlotDisplay.ItemStackSlotDisplay(new ItemStackTemplate(Items.COOKED_BEEF, 1)),
                new SlotDisplay.ItemSlotDisplay(Items.SMOKER),
                100,
                0.35f),
            OptionalInt.empty(),
            RecipeBookCategories.SMOKER_FOOD,
            Optional.empty());

    RecipeDisplayEntry campfireBeef =
        new RecipeDisplayEntry(
            new RecipeDisplayId(15),
            new FurnaceRecipeDisplay(
                new SlotDisplay.ItemSlotDisplay(Items.BEEF),
                SlotDisplay.Empty.INSTANCE,
                new SlotDisplay.ItemStackSlotDisplay(new ItemStackTemplate(Items.COOKED_BEEF, 1)),
                new SlotDisplay.ItemSlotDisplay(Items.CAMPFIRE),
                600,
                0.35f),
            OptionalInt.empty(),
            RecipeBookCategories.CAMPFIRE,
            Optional.empty());

    return List.of(
        new RecipeCollection(List.of(shapedTable, shapelessPlanks, unboundTagRecipe)),
        new RecipeCollection(List.of(furnaceIron, blastingIron, smokingBeef, campfireBeef)));
  }

  private static String readResource(String path) throws Exception {
    try (InputStream in = ClientRecipesFallbackTest.class.getResourceAsStream(path)) {
      assertNotNull(in, "Missing resource: " + path);
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  @Test
  void synthesizesCraftingAndCookingRecipesFromClientRecipeBook() {
    RecipeMap map =
        ClientRecipes.synthesizeFromRecipeBook(sampleCollections(), displayContext, registries);

    Collection<RecipeHolder<CraftingRecipe>> crafting = map.byType(RecipeType.CRAFTING);
    assertEquals(2, crafting.size(), "Expected 1 shaped + 1 shapeless crafting recipe");

    ShapedRecipe shaped =
        crafting.stream()
            .map(RecipeHolder::value)
            .filter(ShapedRecipe.class::isInstance)
            .map(ShapedRecipe.class::cast)
            .findFirst()
            .orElseThrow();
    assertTrue(ClientRecipes.canCraftIn2x2(shaped));
    CraftingInput mixedPlanks =
        CraftingInput.of(
            2,
            2,
            List.of(
                new ItemStack(Items.OAK_PLANKS),
                new ItemStack(Items.SPRUCE_PLANKS),
                new ItemStack(Items.OAK_PLANKS),
                new ItemStack(Items.OAK_PLANKS)));
    assertTrue(
        shaped.matches(mixedPlanks, null),
        "Composite planks SlotDisplay should match mixed planks");
    ItemStack shapedOut = ClientRecipes.resultOf(shaped, displayContext);
    assertTrue(shapedOut.is(Items.CRAFTING_TABLE));
    assertEquals(1, shapedOut.getCount());

    ShapelessRecipe shapeless =
        crafting.stream()
            .map(RecipeHolder::value)
            .filter(ShapelessRecipe.class::isInstance)
            .map(ShapelessRecipe.class::cast)
            .findFirst()
            .orElseThrow();
    assertTrue(shapeless.matches(CraftingInput.of(1, 1, List.of(new ItemStack(Items.OAK_LOG))), null));
    ItemStack shapelessOut = ClientRecipes.resultOf(shapeless, displayContext);
    assertTrue(shapelessOut.is(Items.OAK_PLANKS));
    assertEquals(4, shapelessOut.getCount());

    Collection<RecipeHolder<SmeltingRecipe>> smelting = map.byType(RecipeType.SMELTING);
    assertEquals(1, smelting.size(), "Campfire recipe must not be synthesized as furnace smelting");
    RecipeHolder<SmeltingRecipe> smeltHolder = smelting.iterator().next();
    assertEquals("minecraft", smeltHolder.id().identifier().getNamespace());
    assertTrue(smeltHolder.value().input().test(new ItemStack(Items.RAW_IRON)));
    assertEquals(200, smeltHolder.value().cookingTime());
    assertTrue(ClientRecipes.resultOf(smeltHolder.value(), displayContext).is(Items.IRON_INGOT));

    Collection<RecipeHolder<BlastingRecipe>> blasting = map.byType(RecipeType.BLASTING);
    assertEquals(1, blasting.size());
    RecipeHolder<BlastingRecipe> blastHolder = blasting.iterator().next();
    assertEquals("minecraft", blastHolder.id().identifier().getNamespace());
    assertTrue(blastHolder.value().input().test(new ItemStack(Items.RAW_IRON)));
    assertEquals(100, blastHolder.value().cookingTime());

    Collection<RecipeHolder<SmokingRecipe>> smoking = map.byType(RecipeType.SMOKING);
    assertEquals(1, smoking.size());
    RecipeHolder<SmokingRecipe> smokeHolder = smoking.iterator().next();
    assertEquals("minecraft", smokeHolder.id().identifier().getNamespace());
    assertTrue(smokeHolder.value().input().test(new ItemStack(Items.BEEF)));
    assertEquals(100, smokeHolder.value().cookingTime());
  }

  @Test
  void receivedServerRecipeMapTakesPrecedenceAndClearResetsState() {
    ClientRecipes.clear();
    long gen0 = ClientRecipes.generation();
    assertTrue(ClientRecipes.all().isEmpty());

    RecipeMap map =
        ClientRecipes.synthesizeFromRecipeBook(sampleCollections(), displayContext, registries);
    assertFalse(map.values().isEmpty());

    ClientRecipes.onRecipesReceived(map);
    long gen1 = ClientRecipes.generation();
    assertTrue(gen1 > gen0);
    assertEquals(map.values().size(), ClientRecipes.all().size());
    assertFalse(ClientRecipes.usingRecipeBookFallback());

    String firstId = map.values().iterator().next().id().identifier().toString();
    assertTrue(ClientRecipes.byId(firstId).isPresent());

    ClientRecipes.clear();
    assertTrue(ClientRecipes.generation() > gen1);
    assertTrue(ClientRecipes.all().isEmpty());
  }

  @Test
  void packMcmetaValidAndCompatibleForClientAndServerPackTypes() throws Exception {
    JsonObject root = JsonParser.parseString(readResource("/pack.mcmeta")).getAsJsonObject();
    JsonObject packObj = root.getAsJsonObject("pack");
    assertNotNull(packObj, "pack.mcmeta missing 'pack' object");

    String mcId = SharedConstants.getCurrentVersion().id();
    for (PackType packType : new PackType[] {PackType.CLIENT_RESOURCES, PackType.SERVER_DATA}) {
      var result =
          PackMetadataSection.forPackType(packType).codec().parse(JsonOps.INSTANCE, packObj);
      assertTrue(
          result.result().isPresent(),
          "pack.mcmeta failed decode for " + packType + ": " + result.error());
      PackMetadataSection section = result.result().get();
      String desc = section.description().getString();
      assertFalse(desc.contains("ATM10"), "Obsolete ATM10 description remained: " + desc);
      assertTrue(desc.contains("26."), "Description should name 26.x version: " + desc);
      assertTrue(desc.contains(mcId), "Description should match MC " + mcId + ": " + desc);
      PackCompatibility compat =
          PackCompatibility.forVersion(
              section.supportedFormats(), SharedConstants.getCurrentVersion().packVersion(packType));
      assertEquals(
          PackCompatibility.COMPATIBLE,
          compat,
          "pack.mcmeta incompatible for " + packType + " on MC " + mcId);
    }
  }

  @Test
  void allMixinConfigsDeclareJava25CompatibilityLevel() throws Exception {
    for (String path :
        List.of(
            "/minecompanion.input.mixins.json",
            "/minecompanion.receipts.mixins.json",
            "/minecompanion.compat.mixins.json")) {
      JsonObject obj = JsonParser.parseString(readResource(path)).getAsJsonObject();
      assertEquals("JAVA_25", obj.get("compatibilityLevel").getAsString(), "Mismatch in " + path);
    }
  }
}
