package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CrosshairAndDesignHelperTest {
  @Test
  void subspaceGuardRejectsShipyardCoordinatesAndAllowsWorldCoordinates() {
    assertTrue(CrosshairContext.isSubspaceCoordinate(20_481_032, 127, 20_481_027));
    assertTrue(CrosshairContext.isSubspaceBox(0, 64, 0, 20_481_032, 127, 20_481_027));
    assertFalse(CrosshairContext.isSubspaceCoordinate(3345, 103, -2831));

    assertEquals(
        "subspace_or_foreign",
        CrosshairContext.classifyCoordinateSpace(
            20_481_032.5, 127.5, 20_481_027.5, 3345.5, 103.84, -2831.75, 16.0));
    assertEquals(
        "world",
        CrosshairContext.classifyCoordinateSpace(
            3346.5, 104.5, -2830.5, 3345.5, 103.84, -2831.75, 16.0));
  }

  @Test
  void crosshairPreconditionsAndDriftPreventBlindReplay() {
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
        CrosshairContext.verifyPreconditions(
            "block", "orange_seat", seat, false, false, false, false, true));
    assertTrue(
        CrosshairContext.verifyPreconditions(
                "block", "orange_seat", seat, true, false, false, false, true)
            .startsWith("[SCREEN_BLOCKED]"));
    assertTrue(
        CrosshairContext.verifyPreconditions(
                "block", "orange_seat", seat, false, false, false, true, true)
            .startsWith("[INPUT_LOCKED]"));
    assertTrue(
        CrosshairContext.verifyPreconditions(
                "block", "orange_seat", seat, false, true, false, false, true)
            .startsWith("[UI_BLOCKED]"));
    var changed =
        new CrosshairContext.HitFingerprint(
            "MISS", "minecraft:overworld", "none", 0, 0, 0, "", "", null, "");
    assertTrue(CrosshairContext.verifyDrift(seat, changed).startsWith("[CROSSHAIR_DRIFT]"));
  }

  @Test
  void designHelperMirrorsDetectsConflictsAndWarnsOnCrossProjectFrequencyOverlap() {
    var mirrored = BlueprintDesignHelper.mirrorOffsets(List.of(new int[] {0, 1, 0}), 5, 5, "left_right");
    assertEquals(2, mirrored.size());
    assertArrayEquals(new int[] {0, 1, 4}, mirrored.get(1));

    var conflicts =
        BlueprintDesignHelper.detectPlacementConflicts(
            List.of(
                new BlueprintDesignHelper.Placement(1, 2, 3, "minecraft:stone", Map.of(), 0),
                new BlueprintDesignHelper.Placement(1, 2, 3, "minecraft:oak_planks", Map.of(), 1),
                new BlueprintDesignHelper.Placement(20_481_032, 127, 20_481_027, "minecraft:glass", Map.of(), 2)));
    assertEquals(2, conflicts.size());

    var freq =
        BlueprintDesignHelper.analyzeFrequencyConflicts(
            List.of(new BlueprintDesignHelper.FrequencyBinding("craft-a", "ch1", 0, 1, 2, "tx")),
            List.of(new BlueprintDesignHelper.FrequencyBinding("craft-b", "ch1", 4, 1, 2, "rx")));
    assertTrue(freq.get("cross_project_conflict").getAsBoolean());
    assertEquals(1, freq.getAsJsonArray("shared_channel_warnings").size());
  }
}
