package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Recent block writes, so inspect_block can wait out the client/server settle window. */
public final class RecentWrites {
  public static final int STALE_WINDOW = 100;
  public static final int RETENTION = 600;
  public static final int LIMIT = 256;
  public static final int MAX_BOXES = 16;

  public record Entry(long tick, String expected) {}

  public record BoxEntry(
      String dimension,
      int minX,
      int minY,
      int minZ,
      int maxX,
      int maxY,
      int maxZ,
      long tick,
      String expected) {
    boolean contains(String dim, int x, int y, int z) {
      return dimension.equals(dim)
          && x >= minX
          && x <= maxX
          && y >= minY
          && y <= maxY
          && z >= minZ
          && z <= maxZ;
    }
  }

  private static final LinkedHashMap<String, Entry> WRITES = new LinkedHashMap<>();
  private static final List<BoxEntry> BOXES = new ArrayList<>();

  private RecentWrites() {}

  private static String key(String dimension, int x, int y, int z) {
    return dimension + ":" + x + "," + y + "," + z;
  }

  public static void record(String dimension, int x, int y, int z, long tick, String expected) {
    if (dimension == null || dimension.isBlank()) return;
    String k = key(dimension, x, y, z);
    WRITES.remove(k);
    WRITES.put(k, new Entry(tick, expected == null ? "" : expected));
    prune(tick);
  }

  public static void recordBox(
      String dimension,
      int x1,
      int y1,
      int z1,
      int x2,
      int y2,
      int z2,
      long tick,
      String expected) {
    if (dimension == null || dimension.isBlank()) return;
    if (x1 == x2 && y1 == y2 && z1 == z2) {
      record(dimension, x1, y1, z1, tick, expected);
      return;
    }
    BOXES.removeIf(b -> tick - b.tick() > RETENTION || tick < b.tick());
    BOXES.add(
        new BoxEntry(
            dimension,
            Math.min(x1, x2),
            Math.min(y1, y2),
            Math.min(z1, z2),
            Math.max(x1, x2),
            Math.max(y1, y2),
            Math.max(z1, z2),
            tick,
            expected == null ? "" : expected));
    while (BOXES.size() > MAX_BOXES) BOXES.remove(0);
  }

  public static Entry entry(String dimension, int x, int y, int z) {
    Entry best = WRITES.get(key(dimension, x, y, z));
    for (BoxEntry box : BOXES) {
      if (box.contains(dimension, x, y, z) && (best == null || box.tick() >= best.tick())) {
        best = new Entry(box.tick(), box.expected());
      }
    }
    return best;
  }

  /** Ticks since the last write, or -1 when no write is known. */
  public static long age(String dimension, int x, int y, int z, long now) {
    Entry best = latestValid(dimension, x, y, z, now);
    return best == null ? -1 : now - best.tick();
  }

  private static Entry latestValid(String dimension, int x, int y, int z, long now) {
    Entry point = WRITES.get(key(dimension, x, y, z));
    if (point != null && now - point.tick() < 0) {
      // Recorded under another world's game time; it is not evidence for this world.
      WRITES.remove(key(dimension, x, y, z));
      point = null;
    }
    Entry best = point;
    var it = BOXES.iterator();
    while (it.hasNext()) {
      BoxEntry box = it.next();
      if (!box.contains(dimension, x, y, z)) continue;
      long boxAge = now - box.tick();
      if (boxAge < 0 || boxAge > RETENTION) {
        it.remove();
        continue;
      }
      if (best == null || box.tick() >= best.tick()) {
        best = new Entry(box.tick(), box.expected());
      }
    }
    return best;
  }

  public static boolean staleHint(String dimension, int x, int y, int z, long now) {
    long age = age(dimension, x, y, z, now);
    return age >= 0 && age <= STALE_WINDOW;
  }

  /**
   * Ticks to wait before reading so a just-written coordinate has settled; 0 when no wait is
   * needed.
   */
  public static int waitTicks(String dimension, int x, int y, int z, long now, int settle) {
    if (settle <= 0) return 0;
    long age = age(dimension, x, y, z, now);
    if (age < 0) return 0;
    return (int) Math.min(settle, Math.max(0, settle - age));
  }

  public static JsonObject describe(String dimension, int x, int y, int z, long now) {
    JsonObject out = new JsonObject();
    long age = age(dimension, x, y, z, now);
    out.addProperty("stale_hint", age >= 0 && age <= STALE_WINDOW);
    Entry e = age < 0 ? null : entry(dimension, x, y, z);
    if (e != null) {
      JsonObject write = new JsonObject();
      write.addProperty("tick", e.tick());
      write.addProperty("age_ticks", age);
      write.addProperty("expected", e.expected());
      out.add("recent_write", write);
    }
    return out;
  }

  public static void clear() {
    WRITES.clear();
    BOXES.clear();
  }

  public static int size() {
    return WRITES.size();
  }

  public static int boxCount() {
    return BOXES.size();
  }

  private static void prune(long now) {
    WRITES.values().removeIf(e -> now - e.tick() > RETENTION || now < e.tick());
    if (WRITES.size() <= LIMIT) return;
    var it = WRITES.entrySet().iterator();
    while (WRITES.size() > LIMIT && it.hasNext()) {
      it.next();
      it.remove();
    }
  }

  static Map<String, Entry> snapshot() {
    return Map.copyOf(WRITES);
  }
}
