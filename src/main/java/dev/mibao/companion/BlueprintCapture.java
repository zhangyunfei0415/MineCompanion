package dev.mibao.companion;

import static dev.mibao.companion.BlueprintCaptureArgs.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** World-tick sampler. Only the sanitized immutable spec crosses into the file worker. */
public final class BlueprintCapture {
  private static final int CELLS_PER_TICK = 64;
  private static final int MAX_VIEW_RANGE = 48;
  private static final int MAX_SCAN_TICKS = 600;
  private static final long PREVIEW_DURATION = TimeUnit.MINUTES.toNanos(5);
  private static Preview latest;

  private record Preview(
      String id, WeakReference<ClientLevel> world, WeakReference<LocalPlayer> player, long epoch,
      WeakReference<ClientPacketListener> connection, String scope, String driver, long sampledAt,
      Region area, Samples samples, BlueprintFormat.BlueprintSpec spec, int unknown) {
    boolean matches(Minecraft mc) {
      return mc.level != null && mc.player != null && mc.player == player.get()
          && mc.level == world.get() && epoch == Agent.epoch && scope.equals(Store.scope())
          && mc.getConnection() != null && mc.getConnection() == connection.get()
          && driver.equals(Store.config.driver)
          && System.nanoTime() - sampledAt <= PREVIEW_DURATION;
    }
  }

  private BlueprintCapture() {}

  static void reset() {
    latest = null;
  }

  public static boolean isCaptureJob(Actions.Job job) {
    return job instanceof ScanJob || job instanceof SaveJob;
  }

  public static String validate(JsonObject args) {
    return BlueprintCaptureArgs.validate(args);
  }

  public static Actions.Job start(JsonObject args, Consumer<String> done) {
    var mc = Minecraft.getInstance();
    if (mc.level == null || mc.player == null)
      throw new IllegalArgumentException("[WRONG_CONTEXT] 请先进入当前世界");
    if (saveAction(args)) {
      var save = saveArgs(args);
      if (latest == null || !latest.id().equals(save.id()) || !latest.matches(mc))
        throw invalid("preview_id 已失效，请在当前世界和授权下重新预览");
      if (latest.unknown() != 0) throw invalid("预览有未知格，从另一个站位用原 preview_id 补扫");
      if (latest.spec().voxels.isEmpty()) throw invalid("预览没有可保存的方块");
      return new SaveJob(latest, save.name(), done);
    }
    if (args.has("preview_id")) {
      String id = continuation(args);
      if (latest == null || !latest.id().equals(id) || !latest.matches(mc))
        throw invalid("preview_id 已失效，须在当前连接和世界重新选区");
      var previous = latest;
      latest = null;
      return new ScanJob(id, previous.area(), previous.samples(), previous.sampledAt(), done);
    }
    var region = region(args);
    for (String id : region.exclude())
      if (BuiltInRegistries.BLOCK.keySet().stream().noneMatch(key -> key.toString().equals(id)))
        throw invalid("排除项注册 ID 不存在：" + id);
    latest = null;
    return new ScanJob(UUID.randomUUID().toString(), region, new Samples(), System.nanoTime(), done);
  }

  private static final class Samples {
    private final BitSet seen = new BitSet();
    private final List<BlueprintFormat.Voxel> voxels = new ArrayList<>();
    private final Map<String, Integer> counts = new TreeMap<>();
    private final Map<String, Integer> fluids = new TreeMap<>();
    private final Map<String, Integer> floors = new TreeMap<>();
    private final Map<String, Integer> decorations = new TreeMap<>();
    private final Set<String> omittedConfiguration = new TreeSet<>();
    private int air, excluded;
  }

  private static final class ScanJob extends Actions.Job {
    private final String id;
    private final Region area;
    private final Samples samples;
    private final long startedAt;
    private final LocalPlayer player = Minecraft.getInstance().player;
    private final ClientPacketListener connection = Minecraft.getInstance().getConnection();
    private final String driver = Store.config.driver;
    private final Map<String, Integer> missing = new TreeMap<>();
    private final JsonArray missingSamples = new JsonArray();
    private int cursor, unknown, newlySeen;

    ScanJob(String id, Region area, Samples samples, long startedAt, Consumer<String> done) {
      super(done);
      this.id = id;
      this.area = area;
      this.samples = samples;
      this.startedAt = startedAt;
    }

    @Override
    void tick() {
      var mc = Minecraft.getInstance();
      if (mc.player != player || mc.getCameraEntity() != player || connection == null
          || connection != mc.getConnection() || !driver.equals(Store.config.driver)
          || System.nanoTime() - startedAt > PREVIEW_DURATION
          || ++ticks > MAX_SCAN_TICKS) {
        finish("失败：[CAPTURE_EXPIRED] 采集已失效，未生成预览或文件");
        return;
      }
      int volume = area.x() * area.y() * area.z();
      Actions.status = "蓝图采集 " + cursor + "/" + volume;
      Vec3 eye = player.getEyePosition();
      for (int end = Math.min(cursor + CELLS_PER_TICK, volume); cursor < end; cursor++) {
        if (samples.seen.get(cursor)) continue;
        int before = unknown;
        int x = cursor % area.x(), z = cursor / area.x() % area.z(), y = cursor / area.x() / area.z();
        sample(x, y, z, eye);
        if (unknown == before) {
          samples.seen.set(cursor);
          newlySeen++;
        }
      }
      if (cursor == volume) complete();
    }

    private void sample(int x, int y, int z, Vec3 eye) {
      if (area.bottom() && y == 0) {
        samples.excluded++;
        return;
      }
      var pos = new BlockPos(area.minX() + x, area.minY() + y, area.minZ() + z);
      if (world.isOutsideBuildHeight(pos) || !world.hasChunkAt(pos)) {
        missing("unloaded_or_outside_world", x, y, z);
        return;
      }
      if (!visible(pos, eye)) {
        missing("out_of_range_or_occluded", x, y, z);
        return;
      }
      BlockState state = world.getBlockState(pos);
      if (state.isAir()) {
        samples.air++;
        return;
      }
      if (state.getRenderShape() == RenderShape.INVISIBLE
          && !state.hasBlockEntity()
          && state.getFluidState().isEmpty()) {
        missing("out_of_range_or_occluded", x, y, z);
        return;
      }
      String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
      if (y == 0) samples.floors.merge(id, 1, Integer::sum);
      if (reviewableDecoration(id)) samples.decorations.merge(id, 1, Integer::sum);
      if (area.exclude().contains(id)) {
        samples.excluded++;
        return;
      }
      if (state.hasBlockEntity()) samples.omittedConfiguration.add(id);
      if (!state.getFluidState().isEmpty())
        samples.fluids.merge(BuiltInRegistries.FLUID.getKey(state.getFluidState().getType()).toString(), 1, Integer::sum);
      var props = new TreeMap<String, String>();
      var allowed = state.getBlock().getStateDefinition().getProperties();
      for (var property : allowed) recordProperty(state, property, props);
      samples.voxels.add(new BlueprintFormat.Voxel(x, y, z, id, Map.copyOf(props)));
      samples.counts.merge(id, 1, Integer::sum);
    }

    private boolean reviewableDecoration(String id) {
      return id.startsWith("minecraft:potted_") || id.endsWith("_carpet")
          || id.endsWith("_banner") || id.endsWith("_wall_banner")
          || id.equals("minecraft:flower_pot");
    }

    private boolean visible(BlockPos pos, Vec3 eye) {
      Vec3 center = Vec3.atCenterOf(pos);
      if (eye.distanceToSqr(center) > MAX_VIEW_RANGE * MAX_VIEW_RANGE) return false;
      // Do not treat a ray through an unloaded chunk as unobstructed.
      int cx = ((int) Math.floor(eye.x)) >> 4, cz = ((int) Math.floor(eye.z)) >> 4;
      for (int x = Math.min(cx, pos.getX() >> 4); x <= Math.max(cx, pos.getX() >> 4); x++)
        for (int z = Math.min(cz, pos.getZ() >> 4); z <= Math.max(cz, pos.getZ() >> 4); z++)
          if (!world.hasChunkAt(new BlockPos(x << 4, pos.getY(), z << 4))) return false;
      if (visiblePoint(eye, center, pos)) return true;
      for (var face : net.minecraft.core.Direction.values()) {
        var offset = face.getNormal();
        if (visiblePoint(eye, center.add(offset.getX() * .47, offset.getY() * .47, offset.getZ() * .47), pos))
          return true;
      }
      return false;
    }

    private boolean visiblePoint(Vec3 eye, Vec3 point, BlockPos pos) {
      var hit = world.clip(new ClipContext(eye, point, ClipContext.Block.OUTLINE, ClipContext.Fluid.ANY, player));
      if (hit.getType() == HitResult.Type.MISS) return world.getMaxLocalRawBrightness(pos) > 0;
      if (!hit.getBlockPos().equals(pos)) return false;
      var exposed = pos.relative(hit.getDirection());
      return world.getMaxLocalRawBrightness(pos) > 0
          || world.hasChunkAt(exposed) && world.getMaxLocalRawBrightness(exposed) > 0;
    }

    private void missing(String reason, int x, int y, int z) {
      unknown++;
      missing.merge(reason, 1, Integer::sum);
      if (missingSamples.size() < 32) {
        var sample = new JsonObject();
        sample.add("relative_pos", Store.GSON.toJsonTree(List.of(x, y, z)));
        sample.addProperty("reason", reason);
        missingSamples.add(sample);
      }
    }

    private void complete() {
      samples.voxels.sort(Comparator.comparingInt(BlueprintFormat.Voxel::y)
          .thenComparingInt(BlueprintFormat.Voxel::z).thenComparingInt(BlueprintFormat.Voxel::x));
      var spec = new BlueprintFormat.BlueprintSpec("capture", "nbt", area.x(), area.y(), area.z(),
          samples.voxels, samples.counts);
      latest = new Preview(id, new WeakReference<>(world), new WeakReference<>(player),
          epoch, new WeakReference<>(connection), scope, driver, startedAt, area, samples, spec, unknown);
      var json = new JsonObject();
      json.addProperty("preview_id", latest.id());
      json.addProperty("complete", unknown == 0);
      json.addProperty("can_save", unknown == 0 && !spec.voxels.isEmpty());
      json.add("size", Store.GSON.toJsonTree(List.of(spec.sizeX, spec.sizeY, spec.sizeZ)));
      json.add("block_counts", Store.GSON.toJsonTree(spec.blockCounts));
      json.add("fluid_counts", Store.GSON.toJsonTree(samples.fluids));
      json.add("candidate_bottom_layer_exclusions", Store.GSON.toJsonTree(samples.floors));
      json.add("candidate_decoration_exclusions", Store.GSON.toJsonTree(samples.decorations));
      json.add("configuration_not_captured", Store.GSON.toJsonTree(samples.omittedConfiguration));
      json.addProperty("observed_air", samples.air);
      json.addProperty("excluded", samples.excluded);
      json.addProperty("newly_observed_or_excluded", newlySeen);
      json.addProperty("unknown", unknown);
      if (unknown > 0)
        json.addProperty("next", "从另一可见站位以原 preview_id 继续预览；零光照和遮挡处保持未知");
      if (samples.seen.cardinality() > newlySeen)
        json.addProperty("sample_note", "预览包含多个站位先后取得的观察；区域改变后请重新采集");
      json.add("missing_counts", Store.GSON.toJsonTree(missing));
      json.add("missing_relative_samples", missingSamples);
      finish(json.toString());
    }

    @Override
    void stop() {}

    @Override
    String interrupted() {
      return "采集已取消，未保存蓝图";
    }
  }

  private static <T extends Comparable<T>> void recordProperty(
      BlockState state, Property<T> property, Map<String, String> target) {
    target.put(property.getName(), property.getName(state.getValue(property)));
  }

  private static final class SaveJob extends Actions.Job {
    private final Preview preview;
    private final String name;
    private boolean revoked;
    private CompletableFuture<String> result;

    SaveJob(Preview preview, String name, Consumer<String> done) {
      super(done);
      this.preview = preview;
      this.name = name;
    }

    @Override
    void tick() {
      var mc = Minecraft.getInstance();
      if (!authorized(mc)) {
        finish("失败：[CAPTURE_EXPIRED] 保存授权或预览已失效，请核对蓝图库");
        return;
      }
      if (result == null) {
        var gameDir = mc.gameDirectory.toPath();
        var root = Store.ROOT.resolve("blueprints");
        var library = BlueprintLibrary.searchDirectories();
        var spec = preview.spec();
        int version = SharedConstants.getCurrentVersion().getDataVersion().getVersion();
        result = CompletableFuture.supplyAsync(() -> {
          try {
            String hash = BlueprintCaptureFiles.write(gameDir, root, library, name, spec, version,
                () -> publicationApproved(mc), (destination, temp) -> publish(mc, destination, temp));
            var json = new JsonObject();
            json.addProperty("file_name", name);
            json.addProperty("status", "verified");
            json.addProperty("verified_mutated", true);
            json.addProperty("scope", "local_blueprint_file");
            json.addProperty("blueprint_sha256", hash);
            json.addProperty("round_trip_verified", true);
            json.addProperty("data_version", version);
            return json.toString();
          } catch (FileAlreadyExistsException e) {
            return "失败：[ALREADY_EXISTS] 蓝图库已有同名图纸";
          } catch (java.nio.file.FileSystemException | UnsupportedOperationException e) {
            return "失败：[CAPTURE_WRITE] 蓝图库不可写、无法回读或不支持原子发布";
          } catch (IOException | RuntimeException e) {
            return "失败：[CAPTURE_WRITE] " + Rules.clean(e.getMessage(), 180);
          }
        });
      } else if (result.isDone()) {
        finish(result.join());
      } else if (++ticks > 400) {
        finish("失败：[RESULT_UNCONFIRMED] 保存等待超时，请核对蓝图库");
      }
    }

    private boolean authorized(Minecraft mc) {
      return preview == latest && preview.matches(mc) && Agent.enabled && !Agent.paused
          && !revoked && !Cooperation.yielding() && !HealthRecovery.restricted()
          && !SoundReflex.deferringWrites() && !LocalDialogue.editing
          && Companion.inputFocusPermitted() && Store.hasControl();
    }

    private boolean publicationApproved(Minecraft mc) {
      var permission = new CompletableFuture<Boolean>();
      mc.execute(() -> permission.complete(Actions.job == this && authorized(mc)));
      return permission.completeOnTimeout(false, 10, TimeUnit.SECONDS).join();
    }

    private void publish(Minecraft mc, Path destination, Path temp) throws IOException {
      var completed = new CompletableFuture<Void>();
      mc.execute(() -> {
        try {
          if (Actions.job != this || !authorized(mc)) throw new IOException("采集保存授权已失效");
          // This final atomic, no-replace commit and the authorization check share the client turn.
          Files.createLink(destination, temp);
          completed.complete(null);
        } catch (IOException | RuntimeException failure) {
          completed.completeExceptionally(failure);
        }
      });
      try {
        // The background worker retains the temp file until the queued commit has run.
        completed.join();
      } catch (CompletionException failure) {
        if (failure.getCause() instanceof IOException io) throw io;
        if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
        throw new IOException("无法发布蓝图", failure.getCause());
      }
    }

    @Override
    void stop() {
      revoked = true;
    }

    @Override
    String interrupted() {
      return "保存已停止；如已发布，蓝图库中仅保留完整文件，请刷新核对";
    }
  }
}
