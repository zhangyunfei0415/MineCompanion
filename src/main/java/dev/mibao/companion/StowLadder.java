package dev.mibao.companion;

import java.util.List;

/**
 * Deterministic fallback order for putting the held stack down, and an idempotent attempt report.
 *
 * <p>Issue 2 ends with {@code stow_cursor} failing outright when no empty slot fits the whole stack.
 * The fallback is a fixed ladder — merge into a matching partial stack, then any empty player slot,
 * then the original slot — so a retry after a partial success finishes the job instead of redoing
 * it. Dropping on the ground stays out of the ladder unless the caller explicitly allows it, because
 * a dropped stack is unrecoverable in the general case.
 */
public final class StowLadder {
  /** Merge into a same-item partial stack; the cheapest outcome and never invents a slot. */
  public static final String MERGE = "merge";

  /** Put the stack into an empty player slot. */
  public static final String EMPTY_SLOT = "empty_slot";

  /** Return the stack to the slot it came from, when that slot is still free. */
  public static final String ORIGIN = "origin";

  /** Drop it on the ground; only offered when {@code allowDrop} is on. */
  public static final String DROP = "drop";

  /** Nothing can receive the stack. */
  public static final String BLOCKED = "blocked";

  /**
   * One candidate receiver.
   *
   * @param kind {@link #MERGE}, {@link #EMPTY_SLOT}, {@link #ORIGIN} or {@link #DROP}
   * @param slot the menu slot index, or -1 for {@link #DROP}
   * @param room how many items the slot can still take
   */
  public record Option(String kind, int slot, int room) {}

  /**
   * Picks the first viable option.
   *
   * @param options candidates in the caller's preferred order
   * @param carriedCount how many items are held
   * @param allowDrop whether dropping on the ground is permitted
   * @return the selected option, or a {@link #BLOCKED} option with slot -1
   */
  public static Option choose(List<Option> options, int carriedCount, boolean allowDrop) {
    if (options != null)
      for (var o : options) {
        if (o == null) continue;
        if (DROP.equals(o.kind())) {
          if (allowDrop) return o;
          continue;
        }
        if (o.room() >= carriedCount) return o;
      }
    return new Option(BLOCKED, -1, 0);
  }

  /**
   * Picks the viable option that can take the most items when none fits the whole stack.
   *
   * <p>A vanilla left-click on a partial stack places as much as fits and leaves the remainder on
   * the cursor, so a slot with any room always makes progress. This is the deterministic fallback
   * that turns "背包满" from a dead end into bounded retries.
   *
   * @param options candidates in the caller's preferred order
   * @param allowDrop whether dropping on the ground may be used as a last resort
   * @return the option with the largest positive room, or {@link #BLOCKED} when nothing has room
   */
  public static Option bestEffort(List<Option> options, boolean allowDrop) {
    Option best = new Option(BLOCKED, -1, 0);
    if (options != null)
      for (var o : options) {
        if (o == null || DROP.equals(o.kind())) continue;
        if (o.room() > best.room()) best = o;
      }
    if (best.room() > 0) return best;
    if (allowDrop && options != null)
      for (var o : options) if (o != null && DROP.equals(o.kind())) return o;
    return best;
  }

  /**
   * Idempotent progress report for one stow attempt.
   *
   * <p>{@code attempt} increments only when this call is the one that issues a click, so a repeat
   * after an already-empty cursor reports the same number and the model can tell the difference
   * between "still needed" and "already done".
   *
   * @param attempt the attempt number this call would be, 1-based
   * @param cursorEmpty whether the cursor is already empty on both sources
   * @param done whether the stack was confirmed placed
   * @param kind which rung of the ladder was used
   * @param detail one Chinese sentence for the receipt
   */
  public record Report(int attempt, boolean cursorEmpty, boolean done, String kind, String detail) {
    /** Whether a caller should issue another click. */
    public boolean shouldRetry() {
      return !done && !cursorEmpty;
    }
  }

  /**
   * Builds the report for the current state.
   *
   * @param previousAttempt attempts already made in this task
   * @param cursorEmpty whether the cursor is confirmed empty
   * @param done whether the stack is confirmed placed
   * @param kind which rung of the ladder was used
   * @param detail free-form Chinese explanation
   * @return the report; {@code attempt} is {@code previousAttempt} when nothing was issued
   */
  public static Report report(
      int previousAttempt, boolean cursorEmpty, boolean done, String kind, String detail) {
    int attempt = cursorEmpty || done ? previousAttempt : previousAttempt + 1;
    return new Report(attempt, cursorEmpty, done, kind == null ? BLOCKED : kind, detail);
  }

  /**
   * Model-facing receipt for a stow attempt.
   *
   * @param r the report
   * @param slot the slot that received the stack, or -1
   * @return one bracketed Chinese sentence
   */
  public static String receipt(Report r, int slot) {
    if (r.done())
      return "成功：鼠标物品已放入槽位 " + slot + "（" + r.kind() + "），服务器已确认；第 " + r.attempt() + " 次尝试。";
    if (BLOCKED.equals(r.kind()))
      return "失败：[INVENTORY_FULL] 鼠标持有物品且没有能完整接收的玩家槽；未丢弃，请先腾出背包空位。第 "
          + r.attempt()
          + " 次尝试。";
    return "部分完成：收好鼠标物品已发出但服务器证据不足，保留现场，不重放。第 " + r.attempt() + " 次尝试。";
  }

  private StowLadder() {}
}
