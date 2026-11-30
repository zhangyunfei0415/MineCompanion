package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Issue 2: stowing keeps making progress and a retry after success is a no-op. */
class StowCursorIdempotentTest {
  @Test
  void aSlotThatTakesTheWholeStackWinsOverAnEarlierPartialMerge() {
    var options =
        List.of(
            new StowLadder.Option(StowLadder.MERGE, 3, 5),
            new StowLadder.Option(StowLadder.EMPTY_SLOT, 7, 64));
    var chosen = StowLadder.choose(options, 12, false);
    assertEquals(StowLadder.EMPTY_SLOT, chosen.kind());
    assertEquals(7, chosen.slot());
  }

  @Test
  void whenNothingTakesTheWholeStackTheLargestPartialMergeIsStillProgress() {
    var options =
        List.of(
            new StowLadder.Option(StowLadder.MERGE, 3, 5),
            new StowLadder.Option(StowLadder.MERGE, 9, 21));
    assertEquals(-1, StowLadder.choose(options, 40, false).slot());
    var best = StowLadder.bestEffort(options, false);
    assertEquals(9, best.slot());
    assertEquals(21, best.room());
  }

  @Test
  void droppingIsOnlyEverOfferedWhenTheCallerAllowsIt() {
    var options = List.of(new StowLadder.Option(StowLadder.DROP, -1, 64));
    assertEquals(StowLadder.BLOCKED, StowLadder.choose(options, 3, false).kind());
    assertEquals(StowLadder.DROP, StowLadder.choose(options, 3, true).kind());
    assertEquals(StowLadder.BLOCKED, StowLadder.bestEffort(options, false).kind());
    assertEquals(StowLadder.DROP, StowLadder.bestEffort(options, true).kind());
  }

  @Test
  void nothingPlaceableReportsInventoryFullWithoutClaimingSuccess() {
    var report = StowLadder.report(2, false, false, StowLadder.BLOCKED, "");
    assertEquals(3, report.attempt(), "a failed attempt that issued nothing still counts as an attempt");
    String receipt = StowLadder.receipt(report, -1);
    assertTrue(receipt.contains("[INVENTORY_FULL]"), receipt);
    assertTrue(receipt.contains("未丢弃"), receipt);
    assertTrue(receipt.contains("第 3 次尝试"), receipt);
  }

  @Test
  void aRetryAfterTheCursorIsAlreadyEmptyDoesNotIncrementTheAttempt() {
    var done = StowLadder.report(1, true, true, StowLadder.EMPTY_SLOT, "");
    assertEquals(1, done.attempt());
    assertFalse(done.shouldRetry());
    assertTrue(StowLadder.receipt(done, 12).contains("槽位 12"));
  }

  @Test
  void aPartialAttemptKeepsTheTaskAliveWithTheSameAttemptNumber() {
    var partial = StowLadder.report(2, false, false, StowLadder.MERGE, "");
    assertEquals(3, partial.attempt());
    assertTrue(partial.shouldRetry());
    String receipt = StowLadder.receipt(partial, 5);
    assertTrue(receipt.startsWith("部分完成："), receipt);
    assertTrue(receipt.contains("不重放"), receipt);
  }

  @Test
  void anAlreadyEmptyCursorIsNeverRetriedEvenWithAnUnknownKind() {
    var report = StowLadder.report(0, true, false, null, "");
    assertEquals(StowLadder.BLOCKED, report.kind());
    assertFalse(report.shouldRetry());
  }
}
