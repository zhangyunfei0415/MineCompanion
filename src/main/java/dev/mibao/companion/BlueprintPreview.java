package dev.mibao.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.GameType;

/** Blueprint inspection has no foreground job, input or checkpoint ownership. */
final class BlueprintPreview {
  private static final int CELLS_PER_TICK = 128;
  private static final long DEADLINE_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
  private static Request current;
  private static CompletableFuture<BlueprintLibrary.LoadedBlueprint> loading;

  private record Request(WeakReference<ClientLevel> level, WeakReference<ClientPacketListener> connection,
      String scope, long epoch, long acceptedAt, int x, int y, int z, int lo, int hi,
      WeakReference<WorkbenchScreen> workbench, Consumer<String> done) {
    boolean currentFor(Minecraft client) {
      WorkbenchScreen wb = workbench.get();
      boolean authorized = wb != null ? client.gui.screen() == wb : Agent.enabled && epoch == Agent.epoch;
      return authorized && level.get() != null && level.get() == client.level
          && connection.get() != null && connection.get() == client.getConnection()
          && scope.equals(Store.worldDimKey());
    }
  }

  private static Scan scan;

  static void begin(String name, int x, int y, int z, int rotation, String mirror,
      int lo, int hi, Consumer<String> done) {
    begin(name, x, y, z, rotation, mirror, lo, hi, null, done);
  }

  static void begin(String name, int x, int y, int z, int rotation, String mirror,
      int lo, int hi, WorkbenchScreen workbench, Consumer<String> done) {
    var client = Minecraft.getInstance();
    if (client.level == null || (workbench == null ? !Agent.enabled : client.gui.screen() != workbench)) {
      done.accept("失败：[WRONG_CONTEXT] 蓝图预检需要当前已连接的工地");
      return;
    }
    if (current != null || (loading != null && !loading.isDone())) {
      done.accept("失败：[BLUEPRINT_PREVIEW_BUSY] 上一个蓝图预检仍在读取");
      return;
    }
    var directories = BlueprintLibrary.searchDirectories();
    current = new Request(new WeakReference<>(client.level), new WeakReference<>(client.getConnection()),
        Store.worldDimKey(), Agent.epoch, System.nanoTime(), x, y, z, lo, hi,
        workbench == null ? new WeakReference<>(null) : new WeakReference<>(workbench), done);
    loading = CompletableFuture.supplyAsync(() -> {
      try {
        return BlueprintLibrary.loadFromDirectories(directories, name, rotation, mirror);
      } catch (IOException e) {
        throw new CompletionException(e);
      }
    });
  }

  static void tick() {
    var request = current;
    if (request == null) {
      if (loading != null && loading.isDone()) loading = null;
      return;
    }
    var client = Minecraft.getInstance();
    if (!request.currentFor(client)) {
      discard();
      if (request.workbench().get() == null && Agent.enabled && request.epoch() == Agent.epoch) {
        request.done().accept("失败：[WRONG_CONTEXT] 预检期间世界或维度已变化，请重新预检");
      }
      return;
    }
    if (System.nanoTime() - request.acceptedAt() >= DEADLINE_NANOS) {
      finish(request, "失败：[BLUEPRINT_PREVIEW_TIMEOUT] 预检达到读取时限，未改变工地");
      return;
    }
    if (scan == null) {
      if (!loading.isDone()) return;
      try {
        scan = new Scan(loading.join(), request.x(), request.y(), request.z(), request.lo(), request.hi());
      } catch (CompletionException e) {
        Throwable cause = e.getCause() == null ? e : e.getCause();
        finish(request, "失败：[BLUEPRINT_IO] " + Rules.clean(cause.getMessage(), 220));
        return;
      }
    }
    if (scan.step(CELLS_PER_TICK, client)) finish(request, scan.report(client));
  }

  private static void finish(Request request, String reply) {
    discard();
    if (request.currentFor(Minecraft.getInstance())) request.done().accept(reply);
  }

  static void reset() {
    discard();
    if (loading != null) {
      loading.cancel(true);
      loading = null;
    }
  }

  private static void discard() {
    current = null;
    scan = null;
    if (loading != null && loading.isDone()) loading = null;
  }

  static String synchronous(BlueprintLibrary.LoadedBlueprint loaded, int x, int y, int z, int lo, int hi) {
    var client = Minecraft.getInstance();
    var scan = new Scan(loaded, x, y, z, lo, hi);
    scan.step(Integer.MAX_VALUE, client);
    return scan.report(client);
  }

  private static final class Scan {
    private final BlueprintLibrary.LoadedBlueprint loaded;
    private final BlueprintFormat.BlueprintSpec spec;
    private final int x, y, z, lo, hi;
    private final Map<String, Integer> needed = new LinkedHashMap<>();
    private final JsonArray mismatches = new JsonArray();
    private final JsonArray occupied = new JsonArray();
    private final JsonArray unknown = new JsonArray();
    private final Map<Integer, int[]> layers = new java.util.TreeMap<>();
    private int cursor, targets, matched, mismatch, missing, correctable, blocked, unsupported, unloaded;
    private int maxY;
    private int waterSources, fallingWater;
    private boolean elevatedState;

    Scan(BlueprintLibrary.LoadedBlueprint loaded, int x, int y, int z, int lo, int hi) {
      this.loaded = loaded;
      this.spec = loaded.spec();
      this.x = x;
      this.y = y;
      this.z = z;
      this.lo = Math.max(0, lo);
      this.hi = hi < 0 ? spec.sizeY - 1 : Math.min(spec.sizeY - 1, hi);
    }

    boolean step(int count, Minecraft client) {
      int end = cursor + Math.min(count, spec.voxels.size() - cursor);
      while (cursor < end) {
        var voxel = spec.voxels.get(cursor++);
        if (voxel.y() < lo || voxel.y() > hi) continue;
        targets++;
        maxY = Math.max(maxY, voxel.y());
        elevatedState |= voxel.y() >= 2 && voxel.properties() != null && !voxel.properties().isEmpty();
        inspect(BlueprintPlanner.target(voxel, x, y, z), voxel.y(), client);
      }
      return cursor == spec.voxels.size();
    }

    private void inspect(BlueprintPlanner.BuildStep step, int relY, Minecraft client) {
      var pos = BlueprintBuildJob.pos(step);
      int[] layer = layers.computeIfAbsent(relY, k -> new int[5]);
      if (!BlueprintBuildJob.loaded(client, pos)) {
        unloaded++;
        layer[4]++;
        if (unknown.size() < 8) unknown.add(pos.toShortString());
        return;
      }
      var state = client.level.getBlockState(pos);
      String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
      var properties = BlueprintBuildJob.extractProperties(state);
      var match = BlueprintPlanner.classifyBlock(id, properties, state.canBeReplaced(), step);
      switch (match) {
        case MATCHED -> {
          matched++;
          layer[0]++;
        }
        case STATE_MISMATCH -> {
          mismatch++;
          layer[2]++;
          if (mismatches.size() < 12) {
            mismatches.add(BlueprintBuildJob.sampleDiff(pos, step, id, properties));
          }
        }
        case BLOCKED_EXISTING -> {
          blocked++;
          layer[3]++;
          if (occupied.size() < 12) occupied.add(BlueprintBuildJob.sampleDiff(pos, step, id, properties));
        }
        case MISSING, MERGE_SLAB -> {
          if (BlueprintPlanner.pendingWater(step, match) && state.isAir()) {
            layer[1]++;
            if (BlueprintFinishPolicy.waterSource(step.targetState())) {
              waterSources++;
              needed.merge("minecraft:water_bucket", 1, Integer::sum);
            } else fallingWater++;
          } else if (!BlueprintBuildJob.canPlace(step)) unsupported++;
          else {
            layer[1]++;
            if (match == BlueprintPlanner.MatchStatus.MERGE_SLAB) correctable++;
            else missing++;
            needed.merge(step.itemId(), BlueprintPlanner.materialRemaining(step, match), Integer::sum);
          }
        }
      }
    }

    String report(Minecraft client) {
      var out = new JsonObject();
      out.addProperty("dry_run", true);
      out.addProperty("name", loaded.entry().name());
      out.addProperty("file_name", loaded.entry().name());
      out.addProperty("display_name", spec.name);
      out.addProperty("blueprint_sha256", loaded.sha256());
      out.addProperty("steps_in_range", targets);
      out.add("unverified_transforms", Store.GSON.toJsonTree(spec.unverifiedTransforms));
      out.addProperty("already_matched", matched);
      out.addProperty("state_mismatch", mismatch);
      out.addProperty("needs_placement", missing + correctable);
      out.addProperty("ready_to_place", missing + correctable);
      out.addProperty("ready_to_place_scope", "material_targets_only_not_geometry");
      out.addProperty("water_sources_to_supply", waterSources);
      out.addProperty("falling_water_to_verify", fallingWater);
      out.addProperty("water_requires_full_range_and_opt_in", waterSources > 0);
      out.addProperty("replaceable", missing);
      out.addProperty("correctable", correctable);
      out.add("remaining_materials", Store.GSON.toJsonTree(needed));
      out.addProperty("placement_geometry", "pending_site_check");
      out.addProperty("blocked_existing", blocked);
      out.addProperty("skipped_unsupported", unsupported);
      out.addProperty("unloaded", unloaded);
      out.add("scaffold_estimate", BlueprintScaffoldPlanner.estimateForRange(maxY, elevatedState));
      var layerDiff = new JsonArray();
      layers.forEach((relY, counts) -> {
        var row = new JsonObject();
        row.addProperty("rel_y", relY);
        row.addProperty("world_y", y + relY);
        row.addProperty("matched", counts[0]);
        row.addProperty("missing", counts[1]);
        row.addProperty("state_mismatch", counts[2]);
        row.addProperty("blocked", counts[3]);
        row.addProperty("unloaded", counts[4]);
        layerDiff.add(row);
      });
      out.add("layer_diff", layerDiff);
      if (!mismatches.isEmpty()) out.add("state_mismatch_samples", mismatches);
      if (!occupied.isEmpty()) out.add("blocked_samples", occupied);
      if (!unknown.isEmpty()) out.add("unloaded_samples", unknown);
      if (client.gameMode == null || client.gameMode.getPlayerMode() != GameType.CREATIVE) {
        var shortage = new JsonArray();
        var bag = BlueprintLibrary.playerBagItemCounts();
        needed.forEach((item, count) -> {
          int have = bag.getOrDefault(item, 0);
          if (have >= count) return;
          var row = new JsonObject();
          row.addProperty("item", item);
          row.addProperty("need_remaining", count);
          row.addProperty("in_bag", have);
          shortage.add(row);
        });
        out.add("bag_shortage", shortage);
      }
      return out.toString();
    }
  }
}
