package dev.mibao.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;

/**
 * inspect_block: reads one loaded block or bounded positions batch (up to 64, 16/tick), waiting
 * out a just-finished write on the same coordinates.
 */
public final class InspectBlock extends Actions.Job {
  public static final int BATCH_PER_TICK = 16;
  public static final int MAX_BATCH_POSITIONS = 64;

  private final List<BlockPos> targets;
  private final boolean batchMode;
  private final int settle;
  private final List<JsonObject> inspected = new ArrayList<>();
  private int waited;
  private int cursor;

  private InspectBlock(
      List<BlockPos> targets, boolean batchMode, int settle, Consumer<String> done) {
    super(done);
    this.targets = List.copyOf(targets);
    this.batchMode = batchMode;
    this.settle = settle;
  }

  static void run(JsonObject args, Consumer<String> done) {
    int settle = SkillCatalog.bounded(args, "settleTicks", 2, 0, 20);
    if (args != null && args.has("positions") && !args.get("positions").isJsonNull()) {
      List<BlockPos> list = parsePositions(args.get("positions"));
      if (Actions.job != null) {
        List<JsonObject> immediate = new ArrayList<>(list.size());
        for (BlockPos p : list) immediate.add(inspectEntry(p, settle, 0));
        done.accept(batchReceipt(list, immediate, settle, 0));
        return;
      }
      Actions.job = new InspectBlock(list, true, settle, done);
      return;
    }
    BlockPos pos = Actions.target(args);
    if (Actions.job != null) {
      done.accept(receipt(pos, settle, 0));
      return;
    }
    Actions.job = new InspectBlock(List.of(pos), false, settle, done);
  }

  static List<BlockPos> parsePositions(JsonElement raw) {
    if (raw == null || !raw.isJsonArray()) {
      throw new IllegalArgumentException("[INVALID_ARGUMENT] positions 必须为坐标对象数组");
    }
    JsonArray arr = raw.getAsJsonArray();
    if (arr.isEmpty() || arr.size() > MAX_BATCH_POSITIONS) {
      throw new IllegalArgumentException(
          "[INVALID_ARGUMENT] positions 数量须为 1.." + MAX_BATCH_POSITIONS);
    }
    List<BlockPos> out = new ArrayList<>(arr.size());
    for (JsonElement el : arr) {
      if (!el.isJsonObject()) {
        throw new IllegalArgumentException("[INVALID_ARGUMENT] positions 元素必须为 {x,y,z} 对象");
      }
      JsonObject o = el.getAsJsonObject();
      int x = Rules.requiredInt(o, "x");
      int y = Rules.requiredInt(o, "y");
      int z = Rules.requiredInt(o, "z");
      out.add(new BlockPos(x, y, z));
    }
    return out;
  }

  static boolean shouldWait(int remainingWaitTicks, int settle, int waited) {
    return remainingWaitTicks > 0 && waited < settle;
  }

  private int maxRemainingWait(String dimension, long now) {
    int maxWait = 0;
    for (BlockPos p : targets) {
      int w = RecentWrites.waitTicks(dimension, p.getX(), p.getY(), p.getZ(), now, settle);
      if (w > maxWait) maxWait = w;
    }
    return maxWait;
  }

  @Override
  void tick() {
    Actions.status =
        cursor == 0 ? "检查方块 · 等待写入同步" : "检查方块 · 分帧读回 (" + cursor + "/" + targets.size() + ")";
    if (cursor == 0) {
      int wait = maxRemainingWait(WriteTrace.dimension(), WriteTrace.tick());
      if (shouldWait(wait, settle, waited)) {
        waited++;
        return;
      }
    }
    if (!batchMode) {
      finish(receipt(targets.get(0), settle, waited));
      return;
    }
    int end = Math.min(targets.size(), cursor + BATCH_PER_TICK);
    while (cursor < end) {
      inspected.add(inspectEntry(targets.get(cursor++), settle, waited));
    }
    if (cursor >= targets.size()) {
      finish(batchReceipt(targets, inspected, settle, waited));
    }
  }

  @Override
  String interrupted() {
    return "方块检查已停止；未完成的写入等待不会重放。";
  }

  static String receipt(BlockPos pos, int settle, int waited) {
    return inspectEntry(pos, settle, waited).toString();
  }

  private static JsonObject inspectEntry(BlockPos pos, int settle, int waited) {
    JsonObject out = WorldSense.inspect(pos);
    String dimension = WriteTrace.dimension();
    long now = WriteTrace.tick();
    var recent = RecentWrites.describe(dimension, pos.getX(), pos.getY(), pos.getZ(), now);
    for (var e : recent.entrySet()) out.add(e.getKey(), e.getValue());
    out.addProperty("observed_tick", now);
    out.addProperty("settle_ticks", settle);
    out.addProperty("waited_ticks", waited);
    out.addProperty(
        "pending",
        RecentWrites.waitTicks(dimension, pos.getX(), pos.getY(), pos.getZ(), now, settle) > 0);
    if (CrosshairContext.isSubspaceCoordinate(pos.getX(), pos.getY(), pos.getZ())) {
      out.addProperty("coordinate_space", "subspace_or_foreign");
    } else {
      out.addProperty("coordinate_space", "world");
    }
    return out;
  }

  private static String batchReceipt(
      List<BlockPos> targets, List<JsonObject> blocks, int settle, int waited) {
    JsonObject out = new JsonObject();
    long now = WriteTrace.tick();
    String dim = WriteTrace.dimension();
    boolean anyPending = false;
    for (BlockPos p : targets) {
      if (RecentWrites.waitTicks(dim, p.getX(), p.getY(), p.getZ(), now, settle) > 0) {
        anyPending = true;
        break;
      }
    }
    out.addProperty("mode", "batch");
    out.addProperty("count", blocks.size());
    out.addProperty("observed_tick", now);
    out.addProperty("settle_ticks", settle);
    out.addProperty("waited_ticks", waited);
    out.addProperty("pending", anyPending);
    JsonArray arr = new JsonArray();
    blocks.forEach(arr::add);
    out.add("blocks", arr);
    return out.toString();
  }
}
