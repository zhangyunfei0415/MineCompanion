package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class ForgeBackportTest {
  @Test
  void pendingHandoffWaitsForVerificationAndEmergencyStopRetiresIt() {
    var board = new CommunityBoard();
    var task = board.addWithEvent("uuid", "Player", "deliver 8", "overworld", "chest", "scope", "event-1", 1000);
    board.claim(task.id, "Harness", "HARNESS", true, "", 1001);
    task.state = "ACTIVE";
    board.pauseForHandoff("HARNESS", "switch", true, "request-1", 1002);
    assertEquals("HANDOFF", task.state);
    assertEquals("request-1", task.pendingRequestId);
    assertNull(board.nextAutoDispatchable("overworld"));
    assertThrows(IllegalArgumentException.class,
        () -> board.claim(task.id, "API", "API", false, "", 1003));
    board.stop();
    assertEquals("STOPPED", task.state);
    assertNull(board.nextAutoDispatchable("overworld"));
  }

  @Test
  void worldAndGuiBindingsDoNotConflictUnlessTheOtherBindingCanRespond() {
    assertFalse(InputPolicy.conflictsInContext(false, false, false));
    assertTrue(InputPolicy.conflictsInContext(true, false, true));
    assertTrue(InputPolicy.conflictsInContext(false, true, false));
    assertTrue(InputPolicy.conflictsInContext(false, false, true));
  }

  @Test
  void hostileCuesAndUnknownDamageSelectDifferentResponses() {
    assertEquals(SoundPolicy.Tier.WARN, SoundPolicy.classify(
        "pack:attack", "HOSTILE", 5, false, List.of(), List.of(), List.of()));
    assertEquals(SoundPolicy.Tier.IGNORE, SoundPolicy.classify(
        "pack:attack", "HOSTILE", 5, false, List.of(), List.of(), List.of("pack:attack")));
    assertTrue(SoundPolicy.isAttackCue("minecraft:entity.skeleton.shoot"));
    assertFalse(SoundPolicy.isAttackCue("minecraft:entity.skeleton.step"));
    assertEquals("REPORT", SoundPolicy.chooseResponse("RETREAT", false));
    assertEquals("RETREAT", SoundPolicy.chooseResponse(null, true));
  }

  @Test
  void scaledHudUsesTheSameClampedPlacementForTheEditorAndOverlay() {
    var custom = new HudPlacement("CUSTOM", 74, 95, 190, 125);
    assertEquals(new OverlayLayout.Rect(74, 95, 238, 100), custom.bounds(640, 260, 80));
    var bottom = new HudPlacement("BOTTOM_RIGHT", -1, 42, 190, 100);
    assertEquals(new OverlayLayout.Rect(442, 176, 190, 80), bottom.bounds(640, 260, 80));
    assertEquals(0, HudPlacement.snap(3, 300));
  }

  @Test
  void serverSlotRouteMatchesVanillaForHotbarAndCreativeCatalog() {
    assertTrue(MenuSyncEvidence.acceptsMenuSlot(0, 7, true, true));
    assertFalse(MenuSyncEvidence.acceptsMenuSlot(0, 7, false, false));
    assertFalse(MenuSyncEvidence.acceptsMenuSlot(0, 0, false, true));
    assertTrue(MenuSyncEvidence.acceptsMenuSlot(7, 7, false, false));
    assertFalse(MenuSyncEvidence.acceptsMenuSlot(8, 7, false, false));
  }

  @Test
  void giveItemSpecRetainsForgeNbtAndLetsTheItemDetermineItsStackLimit() {
    var spec = GiveOutcome.selfItemSpec("give @s stone{display:{Name:'Example'}} 128", "Player");
    assertEquals("minecraft:stone{display:{Name:'Example'}}", spec.argument());
    assertEquals(128, spec.count());
    assertNull(GiveOutcome.selfItemSpec("give AnotherPlayer stone", "Player"));
    assertThrows(IllegalArgumentException.class, () -> GiveOutcome.selfItemSpec("give @s stone 0", "Player"));
  }

  @Test
  void completedVanillaTickAdvancesSampleClockAndIsWiredInCompanion() throws Exception {
    long before = PlayerControls.vanillaTicks();
    PlayerControls.completedVanillaTick();
    assertEquals(before + 1, PlayerControls.vanillaTicks());
    String companionSource =
        java.nio.file.Files.readString(
            java.nio.file.Path.of("src/main/java/dev/mibao/companion/Companion.java"));
    assertTrue(
        companionSource.contains("PlayerControls.completedVanillaTick()"),
        "Companion tick must advance PlayerControls.completedVanillaTick() every client END tick");
  }

  @Test
  void followControlLandingSettlesOnGroundAndBoundsTicks() {
    assertEquals(80, FollowPolicy.MAX_LANDING_TICKS);
    assertTrue(FollowPolicy.settledOnGround(true, 0.0));
    assertTrue(FollowPolicy.settledOnGround(true, -0.05));
    assertFalse(FollowPolicy.settledOnGround(false, 0.0));
    assertFalse(FollowPolicy.settledOnGround(true, -0.20));
  }
}
