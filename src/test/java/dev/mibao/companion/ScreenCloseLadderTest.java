package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/** Issue 2: closing a screen splits into three levels instead of one blanket refusal. */
class ScreenCloseLadderTest {
  private static final ScreenCloseLadder.Facts CONTAINER_SYNCED_EMPTY =
      new ScreenCloseLadder.Facts(true, true, true, true, false, false, false, 10, 0);

  @Test
  void noScreenAndNonItemScreensCloseLocallyWithoutServerState() {
    var none =
        ScreenCloseLadder.classify(
            new ScreenCloseLadder.Facts(false, false, false, false, false, false, false, 0, 0));
    assertEquals(ScreenCloseLadder.LOCAL_ONLY, none.level());
    assertTrue(none.mayClose());
    var chat =
        ScreenCloseLadder.classify(
            new ScreenCloseLadder.Facts(true, false, false, false, false, false, false, 0, 0));
    assertEquals(ScreenCloseLadder.LOCAL_ONLY, chat.level());
    assertTrue(chat.mayClose(), "a chat screen must not be blocked by container bookkeeping");
  }

  @Test
  void anUnsyncedMenuIsPendingRatherThanBlockingForever() {
    var step =
        ScreenCloseLadder.classify(
            new ScreenCloseLadder.Facts(true, true, false, true, false, false, false, 10, 0));
    assertEquals(ScreenCloseLadder.PENDING_TRANSACTION, step.level());
    assertFalse(step.mayClose());
    assertTrue(step.needsResync());
    assertEquals("resync_inventory", step.nextAction());
    assertTrue(ScreenCloseLadder.refusal(step).contains("resync_inventory"));
  }

  @Test
  void aHeldCursorAsksForStowInsteadOfReportingABlockingCraftGrid() {
    var step =
        ScreenCloseLadder.classify(
            new ScreenCloseLadder.Facts(true, true, true, false, false, false, false, 10, 0));
    assertEquals(ScreenCloseLadder.PENDING_TRANSACTION, step.level());
    assertFalse(step.mayClose());
    assertEquals("stow_cursor", step.nextAction());
    assertTrue(ScreenCloseLadder.refusal(step).contains("[PENDING_TRANSACTION]"));
  }

  @Test
  void aSyncedContainerWithAnEmptyCursorAndRoomCloses() {
    var step = ScreenCloseLadder.classify(CONTAINER_SYNCED_EMPTY);
    assertEquals(ScreenCloseLadder.MANAGED, step.level());
    assertTrue(step.mayClose());
    assertEquals("", ScreenCloseLadder.refusal(step));
  }

  @Test
  void inputsThatWouldNotFitRefuseTheCloseButStayManaged() {
    var step =
        ScreenCloseLadder.classify(
            new ScreenCloseLadder.Facts(true, true, true, true, true, false, true, 1, 3));
    assertEquals(ScreenCloseLadder.MANAGED, step.level());
    assertFalse(step.mayClose());
    assertTrue(step.detail().contains("背包只剩 1 个空位"), step.detail());
  }

  @Test
  void inputsThatFitOrAreNotReturnedOnlyNeedRoomWhenTheMenuReturnsThem() {
    var fits =
        ScreenCloseLadder.classify(
            new ScreenCloseLadder.Facts(true, true, true, true, true, false, true, 5, 3));
    assertTrue(fits.mayClose());
    var storage =
        ScreenCloseLadder.classify(
            new ScreenCloseLadder.Facts(true, true, true, true, true, false, false, 0, 0));
    assertTrue(storage.mayClose(), "a storage block keeps its contents, so closing is always safe");
  }

  @Test
  void aMenuThatDropsInputsOnCloseIsNeverClosedWithItemsInside() {
    // The beacon payment slot is gone for good once the screen closes.
    var step =
        ScreenCloseLadder.classify(
            new ScreenCloseLadder.Facts(true, true, true, true, true, true, false, 36, 1));
    assertEquals(ScreenCloseLadder.PENDING_TRANSACTION, step.level());
    assertFalse(step.mayClose());
    assertTrue(step.detail().contains("丢弃"), step.detail());
    assertFalse(step.needsResync(), "a resync cannot save items that closing would discard");
  }
}
