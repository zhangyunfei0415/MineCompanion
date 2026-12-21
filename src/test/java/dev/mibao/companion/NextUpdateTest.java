package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.neoforged.neoforge.client.settings.IKeyConflictContext;
import org.junit.jupiter.api.Test;

class NextUpdateTest {
  @Test
  void inactiveGuiBindingDoesNotBlockWorldBinding() {
    var world = new Context("world", true);
    assertFalse(PlayerControls.conflictsInContext(world, new Context("gui", false)));
    assertTrue(PlayerControls.conflictsInContext(world, new Context("world", true)));
    assertTrue(PlayerControls.conflictsInContext(world, new Context("universal", false)));
    assertTrue(PlayerControls.conflictsInContext(world, new Context("custom", true)));
  }

  private record Context(String id, boolean active) implements IKeyConflictContext {
    @Override public boolean isActive() { return active; }
    @Override public boolean conflicts(IKeyConflictContext other) {
      return other instanceof Context c && (id.equals("universal") || id.equals(c.id));
    }
  }

  @Test
  void hostileSoundsWarnAndUnknownDamageDoesNotCauseBlindRetreat() {
    assertEquals(SoundPolicy.Tier.WARN,
        SoundPolicy.classify("mod:attack", "HOSTILE", 5, false, List.of(), List.of(), List.of()));
    assertEquals(SoundPolicy.Tier.IGNORE,
        SoundPolicy.classify("mod:attack", "HOSTILE", 5, false, List.of(), List.of(), List.of("mod:attack")));
    assertEquals(SoundPolicy.Tier.IGNORE,
        SoundPolicy.classify("mod:attack", "HOSTILE", 9, false, List.of(), List.of(), List.of()));
    assertEquals("REPORT", SoundReflex.chooseResponse("RETREAT", false));
    assertEquals("RETREAT", SoundReflex.chooseResponse(null, true));
    assertEquals("SHIELD", SoundReflex.chooseResponse("SHIELD", true));
    assertTrue(SoundReflex.isAttackCue("minecraft:entity.skeleton.shoot"));
    assertFalse(SoundReflex.isAttackCue("minecraft:entity.skeleton.step"));
  }

  @Test
  void scaledHudUsesBothFreeCoordinatesAndSafeBounds() {
    var custom = new HudPlacement("CUSTOM", 74, 95, 190, 125);
    assertEquals(new OverlayLayout.Rect(74, 95, 238, 100), custom.bounds(640, 260, 80));
    var corner = new HudPlacement("BOTTOM_RIGHT", -1, 42, 190, 100);
    assertEquals(new OverlayLayout.Rect(442, 176, 190, 80), corner.bounds(640, 260, 80));
    var below = new HudPlacement("UNDER_MINIMAP", -1, 112, 190, 100);
    assertEquals(112, below.bounds(640, 260, 80).y());
    assertEquals(0, HudPlacement.snap(3, 300));
    assertEquals(300, HudPlacement.snap(297, 300));
  }
}
