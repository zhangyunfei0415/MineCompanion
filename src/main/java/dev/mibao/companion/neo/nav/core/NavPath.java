package dev.mibao.companion.neo.nav.core;

import java.util.Arrays;
import java.util.NoSuchElementException;
import java.util.Objects;

/**
 * Immutable planned navigation path containing packed node keys, per-segment {@link MoveAction}s,
 * and segment tick costs.
 */
public record NavPath(
    long[] nodeKeys,
    MoveAction[] actions,
    double[] segmentCosts,
    int nodesExpanded,
    PlanStatus status) {

  public static final NavPath EMPTY_FAILED =
      new NavPath(new long[0], new MoveAction[0], new double[0], 0, PlanStatus.FAILED);

  public NavPath {
    Objects.requireNonNull(nodeKeys, "nodeKeys");
    Objects.requireNonNull(actions, "actions");
    Objects.requireNonNull(segmentCosts, "segmentCosts");
    Objects.requireNonNull(status, "status");
    nodeKeys = nodeKeys.clone();
    actions = actions.clone();
    segmentCosts = segmentCosts.clone();
    if (nodeKeys.length == 0) {
      if (actions.length != 0 || segmentCosts.length != 0) {
        throw new IllegalArgumentException("Empty path must have zero actions and costs");
      }
    } else if (actions.length != nodeKeys.length - 1
        || segmentCosts.length != nodeKeys.length - 1) {
      throw new IllegalArgumentException("actions and segmentCosts length must equal nodeKeys.length - 1");
    }
  }

  public int length() {
    return nodeKeys.length;
  }

  public int edgeCount() {
    return actions.length;
  }

  public boolean isEmpty() {
    return nodeKeys.length == 0;
  }

  public long src() {
    if (nodeKeys.length == 0) {
      throw new NoSuchElementException("Path is empty");
    }
    return nodeKeys[0];
  }

  public long dest() {
    if (nodeKeys.length == 0) {
      throw new NoSuchElementException("Path is empty");
    }
    return nodeKeys[nodeKeys.length - 1];
  }

  public boolean containsKey(long key) {
    return indexOf(key) >= 0;
  }

  public int indexOf(long key) {
    for (int i = 0; i < nodeKeys.length; i++) {
      if (nodeKeys[i] == key) {
        return i;
      }
    }
    return -1;
  }

  public double totalCost() {
    double sum = 0.0;
    for (double c : segmentCosts) {
      sum += c;
    }
    return sum;
  }

  public NavPath cutoffFrom(int firstIdx) {
    if (firstIdx < 0 || firstIdx >= nodeKeys.length) {
      throw new IndexOutOfBoundsException("firstIdx=" + firstIdx + ", length=" + nodeKeys.length);
    }
    if (firstIdx == 0) {
      return this;
    }
    return new NavPath(
        Arrays.copyOfRange(nodeKeys, firstIdx, nodeKeys.length),
        Arrays.copyOfRange(actions, firstIdx, actions.length),
        Arrays.copyOfRange(segmentCosts, firstIdx, segmentCosts.length),
        nodesExpanded,
        status);
  }

  /**
   * Splices {@code suffix} onto {@code this}.
   *
   * <p>When {@code allowOverlapCutoff} is {@code false}, {@code suffix.src()} must equal {@code
   * this.dest()} (direct concatenation). When {@code allowOverlapCutoff} is {@code true}, the
   * earliest prefix index {@code i >= minPrefixCursor} whose node appears in {@code suffix} is used
   * as the splice point, discarding any skipped tail of {@code this} and prefix of {@code suffix}.
   */
  public NavPath spliceWith(NavPath suffix, int minPrefixCursor, boolean allowOverlapCutoff) {
    Objects.requireNonNull(suffix, "suffix");
    if (this.isEmpty()) {
      return suffix;
    }
    if (suffix.isEmpty()) {
      return this;
    }
    int startCursor = Math.max(0, Math.min(minPrefixCursor, nodeKeys.length - 1));

    int prefixJoinIdx = -1;
    int suffixJoinIdx = -1;

    if (!allowOverlapCutoff) {
      if (suffix.src() != this.dest()) {
        throw new IllegalArgumentException(
            "Direct splice requires suffix.src() == this.dest(), got "
                + NavPos.format(suffix.src())
                + " vs "
                + NavPos.format(this.dest()));
      }
      prefixJoinIdx = this.nodeKeys.length - 1;
      suffixJoinIdx = 0;
    } else {
      for (int i = startCursor; i < this.nodeKeys.length; i++) {
        int j = suffix.indexOf(this.nodeKeys[i]);
        if (j >= 0) {
          prefixJoinIdx = i;
          suffixJoinIdx = j;
          break;
        }
      }
      if (prefixJoinIdx < 0) {
        throw new IllegalArgumentException("No overlapping splice node found from cursor " + startCursor);
      }
    }

    int prefixEdges = prefixJoinIdx;
    int suffixEdges = (suffix.nodeKeys.length - 1) - suffixJoinIdx;
    int totalNodes = prefixEdges + 1 + suffixEdges;
    long[] outKeys = new long[totalNodes];
    MoveAction[] outActions = new MoveAction[totalNodes - 1];
    double[] outCosts = new double[totalNodes - 1];

    System.arraycopy(this.nodeKeys, 0, outKeys, 0, prefixJoinIdx + 1);
    System.arraycopy(this.actions, 0, outActions, 0, prefixEdges);
    System.arraycopy(this.segmentCosts, 0, outCosts, 0, prefixEdges);

    if (suffixEdges > 0) {
      System.arraycopy(
          suffix.nodeKeys, suffixJoinIdx + 1, outKeys, prefixJoinIdx + 1, suffixEdges);
      System.arraycopy(
          suffix.actions, suffixJoinIdx, outActions, prefixEdges, suffixEdges);
      System.arraycopy(
          suffix.segmentCosts, suffixJoinIdx, outCosts, prefixEdges, suffixEdges);
    }

    return new NavPath(
        outKeys,
        outActions,
        outCosts,
        this.nodesExpanded + suffix.nodesExpanded,
        suffix.status);
  }
}
