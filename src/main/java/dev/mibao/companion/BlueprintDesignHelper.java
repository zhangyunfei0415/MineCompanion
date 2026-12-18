package dev.mibao.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Pure deterministic blueprint design helpers: mirror symmetry, relative offset conflict checks,
 * multi-project wireless frequency collision detection, and build-phase ordering. Zero {@code
 * net.minecraft.*} imports so tests run cleanly in sharedCoreTest and platform unit tests.
 */
public final class BlueprintDesignHelper {
  public record Placement(
      int x, int y, int z, String blockId, Map<String, String> properties, int order) {}

  public record FrequencyBinding(
      String project, String channel, int x, int y, int z, String role) {}

  private BlueprintDesignHelper() {}

  public static List<int[]> mirrorOffsets(
      List<int[]> offsets, int sizeX, int sizeZ, String mirrorMode) {
    if (offsets == null || offsets.isEmpty()) return List.of();
    String mirror = BlueprintFormat.normalizeMirror(mirrorMode);
    var out = new ArrayList<int[]>(offsets.size() * 2);
    var seen = new LinkedHashSet<String>();
    for (int[] off : offsets) {
      if (off == null || off.length < 3) continue;
      addUnique(out, seen, off[0], off[1], off[2]);
      if ("left_right".equals(mirror)) {
        addUnique(out, seen, off[0], off[1], sizeZ - 1 - off[2]);
      } else if ("front_back".equals(mirror)) {
        addUnique(out, seen, sizeX - 1 - off[0], off[1], off[2]);
      }
    }
    return List.copyOf(out);
  }

  public static List<String> detectPlacementConflicts(List<Placement> placements) {
    if (placements == null || placements.isEmpty()) return List.of();
    var byPos = new LinkedHashMap<String, Placement>();
    var conflicts = new ArrayList<String>();
    for (Placement p : placements) {
      if (p == null) continue;
      if (CrosshairContext.isSubspaceCoordinate(p.x(), p.y(), p.z())) {
        conflicts.add(
            "[SUBSPACE_COORDINATE] 放置坐标 (" + p.x() + "," + p.y() + "," + p.z() + ") 处于子空间坐标系");
      }
      String key = p.x() + "," + p.y() + "," + p.z();
      Placement prev = byPos.putIfAbsent(key, p);
      if (prev != null) {
        boolean sameBlock =
            Objects.equals(prev.blockId(), p.blockId())
                && Objects.equals(prev.properties(), p.properties());
        conflicts.add(
            sameBlock
                ? "重复放置坐标 " + key + "（同方块 " + p.blockId() + "）"
                : "冲突覆盖坐标 " + key + "（" + prev.blockId() + " vs " + p.blockId() + "）");
      }
    }
    return List.copyOf(conflicts);
  }

  public static JsonObject analyzeFrequencyConflicts(
      List<FrequencyBinding> primary, List<FrequencyBinding> secondary) {
    JsonObject out = new JsonObject();
    var byChannel = new LinkedHashMap<String, List<FrequencyBinding>>();
    var projectsByChannel = new LinkedHashMap<String, Set<String>>();
    if (primary != null) {
      for (FrequencyBinding b : primary) {
        if (b == null || b.channel() == null || b.channel().isBlank()) continue;
        byChannel.computeIfAbsent(b.channel(), k -> new ArrayList<>()).add(b);
        projectsByChannel
            .computeIfAbsent(b.channel(), k -> new LinkedHashSet<>())
            .add(nonBlank(b.project(), "primary"));
      }
    }
    if (secondary != null) {
      for (FrequencyBinding b : secondary) {
        if (b == null || b.channel() == null || b.channel().isBlank()) continue;
        byChannel.computeIfAbsent(b.channel(), k -> new ArrayList<>()).add(b);
        projectsByChannel
            .computeIfAbsent(b.channel(), k -> new LinkedHashSet<>())
            .add(nonBlank(b.project(), "secondary"));
      }
    }
    JsonArray sharedWarnings = new JsonArray();
    JsonArray unpairedWarnings = new JsonArray();
    for (var entry : byChannel.entrySet()) {
      String ch = entry.getKey();
      Set<String> projects = projectsByChannel.getOrDefault(ch, Set.of());
      if (projects.size() > 1) {
        JsonObject warn = new JsonObject();
        warn.addProperty("channel", ch);
        JsonArray pArr = new JsonArray();
        projects.forEach(pArr::add);
        warn.add("projects", pArr);
        warn.addProperty("warning", "跨工程共用频率 " + ch + "，可能发生联动误触");
        sharedWarnings.add(warn);
      }
      boolean hasTx = false;
      boolean hasRx = false;
      for (FrequencyBinding b : entry.getValue()) {
        String role = b.role() == null ? "" : b.role().toLowerCase(java.util.Locale.ROOT);
        if (role.contains("tx") || role.contains("send") || role.contains("emit")) hasTx = true;
        if (role.contains("rx") || role.contains("recv")) hasRx = true;
      }
      if (hasTx != hasRx && (hasTx || hasRx)) {
        JsonObject warn = new JsonObject();
        warn.addProperty("channel", ch);
        warn.addProperty("missing_role", hasTx ? "receiver" : "transmitter");
        unpairedWarnings.add(warn);
      }
    }
    out.addProperty("cross_project_conflict", !sharedWarnings.isEmpty());
    out.add("shared_channel_warnings", sharedWarnings);
    out.add("unpaired_channel_warnings", unpairedWarnings);
    return out;
  }

  public static JsonObject layerOrderSummary(BlueprintFormat.BlueprintSpec spec) {
    JsonObject out = new JsonObject();
    if (spec == null) return out;
    Map<Integer, Integer> countsByY = new TreeMap<>();
    for (BlueprintFormat.Voxel v : spec.voxels) {
      countsByY.merge(v.y(), 1, Integer::sum);
    }
    JsonArray layers = new JsonArray();
    for (var e : countsByY.entrySet()) {
      JsonObject row = new JsonObject();
      row.addProperty("y", e.getKey());
      row.addProperty("blocks", e.getValue());
      layers.add(row);
    }
    out.addProperty("name", spec.name);
    out.addProperty("total_blocks", spec.voxels.size());
    out.add("layers", layers);
    return out;
  }

  private static void addUnique(List<int[]> out, Set<String> seen, int x, int y, int z) {
    String key = x + "," + y + "," + z;
    if (seen.add(key)) out.add(new int[] {x, y, z});
  }

  private static String nonBlank(String s, String fallback) {
    return s == null || s.isBlank() ? fallback : s;
  }
}
