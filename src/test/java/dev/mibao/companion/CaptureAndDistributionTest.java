package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class CaptureAndDistributionTest {
  @TempDir Path game;

  @Test
  void captureNormalizesCornersAndRejectsInvalidExtents() {
    var args = json("""
        {"x1":12,"y1":70,"z1":-20,"x2":8,"y2":68,"z2":-19,
         "exclude_bottom":true,"exclude":["minecraft:torch"]}
        """);
    assertEquals("", BlueprintCaptureArgs.validate(args));
    var area = BlueprintCaptureArgs.region(args);
    assertEquals(List.of(8, 68, -20, 5, 3, 2),
        List.of(area.minX(), area.minY(), area.minZ(), area.x(), area.y(), area.z()));
    assertTrue(area.bottom());
    assertEquals(Set.of("minecraft:torch"), area.exclude());
    args.addProperty("x1", 100);
    assertTrue(BlueprintCaptureArgs.validate(args).startsWith("[INVALID_ARGUMENT]"));
    args.remove("x1");
    assertTrue(BlueprintCaptureArgs.validate(args).startsWith("[ARGUMENT_REQUIRED]"));
    args.addProperty("x1", 12.5);
    assertTrue(BlueprintCaptureArgs.validate(args).startsWith("[INVALID_ARGUMENT]"));
  }

  @Test
  void structureRoundTripsRelativeVoxelsWithNoBlockEntityOrEntityData() throws IOException {
    var spec = specimen();
    byte[] encoded = BlueprintCaptureFiles.encode(spec, 3955);
    BlueprintCaptureFiles.verify(spec, BlueprintFormat.parse("test.nbt", encoded));
    var raw = BlueprintFormat.readNbt(encoded);
    assertEquals(3955, raw.get("DataVersion"));
    assertEquals(List.of(), raw.get("entities"));
    for (Object block : (List<?>) raw.get("blocks"))
      assertEquals(Set.of("pos", "state"), ((Map<?, ?>) block).keySet());
    assertEquals(Set.of("DataVersion", "size", "palette", "blocks", "entities"), raw.keySet());
  }

  @Test
  void publishesOnlyWithCurrentPermissionAndNeverOverwrites() throws IOException {
    var root = game.resolve("config/logistics-companion/blueprints");
    var expected = specimen();
    assertThrows(IOException.class, () -> BlueprintCaptureFiles.write(
        game, root, List.of(root), "test", expected, 3955, () -> true, (destination, temp) -> {
          assertFalse(Files.exists(destination));
          BlueprintCaptureFiles.verify(expected, BlueprintFormat.parse("test.nbt", Files.readAllBytes(temp)));
          throw new IOException("revoked at publication");
        }));
    try (var files = Files.list(root)) {
      assertEquals(0, files.count());
    }
    String hash = BlueprintCaptureFiles.write(
        game, root, List.of(root), "Test.NBT", expected, 3955, () -> true, Files::createLink);
    assertTrue(hash.matches("[A-F0-9]{64}"));
    var saved = root.resolve("test.nbt");
    byte[] data = Files.readAllBytes(saved);
    assertThrows(FileAlreadyExistsException.class, () -> BlueprintCaptureFiles.write(
        game, root, List.of(), "test", expected, 3955, () -> true, Files::createLink));
    assertArrayEquals(data, Files.readAllBytes(saved));
    BlueprintCaptureFiles.verify(expected, BlueprintFormat.load(saved));
    for (String name : List.of("../other", "C:/chart", "test.nbt.tmp", "con", "a b", "root/file"))
      assertThrows(IllegalArgumentException.class, () -> BlueprintCaptureArgs.fileName(name));
  }

  @Test
  void continuationBindsTheInitialRegionAndExclusionRules() {
    String id = "b3c701cd-b6ad-4705-b9af-4dccbfdd0b83";
    var args = new JsonObject();
    args.addProperty("action", "preview");
    args.addProperty("preview_id", id);
    assertEquals("", BlueprintCaptureArgs.validate(args));
    assertEquals(id, BlueprintCaptureArgs.continuation(args));
    args.addProperty("x1", 2);
    assertTrue(BlueprintCaptureArgs.validate(args).startsWith("[INVALID_ARGUMENT]"));
    args.remove("x1");
    args.addProperty("exclude_bottom", true);
    assertTrue(BlueprintCaptureArgs.validate(args).startsWith("[INVALID_ARGUMENT]"));
    args.remove("exclude_bottom");
    args.addProperty("preview_id", "invalid");
    assertTrue(BlueprintCaptureArgs.validate(args).startsWith("[INVALID_ARGUMENT]"));
  }

  @Test
  void exportRejectsDirectoryEscapeAndANameAlreadyDiscoverableInAnotherLibrary() throws IOException {
    var root = game.resolve("config/logistics-companion/blueprints");
    var alternate = Files.createDirectories(game.resolve("schematics/imported"));
    Files.writeString(alternate.resolve("Existing.litematic"), "existing");
    assertThrows(FileAlreadyExistsException.class, () -> BlueprintCaptureFiles.write(
        game, root, List.of(game.resolve("schematics")), "existing", specimen(), 3955,
        () -> true, Files::createLink));
    assertEquals("existing", Files.readString(alternate.resolve("Existing.litematic")));
    assertFalse(Files.exists(root.resolve("existing.nbt")));
    assertThrows(IOException.class, () -> BlueprintCaptureFiles.write(
        game.resolve("config"), game.resolve("schematics"), List.of(), "escape", specimen(), 3955,
        () -> true, Files::createLink));
    assertFalse(Files.exists(game.resolve("schematics/escape.nbt")));
  }

  @Test
  void distributionRejectsOldAliasesAndUnsafeSlotsBeforeDispatch() {
    var old = json("""
        {"gui_view":3,"source_slot":12,"target_slots":[1,2]}
        """);
    assertTrue(assertThrows(IllegalArgumentException.class, () -> GuiDistributeArgs.parse(old))
        .getMessage().startsWith("[ARGUMENT_REQUIRED]"));
    for (String bad : List.of("null", "\"[1,2]\"", "[]", "[\"1\"]", "[1.5]", "[12]",
        "[1,1]", "[512]", "[-1]", "[null]", "[" + "1,".repeat(64) + "2]")) {
      var args = json("{\"gui_view\":3,\"source\":12,\"slots\":" + bad + "}");
      assertTrue(assertThrows(IllegalArgumentException.class, () -> GuiDistributeArgs.parse(args))
          .getMessage().startsWith("[INVALID_ARGUMENT]"), bad);
    }
    var request = GuiDistributeArgs.parse(json("{\"gui_view\":3,\"source\":12,\"slots\":[1,2]}"));
    assertEquals(List.of(1, 2), request.targets());
    assertEquals(12, request.source());
    assertEquals(3, request.view());
  }

  @Test
  void fallbackPlanPlacesExactlyOneItemPerSlotThenReturnsTheCursor() {
    assertEquals(List.of(new GesturePlan.Click(12, 0, "PICKUP"),
        new GesturePlan.Click(1, 1, "PICKUP"), new GesturePlan.Click(2, 1, "PICKUP"),
        new GesturePlan.Click(12, 0, "PICKUP")), GesturePlan.oneEach(12, List.of(1, 2), 8, false));
  }

  @Test
  void invalidDistributionAbortsAnOtherwiseValidApiBatchEvenWithoutStrictSchema() {
    JsonArray calls = new JsonArray();
    calls.add(json("""
        {"id":"valid","function":{"name":"go_to","arguments":{"place":"table"}}}
        """));
    calls.add(json("""
        {"id":"bad","function":{"name":"gui_distribute","arguments":{"gui_view":2,"source":8,"slots":[1,1]}}}
        """));
    var result = ToolContractValidator.validateBatch(calls, Map.of(), Set.of(), false);
    assertFalse(result.ok());
    assertEquals("bad", result.failedCallId());
    assertEquals("INVALID_ARGUMENT", result.errorCode());
    for (String id : List.of("valid", "bad")) {
      var receipt = result.toRejectedReceipt(id);
      assertTrue(receipt.get("batch_aborted").getAsBoolean());
      assertFalse(receipt.get("executed").getAsBoolean());
      assertEquals(id, receipt.get("call_id").getAsString());
    }
  }

  private static BlueprintFormat.BlueprintSpec specimen() {
    var voxels = List.of(new BlueprintFormat.Voxel(0, 0, 0, "minecraft:chest", Map.of("facing", "north")),
        new BlueprintFormat.Voxel(1, 1, 0, "minecraft:stone_slab", Map.of("type", "double")));
    return new BlueprintFormat.BlueprintSpec("test", "nbt", 2, 2, 1, voxels,
        Map.of("minecraft:chest", 1, "minecraft:stone_slab", 1));
  }

  private static JsonObject json(String raw) {
    return JsonParser.parseString(raw).getAsJsonObject();
  }
}
