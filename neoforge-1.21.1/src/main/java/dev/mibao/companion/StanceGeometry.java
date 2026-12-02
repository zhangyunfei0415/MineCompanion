package dev.mibao.companion;

import java.util.List;

/**
 * Which stance cells around an interaction target are worth trying, and how far they reach.
 *
 * <p>A tall multi-block machine is a normal base fixture, but the stance search used to look only at
 * {@code -4..+3} on Y and measure distance horizontally. A player standing on the floor two blocks
 * below an alloy smelter therefore looked infinitely far away. The rules here are pure arithmetic so
 * they can be tested without a client.
 */
public final class StanceGeometry {
  /** Hard cap on the vertical offset asked of the search, above and below. */
  public static final int MAX_UP = 6;

  /** Floor offset kept from the original behaviour: a player can drop a little, not much. */
  public static final int MAX_DOWN = 6;

  private StanceGeometry() {}

  /**
   * Vertical interaction offset ceiling for a target of the given height.
   *
   * @param blockHeight {@code BlockState.getShape(...).max(Y)}; the full-block height is 1.0
   * @return how many blocks above the target the search may look, clamped to 0..{@link #MAX_UP}
   */
  public static int upOffset(double blockHeight) {
    double height = Double.isFinite(blockHeight) && blockHeight > 0 ? blockHeight : 1.0;
    // A machine N blocks tall occupies N cells above its base, so a player must be able to look one
    // cell past the top face; the two-block baseline normal machines need is the floor of that.
    int wanted = (int) Math.ceil(Math.min(MAX_UP - 1, Math.max(1.0, height))) + 1;
    return Math.max(0, Math.min(MAX_UP, wanted));
  }

  /**
   * Effective vertical range after combining the block height with a caller's request.
   *
   * @param minDy requested floor offset (negative)
   * @param maxDy requested ceiling offset (positive)
   * @param blockHeight target's shape height
   * @return two-element array {@code [minDy, maxDy]} clamped to the supported window
   */
  public static int[] verticalRange(int minDy, int maxDy, double blockHeight) {
    int floor = Math.max(-MAX_DOWN, Math.min(0, minDy));
    int ceiling = Math.max(0, Math.min(MAX_UP, Math.max(maxDy, upOffset(blockHeight))));
    return new int[] {floor, ceiling};
  }

  /**
   * Whether a candidate cell's vertical offset is inside the interaction window.
   *
   * @param dy candidate Y minus target Y
   * @param blockHeight target's shape height
   * @return true when the offset is reachable
   */
  public static boolean withinWindow(int dy, double blockHeight) {
    int[] range = verticalRange(-MAX_DOWN, 0, blockHeight);
    return dy >= range[0] && dy <= range[1];
  }

  /**
   * True distance from the player to a candidate stance, counting height.
   *
   * <p>The horizontal-only measure made a cell directly above the player look as close as the one
   * they stand in, so the "nearest" cell in a failure report could be metres of climbing away.
   *
   * @param footX candidate stance centre X
   * @param footY candidate stance foot Y
   * @param footZ candidate stance centre Z
   * @param playerX player X
   * @param playerY player feet Y
   * @param playerZ player Z
   * @return Euclidean distance
   */
  public static double distance(
      double footX, double footY, double footZ, double playerX, double playerY, double playerZ) {
    double dx = footX - playerX, dy = footY - playerY, dz = footZ - playerZ;
    return Math.sqrt(dx * dx + dy * dy + dz * dz);
  }

  /**
   * Hint explaining why a stance search failed and what to do instead.
   *
   * @param scanned cells examined
   * @param standCells cells a player could stand in
   * @param visibleFromStand standing cells with line of sight
   * @param maxRadius radius the search used
   * @return one actionable Chinese sentence
   */
  public static String failureHint(int scanned, int standCells, int visibleFromStand, int maxRadius) {
    if (scanned == 0) return "未扫描任何站位，请先确认目标区块已加载。";
    if (standCells == 0)
      return "目标 "
          + (maxRadius * 2 + 1)
          + "×"
          + (maxRadius * 2 + 1)
          + " 范围内没有可站立格（四周被方块或危险占据）；先清出一格落脚点，或改用 go_to 靠近后再交互。";
    if (visibleFromStand == 0)
      return "有 "
          + standCells
          + " 个可站立格但都被遮挡；拆掉正对目标的一格方块，或从侧面靠近后重试。";
    return "";
  }

  /**
   * Where the highest interaction face is and how to raise the eye line to it.
   *
   * @param targetY the target block's own Y
   * @param blockHeight target's shape height, in blocks
   * @param playerFeetY the player's current feet Y
   * @return one actionable Chinese sentence naming the top face and the stance height to build
   */
  public static String scaffoldHint(int targetY, double blockHeight, int playerFeetY) {
    double height = Double.isFinite(blockHeight) && blockHeight > 0 ? blockHeight : 1.0;
    int topY = targetY + Math.max(1, (int) Math.ceil(Math.min(MAX_UP, height)));
    String face = "目标最高交互面在 y=" + topY + "（方块 y=" + targetY + "，高 " + height + "）";
    // Standing inside the window does not mean the machine is visible: the search runs this hint
    // only after it found no stance with line of sight, so claiming "same height, can interact"
    // contradicts the occlusion reason printed just before it and sends the model to retry blind.
    if (playerFeetY >= targetY - MAX_DOWN && playerFeetY <= topY)
      return face + "；站位高度已在可交互范围内，失败原因是视线被挡，先清出正对目标的视线再试。";
    if (playerFeetY < targetY - MAX_DOWN)
      return face
          + "；你脚下 y="
          + playerFeetY
          + " 太低，先垫到 y="
          + Math.max(targetY - 1, playerFeetY)
          + "~"
          + topY
          + "（垫脚方块或楼梯）再用侧面命中。";
    return face + "；你脚下 y=" + playerFeetY + " 太高，下到 y=" + topY + "~" + (targetY + 1) + " 再试。";
  }

  /**
   * Ordered probe directions for the side-hit fallback: aim at the target's own faces instead of
   * requiring a clear line to its centre.
   *
   * @return directions to try, nearest-to-player judgement left to the caller
   */
  public static List<String> sideHitOrder() {
    return List.of("north", "south", "east", "west", "up", "down");
  }
}
