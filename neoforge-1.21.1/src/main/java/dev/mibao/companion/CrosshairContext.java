package dev.mibao.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Objects;

/**
 * Pure crosshair & coordinate-space classifier and drift guard. Zero {@code net.minecraft.*}
 * imports so it compiles in both Forge/NeoForge and {@code sharedCoreTest}.
 */
public final class CrosshairContext {
  /**
   * Valkyrien Skies / Sable shipyards and similar subspace mods map assembled structures into
   * distant regions (e.g. {@code >= 16,000,000}, observed live at {@code (20481032, 127, 20481027)}).
   */
  public static final int SUBSPACE_AXIS_LIMIT = 8_388_608;

  public record HitFingerprint(
      String hitType,
      String dimension,
      String coordinateSpace,
      int blockX,
      int blockY,
      int blockZ,
      String blockId,
      String face,
      Integer entityId,
      String entityType) {
    public String targetId() {
      if ("BLOCK".equals(hitType)) return blockId == null || blockId.isBlank() ? "unknown_block" : blockId;
      if ("ENTITY".equals(hitType)) return entityType == null || entityType.isBlank() ? "unknown_entity" : entityType;
      return "air";
    }

    public String shortHash() {
      String canonical =
          String.join(
              "|",
              nonNull(hitType),
              nonNull(dimension),
              nonNull(coordinateSpace),
              Integer.toString(blockX),
              Integer.toString(blockY),
              Integer.toString(blockZ),
              nonNull(blockId),
              nonNull(face),
              entityId == null ? "-" : Integer.toString(entityId),
              nonNull(entityType));
      try {
        byte[] digest =
            MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(12);
        for (int i = 0; i < 6; i++) sb.append(String.format(Locale.ROOT, "%02x", digest[i] & 0xFF));
        return sb.toString();
      } catch (Exception ignored) {
        return Integer.toHexString(canonical.hashCode());
      }
    }

    public JsonObject toJson() {
      JsonObject o = new JsonObject();
      o.addProperty("hit_type", nonNull(hitType));
      o.addProperty("dimension", nonNull(dimension));
      o.addProperty("coordinate_space", nonNull(coordinateSpace));
      o.addProperty("target_id", targetId());
      o.addProperty("fingerprint", shortHash());
      if ("BLOCK".equals(hitType)) {
        JsonArray pos = new JsonArray();
        pos.add(blockX);
        pos.add(blockY);
        pos.add(blockZ);
        o.add("pos", pos);
        if (face != null && !face.isBlank()) o.addProperty("face", face);
      } else if ("ENTITY".equals(hitType) && entityId != null) {
        o.addProperty("entity_id", entityId);
      }
      return o;
    }
  }

  private CrosshairContext() {}

  public static boolean isSubspaceCoordinate(int x, int y, int z) {
    return Math.abs((long) x) >= SUBSPACE_AXIS_LIMIT || Math.abs((long) z) >= SUBSPACE_AXIS_LIMIT;
  }

  public static boolean isSubspaceCoordinate(double x, double y, double z) {
    return !Double.isFinite(x)
        || !Double.isFinite(y)
        || !Double.isFinite(z)
        || Math.abs(x) >= SUBSPACE_AXIS_LIMIT
        || Math.abs(z) >= SUBSPACE_AXIS_LIMIT;
  }

  public static boolean isSubspaceBox(int x1, int y1, int z1, int x2, int y2, int z2) {
    return isSubspaceCoordinate(x1, y1, z1) || isSubspaceCoordinate(x2, y2, z2);
  }

  public static String guardMessage(String action, int x, int y, int z) {
    String label = action == null || action.isBlank() ? "坐标操作" : action;
    return "[SUBSPACE_COORDINATE_BLOCKED] 坐标 ("
        + x
        + ","
        + y
        + ","
        + z
        + ") 处于疑似子空间/船坞坐标系，禁止直接送往"
        + label
        + "；请先用 inspect_crosshair 读取坐标系并通过 use_crosshair 走客户端准星交互。";
  }

  public static String guardMessage(String action, double x, double y, double z) {
    return guardMessage(action, (int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
  }

  public static String classifyCoordinateSpace(
      double x,
      double y,
      double z,
      double playerX,
      double playerY,
      double playerZ,
      double maxWorldReach) {
    if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) return "unknown";
    if (isSubspaceCoordinate(x, y, z)) return "subspace_or_foreign";
    if (Double.isFinite(playerX) && Double.isFinite(playerY) && Double.isFinite(playerZ)) {
      double dx = x - playerX;
      double dy = y - playerY;
      double dz = z - playerZ;
      double limit = Math.max(16.0, maxWorldReach + 24.0);
      if (dx * dx + dy * dy + dz * dz > limit * limit) return "subspace_or_foreign";
    }
    return "world";
  }

  public static boolean allowsWorldCoordinateActions(String coordinateSpace) {
    return "world".equals(coordinateSpace);
  }

  public static boolean matchesExpectedType(String expectedType, HitFingerprint live) {
    if (expectedType == null || expectedType.isBlank()) return true;
    String norm = expectedType.strip().toLowerCase(Locale.ROOT);
    if (norm.equals("any")) return true;
    if (live == null) return false;
    return switch (norm) {
      case "block" -> "BLOCK".equals(live.hitType());
      case "entity" -> "ENTITY".equals(live.hitType());
      case "air", "miss", "none" -> "MISS".equals(live.hitType());
      default -> false;
    };
  }

  public static boolean matchesExpectedTarget(String expectedTarget, HitFingerprint live) {
    if (expectedTarget == null || expectedTarget.isBlank() || "*".equals(expectedTarget.strip())) {
      return true;
    }
    if (live == null) return false;
    String want = expectedTarget.strip().toLowerCase(Locale.ROOT);
    String actual = nonNull(live.targetId()).toLowerCase(Locale.ROOT);
    if (actual.equals(want)) return true;
    int colon = actual.indexOf(':');
    return colon >= 0 && actual.substring(colon + 1).equals(want);
  }

  public static String verifyPreconditions(
      String expectedType,
      String expectedTarget,
      HitFingerprint live,
      boolean screenOpen,
      boolean companionUiOpen,
      boolean paused,
      boolean injecting,
      boolean focusPermitted) {
    if (paused) return "[INTERRUPTED] Companion 已处于暂停/急停状态，未派发准星交互";
    if (injecting) return "[INPUT_LOCKED] 正在执行底层输入注入，禁止并发触发准星交互";
    if (!focusPermitted) return "[INPUT_BLOCKED] 游戏窗口未聚焦且未开启后台输入，未派发准星交互";
    if (companionUiOpen) return "[UI_BLOCKED] 伙伴界面或观察窗打开中，未派发准星交互";
    if (screenOpen) return "[SCREEN_BLOCKED] 当前存在打开的游戏菜单/界面遮挡，未派发准星交互";
    if (live == null) return "[CROSSHAIR_UNAVAILABLE] 当前准星状态不可用，未派发准星交互";
    if (!matchesExpectedType(expectedType, live)) {
      return "[CROSSHAIR_TARGET_MISMATCH] 当前准星命中类型为 "
          + live.hitType()
          + "（目标 "
          + live.targetId()
          + "），与期望 "
          + expectedType
          + " 不符，未派发准星交互";
    }
    if (!matchesExpectedTarget(expectedTarget, live)) {
      return "[CROSSHAIR_TARGET_MISMATCH] 当前准星目标为 "
          + live.targetId()
          + "，与期望 "
          + expectedTarget
          + " 不符，未派发准星交互";
    }
    return "";
  }

  public static String verifyDrift(HitFingerprint bound, HitFingerprint live) {
    if (bound == null || live == null) return "[CROSSHAIR_DRIFT] 准星上下文丢失，未派发点击";
    if (!Objects.equals(bound.dimension(), live.dimension())) {
      return "[CROSSHAIR_DRIFT] 维度已变化（"
          + bound.dimension()
          + " -> "
          + live.dimension()
          + "），未派发点击";
    }
    if (!Objects.equals(bound.hitType(), live.hitType())) {
      return "[CROSSHAIR_DRIFT] 准星命中类型已从 "
          + bound.hitType()
          + " 变为 "
          + live.hitType()
          + "，未派发点击";
    }
    if ("BLOCK".equals(bound.hitType())) {
      if (bound.blockX() != live.blockX()
          || bound.blockY() != live.blockY()
          || bound.blockZ() != live.blockZ()
          || !Objects.equals(bound.blockId(), live.blockId())) {
        return "[CROSSHAIR_DRIFT] 准星目标方块已从 "
            + bound.blockId()
            + "@("
            + bound.blockX()
            + ","
            + bound.blockY()
            + ","
            + bound.blockZ()
            + ") 变为 "
            + live.blockId()
            + "@("
            + live.blockX()
            + ","
            + live.blockY()
            + ","
            + live.blockZ()
            + ")，未派发点击";
      }
    } else if ("ENTITY".equals(bound.hitType())) {
      if (!Objects.equals(bound.entityId(), live.entityId())
          || !Objects.equals(bound.entityType(), live.entityType())) {
        return "[CROSSHAIR_DRIFT] 准星目标实体已从 "
            + bound.entityType()
            + "#"
            + bound.entityId()
            + " 变为 "
            + live.entityType()
            + "#"
            + live.entityId()
            + "，未派发点击";
      }
    }
    return "";
  }

  private static String nonNull(String s) {
    return s == null ? "" : s;
  }
}
