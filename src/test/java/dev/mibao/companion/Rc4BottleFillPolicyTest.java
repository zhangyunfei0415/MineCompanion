package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/** W6 rc4 bottle preflight: only explicit water sources and counted empty bottles may be used. */
class Rc4BottleFillPolicyTest {
  @Test
  void existingWaterNeedsNoSourceClick() {
    var d = BottleFillPolicy.plan(3, 3, 0, false, false, true);
    assertTrue(d.ready());
    assertFalse(d.needsFill());
    assertEquals(0, d.fillCount());
  }

  @Test
  void missingWaterRequiresExplicitSourceCoordinates() {
    var d = BottleFillPolicy.plan(3, 0, 3, false, false, true);
    assertFalse(d.ready());
    assertEquals("MISSING_WATER", d.code());
  }

  @Test
  void fillsOnlyMissingBottlesWhenSourceAndEmptyBottlesAreSufficient() {
    var d = BottleFillPolicy.plan(3, 1, 2, true, true, true);
    assertTrue(d.ready());
    assertTrue(d.needsFill());
    assertEquals(2, d.fillCount());
    assertEquals("WATER_FILL", d.code());
  }

  @Test
  void blocksInvalidSourceWithoutClicking() {
    var d = BottleFillPolicy.plan(2, 0, 2, true, false, true);
    assertFalse(d.ready());
    assertEquals("WATER_SOURCE_INVALID", d.code());
  }

  @Test
  void blocksWhenEmptyBottlesOrPermissionMissing() {
    var noBottles = BottleFillPolicy.plan(3, 0, 2, true, true, true);
    assertFalse(noBottles.ready());
    assertEquals("MISSING_EMPTY_BOTTLE", noBottles.code());
    var denied = BottleFillPolicy.plan(3, 0, 3, true, true, false);
    assertFalse(denied.ready());
    assertEquals("FILL_NOT_AUTHORIZED", denied.code());
  }

  @Test
  void cauldronLevelPrecheckStopsBeforePartialClicking() {
    // Level 1 cauldron can fill one bottle; a two-bottle order must wait without clicking.
    var blocked = BottleFillPolicy.plan(2, 0, 2, true, true, true, 1);
    assertFalse(blocked.ready());
    assertEquals("WATER_SOURCE_INSUFFICIENT", blocked.code());
    assertEquals(0, blocked.fillCount());
    var enough = BottleFillPolicy.plan(2, 0, 2, true, true, true, 2);
    assertTrue(enough.ready());
    assertEquals(2, enough.fillCount());
  }
}
