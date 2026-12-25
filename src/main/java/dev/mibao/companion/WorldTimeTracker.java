package dev.mibao.companion;

import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.stats.Stats;

/**
 * Tracks Minecraft day time, sleep eligibility, and phantom rest timer ({@code TIME_SINCE_REST}).
 * Uses server stats packets refreshed periodically on join, sleep wake-up, and every 600 ticks,
 * extrapolating honestly between refreshes.
 */
public final class WorldTimeTracker {
  public static final int PHANTOM_ALERT_TICKS = 48_000;
  private static final long STATS_REFRESH_INTERVAL_TICKS = 600L;

  public record TimeSnapshot(
      long dayTime,
      boolean isNight,
      boolean canSleepNow,
      int ticksSinceRest,
      double nightsWithoutSleep,
      boolean phantomRisk,
      String source) {}

  private static String trackedDimension = "";
  private static int trackedEntityId = -1;
  private static boolean trackedAlive;
  private static boolean wasSleeping;
  private static boolean hasServerSync;
  private static int syncedStat;
  private static long syncedAtGameTime;
  private static long sessionStartGameTime;
  private static long nextStatsRequestGameTime;
  private static long lastAlertedDay = -1L;

  private WorldTimeTracker() {}

  public static TimeSnapshot compute(
      long rawDayTime,
      boolean levelIsNight,
      boolean levelIsDay,
      boolean bedWorks,
      boolean thundering,
      int syncedStatValue,
      long syncedGameTime,
      long currentGameTime,
      boolean serverSynced,
      long sessionStart) {
    long dayTime = Math.floorMod(rawDayTime, 24_000L);
    boolean canSleep = bedWorks && (!levelIsDay || thundering);
    int ticksSinceRest =
        serverSynced
            ? Math.max(0, syncedStatValue + (int) Math.max(0L, currentGameTime - syncedGameTime))
            : (int) Math.max(0L, currentGameTime - sessionStart);
    double nights = Math.round((ticksSinceRest / 24_000.0) * 10.0) / 10.0;
    boolean phantomRisk = ticksSinceRest >= PHANTOM_ALERT_TICKS;
    String source =
        !serverSynced
            ? "client_session_estimate"
            : (currentGameTime <= syncedGameTime + 40L
                ? "server_stats"
                : "server_stats_extrapolated");
    return new TimeSnapshot(
        dayTime, levelIsNight, canSleep, ticksSinceRest, nights, phantomRisk, source);
  }

  public static TimeSnapshot computeFromClock(
      long rawDayTime,
      boolean hasFixedTime,
      boolean bedWorks,
      boolean raining,
      boolean thundering,
      int syncedStatValue,
      long syncedGameTime,
      long currentGameTime,
      boolean serverSynced,
      long sessionStart) {
    long dayTime = Math.floorMod(rawDayTime, 24_000L);
    boolean isNight = !hasFixedTime && dayTime >= 12_542L && dayTime <= 23_458L;
    boolean sleepWindow =
        !hasFixedTime
            && (raining
                ? (dayTime >= 12_010L && dayTime <= 23_991L)
                : (dayTime >= 12_542L && dayTime <= 23_458L));
    boolean canSleep = bedWorks && (thundering || sleepWindow);
    int ticksSinceRest =
        serverSynced
            ? Math.max(0, syncedStatValue + (int) Math.max(0L, currentGameTime - syncedGameTime))
            : (int) Math.max(0L, currentGameTime - sessionStart);
    double nights = Math.round((ticksSinceRest / 24_000.0) * 10.0) / 10.0;
    boolean phantomRisk = ticksSinceRest >= PHANTOM_ALERT_TICKS;
    String source =
        !serverSynced
            ? "client_session_estimate"
            : (currentGameTime <= syncedGameTime + 40L
                ? "server_stats"
                : "server_stats_extrapolated");
    return new TimeSnapshot(
        dayTime, isNight, canSleep, ticksSinceRest, nights, phantomRisk, source);
  }

  public static void reset() {
    trackedDimension = "";
    trackedEntityId = -1;
    trackedAlive = false;
    wasSleeping = false;
    hasServerSync = false;
    syncedStat = 0;
    syncedAtGameTime = 0L;
    sessionStartGameTime = 0L;
    nextStatsRequestGameTime = 0L;
    lastAlertedDay = -1L;
  }

  public static void tick() {
    Minecraft mc = Minecraft.getInstance();
    if (mc == null || mc.level == null || mc.player == null) {
      reset();
      return;
    }
    var player = mc.player;
    var level = mc.level;
    long now = level.getGameTime();
    String dim = level.dimension().identifier().toString();
    boolean alive = player.isAlive() && !player.isDeadOrDying();
    if (player.getId() != trackedEntityId || !dim.equals(trackedDimension)) {
      reset();
      trackedEntityId = player.getId();
      trackedDimension = dim;
      trackedAlive = alive;
      sessionStartGameTime = now;
      nextStatsRequestGameTime = now + 20L;
      return;
    }
    if (!trackedAlive && alive) {
      hasServerSync = true;
      syncedStat = 0;
      syncedAtGameTime = now;
      lastAlertedDay = -1L;
      nextStatsRequestGameTime = now + 10L;
    }
    trackedAlive = alive;

    boolean sleeping = player.isSleeping();
    if (wasSleeping && !sleeping) {
      hasServerSync = true;
      syncedStat = 0;
      syncedAtGameTime = now;
      lastAlertedDay = -1L;
      nextStatsRequestGameTime = now + 10L;
    }
    wasSleeping = sleeping;

    if (now >= nextStatsRequestGameTime && mc.getConnection() != null) {
      nextStatsRequestGameTime = now + STATS_REFRESH_INTERVAL_TICKS;
      try {
        mc.getConnection()
            .send(new ServerboundClientCommandPacket(ServerboundClientCommandPacket.Action.REQUEST_STATS));
      } catch (RuntimeException ignored) {
      }
    }

    TimeSnapshot snap = snapshot();
    if (snap != null && snap.phantomRisk()) {
      long day = Math.floorDiv(level.getDefaultClockTime(), 24_000L);
      if (day != lastAlertedDay) {
        lastAlertedDay = day;
        try {
          Companion.notifyUser(
              "[PHANTOM_RISK] 已连续 "
                  + snap.nightsWithoutSleep()
                  + " 晚未睡觉（ticks_since_rest="
                  + snap.ticksSinceRest()
                  + "），建议尽快找床睡觉防幻翼。");
        } catch (RuntimeException ignored) {
        }
      }
    }
  }

  public static void onStatsPacketReceived() {
    Minecraft mc = Minecraft.getInstance();
    if (mc == null || !mc.isSameThread() || mc.player == null || mc.level == null) return;
    try {
      int value = mc.player.getStats().getValue(Stats.CUSTOM.get(Stats.TIME_SINCE_REST));
      syncedStat = Math.max(0, value);
      syncedAtGameTime = mc.level.getGameTime();
      hasServerSync = true;
    } catch (RuntimeException ignored) {
    }
  }

  public static TimeSnapshot snapshot() {
    Minecraft mc = Minecraft.getInstance();
    if (mc == null || mc.level == null || mc.player == null) return null;
    var level = mc.level;
    return computeFromClock(
        level.getDefaultClockTime(),
        level.dimensionType().hasFixedTime(),
        bedWorks(level),
        level.isRaining(),
        level.isThundering(),
        syncedStat,
        syncedAtGameTime,
        level.getGameTime(),
        hasServerSync,
        sessionStartGameTime);
  }

  private static boolean bedWorks(net.minecraft.client.multiplayer.ClientLevel level) {
    var rule =
        level
            .environmentAttributes()
            .getDimensionValue(net.minecraft.world.attribute.EnvironmentAttributes.BED_RULE);
    return rule != null
        && !rule.explodes()
        && rule.canSleep() != net.minecraft.world.attribute.BedRule.Rule.NEVER;
  }

  public static void append(JsonObject target) {
    TimeSnapshot snap = snapshot();
    if (snap == null || target == null) return;
    target.addProperty("day_time", snap.dayTime());
    target.addProperty("is_night", snap.isNight());
    target.addProperty("can_sleep_now", snap.canSleepNow());
    target.addProperty("ticks_since_rest", snap.ticksSinceRest());
    target.addProperty("nights_without_sleep", snap.nightsWithoutSleep());
    target.addProperty("phantom_risk", snap.phantomRisk());
    target.addProperty("ticks_since_rest_source", snap.source());
  }
}
