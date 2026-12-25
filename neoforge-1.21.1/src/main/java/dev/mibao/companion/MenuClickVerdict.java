package dev.mibao.companion;

import java.util.List;

/**
 * Pure business-conservation classifier for container QUICK_MOVE, PICKUP, and SWAP receipts. Zero
 * {@code net.minecraft.*} dependencies.
 */
public final class MenuClickVerdict {
  public enum MenuKind {
    TWO_PARTITION_STORAGE,
    CRAFTING_RESULT,
    FURNACE_OR_MERCHANT_RESULT,
    KNOWN_INVENTORY_OR_INPUT,
    UNKNOWN_MENU
  }

  public enum Status {
    VERIFIED,
    NO_EFFECT,
    DESTINATION_FULL,
    UNVERIFIED
  }

  public record SlotSnap(
      int index,
      boolean playerPartition,
      boolean resultSlot,
      String strictKey,
      int count,
      int maxStack) {
    public boolean isEmpty() {
      return count <= 0 || strictKey == null || strictKey.isEmpty();
    }

    public boolean sameKey(SlotSnap other) {
      if (isEmpty() && (other == null || other.isEmpty())) return true;
      if (isEmpty() || other == null || other.isEmpty()) return false;
      return strictKey.equals(other.strictKey);
    }

    public boolean exactEqual(SlotSnap other) {
      if (isEmpty() && (other == null || other.isEmpty())) return true;
      if (isEmpty() || other == null || other.isEmpty()) return false;
      return count == other.count && strictKey.equals(other.strictKey);
    }
  }

  public record Result(
      Status status, int actualMoved, int remaining, String reasonCode, String summary) {}

  public static Result classifyQuickMove(
      MenuKind kind,
      int clickedSlot,
      List<SlotSnap> prior,
      List<SlotSnap> after,
      SlotSnap priorCursor,
      SlotSnap afterCursor,
      boolean hasFullFreshSnapshot,
      boolean destinationHasCapacity) {
    if (prior == null
        || after == null
        || prior.size() != after.size()
        || clickedSlot < 0
        || clickedSlot >= prior.size()) {
      return new Result(
          Status.UNVERIFIED,
          -1,
          -1,
          "[MENU_SYNC_MISMATCH]",
          "部分完成：菜单快照大小变化或槽位越界，无法核验实际转移量。");
    }
    SlotSnap pSrc = prior.get(clickedSlot);
    SlotSnap aSrc = after.get(clickedSlot);
    boolean cursorUnchanged =
        priorCursor != null && afterCursor != null && priorCursor.exactEqual(afterCursor);
    String key = pSrc.strictKey();
    int srcDrop = pSrc.isEmpty() ? 0 : (pSrc.count() - (pSrc.sameKey(aSrc) ? aSrc.count() : 0));

    return switch (kind) {
      case TWO_PARTITION_STORAGE -> {
        boolean srcIsPlayer = pSrc.playerPartition();
        int srcPartDrop =
            partitionCount(prior, srcIsPlayer, key) - partitionCount(after, srcIsPlayer, key);
        int destPartGain =
            partitionCount(after, !srcIsPlayer, key) - partitionCount(prior, !srcIsPlayer, key);
        if (cursorUnchanged && srcDrop > 0 && srcPartDrop == srcDrop && destPartGain == srcDrop) {
          int rem = pSrc.sameKey(aSrc) ? aSrc.count() : 0;
          yield new Result(
              Status.VERIFIED,
              srcDrop,
              rem,
              "NONE",
              "成功：快捷转移已由服务器快照核验，实际转移 " + srcDrop + " 件，源槽剩余 " + rem + " 件。");
        }
        if (srcDrop == 0 && srcPartDrop == 0 && destPartGain == 0 && cursorUnchanged) {
          if (!hasFullFreshSnapshot) {
            yield new Result(
                Status.UNVERIFIED,
                -1,
                pSrc.count(),
                "[MENU_SYNC_PENDING]",
                "部分完成：尚未取得完整新快照，暂无法确认转移是否生效。");
          }
          if (!destinationHasCapacity) {
            yield new Result(
                Status.DESTINATION_FULL,
                0,
                pSrc.count(),
                "[QUICK_MOVE_NO_EFFECT] [DESTINATION_FULL]",
                "部分完成：[QUICK_MOVE_NO_EFFECT] [DESTINATION_FULL] 槽位未变化（目标容器已满，actual_moved=0）。");
          }
          yield new Result(
              Status.NO_EFFECT,
              0,
              pSrc.count(),
              "[QUICK_MOVE_NO_EFFECT]",
              "部分完成：[QUICK_MOVE_NO_EFFECT] 服务器确认槽位未变化（actual_moved=0；目标容器可能不支持 Shift 转移）。");
        }
        yield new Result(
            Status.UNVERIFIED,
            -1,
            pSrc.sameKey(aSrc) ? aSrc.count() : 0,
            "[QUICK_MOVE_UNVERIFIED]",
            "部分完成：观测到非守恒变化（src_drop="
                + srcDrop
                + ", src_net_drop="
                + srcPartDrop
                + ", dest_net_gain="
                + destPartGain
                + "），请重新观察实际库存。");
      }
      case CRAFTING_RESULT -> {
        int playerGain = partitionCount(after, true, key) - partitionCount(prior, true, key);
        int gridDrop = nonPlayerNonResultDropTotal(prior, after);
        if (cursorUnchanged && !pSrc.isEmpty() && playerGain > 0 && gridDrop > 0) {
          yield new Result(
              Status.VERIFIED,
              playerGain,
              aSrc.sameKey(pSrc) ? aSrc.count() : 0,
              "NONE",
              "成功：快捷合成已由服务器核验，背包严格新增产物 " + playerGain + " 件，原料槽消耗 " + gridDrop + " 件。");
        }
        if (playerGain == 0 && gridDrop == 0 && cursorUnchanged) {
          if (!hasFullFreshSnapshot) {
            yield new Result(
                Status.UNVERIFIED,
                -1,
                pSrc.count(),
                "[MENU_SYNC_PENDING]",
                "部分完成：尚未取得完整新快照，暂无法确认合成结果。");
          }
          yield new Result(
              Status.NO_EFFECT,
              0,
              pSrc.count(),
              "[QUICK_MOVE_NO_EFFECT]",
              "部分完成：[QUICK_MOVE_NO_EFFECT] 合成输出与原料均未变化（actual_moved=0）。");
        }
        yield new Result(
            Status.UNVERIFIED,
            -1,
            pSrc.count(),
            "[QUICK_MOVE_UNVERIFIED]",
            "部分完成：观测到产物差额 player_gain=" + playerGain + "，原料减少=" + gridDrop + "，无法完全归因，请重新观察。");
      }
      case FURNACE_OR_MERCHANT_RESULT -> {
        int playerGain = partitionCount(after, true, key) - partitionCount(prior, true, key);
        int nonPlayerDrop = nonPlayerDropTotal(prior, after);
        if (cursorUnchanged && !pSrc.isEmpty() && playerGain > 0 && (srcDrop > 0 || nonPlayerDrop > 0)) {
          yield new Result(
              Status.VERIFIED,
              playerGain,
              aSrc.sameKey(pSrc) ? aSrc.count() : 0,
              "NONE",
              "成功：结果槽快捷取出已核验，背包新增 " + playerGain + " 件。");
        }
        if (playerGain == 0 && srcDrop == 0 && nonPlayerDrop == 0 && cursorUnchanged) {
          if (!hasFullFreshSnapshot) {
            yield new Result(
                Status.UNVERIFIED, -1, pSrc.count(), "[MENU_SYNC_PENDING]", "部分完成：等待完整新快照。");
          }
          yield new Result(
              Status.NO_EFFECT,
              0,
              pSrc.count(),
              "[QUICK_MOVE_NO_EFFECT]",
              "部分完成：[QUICK_MOVE_NO_EFFECT] 结果槽未变化（actual_moved=0）。");
        }
        yield new Result(
            Status.UNVERIFIED,
            -1,
            pSrc.count(),
            "[QUICK_MOVE_UNVERIFIED]",
            "部分完成：结果槽差额未完全匹配（player_gain=" + playerGain + ", src_drop=" + srcDrop + "）。");
      }
      case KNOWN_INVENTORY_OR_INPUT -> {
        int totalBefore = totalCount(prior, key);
        int totalAfter = totalCount(after, key);
        boolean slotChanged = !pSrc.exactEqual(aSrc);
        int gainedElsewhere = 0;
        for (int i = 0; i < prior.size(); i++) {
          if (i == clickedSlot) continue;
          int diff =
              (after.get(i).sameKey(pSrc) ? after.get(i).count() : 0)
                  - (prior.get(i).sameKey(pSrc) ? prior.get(i).count() : 0);
          if (diff > 0) gainedElsewhere += diff;
        }
        if (cursorUnchanged && srcDrop > 0 && totalBefore == totalAfter && gainedElsewhere == srcDrop) {
          int rem = pSrc.sameKey(aSrc) ? aSrc.count() : 0;
          yield new Result(
              Status.VERIFIED,
              srcDrop,
              rem,
              "NONE",
              "成功：槽位转移已核验，实际移动 " + srcDrop + " 件，源槽剩余 " + rem + " 件。");
        }
        if (!slotChanged && cursorUnchanged && totalBefore == totalAfter) {
          if (!hasFullFreshSnapshot) {
            yield new Result(
                Status.UNVERIFIED, -1, pSrc.count(), "[MENU_SYNC_PENDING]", "部分完成：等待完整新快照。");
          }
          yield new Result(
              Status.NO_EFFECT,
              0,
              pSrc.count(),
              "[QUICK_MOVE_NO_EFFECT]",
              "部分完成：[QUICK_MOVE_NO_EFFECT] 源槽未变化（actual_moved=0）。");
        }
        yield new Result(
            Status.UNVERIFIED,
            -1,
            pSrc.sameKey(aSrc) ? aSrc.count() : 0,
            "[QUICK_MOVE_UNVERIFIED]",
            "部分完成：槽位变化不满足守恒（src_drop=" + srcDrop + ", gained=" + gainedElsewhere + "）。");
      }
      case UNKNOWN_MENU -> new Result(
          Status.UNVERIFIED,
          -1,
          pSrc.sameKey(aSrc) ? aSrc.count() : 0,
          "[QUICK_MOVE_UNVERIFIED]",
          "部分完成：未知容器菜单无法排除自动回填或并发变动（src_drop="
              + srcDrop
              + "）；请重新 inspect_gui 核对实际数量。");
    };
  }

  public static Result classifyPickup(
      int clickedSlot,
      SlotSnap priorTarget,
      SlotSnap afterTarget,
      SlotSnap priorCursor,
      SlotSnap afterCursor,
      boolean hasFullFreshSnapshot) {
    boolean targetChanged = !priorTarget.exactEqual(afterTarget);
    boolean cursorChanged = !priorCursor.exactEqual(afterCursor);
    if (targetChanged || cursorChanged) {
      return new Result(
          Status.VERIFIED,
          -1,
          afterTarget.count(),
          "NONE",
          "成功：槽位与鼠标物品变化已由服务器同步核对；生产完成需再检查产物。");
    }
    if (!hasFullFreshSnapshot) {
      return new Result(
          Status.UNVERIFIED, -1, priorTarget.count(), "[MENU_SYNC_PENDING]", "部分完成：等待目标槽与鼠标新快照。");
    }
    return new Result(
        Status.NO_EFFECT,
        0,
        priorTarget.count(),
        "[NO_EFFECT]",
        "部分完成：服务器确认目标槽与鼠标没有变化，请检查物品、槽位条件或机器适配。");
  }

  public static Result classifySwap(
      int clickedSlot,
      SlotSnap priorTarget,
      SlotSnap afterTarget,
      SlotSnap priorHotbar,
      SlotSnap afterHotbar,
      SlotSnap priorCursor,
      SlotSnap afterCursor,
      boolean hasFullFreshSnapshot) {
    boolean targetChanged = !priorTarget.exactEqual(afterTarget);
    boolean hotbarChanged = !priorHotbar.exactEqual(afterHotbar);
    boolean cursorUnchanged = priorCursor.exactEqual(afterCursor);
    if (cursorUnchanged && (targetChanged || hotbarChanged)) {
      return new Result(
          Status.VERIFIED,
          -1,
          afterTarget.count(),
          "NONE",
          "成功：快捷栏交换已由服务器同步核对。");
    }
    if (!hasFullFreshSnapshot) {
      return new Result(
          Status.UNVERIFIED, -1, priorTarget.count(), "[MENU_SYNC_PENDING]", "部分完成：等待交换槽位新快照。");
    }
    return new Result(
        Status.NO_EFFECT,
        0,
        priorTarget.count(),
        "[NO_EFFECT]",
        "部分完成：服务器确认目标槽与快捷栏槽没有变化。");
  }

  private static int partitionCount(List<SlotSnap> snaps, boolean playerPartition, String key) {
    if (key == null || key.isEmpty()) return 0;
    int total = 0;
    for (SlotSnap s : snaps) {
      if (s.playerPartition() == playerPartition && !s.resultSlot() && key.equals(s.strictKey())) {
        total += s.count();
      }
    }
    return total;
  }

  private static int totalCount(List<SlotSnap> snaps, String key) {
    if (key == null || key.isEmpty()) return 0;
    int total = 0;
    for (SlotSnap s : snaps) {
      if (key.equals(s.strictKey())) total += s.count();
    }
    return total;
  }

  private static int nonPlayerNonResultDropTotal(List<SlotSnap> prior, List<SlotSnap> after) {
    int total = 0;
    for (int i = 0; i < prior.size(); i++) {
      SlotSnap p = prior.get(i);
      SlotSnap a = after.get(i);
      if (!p.playerPartition() && !p.resultSlot() && !p.isEmpty()) {
        int drop = p.count() - (p.sameKey(a) ? a.count() : 0);
        if (drop > 0) total += drop;
      }
    }
    return total;
  }

  private static int nonPlayerDropTotal(List<SlotSnap> prior, List<SlotSnap> after) {
    int total = 0;
    for (int i = 0; i < prior.size(); i++) {
      SlotSnap p = prior.get(i);
      SlotSnap a = after.get(i);
      if (!p.playerPartition() && !p.isEmpty()) {
        int drop = p.count() - (p.sameKey(a) ? a.count() : 0);
        if (drop > 0) total += drop;
      }
    }
    return total;
  }

  private MenuClickVerdict() {}
}
