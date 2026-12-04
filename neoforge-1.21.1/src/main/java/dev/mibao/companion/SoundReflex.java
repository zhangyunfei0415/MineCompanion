package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/**
 * 0ms client-side high-priority reflex lane triggered by lethal primed explosives or near lava
 * while mining. Runs inside LocalExecutor right after HealthRecovery and before CombatEvidence.
 */
public final class SoundReflex {
  private static boolean active, holdInPlaceSafe;
  private static int ticksLeft;
  private static double threatX, threatY, threatZ;
  private static float retreatYaw;
  private static long lastDangerMs, lastLavaStopMs;
  private static String lastDetail = "无";
  private static final long ALERT_NS = 3_000_000_000L;
  private static long alertUntil, damageAt;
  private static Vec3 alertPosition, damagePosition;
  private static String alertSound = "", alertBearing = "", attacker = "";
  private static String interruptedProgress = "";
  private static boolean damageWindow, raisedShield;
  private static boolean checkAlert;
  private static double escapeDistanceSq = 81;
  private static String response = "";
  private static Object sampledPlayer;
  private static float lastHealth;

  private SoundReflex() {}

  public static void reset() {
    releaseShield();
    active = false;
    holdInPlaceSafe = false;
    ticksLeft = 0;
    lastDetail = "无";
    lastDangerMs = lastLavaStopMs = alertUntil = damageAt = 0;
    alertPosition = damagePosition = null;
    alertSound = alertBearing = attacker = response = "";
    interruptedProgress = "";
    damageWindow = false;
    checkAlert = false;
    sampledPlayer = null;
    PlayerControls.release();
  }

  public static boolean active() {
    return active;
  }

  static boolean deferringWrites() {
    return damageWindow && active;
  }

  static boolean alerting() {
    return System.nanoTime() < alertUntil;
  }

  static void warn(String id, String bearing, double x, double y, double z) {
    if (!Agent.enabled || Agent.paused) return;
    long now = System.nanoTime();
    boolean announce = now >= alertUntil;
    checkAlert |= announce || !alertSound.equals(id);
    alertUntil = now + ALERT_NS;
    alertSound = id;
    alertBearing = bearing;
    alertPosition = new Vec3(x, y, z);
    if (announce) HarnessController.publishThreat("threat_alert", "附近听到敌对动静");
  }

  static void damage(net.minecraft.world.entity.Entity source, net.minecraft.world.entity.Entity direct) {
    if (!Agent.enabled || Agent.paused || !Store.config.selfDefense) return;
    var origin = source != null ? source : direct;
    damageAt = System.nanoTime();
    damagePosition = origin == null ? null : origin.position();
    attacker = source == null ? "" :
        net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(source.getType()).toString();
  }

  static void sampleDamage() {
    var mc = Minecraft.getInstance();
    var player = mc.player;
    if (player == null || player.isDeadOrDying()) return;
    float health = player.getHealth();
    long now = System.nanoTime();
    boolean packet = damageAt != 0 && now - damageAt < 1_000_000_000L;
    boolean healthLoss = sampledPlayer == player && health < lastHealth;
    sampledPlayer = player;
    lastHealth = health;
    boolean inspectAlert = checkAlert && now < alertUntil;
    checkAlert = false;
    if (!packet && !healthLoss && !inspectAlert) return;
    if (!Store.config.selfDefense || !canAct() || mc.screen != null) {
      damageAt = 0;
      return;
    }
    Vec3 origin = packet ? damagePosition : null;
    damageAt = 0;
    if (!packet) attacker = "";
    if (!packet && !healthLoss) {
      if (active || !isAttackCue(alertSound)) return;
      var threats = mc.level.getEntitiesOfClass(
          net.minecraft.world.entity.monster.Monster.class,
          player.getBoundingBox().inflate(8),
          mob -> mob.isAlive() && mob.position().distanceToSqr(alertPosition) <= 9
              && player.hasLineOfSight(mob));
      if (threats.isEmpty()) {
        if (Actions.job == null && Agent.task.isBlank() && !FollowControl.active()
            && !NavigationEngine.anyExternalActive() && !DutyScheduler.isArmed())
          Actions.look(alertPosition.add(0, 1, 0));
        return;
      }
      var mob = threats.getFirst();
      origin = mob.position();
      attacker = net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).toString();
    }
    if (active) {
      if (damageWindow) ticksLeft = 34;
      return;
    }
    if (origin == null && now < alertUntil && isAttackCue(alertSound)) origin = alertPosition;
    response = chooseResponse(Store.config.damageResponse, origin != null);
    if (!packet && !healthLoss && response.equals("COUNTER")) response = "RETREAT";
    String reason = "[THREAT_INTERRUPTED] "
        + (packet || healthLoss ? "已受击" : "确认附近攻击威胁")
        + "，作业暂停。恢复前请核对原请求与已确认进度。";
    damageWindow = active = true;
    ticksLeft = 34;
    interruptedProgress = "";
    interruptJobs(reason, true);
    if (origin != null) {
      threatX = origin.x;
      threatY = origin.y;
      threatZ = origin.z;
      retreatYaw = pickSafeRetreatYaw(threatX, threatZ);
      double distance = Math.sqrt(player.position().distanceToSqr(origin));
      escapeDistanceSq = Math.pow(Math.max(9, distance + 4), 2);
      damagePosition = origin;
    }
    lastDetail = reason;
    Actions.status = reason;
    HarnessController.publishThreat("combat_interrupted", reason);
    Companion.notifyUser(reason);
  }

  static String chooseResponse(String policy, boolean knownDirection) {
    return switch (String.valueOf(policy)) {
      case "REPORT", "SHIELD", "COUNTER" -> policy;
      default -> knownDirection ? "RETREAT" : "REPORT";
    };
  }

  static boolean isAttackCue(String id) {
    return id.endsWith(".shoot") || id.endsWith(".swoop") || id.endsWith(".sonic_boom");
  }

  private static boolean canReflexNow() {
    return Store.config.soundReflex && canAct();
  }

  private static boolean canAct() {
    var mc = Minecraft.getInstance();
    return Agent.enabled
        && Navigator.motionAllowed()
        && !Cooperation.yielding()
        && !dev.mibao.companion.neo.input.InputControl.isArmed()
        && mc.player != null
        && mc.level != null
        && !mc.player.isDeadOrDying()
        && !HealthRecovery.active()
        && !Panel.managing(mc.screen);
  }

  public static void triggerDanger(String soundId, double sx, double sy, double sz, double dist) {
    long now = System.currentTimeMillis();
    if (now - lastDangerMs < 800 || !canReflexNow()) return;
    lastDangerMs = now;
    if (damageWindow) {
      CombatEvidence.cancelDefense();
      releaseShield();
      response = "RETREAT";
    }
    threatX = sx;
    threatY = sy;
    threatZ = sz;
    escapeDistanceSq = 81;

    String reason =
        "部分完成：[SOUND_REFLEX] 检测到致命声源 "
            + soundId
            + "（距 "
            + String.format(Locale.ROOT, "%.1f", dist)
            + "m），已中断作业并本地冲刺撤离，请重新观察四周安全。";
    interruptJobs(reason, false);
    retreatYaw = pickSafeRetreatYaw(sx, sz);
    holdInPlaceSafe = !isForwardSafe(Minecraft.getInstance().player.position(), retreatYaw);
    active = true;
    ticksLeft = 34;
    lastDetail = (holdInPlaceSafe ? "高空原地避险 " : "正在撤离 ") + soundId;
    Actions.status = "声音避险 · " + lastDetail;
    Companion.notifyUser("高危警报：" + soundId + (holdInPlaceSafe ? "（四周高空落差，已原地潜行防坠）！" : "，已触发本地快速撤离！"));
  }

  public static void triggerMiningLavaStop(
      String soundId, double sx, double sy, double sz, double dist) {
    long now = System.currentTimeMillis();
    if (now - lastLavaStopMs < 2000 || !canReflexNow()) return;
    boolean mining =
        Actions.job instanceof MiningJob
            || Actions.job instanceof MiningRouteJob
            || Actions.job instanceof BaritoneMiningJob
            || (Actions.job instanceof AutoActionJob auto && auto.isMineMode());
    if (!mining) return;
    lastLavaStopMs = now;
    String reason =
        "部分完成：[SOUND_REFLEX_LAVA] 挖掘期间近处出现熔岩冒泡音（"
            + String.format(Locale.ROOT, "%.1f", dist)
            + "m），已紧急停镐，请用 inspect_block 确认前方安全。";
    interruptJobs(reason, false);
    lastDetail = "已停镐避让熔岩（" + String.format(Locale.ROOT, "%.1f", dist) + "m）";
    Companion.notifyUser("声音警报：近处检测到 " + soundId + "，已暂停挖掘！");
  }

  private static void interruptJobs(String reason, boolean preserveProgress) {
    var mc = Minecraft.getInstance();
    if (mc.gameMode != null) mc.gameMode.stopDestroyBlock();
    FollowControl.suspend(reason);
    DutyScheduler.suspend(reason);
    NavigationEngine.cancelActive(reason);
    Navigator.release();
    MiningExpedition.cancelActive();
    PlayerControls.release();
    if (preserveProgress && Actions.job != null) {
      var job = Actions.job;
      String progress = job.interrupted();
      interruptedProgress = progress;
      job.finish(progress.isBlank() ? "部分完成：" + reason : "部分完成：" + reason + " " + progress);
    }
    Agent.clearContinuationTasksForSafety();
    if (Actions.job != null) Actions.job.finish(reason);
  }

  public static boolean tick() {
    if (!active) return false;
    var mc = Minecraft.getInstance();
    if (!(damageWindow ? Store.config.selfDefense && canAct() : canReflexNow())
        || mc.screen != null || --ticksLeft <= 0) {
      end("声音避险撤离结束；请重新观察现场安全。");
      return false;
    }
    if (damageWindow && response.equals("COUNTER")) {
      CombatEvidence.defend();
      return true;
    }
    if (damageWindow && response.equals("REPORT")) return true;
    if (damageWindow && response.equals("SHIELD")) {
      var p = mc.player;
      Vec3 source = damagePosition != null ? damagePosition
          : System.nanoTime() < alertUntil ? alertPosition : null;
      if (source != null) Actions.look(source);
      if (mc.gameMode != null && p.getOffhandItem().getItem() instanceof net.minecraft.world.item.ShieldItem
          && !p.getCooldowns().isOnCooldown(p.getOffhandItem().getItem())) {
        if (!p.isUsingItem()) {
          mc.gameMode.useItem(p, net.minecraft.world.InteractionHand.OFF_HAND);
          raisedShield = p.isUsingItem();
        }
        if (raisedShield) PlayerControls.holdFood();
      }
      return true;
    }
    double dx = mc.player.getX() - threatX;
    double dy = mc.player.getY() - threatY;
    double dz = mc.player.getZ() - threatZ;
    if (dx * dx + dy * dy + dz * dz >= escapeDistanceSq) {
      end("已拉开距离，请重新观察威胁和原作业。");
      return false;
    }
    if (!isForwardSafe(mc.player.position(), retreatYaw)) {
      retreatYaw = pickSafeRetreatYaw(threatX, threatZ);
      holdInPlaceSafe = !isForwardSafe(mc.player.position(), retreatYaw);
    } else {
      holdInPlaceSafe = false;
    }
    if (holdInPlaceSafe) {
      // Never sprint off a 1-wide high-altitude scaffold/cliff when no safe retreat direction exists.
      PlayerControls.motionState(false, false, false, true);
      Actions.status = "声音避险 · 高空防坠原地潜行";
      return true;
    }
    mc.player.setYRot(retreatYaw);
    mc.player.setYHeadRot(retreatYaw);
    boolean jump = mc.player.horizontalCollision && mc.player.onGround();
    PlayerControls.motionState(true, jump, true, false);
    Actions.status = "声音避险 · " + lastDetail;
    return true;
  }

  private static void end(String status) {
    boolean combat = damageWindow;
    damageWindow = false;
    releaseShield();
    if (combat) CombatEvidence.cancelDefense();
    active = false;
    holdInPlaceSafe = false;
    ticksLeft = 0;
    PlayerControls.release();
    lastDetail = status;
    Actions.status = status;
    if (combat) HarnessController.publishThreat("combat_reobserve", status);
  }

  private static void releaseShield() {
    if (!raisedShield) return;
    var mc = Minecraft.getInstance();
    if (mc.player != null && mc.gameMode != null && mc.player.isUsingItem())
      mc.gameMode.releaseUsingItem(mc.player);
    raisedShield = false;
  }

  static void relinquish() {
    if (active) end("本地避险已停止，控制交回玩家。");
    damageAt = 0;
    sampledPlayer = null;
    checkAlert = false;
  }

  private static float pickSafeRetreatYaw(double sx, double sz) {
    var player = Minecraft.getInstance().player;
    if (player == null) return 0f;
    double awayX = player.getX() - sx;
    double awayZ = player.getZ() - sz;
    float baseYaw =
        Math.hypot(awayX, awayZ) < 0.1
            ? player.getYRot()
            : (float) (Math.toDegrees(Math.atan2(awayZ, awayX)) - 90.0);
    float[] offsets = {0f, 35f, -35f, 70f, -70f, 110f, -110f, 145f, -145f, 180f};
    for (float off : offsets) {
      float cand = baseYaw + off;
      if (isForwardSafe(player.position(), cand)) return cand;
    }
    return baseYaw;
  }

  private static boolean isForwardSafe(Vec3 pos, float yawDeg) {
    var level = Minecraft.getInstance().level;
    if (level == null) return false;
    double rad = Math.toRadians(yawDeg);
    double fx = -Math.sin(rad);
    double fz = Math.cos(rad);
    for (int step = 1; step <= 3; step++) {
      BlockPos foot = BlockPos.containing(pos.x + fx * step, pos.y + 0.1, pos.z + fz * step);
      if (!level.hasChunkAt(foot)) return false;
      if (!level.getBlockState(foot).getCollisionShape(level, foot).isEmpty()
          || !level.getBlockState(foot.above()).getCollisionShape(level, foot.above()).isEmpty())
        return false;
      if (!level.getFluidState(foot).isEmpty() || !level.getFluidState(foot.above()).isEmpty())
        return false;
      boolean hasFloor = false;
      for (int drop = 1; drop <= 2; drop++) {
        BlockPos below = foot.below(drop);
        if (!level.hasChunkAt(below)) break;
        if (!level.getFluidState(below).isEmpty()) return false;
        if (!level.getBlockState(below).getCollisionShape(level, below).isEmpty()) {
          hasFloor = true;
          break;
        }
      }
      if (!hasFloor) return false;
    }
    return true;
  }

  public static JsonObject observe() {
    var o = new JsonObject();
    o.addProperty("active", active);
    o.addProperty("enabled", Store.config.soundReflex);
    o.addProperty("detail", lastDetail);
    boolean alert = System.nanoTime() < alertUntil;
    o.addProperty("alert_state", alert ? "alert" : "clear");
    o.addProperty("combat_state", damageWindow && active ? response.toLowerCase(Locale.ROOT) : "idle");
    if (alert) {
      o.addProperty("sound", alertSound);
      o.addProperty("bearing", alertBearing);
      o.addProperty("x", alertPosition.x);
      o.addProperty("y", alertPosition.y);
      o.addProperty("z", alertPosition.z);
    }
    if (!attacker.isBlank()) o.addProperty("recent_attacker", attacker);
    if (!interruptedProgress.isBlank()) o.addProperty("interrupted_progress", interruptedProgress);
    return o;
  }
}
