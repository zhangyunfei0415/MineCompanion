package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/** Issue 2: the cursor must be judged by the server receipt, not by the client prediction alone. */
class InventoryCursorAuthorityTest {
  @Test
  void agreeOnEmptyLetsWorldWorkStart() {
    var v = CursorAuthority.compare("", "", 40);
    assertEquals(CursorAuthority.CONFIRMED_EMPTY, v.state());
    assertTrue(v.mayProceed());
    assertFalse(v.needsResync());
    assertEquals("", v.nextAction());
    assertEquals("", CursorAuthority.refusal(v));
  }

  @Test
  void clientPredictionHoldingWhileServerClearedAsksForResyncNotStow() {
    // The deadlock in issue 2: stowing here would place a stack the server already took back.
    var v = CursorAuthority.compare("minecraft:iron_ingot#sha256:aa", "", 900);
    assertEquals(CursorAuthority.CURSOR_UNVERIFIED, v.state());
    assertFalse(v.mayProceed());
    assertTrue(v.needsResync());
    assertEquals("resync_inventory", v.nextAction());
    String refusal = CursorAuthority.refusal(v);
    assertTrue(refusal.startsWith("[CURSOR_UNVERIFIED]"), refusal);
    assertTrue(refusal.contains("resync_inventory"), refusal);
    assertTrue(refusal.contains("不要 stow_cursor"), refusal);
  }

  @Test
  void clientEmptyWhileServerStillHoldsNeverAssumesTheItemsVanished() {
    var v = CursorAuthority.compare("", "minecraft:oak_log#sha256:bb", 300);
    assertEquals(CursorAuthority.CURSOR_UNVERIFIED, v.state());
    assertFalse(v.mayProceed());
    assertEquals("resync_inventory", v.nextAction());
    assertTrue(CursorAuthority.refusal(v).contains("服务器回执仍持有"));
  }

  @Test
  void matchingNonEmptyStacksRefuseWorldWorkAndAskForStow() {
    var v = CursorAuthority.compare("minecraft:stone#sha256:cc", "minecraft:stone#sha256:cc", 100);
    assertEquals(CursorAuthority.CONFIRMED_HELD, v.state());
    assertFalse(v.mayProceed());
    assertFalse(v.needsResync());
    assertEquals("stow_cursor", v.nextAction());
    assertEquals("[CURSOR_OCCUPIED] 鼠标持有物品，请先stow_cursor再开始世界作业", CursorAuthority.refusal(v));
  }

  @Test
  void mismatchedContentsAreUnverifiedRatherThanSilentlyTrusted() {
    var v = CursorAuthority.compare("minecraft:dirt#sha256:dd", "minecraft:dirt#sha256:ee", 100);
    assertEquals(CursorAuthority.CURSOR_UNVERIFIED, v.state());
    assertTrue(v.needsResync());
    assertTrue(v.detail().contains("不一致"));
  }

  @Test
  void aStaleServerReceiptCannotOverturnAHeldClientStack() {
    var held = CursorAuthority.compare("minecraft:coal#sha256:ff", "", CursorAuthority.FRESH_MILLIS + 1);
    assertEquals(CursorAuthority.CONFIRMED_HELD, held.state());
    assertEquals("stow_cursor", held.nextAction());
    var fresh = CursorAuthority.compare("minecraft:coal#sha256:ff", "", CursorAuthority.FRESH_MILLIS);
    assertEquals(CursorAuthority.CURSOR_UNVERIFIED, fresh.state());
  }

  @Test
  void missingReceiptTrustsAnEmptyClientCursorButNeverAHeldOne() {
    var empty = CursorAuthority.compare("", "", -1);
    assertEquals(CursorAuthority.CONFIRMED_EMPTY, empty.state());
    assertTrue(empty.mayProceed());
    var held = CursorAuthority.compare("minecraft:apple#sha256:11", "", -1);
    assertEquals(CursorAuthority.CONFIRMED_HELD, held.state());
    assertFalse(held.mayProceed());
    assertEquals("stow_cursor", held.nextAction());
  }

  @Test
  void nullFingerprintsAreTreatedAsEmptyInsteadOfThrowing() {
    var v = CursorAuthority.compare(null, null, -1);
    assertEquals(CursorAuthority.CONFIRMED_EMPTY, v.state());
    assertTrue(v.mayProceed());
  }
}
