package dev.mibao.companion;

/**
 * Reconciles the client's held-item stack with the last server receipt.
 *
 * <p>The false {@code CURSOR_OCCUPIED} deadlock in issue 2 comes from trusting one source. The
 * client's {@code AbstractContainerMenu.getCarried()} is a prediction; the server's
 * {@code ClientboundContainerSetSlotPacket} for slot -1 is the authority. When they disagree the
 * honest answer is "unverified, resync first" — never "stow it", because stowing a stack the server
 * already reclaimed would invent items.
 *
 * <p>Fingerprints are {@code ""} for an empty stack and a stable item string otherwise, so this
 * class needs no Minecraft types.
 */
public final class CursorAuthority {
  /** Both sources agree the cursor is empty. */
  public static final String CONFIRMED_EMPTY = "CONFIRMED_EMPTY";

  /** Both sources agree something is held; stowing is legitimate. */
  public static final String CONFIRMED_HELD = "CONFIRMED_HELD";

  /** The two sources disagree, or only one is available and it is stale. */
  public static final String CURSOR_UNVERIFIED = "CURSOR_UNVERIFIED";

  /** A server cursor receipt older than this is not trusted to overturn the client's stack. */
  public static final long FRESH_MILLIS = 5_000L;

  /**
   * One reconciliation result.
   *
   * @param state {@link #CONFIRMED_EMPTY}, {@link #CONFIRMED_HELD} or {@link #CURSOR_UNVERIFIED}
   * @param mayProceed whether world work may start without further observation
   * @param needsResync whether a bounded inventory resync should be requested first
   * @param nextAction the tool to call next, or an empty string when nothing is needed
   * @param detail one Chinese sentence explaining the disagreement
   */
  public record Verdict(
      String state, boolean mayProceed, boolean needsResync, String nextAction, String detail) {}

  /**
   * Compares the two cursor sources.
   *
   * @param clientFingerprint what {@code getCarried()} shows, {@code ""} when empty
   * @param serverFingerprint what the last server receipt shows, {@code ""} when unknown or empty
   * @param serverAgeMillis age of that receipt; negative when no receipt arrived yet
   * @return the reconciliation verdict
   */
  public static Verdict compare(
      String clientFingerprint, String serverFingerprint, long serverAgeMillis) {
    String client = clientFingerprint == null ? "" : clientFingerprint;
    String server = serverFingerprint == null ? "" : serverFingerprint;
    if (serverAgeMillis < 0)
      return client.isEmpty()
          ? new Verdict(
              CONFIRMED_EMPTY, true, false, "", "尚无服务器光标回执，客户端光标为空，按空处理")
          : new Verdict(
              CONFIRMED_HELD, false, false, "stow_cursor", "尚无服务器光标回执，但客户端仍持有物品");
    if (client.isEmpty() && server.isEmpty())
      return new Verdict(CONFIRMED_EMPTY, true, false, "", "");
    if (client.isEmpty())
      return new Verdict(
          CURSOR_UNVERIFIED,
          false,
          true,
          "resync_inventory",
          "客户端光标为空，但服务器回执仍持有被解除的物品；先重同步，不要开始世界作业");
    if (server.isEmpty())
      return serverAgeMillis <= FRESH_MILLIS
          ? new Verdict(
              CURSOR_UNVERIFIED,
              false,
              true,
              "resync_inventory",
              "客户端预测仍持有物品，但服务器已清空光标；重同步确认前不要 stow_cursor，否则会重复放置")
          : new Verdict(
              CONFIRMED_HELD,
              false,
              false,
              "stow_cursor",
              "服务器光标回执已过时，按客户端持有的物品处理");
    if (client.equals(server)) return new Verdict(CONFIRMED_HELD, false, false, "stow_cursor", "");
    return new Verdict(
        CURSOR_UNVERIFIED,
        false,
        true,
        "resync_inventory",
        "客户端与服务器对鼠标物品的内容不一致；先重同步再决定是否收回");
  }

  /**
   * Model-facing refusal for a verdict that stopped world work.
   *
   * @param verdict the reconciliation verdict
   * @return an empty string when work may proceed, otherwise one bracketed refusal sentence
   */
  public static String refusal(Verdict verdict) {
    if (verdict.mayProceed()) return "";
    if (CONFIRMED_HELD.equals(verdict.state()))
      return "[CURSOR_OCCUPIED] 鼠标持有物品，请先stow_cursor再开始世界作业";
    String detail = verdict.detail().isBlank() ? "" : "：" + verdict.detail();
    return "[CURSOR_UNVERIFIED]" + detail + "；请先 " + verdict.nextAction() + " 后重试，不要 stow_cursor";
  }

  private CursorAuthority() {}
}
