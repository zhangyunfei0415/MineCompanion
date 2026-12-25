package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.Property;

/**
 * Optional Pipez compatibility helper with zero compile-time dependency on Pipez. Contains both
 * pure transition/geometry planners (unit-testable) and reflection/NBT client state readers.
 */
public final class PipezCompat {
  public enum SideState {
    CONNECTED("connected"),
    EXTRACTING("extracting"),
    DISCONNECTED("disconnected"),
    NONE("none");

    public final String wire;

    SideState(String wire) {
      this.wire = wire;
    }
  }

  public enum TargetMode {
    CONNECT("connect"),
    EXTRACT("extract"),
    DISCONNECT("disconnect");

    public final String wire;

    TargetMode(String wire) {
      this.wire = wire;
    }

    public static TargetMode parse(String raw) {
      if (raw == null || raw.isBlank()) {
        throw new IllegalArgumentException("[INVALID_ARGUMENT] mode 须为 connect/extract/disconnect");
      }
      return switch (raw.trim().toLowerCase(Locale.ROOT)) {
        case "connect", "connected" -> CONNECT;
        case "extract", "extracting" -> EXTRACT;
        case "disconnect", "disconnected" -> DISCONNECT;
        default ->
            throw new IllegalArgumentException(
                "[INVALID_ARGUMENT] 不支持的管道模式: " + raw + "（须为 connect/extract/disconnect）");
      };
    }
  }

  public enum ClickTarget {
    ARM,
    CORE_FACE
  }

  public record TransitionPlan(
      boolean valid, boolean alreadyMatches, List<ClickTarget> steps, String error) {}

  private static final double CORE_MIN = 5.0 / 16.0;
  private static final double CORE_MAX = 11.0 / 16.0;
  private static final double EPS = 1e-4;

  private PipezCompat() {}

  public static SideState computeSideState(
      boolean blockConnected, boolean extracting, boolean disconnected) {
    if (disconnected) return SideState.DISCONNECTED;
    if (extracting) return SideState.EXTRACTING;
    if (blockConnected) return SideState.CONNECTED;
    return SideState.NONE;
  }

  public static TransitionPlan planTransitions(
      SideState current, TargetMode target, boolean neighborIsSamePipe, boolean neighborConnectable) {
    if (current == null || target == null) {
      return new TransitionPlan(false, false, List.of(), "[INVALID_ARGUMENT] 缺少当前或目标管道状态");
    }
    if ((current == SideState.CONNECTED && target == TargetMode.CONNECT)
        || (current == SideState.EXTRACTING && target == TargetMode.EXTRACT)
        || (current == SideState.DISCONNECTED && target == TargetMode.DISCONNECT)
        || (current == SideState.NONE && target == TargetMode.DISCONNECT)) {
      return new TransitionPlan(true, true, List.of(), "");
    }
    if (current == SideState.NONE && !neighborConnectable) {
      return new TransitionPlan(
          false, false, List.of(), "[PIPE_SIDE_UNCONNECTABLE] 该方向无有效可连接相邻方块");
    }
    if (neighborIsSamePipe) {
      return switch (target) {
        case EXTRACT ->
            new TransitionPlan(
                false, false, List.of(), "[PIPE_EXTRACT_INVALID_ON_PIPE] 同类管道之间不支持 extract 模式");
        case DISCONNECT -> new TransitionPlan(true, false, List.of(ClickTarget.ARM), "");
        case CONNECT -> new TransitionPlan(true, false, List.of(ClickTarget.CORE_FACE), "");
      };
    }
    return switch (current) {
      case CONNECTED ->
          target == TargetMode.EXTRACT
              ? new TransitionPlan(true, false, List.of(ClickTarget.ARM), "")
              : new TransitionPlan(true, false, List.of(ClickTarget.ARM, ClickTarget.ARM), "");
      case EXTRACTING ->
          target == TargetMode.DISCONNECT
              ? new TransitionPlan(true, false, List.of(ClickTarget.ARM), "")
              : new TransitionPlan(true, false, List.of(ClickTarget.ARM, ClickTarget.CORE_FACE), "");
      case DISCONNECTED, NONE ->
          target == TargetMode.CONNECT
              ? new TransitionPlan(true, false, List.of(ClickTarget.CORE_FACE), "")
              : new TransitionPlan(true, false, List.of(ClickTarget.CORE_FACE, ClickTarget.ARM), "");
    };
  }

  public static List<double[]> candidateLocalHitPoints(String sideName, ClickTarget target) {
    String side = sideName == null ? "" : sideName.trim().toLowerCase(Locale.ROOT);
    List<double[]> pts = new ArrayList<>();
    if (target == ClickTarget.ARM) {
      double[] along =
          switch (side) {
            case "east", "south", "up" ->
                new double[] {13.5 / 16.0, 14.5 / 16.0, 12.4 / 16.0, 15.3 / 16.0};
            case "west", "north", "down" ->
                new double[] {2.5 / 16.0, 1.5 / 16.0, 3.6 / 16.0, 0.7 / 16.0};
            default -> new double[0];
          };
      double minIn = CORE_MIN + 0.015;
      double maxIn = CORE_MAX - 0.015;
      double[][] perp = {
        {0.5, minIn}, {0.5, maxIn}, {minIn, 0.5}, {maxIn, 0.5}, {0.5, 0.5}
      };
      for (double a : along) {
        for (double[] p : perp) {
          pts.add(mapLocal(side, a, p[0], p[1]));
        }
      }
      double collar =
          switch (side) {
            case "east", "south", "up" -> 15.5 / 16.0;
            case "west", "north", "down" -> 0.5 / 16.0;
            default -> -1.0;
          };
      if (collar >= 0.0) {
        double loCollar = 4.5 / 16.0;
        double hiCollar = 11.5 / 16.0;
        double[][] collarPerp = {
          {0.5, loCollar}, {0.5, hiCollar}, {loCollar, 0.5}, {hiCollar, 0.5}
        };
        for (double[] p : collarPerp) {
          pts.add(mapLocal(side, collar, p[0], p[1]));
        }
      }
      return pts;
    }
    double face =
        switch (side) {
          case "east", "south", "up" -> CORE_MAX;
          case "west", "north", "down" -> CORE_MIN;
          default -> 0.5;
        };
    double[][] offsets = {
      {0.5, 0.5},
      {0.38, 0.5},
      {0.62, 0.5},
      {0.5, 0.38},
      {0.5, 0.62},
      {0.38, 0.38},
      {0.62, 0.62},
      {0.38, 0.62},
      {0.62, 0.38}
    };
    for (double[] uv : offsets) {
      pts.add(mapLocal(side, face, uv[0], uv[1]));
    }
    return pts;
  }

  public static boolean isValidPipeHit(
      double lx,
      double ly,
      double lz,
      String hitFaceName,
      String targetSideName,
      ClickTarget target) {
    if (target == null || targetSideName == null || targetSideName.isBlank()) return false;
    boolean isArm = hitMatchesArm(lx, ly, lz, targetSideName);
    if (target == ClickTarget.ARM) {
      return isArm;
    }
    return !isArm && targetSideName.trim().equalsIgnoreCase(hitFaceName);
  }

  private static double[] mapLocal(String side, double axisVal, double u, double v) {
    return switch (side) {
      case "east", "west" -> new double[] {axisVal, u, v};
      case "up", "down" -> new double[] {u, axisVal, v};
      case "north", "south" -> new double[] {u, v, axisVal};
      default -> new double[] {0.5, 0.5, 0.5};
    };
  }

  public static boolean hitMatchesArm(double lx, double ly, double lz, String sideName) {
    String side = sideName == null ? "" : sideName.trim().toLowerCase(Locale.ROOT);
    return switch (side) {
      case "east" -> lx > CORE_MAX + EPS;
      case "west" -> lx < CORE_MIN - EPS;
      case "up" -> ly > CORE_MAX + EPS;
      case "down" -> ly < CORE_MIN - EPS;
      case "south" -> lz > CORE_MAX + EPS;
      case "north" -> lz < CORE_MIN - EPS;
      default -> false;
    };
  }

  public static boolean isPipezBlock(BlockState state) {
    if (state == null) return false;
    Block block = state.getBlock();
    String id = BuiltInRegistries.BLOCK.getKey(block).toString();
    return (id.startsWith("pipez:") && id.endsWith("_pipe"))
        || block.getClass().getName().startsWith("de.maxhenkel.pipez.blocks.");
  }

  public static Direction parseDirection(String raw) {
    if (raw == null || raw.isBlank()) {
      throw new IllegalArgumentException("[INVALID_ARGUMENT] side 须为 north/south/east/west/up/down");
    }
    Direction dir = Direction.byName(raw.trim().toLowerCase(Locale.ROOT));
    if (dir == null) {
      throw new IllegalArgumentException(
          "[INVALID_ARGUMENT] 不支持的方向: " + raw + "（须为 north/south/east/west/up/down）");
    }
    return dir;
  }

  public static SideState readSideState(Level level, BlockPos pos, Direction dir) {
    if (level == null || pos == null || dir == null || !level.hasChunkAt(pos)) return SideState.NONE;
    BlockState state = level.getBlockState(pos);
    if (!isPipezBlock(state)) return SideState.NONE;
    boolean connected = boolProp(state, dir.getName());
    boolean[] ext = new boolean[6];
    boolean[] dis = new boolean[6];
    readFlags(level.getBlockEntity(pos), ext, dis);
    int idx = dir.get3DDataValue();
    return computeSideState(connected, ext[idx], dis[idx]);
  }

  public static JsonObject inspectPipe(Level level, BlockPos pos) {
    if (level == null || pos == null || !level.hasChunkAt(pos)) return null;
    BlockState state = level.getBlockState(pos);
    if (!isPipezBlock(state)) return null;
    boolean[] ext = new boolean[6];
    boolean[] dis = new boolean[6];
    BlockEntity be = level.getBlockEntity(pos);
    readFlags(be, ext, dis);
    JsonObject out = new JsonObject();
    out.addProperty("pipe_block", BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
    out.addProperty("has_data", boolProp(state, "has_data"));
    JsonObject sides = new JsonObject();
    for (Direction d : Direction.values()) {
      int idx = d.get3DDataValue();
      boolean connected = boolProp(state, d.getName());
      sides.addProperty(d.getName(), computeSideState(connected, ext[idx], dis[idx]).wire);
    }
    out.add("sides", sides);
    if (be != null) {
      CompoundTag tag = NeoItemCompat.blockEntityTag(be);
      var upgList = tag != null ? tag.getList("Upgrades") : java.util.Optional.<net.minecraft.nbt.ListTag>empty();
      var upgComp = tag != null ? tag.getCompound("Upgrade") : java.util.Optional.<CompoundTag>empty();
      if (upgList.isPresent()) {
        out.addProperty("has_upgrades", !upgList.get().isEmpty());
      } else if (upgComp.isPresent()) {
        String id = upgComp.get().getStringOr("id", "");
        if (!id.isBlank()) out.addProperty("upgrade_item", id);
      }
    }
    return out;
  }

  public static boolean isNeighborSamePipe(Level level, BlockPos pos, Direction dir) {
    BlockPos n = pos.relative(dir);
    return level.hasChunkAt(n) && level.getBlockState(n).getBlock() == level.getBlockState(pos).getBlock();
  }

  public static boolean isNeighborConnectable(Level level, BlockPos pos, Direction dir) {
    BlockPos n = pos.relative(dir);
    if (!level.hasChunkAt(n)) return false;
    BlockState ns = level.getBlockState(n);
    if (ns.isAir() || !ns.getFluidState().isEmpty() && !ns.hasBlockEntity()) return false;
    if (ns.getBlock() == level.getBlockState(pos).getBlock()) return true;
    try {
      Block block = level.getBlockState(pos).getBlock();
      Method m = block.getClass().getMethod("isAbleToConnect", Level.class, BlockPos.class, Direction.class);
      Object res = m.invoke(block, level, pos, dir);
      if (res instanceof Boolean b) return b;
    } catch (ReflectiveOperationException | RuntimeException ignored) {
    }
    return ns.hasBlockEntity();
  }

  private static boolean boolProp(BlockState state, String name) {
    for (Property<?> prop : state.getProperties()) {
      if (prop instanceof BooleanProperty bp && prop.getName().equals(name)) {
        return state.getValue(bp);
      }
    }
    return false;
  }

  private static void readFlags(BlockEntity be, boolean[] ext, boolean[] dis) {
    if (be == null) return;
    boolean reflected = false;
    try {
      Method mExt = be.getClass().getMethod("isExtracting", Direction.class);
      Method mDis = be.getClass().getMethod("isDisconnected", Direction.class);
      for (Direction d : Direction.values()) {
        int idx = d.get3DDataValue();
        Object e = mExt.invoke(be, d);
        Object x = mDis.invoke(be, d);
        ext[idx] = e instanceof Boolean b && b;
        dis[idx] = x instanceof Boolean b && b;
      }
      reflected = true;
    } catch (ReflectiveOperationException | RuntimeException ignored) {
    }
    if (reflected) return;
    CompoundTag tag = NeoItemCompat.blockEntityTag(be);
    if (tag == null) return;
    readByteList(tag, "ExtractingSides", ext);
    readByteList(tag, "DisconnectedSides", dis);
  }

  private static void readByteList(CompoundTag tag, String key, boolean[] out) {
    var listOpt = tag.getList(key);
    if (listOpt.isEmpty()) return;
    var list = listOpt.get();
    for (int i = 0; i < Math.min(out.length, list.size()); i++) {
      Tag entry = list.get(i);
      if (entry instanceof net.minecraft.nbt.ByteTag bt) {
        out[i] = bt.byteValue() != 0;
      }
    }
  }
}
