package dev.mibao.companion;

/**
 * Decides what closing the open screen actually requires.
 *
 * <p>Issue 2 reports {@code close_screen} refusing with {@code SCREEN_BLOCKING} /
 * {@code MENU_UNCONFIRMED} when nothing was wrong. The two situations are different: a local UI
 * close that only has to satisfy local preconditions, and a close that would abandon an unresolved
 * server transaction. Collapsing them into one refusal is what made the ladder feel like a deadlock.
 *
 * <p>The three levels are ordered by how much is unknown, never by severity:
 *
 * <ul>
 *   <li>{@link #LOCAL_ONLY} — no container menu is involved; closing is a purely client action.
 *   <li>{@link #MANAGED} — a container menu this code understands; closing is safe while the local
 *       preconditions hold (empty cursor, and no craft-grid items that would be dropped).
 *   <li>{@link #PENDING_TRANSACTION} — the server's view is unsettled; closing now would abandon an
 *       in-flight write, so resync first.
 * </ul>
 */
public final class ScreenCloseLadder {
  /** Closing touches no server-side menu. */
  public static final String LOCAL_ONLY = "LOCAL_ONLY";

  /** Closing is a normal container close once local preconditions hold. */
  public static final String MANAGED = "MANAGED";

  /** A server transaction has not settled; closing now would abandon it. */
  public static final String PENDING_TRANSACTION = "PENDING_TRANSACTION";

  /**
   * Facts about the open screen, gathered by the caller from the live client.
   *
   * @param hasScreen a screen is open at all
   * @param containerScreen the screen is an {@code AbstractContainerScreen}
   * @param menuSynced the server sent a complete, stable slot snapshot
   * @param cursorEmpty no item is held on the cursor
   * @param inputsHoldItems the craft grid or a menu input slot still holds items
   * @param closeDropsItems closing would discard those input items instead of returning them
   * @param closeReturnsItems the menu hands inputs back to the player when it closes
   * @param freeSlots empty player inventory slots
   * @param pendingItems items that closing would hand back
   */
  public record Facts(
      boolean hasScreen,
      boolean containerScreen,
      boolean menuSynced,
      boolean cursorEmpty,
      boolean inputsHoldItems,
      boolean closeDropsItems,
      boolean closeReturnsItems,
      int freeSlots,
      int pendingItems) {}

  /**
   * One classified close step.
   *
   * @param level {@link #LOCAL_ONLY}, {@link #MANAGED} or {@link #PENDING_TRANSACTION}
   * @param mayClose whether the close may be issued now
   * @param needsResync whether a bounded menu resync should be requested first
   * @param nextAction the tool or step to run next; empty when {@code mayClose} is true
   * @param detail one Chinese sentence naming the actual obstacle
   */
  public record Step(
      String level, boolean mayClose, boolean needsResync, String nextAction, String detail) {}

  /**
   * Classifies one close attempt.
   *
   * @param f the live facts
   * @return the classified step
   */
  public static Step classify(Facts f) {
    if (!f.hasScreen()) return new Step(LOCAL_ONLY, true, false, "", "当前没有打开的界面。");
    if (!f.containerScreen())
      return new Step(LOCAL_ONLY, true, false, "", "非物品界面，按 Esc/onClose 关闭即可。");
    if (!f.menuSynced())
      return new Step(
          PENDING_TRANSACTION,
          false,
          true,
          "resync_inventory",
          "菜单还没有稳定的服务器快照，此刻关闭会放弃未确认的写入；先 resync_inventory");
    if (!f.cursorEmpty())
      return new Step(
          PENDING_TRANSACTION,
          false,
          false,
          "stow_cursor",
          "鼠标还持有物品，关闭会把它留在界面上；先 stow_cursor");
    if (f.inputsHoldItems() && f.closeDropsItems())
      return new Step(
          PENDING_TRANSACTION,
          false,
          false,
          "先取出输入槽的物品",
          "关闭这个界面会直接丢弃输入槽里的 " + f.pendingItems() + " 件物品（例如信标的付款槽）；先把它们取回背包");
    if (f.inputsHoldItems() && f.closeReturnsItems() && f.freeSlots() < f.pendingItems())
      return new Step(
          MANAGED,
          false,
          false,
          "先腾出背包空位或清空合成栏",
          "合成栏或输入槽仍有 " + f.pendingItems() + " 件物品，关闭会退还但背包只剩 " + f.freeSlots() + " 个空位");
    return new Step(MANAGED, true, false, "", "");
  }

  /**
   * Model-facing refusal line for a step that may not close.
   *
   * @param step a step returned by {@link #classify(Facts)}
   * @return an empty string when the close may proceed
   */
  public static String refusal(Step step) {
    if (step.mayClose()) return "";
    String detail = step.detail().isBlank() ? "" : "：" + step.detail();
    String next = step.nextAction().isBlank() ? "" : "；下一步 " + step.nextAction();
    return "[" + step.level() + "]" + detail + next + "，本次未关闭界面。";
  }

  private ScreenCloseLadder() {}
}
