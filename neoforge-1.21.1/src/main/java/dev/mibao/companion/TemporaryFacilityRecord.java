package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.time.Instant;
import java.util.*;

/**
 * Pure durable ledger of temporary work facilities (scaffolds, pillars, temporary workbench/blocks)
 * recorded by ownership, dimension, and reclaimability. Zero {@code net.minecraft.*} dependencies.
 */
final class TemporaryFacilityRecord {
  static final int MAX_RECORDS = 256;

  record Entry(
      String id,
      String taskId,
      String dimension,
      int x,
      int y,
      int z,
      String blockId,
      String kind,
      String createdAt,
      boolean reclaimed,
      boolean safeToReclaim) {
    JsonObject toJson() {
      var o = new JsonObject();
      o.addProperty("id", id);
      o.addProperty("task_id", taskId);
      o.addProperty("dimension", dimension);
      o.addProperty("x", x);
      o.addProperty("y", y);
      o.addProperty("z", z);
      o.addProperty("block_id", blockId);
      o.addProperty("kind", kind);
      o.addProperty("created_at", createdAt);
      o.addProperty("reclaimed", reclaimed);
      o.addProperty("safe_to_reclaim", safeToReclaim);
      return o;
    }

    static Entry fromJson(JsonObject o) {
      if (o == null) return null;
      String id = str(o, "id", "");
      String dim = str(o, "dimension", "");
      if (id.isBlank() || dim.isBlank()) return null;
      return new Entry(
          id,
          str(o, "task_id", ""),
          dim,
          intVal(o, "x", 0),
          intVal(o, "y", 0),
          intVal(o, "z", 0),
          str(o, "block_id", ""),
          str(o, "kind", ""),
          str(o, "created_at", ""),
          boolVal(o, "reclaimed", false),
          boolVal(o, "safe_to_reclaim", true));
    }
  }

  private TemporaryFacilityRecord() {}

  static void record(
      List<JsonObject> store,
      String taskId,
      String dimension,
      int x,
      int y,
      int z,
      String blockId,
      String kind,
      boolean safeToReclaim,
      Instant at) {
    if (store == null || dimension == null || dimension.isBlank()) return;
    String id = dimension + "|" + x + "," + y + "," + z + "|" + (blockId == null ? "" : blockId);
    for (int i = store.size() - 1; i >= 0; i--) {
      Entry existing = Entry.fromJson(store.get(i));
      if (existing != null && existing.id().equals(id) && !existing.reclaimed()) {
        return;
      }
    }
    var entry =
        new Entry(
            id,
            taskId == null ? "" : taskId,
            dimension,
            x,
            y,
            z,
            blockId == null ? "" : blockId,
            kind == null ? "" : kind,
            (at == null ? Instant.now() : at).toString(),
            false,
            safeToReclaim);
    store.add(entry.toJson());
    while (store.size() > MAX_RECORDS) {
      store.remove(0);
    }
  }

  static boolean markReclaimed(
      List<JsonObject> store, String dimension, int x, int y, int z, Instant at) {
    if (store == null || dimension == null || dimension.isBlank()) return false;
    boolean changed = false;
    String stamp = (at == null ? Instant.now() : at).toString();
    for (int i = 0; i < store.size(); i++) {
      JsonObject raw = store.get(i);
      Entry e = Entry.fromJson(raw);
      if (e != null
          && !e.reclaimed()
          && dimension.equals(e.dimension())
          && e.x() == x
          && e.y() == y
          && e.z() == z) {
        JsonObject updated = raw.deepCopy();
        updated.addProperty("reclaimed", true);
        updated.addProperty("reclaimed_at", stamp);
        store.set(i, updated);
        changed = true;
      }
    }
    return changed;
  }

  static List<Entry> activeInDimension(List<JsonObject> store, String dimension) {
    if (store == null || dimension == null || dimension.isBlank()) return List.of();
    List<Entry> out = new ArrayList<>();
    for (JsonObject raw : store) {
      Entry e = Entry.fromJson(raw);
      if (e != null && !e.reclaimed() && dimension.equals(e.dimension())) out.add(e);
    }
    return List.copyOf(out);
  }

  private static String str(JsonObject o, String k, String fallback) {
    return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : fallback;
  }

  private static int intVal(JsonObject o, String k, int fallback) {
    return o.has(k) && o.get(k).isJsonPrimitive() && o.get(k).getAsJsonPrimitive().isNumber()
        ? o.get(k).getAsInt()
        : fallback;
  }

  private static boolean boolVal(JsonObject o, String k, boolean fallback) {
    return o.has(k) && o.get(k).isJsonPrimitive() && o.get(k).getAsJsonPrimitive().isBoolean()
        ? o.get(k).getAsBoolean()
        : fallback;
  }
}
