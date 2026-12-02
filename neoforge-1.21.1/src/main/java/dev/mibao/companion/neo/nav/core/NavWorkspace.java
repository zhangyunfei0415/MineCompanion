package dev.mibao.companion.neo.nav.core;

import java.util.Arrays;

/**
 * Self-contained, zero-GC search workspace using an open-addressed primitive hash table,
 * indexed binary min-heap, generation-counter reset, and multi-weight {@code bestSoFar} tracking.
 */
public final class NavWorkspace {
  public static final byte MODE_GROUND = 0;
  public static final byte MODE_FLYING = 1;
  public static final double[] WEIGHTS = {1.0, 1.5, 3.0};
  public static final double MIN_PROGRESS_DIST_SQ = 25.0;

  private static final int INITIAL_NODE_CAP = 4096;
  private static final int INITIAL_HASH_CAP = 8192;

  private long[] hashKeys = new long[INITIAL_HASH_CAP];
  private byte[] hashModes = new byte[INITIAL_HASH_CAP];
  private int[] hashNodeIds = new int[INITIAL_HASH_CAP];
  private int[] hashGens = new int[INITIAL_HASH_CAP];
  private int hashMask = INITIAL_HASH_CAP - 1;
  private int generation = 1;

  private long[] nodeKeys = new long[INITIAL_NODE_CAP];
  private byte[] nodeModes = new byte[INITIAL_NODE_CAP];
  private double[] gScore = new double[INITIAL_NODE_CAP];
  private double[] hScore = new double[INITIAL_NODE_CAP];
  private double[] fScore = new double[INITIAL_NODE_CAP];
  private int[] parentId = new int[INITIAL_NODE_CAP];
  private byte[] parentAction = new byte[INITIAL_NODE_CAP];
  private int[] heapIndex = new int[INITIAL_NODE_CAP];
  private int[] closedGen = new int[INITIAL_NODE_CAP];

  private int[] heap = new int[INITIAL_NODE_CAP];
  private int nodeCount = 0;
  private int heapSize = 0;

  private final int[] bestNodeIds = new int[WEIGHTS.length];
  private final double[] bestScores = new double[WEIGHTS.length];

  private int borderNodeId = -1;
  private double borderBestH = Double.POSITIVE_INFINITY;

  public void reset(double initialHeuristic) {
    if (generation == Integer.MAX_VALUE) {
      Arrays.fill(hashGens, 0);
      Arrays.fill(closedGen, 0);
      generation = 1;
    } else {
      generation++;
    }
    nodeCount = 0;
    heapSize = 0;
    Arrays.fill(bestNodeIds, -1);
    for (int i = 0; i < WEIGHTS.length; i++) {
      bestScores[i] = initialHeuristic - 1e-6;
    }
    borderNodeId = -1;
    borderBestH = Double.POSITIVE_INFINITY;
  }

  public int findNode(long key) {
    return findNode(key, MODE_GROUND);
  }

  public int findNode(long key, byte mode) {
    int slot = mixKey(key, mode) & hashMask;
    while (hashGens[slot] == generation) {
      if (hashKeys[slot] == key && hashModes[slot] == mode) {
        return hashNodeIds[slot];
      }
      slot = (slot + 1) & hashMask;
    }
    return -1;
  }

  public int getOrCreateNode(long key, double h) {
    return getOrCreateNode(key, MODE_GROUND, h);
  }

  public int getOrCreateNode(long key, byte mode, double h) {
    int slot = mixKey(key, mode) & hashMask;
    while (hashGens[slot] == generation) {
      if (hashKeys[slot] == key && hashModes[slot] == mode) {
        return hashNodeIds[slot];
      }
      slot = (slot + 1) & hashMask;
    }
    if ((nodeCount + 1) * 2 >= hashKeys.length) {
      rehash();
      slot = mixKey(key, mode) & hashMask;
      while (hashGens[slot] == generation) {
        slot = (slot + 1) & hashMask;
      }
    }
    int id = nodeCount++;
    ensureNodeCapacity(nodeCount);

    hashKeys[slot] = key;
    hashModes[slot] = mode;
    hashNodeIds[slot] = id;
    hashGens[slot] = generation;

    nodeKeys[id] = key;
    nodeModes[id] = mode;
    gScore[id] = Double.POSITIVE_INFINITY;
    hScore[id] = h;
    fScore[id] = Double.POSITIVE_INFINITY;
    parentId[id] = -1;
    parentAction[id] = -1;
    heapIndex[id] = -1;
    return id;
  }

  public boolean isClosed(int nodeId) {
    return closedGen[nodeId] == generation;
  }

  public void markClosed(int nodeId) {
    closedGen[nodeId] = generation;
  }

  public boolean isOpenEmpty() {
    return heapSize == 0;
  }

  public void pushOrDecrease(int nodeId, double newG, double newF, int parent, byte actionOrd) {
    gScore[nodeId] = newG;
    fScore[nodeId] = newF;
    parentId[nodeId] = parent;
    parentAction[nodeId] = actionOrd;
    int idx = heapIndex[nodeId];
    if (idx < 0) {
      if (heapSize >= heap.length) {
        heap = Arrays.copyOf(heap, heap.length * 2);
      }
      heap[heapSize] = nodeId;
      heapIndex[nodeId] = heapSize;
      siftUp(heapSize);
      heapSize++;
    } else {
      siftUp(idx);
    }
  }

  public int popMin() {
    int top = heap[0];
    heapIndex[top] = -1;
    heapSize--;
    if (heapSize > 0) {
      int last = heap[heapSize];
      heap[0] = last;
      heapIndex[last] = 0;
      siftDown(0);
    }
    return top;
  }

  public long nodeKey(int nodeId) {
    return nodeKeys[nodeId];
  }

  public byte nodeMode(int nodeId) {
    return nodeModes[nodeId];
  }

  public double g(int nodeId) {
    return gScore[nodeId];
  }

  public double h(int nodeId) {
    return hScore[nodeId];
  }

  public byte parentActionOrdinal(int nodeId) {
    return parentAction[nodeId];
  }

  public void considerBestSoFar(int nodeId, long startKey) {
    double distSq = NavPos.distanceSq(startKey, nodeKeys[nodeId]);
    if (distSq < MIN_PROGRESS_DIST_SQ) {
      return;
    }
    double g = gScore[nodeId];
    double h = hScore[nodeId];
    for (int i = 0; i < WEIGHTS.length; i++) {
      double score = h + g / WEIGHTS[i];
      if (score < bestScores[i]) {
        bestScores[i] = score;
        bestNodeIds[i] = nodeId;
      }
    }
  }

  public void considerBorderNode(int nodeId, int startId, long startKey) {
    double h = hScore[nodeId];
    if (h >= hScore[startId] || NavPos.distanceSq(startKey, nodeKeys[nodeId]) < MIN_PROGRESS_DIST_SQ) {
      return;
    }
    if (borderNodeId < 0 || h < borderBestH) {
      borderBestH = h;
      borderNodeId = nodeId;
    }
  }

  public int pickBestProgressNode() {
    for (int id : bestNodeIds) {
      if (id >= 0) {
        return id;
      }
    }
    return -1;
  }

  public int borderNodeId() {
    return borderNodeId;
  }

  public NavPath reconstructPath(int targetNodeId, int nodesExpanded, PlanStatus status) {
    int count = 0;
    int cur = targetNodeId;
    while (cur >= 0) {
      count++;
      cur = parentId[cur];
    }
    long[] keys = new long[count];
    MoveAction[] actions = new MoveAction[Math.max(0, count - 1)];
    double[] costs = new double[Math.max(0, count - 1)];

    cur = targetNodeId;
    for (int idx = count - 1; idx >= 0; idx--) {
      keys[idx] = nodeKeys[cur];
      int p = parentId[cur];
      if (p >= 0) {
        actions[idx - 1] = MoveAction.fromOrdinal(parentAction[cur] & 0xFF);
        costs[idx - 1] = gScore[cur] - gScore[p];
      }
      cur = p;
    }
    return new NavPath(keys, actions, costs, nodesExpanded, status);
  }

  private void siftUp(int idx) {
    int nodeId = heap[idx];
    while (idx > 0) {
      int parentIdx = (idx - 1) >>> 1;
      int pNode = heap[parentIdx];
      if (!lessThan(nodeId, pNode)) {
        break;
      }
      heap[idx] = pNode;
      heapIndex[pNode] = idx;
      idx = parentIdx;
    }
    heap[idx] = nodeId;
    heapIndex[nodeId] = idx;
  }

  private void siftDown(int idx) {
    int nodeId = heap[idx];
    int half = heapSize >>> 1;
    while (idx < half) {
      int childIdx = (idx << 1) + 1;
      int childNode = heap[childIdx];
      int rightIdx = childIdx + 1;
      if (rightIdx < heapSize && lessThan(heap[rightIdx], childNode)) {
        childIdx = rightIdx;
        childNode = heap[rightIdx];
      }
      if (!lessThan(childNode, nodeId)) {
        break;
      }
      heap[idx] = childNode;
      heapIndex[childNode] = idx;
      idx = childIdx;
    }
    heap[idx] = nodeId;
    heapIndex[nodeId] = idx;
  }

  private boolean lessThan(int a, int b) {
    double fa = fScore[a];
    double fb = fScore[b];
    if (fa != fb) {
      return fa < fb;
    }
    return hScore[a] < hScore[b];
  }

  private void ensureNodeCapacity(int needed) {
    if (needed <= nodeKeys.length) {
      return;
    }
    int newCap = nodeKeys.length * 2;
    nodeKeys = Arrays.copyOf(nodeKeys, newCap);
    nodeModes = Arrays.copyOf(nodeModes, newCap);
    gScore = Arrays.copyOf(gScore, newCap);
    hScore = Arrays.copyOf(hScore, newCap);
    fScore = Arrays.copyOf(fScore, newCap);
    parentId = Arrays.copyOf(parentId, newCap);
    parentAction = Arrays.copyOf(parentAction, newCap);
    heapIndex = Arrays.copyOf(heapIndex, newCap);
    closedGen = Arrays.copyOf(closedGen, newCap);
  }

  private void rehash() {
    int newCap = hashKeys.length * 2;
    int newMask = newCap - 1;
    long[] newKeys = new long[newCap];
    byte[] newModes = new byte[newCap];
    int[] newIds = new int[newCap];
    int[] newGens = new int[newCap];

    for (int i = 0; i < hashKeys.length; i++) {
      if (hashGens[i] == generation) {
        long k = hashKeys[i];
        byte m = hashModes[i];
        int slot = mixKey(k, m) & newMask;
        while (newGens[slot] == generation) {
          slot = (slot + 1) & newMask;
        }
        newKeys[slot] = k;
        newModes[slot] = m;
        newIds[slot] = hashNodeIds[i];
        newGens[slot] = generation;
      }
    }

    hashKeys = newKeys;
    hashModes = newModes;
    hashNodeIds = newIds;
    hashGens = newGens;
    hashMask = newMask;
  }

  private static int mixKey(long key, byte mode) {
    long h = (key ^ ((long) mode * 0xBF58476D1CE4E5B9L)) * 0x9E3779B97F4A7C15L;
    h ^= (h >>> 32);
    return (int) (h ^ (h >>> 16));
  }
}
