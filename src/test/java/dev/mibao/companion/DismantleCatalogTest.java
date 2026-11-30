package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A verified-safe list must unlock exactly what it names, and nothing a red line protects. */
class DismantleCatalogTest {
  @AfterEach
  void reset() {
    DismantleCatalog.reload(null);
  }

  @Test
  void builtInSetUnlocksCreateTransportButNotMachinesThatHoldItems() {
    assertTrue(DismantleCatalog.allows("create:portable_storage_interface"));
    assertTrue(DismantleCatalog.allows("create:chute"));
    assertTrue(DismantleCatalog.allows("create:encased_fan"));
    assertTrue(DismantleCatalog.allows("create:mechanical_harvester"));
    // Blocks that do keep an inventory, and every unknown machine, stay refused.
    assertFalse(DismantleCatalog.allows("create:item_vault"));
    assertFalse(DismantleCatalog.allows("create:stockpile_switch"));
    assertFalse(DismantleCatalog.allows("ae2:drive"));
    assertFalse(DismantleCatalog.allows("minecraft:chest"));
    assertFalse(DismantleCatalog.allows(""));
    assertFalse(DismantleCatalog.allows(null));
  }

  @Test
  void hardRefusedBlocksStayRefusedEvenWhenTheFileListsThem(@TempDir Path dir) throws Exception {
    Path file = dir.resolve(DismantleCatalog.FILE);
    Files.writeString(
        file,
        "{\"entries\":[{\"id\":\"minecraft:bedrock\",\"risk\":\"SAFE_NON_INVENTORY\",\"drops_verified\":true},"
            + "{\"id\":\"ae2:drive\",\"risk\":\"SAFE_NON_INVENTORY\",\"drops_verified\":true}]}");
    DismantleCatalog.reload(file);
    assertFalse(DismantleCatalog.allows("minecraft:bedrock"));
    // A machine with an inventory is only admitted when a human explicitly marks it safe.
    assertTrue(DismantleCatalog.allows("ae2:drive"));
    assertTrue(DismantleCatalog.hint("minecraft:bedrock").contains("永久保护"));
  }

  @Test
  void onlyTheSafeRiskWithVerifiedDropsAdmitsABlock(@TempDir Path dir) throws Exception {
    Path file = dir.resolve(DismantleCatalog.FILE);
    Files.writeString(
        file,
        "{\"entries\":["
            + "{\"id\":\"create:item_vault\",\"risk\":\"SAFE_NON_INVENTORY\",\"drops_verified\":false},"
            + "{\"id\":\"create:fluid_tank\",\"risk\":\"INVENTORY_UNKNOWN\",\"drops_verified\":true},"
            + "{\"id\":\"create:stockpile_switch\",\"risk\":\"SAFE_NON_INVENTORY\",\"drops_verified\":true}]}");
    DismantleCatalog.reload(file);
    assertFalse(DismantleCatalog.allows("create:item_vault"), "drops_verified=false must not admit");
    assertFalse(
        DismantleCatalog.allows("create:fluid_tank"), "risk must be SAFE_NON_INVENTORY exactly");
    assertTrue(DismantleCatalog.allows("create:stockpile_switch"));
    assertTrue(DismantleCatalog.hint("create:item_vault").contains("drops_verified"));
  }

  @Test
  void aMissingFileFallsBackToTheBuiltInSetAndJunkKeepsIt(@TempDir Path dir) throws Exception {
    assertEquals(DismantleCatalog.size(), DismantleCatalog.reload(dir.resolve("absent.json")));
    assertTrue(DismantleCatalog.allows("create:chute"));

    Path junk = dir.resolve("junk.json");
    Files.writeString(junk, "{ not json");
    int size = DismantleCatalog.reload(junk);
    assertEquals(DismantleCatalog.size(), size);
    assertTrue(DismantleCatalog.allows("create:chute"), "an unreadable file must not unlock less");
    assertFalse(DismantleCatalog.lastError().isEmpty());
  }

  @Test
  void ordinaryMachineNamesKeepThePlainRefusalWithAnActionableHint() {
    String message = BreakPolicy.denial("mekanism:steel_casing", true, true, true, true);
    assertTrue(message.contains("UNSUPPORTED_MACHINE"));
    assertTrue(message.contains(DismantleCatalog.FILE));
    assertTrue(message.contains("\"risk\":\"SAFE_NON_INVENTORY\""));
    String unknown = BreakPolicy.denial("somemod:gizmo_block", true, true, true, false);
    assertTrue(unknown.contains(DismantleCatalog.FILE));
  }

  @Test
  void listedCreateComponentsStillRequireExplicitConfirmation() {
    assertTrue(
        BreakPolicy.denial("create:chute", true, true, false, false)
            .contains("CONFIRM_REQUIRED"));
    assertEquals("", BreakPolicy.denial("create:chute", true, true, true, false));
    // Targeted refusal still wins for bulk collection of a block entity.
    assertTrue(
        BreakPolicy.denial("create:chute", true, false, true, true)
            .contains("BLOCK_ENTITY_PROTECTED"));
    // Red rows are untouched by the catalogue.
    assertTrue(
        BreakPolicy.denial("ae2:drive", true, true, true, true).contains("UNSUPPORTED_MACHINE"));
    assertTrue(
        BreakPolicy.denial("minecraft:spawner", true, true, true, true)
            .contains("BLOCK_PROTECTED"));
  }

  @Test
  void anEditedFileIsPickedUpWithoutRestart(@TempDir Path dir) throws Exception {
    Path file = dir.resolve(DismantleCatalog.FILE);
    Files.writeString(file, "{\"entries\":[]}");
    DismantleCatalog.reload(file);
    assertFalse(DismantleCatalog.allows("create:custom_machine"));
    Files.writeString(
        file,
        "{\"entries\":[{\"id\":\"create:custom_machine\",\"risk\":\"SAFE_NON_INVENTORY\",\"drops_verified\":true}]}");
    DismantleCatalog.ensureLoaded(file);
    assertTrue(DismantleCatalog.allows("create:custom_machine"));
    assertTrue(DismantleCatalog.hint("create:custom_machine").contains("risk=SAFE_NON_INVENTORY"));
  }
}
