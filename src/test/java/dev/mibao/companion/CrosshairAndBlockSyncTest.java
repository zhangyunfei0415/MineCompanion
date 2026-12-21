package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonParser;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Independent NeoForge tests for Yunsuo-02 P1 systems: CrosshairContext subspace guards,
 * RecentWrites box sync, InspectBlock full settle/batch parsing, creative NBT/component scoping,
 * and BlueprintDesignHelper symmetry & frequency checks.
 */
class CrosshairAndBlockSyncTest {
  @BeforeEach
  void clearWrites() {
    RecentWrites.clear();
  }

  @Test
  void subspaceGuardRejectsShipyardCoordinatesWhileAllowingNormalWorldCoordinates() {
    assertTrue(CrosshairContext.isSubspaceCoordinate(20_481_032, 127, 20_481_027));
    assertTrue(CrosshairContext.isSubspaceBox(100, 64, 100, 20_481_032, 127, 20_481_027));
    assertFalse(CrosshairContext.isSubspaceCoordinate(3345, 103, -2831));

    assertEquals(
        "subspace_or_foreign",
        CrosshairContext.classifyCoordinateSpace(
            20_481_032.5, 127.5, 20_481_027.5, 3345.5, 103.84, -2831.75, 16.0));
    assertEquals(
        "world",
        CrosshairContext.classifyCoordinateSpace(3348.5, 104.5, -2830.5, 3345.5, 103.84, -2831.75, 16.0));
  }

  @Test
  void crosshairPreconditionsAndDriftBlockScreensFocusAndTargetChanges() {
    var seat =
        new CrosshairContext.HitFingerprint(
            "BLOCK",
            "minecraft:overworld",
            "subspace_or_foreign",
            20_481_032,
            127,
            20_481_027,
            "vs_clockwork:orange_seat",
            "up",
            null,
            "");
    assertEquals(
        "",
        CrosshairContext.verifyPreconditions("block", "vs_clockwork:orange_seat", seat, false, false, false, false, true));
    assertTrue(
        CrosshairContext.verifyPreconditions("block", "orange_seat", seat, true, false, false, false, true)
            .startsWith("[SCREEN_BLOCKED]"));
    assertTrue(
        CrosshairContext.verifyPreconditions("block", "orange_seat", seat, false, true, false, false, true)
            .startsWith("[UI_BLOCKED]"));
    assertTrue(
        CrosshairContext.verifyPreconditions("block", "orange_seat", seat, false, false, false, true, true)
            .startsWith("[INPUT_LOCKED]"));
    assertTrue(
        CrosshairContext.verifyPreconditions("block", "orange_seat", seat, false, false, true, false, true)
            .startsWith("[INTERRUPTED]"));
    assertTrue(
        CrosshairContext.verifyPreconditions("block", "orange_seat", seat, false, false, false, false, false)
            .startsWith("[INPUT_BLOCKED]"));

    var shifted =
        new CrosshairContext.HitFingerprint(
            "BLOCK",
            "minecraft:overworld",
            "world",
            3345,
            104,
            -2830,
            "minecraft:air",
            "up",
            null,
            "");
    assertTrue(CrosshairContext.verifyDrift(seat, shifted).startsWith("[CROSSHAIR_DRIFT]"));
  }

  @Test
  void recentWritesBoxAndInspectBlockFullSettleWorkTogether() {
    RecentWrites.recordBox("minecraft:overworld", 10, 64, 10, 14, 66, 12, 100L, "minecraft:redstone_block");
    assertEquals(1, RecentWrites.boxCount());
    assertEquals(0L, RecentWrites.age("minecraft:overworld", 12, 65, 11, 100L));
    assertEquals(4, RecentWrites.waitTicks("minecraft:overworld", 12, 65, 11, 100L, 4));

    // Full settle=4 waits 4 ticks without cutting settle window in half.
    assertTrue(InspectBlock.shouldWait(4, 4, 0));
    assertTrue(InspectBlock.shouldWait(3, 4, 1));
    assertTrue(InspectBlock.shouldWait(2, 4, 2));
    assertTrue(InspectBlock.shouldWait(1, 4, 3));
    assertFalse(InspectBlock.shouldWait(1, 4, 4));
    assertFalse(InspectBlock.shouldWait(0, 4, 1));

    var validBatch = JsonParser.parseString("[{\"x\":10,\"y\":64,\"z\":10},{\"x\":11,\"y\":64,\"z\":10}]");
    assertEquals(2, InspectBlock.parsePositions(validBatch).size());
    assertThrows(
        IllegalArgumentException.class,
        () -> InspectBlock.parsePositions(JsonParser.parseString("[]")));
  }

  @Test
  void commandPolicyBlocksSubspaceAndScopesCreativeNbtAndComponents() {
    var profile = new CommandProfile();
    assertThrows(
        IllegalArgumentException.class,
        () -> GameCommandPolicy.parse("tp @s 20481032 127 20481027", profile, 3345, 103, -2831));
    assertThrows(
        IllegalArgumentException.class,
        () -> GameCommandPolicy.parse("setblock 20481032 127 20481027 minecraft:stone", profile, 3345, 103, -2831));

    // Without grants, NBT setblock and component give are denied.
    assertThrows(
        IllegalArgumentException.class,
        () -> GameCommandPolicy.parse("setblock 0 64 0 minecraft:chest{Custom:1}", profile, 0, 64, 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> GameCommandPolicy.parse("give @s minecraft:stick[minecraft:custom_data={f:1}] 1", profile, 0, 64, 0));

    profile.creativeBlockNbt = true;
    profile.creativeItemComponents = true;
    assertEquals(
        "minecraft:chest",
        GameCommandPolicy.parse("setblock 0 64 0 minecraft:chest{Custom:1}", profile, 0, 64, 0)
            .expectedBlock());
    assertTrue(
        GameCommandPolicy.parse("give @s minecraft:stick[minecraft:custom_data={f:1}] 1", profile, 0, 64, 0)
            .command()
            .contains("custom_data"));
    // Still blocks @a and summon without broadSelectors/customCommands.
    assertThrows(
        IllegalArgumentException.class,
        () -> GameCommandPolicy.parse("give @a minecraft:stick[minecraft:custom_data={f:1}] 1", profile, 0, 64, 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> GameCommandPolicy.parse("summon minecraft:zombie 0 64 0 {NoAI:1b}", profile, 0, 64, 0));
  }

  @Test
  void blueprintFormatAndDesignHelperCheckHingeChestTypeAndFrequencyConflicts() {
    var voxels =
        List.of(
            new BlueprintFormat.Voxel(
                0, 0, 0, "minecraft:oak_door", Map.of("facing", "north", "hinge", "left")),
            new BlueprintFormat.Voxel(
                1, 0, 0, "minecraft:chest", Map.of("facing", "north", "type", "left")),
            new BlueprintFormat.Voxel(
                2, 0, 0, "minecraft:oak_slab", Map.of("type", "top")));
    var spec =
        new BlueprintFormat.BlueprintSpec(
            "hinge_test",
            "nbt",
            3,
            1,
            3,
            voxels,
            Map.of("minecraft:oak_door", 1, "minecraft:chest", 1, "minecraft:oak_slab", 1));
    var mirrored = spec.transform(0, "left_right");
    var door =
        mirrored.voxels.stream().filter(v -> v.blockId().equals("minecraft:oak_door")).findFirst().orElseThrow();
    assertEquals("right", door.properties().get("hinge"));
    assertTrue(mirrored.unverifiedTransforms.contains("minecraft:chest:type"));
    assertFalse(mirrored.unverifiedTransforms.contains("minecraft:oak_slab:type"));

    var report =
        BlueprintDesignHelper.analyzeFrequencyConflicts(
            List.of(
                new BlueprintDesignHelper.FrequencyBinding("yunsuo-02", "throttle", 0, 1, 2, "tx"),
                new BlueprintDesignHelper.FrequencyBinding("yunsuo-02", "yaw", 0, 1, 3, "tx")),
            List.of(new BlueprintDesignHelper.FrequencyBinding("escort-01", "throttle", 10, 1, 2, "rx")));
    assertTrue(report.get("cross_project_conflict").getAsBoolean());
    assertEquals(1, report.getAsJsonArray("shared_channel_warnings").size());
    assertEquals(1, report.getAsJsonArray("unpaired_channel_warnings").size());
  }
}
