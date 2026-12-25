package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

/** Unified durability and Pickle-Tweaks broken-tool guard shared by mining jobs and tool choosers. */
public final class ToolDurabilityPolicy {
  public static final double LOW_WARNING_PCT = 15.0;
  public static final double CRITICAL_STOP_PCT = 5.0;
  public static final int CRITICAL_MIN_REMAINING = 5;

  public record DurabilitySnapshot(
      int damage,
      int maxDamage,
      int remaining,
      double durabilityPct,
      boolean lowWarning,
      boolean criticalStop) {}

  private static final Pattern BROKEN_TAG =
      Pattern.compile("(?i)(?:^|[{,\\s\"'])(?:broken|tic_broken)\"?\\s*:\\s*(?:1b?|true)\\b");
  private static final Pattern BROKEN_WORD = Pattern.compile("(?i)\\bbroken\\b");
  private static final Map<String, Integer> LAST_ALERT_BUCKET = new ConcurrentHashMap<>();

  public static int criticalReserve(int maxDamage) {
    if (maxDamage <= 1) return 0;
    if (maxDamage <= 6) return 1;
    return Math.max(
        CRITICAL_MIN_REMAINING, (int) Math.ceil(maxDamage * (CRITICAL_STOP_PCT / 100.0)));
  }

  public static DurabilitySnapshot inspect(int damage, int maxDamage) {
    int safeMax = Math.max(0, maxDamage);
    int safeDamage = Math.max(0, Math.min(damage, safeMax));
    int remaining = Math.max(0, safeMax - safeDamage);
    double pct = safeMax > 0 ? Math.round((remaining * 1000.0) / safeMax) / 10.0 : 100.0;
    boolean critical = safeMax > 1 && remaining <= criticalReserve(safeMax);
    boolean low = safeMax > 1 && (critical || remaining * 100.0 <= safeMax * LOW_WARNING_PCT);
    return new DurabilitySnapshot(safeDamage, safeMax, remaining, pct, low, critical);
  }

  public static DurabilitySnapshot inspectStack(ItemStack stack) {
    if (stack == null || stack.isEmpty() || !stack.isDamageableItem() || stack.getMaxDamage() <= 0)
      return null;
    return inspect(stack.getDamageValue(), stack.getMaxDamage());
  }

  public static boolean isLowWarning(ItemStack stack) {
    DurabilitySnapshot snap = inspectStack(stack);
    return snap != null && snap.lowWarning();
  }

  public static boolean isCriticalStop(ItemStack stack) {
    DurabilitySnapshot snap = inspectStack(stack);
    return snap != null && snap.criticalStop();
  }

  public static int effectiveReserve(int maxDamage, int requestedReserve, boolean allowBreak) {
    if (allowBreak) return Math.max(1, requestedReserve);
    return Math.max(requestedReserve, criticalReserve(maxDamage));
  }

  public static void resetAlerts() {
    LAST_ALERT_BUCKET.clear();
  }

  public static void maybeWakeupLowDurability(ItemStack stack, int slot) {
    DurabilitySnapshot snap = inspectStack(stack);
    if (snap == null || !snap.lowWarning()) return;
    String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    String key = id + "#" + slot;
    int bucket = snap.remaining() / 5;
    Integer prev = LAST_ALERT_BUCKET.put(key, bucket);
    if (prev != null && prev <= bucket) return;
    try {
      String msg =
          "[TOOL_LOW_DURABILITY] 工具 "
              + id
              + "（槽位 "
              + slot
              + "）剩余耐久 "
              + snap.remaining()
              + "/"
              + snap.maxDamage()
              + "（"
              + snap.durabilityPct()
              + "%）"
              + (snap.criticalStop() ? "，已进入防碎拦截线" : "，请及时更换或修复");
      Companion.notifyUser(msg);
      if (Store.config != null
          && Store.config.harnessWakeEnabled
          && Store.config.harnessWakeEndpoint != null
          && !Store.config.harnessWakeEndpoint.isBlank()) {
        JsonObject payload = new JsonObject();
        payload.addProperty("event", "TOOL_LOW_DURABILITY");
        payload.addProperty("work_id", "durability-" + id + "-" + slot + "-" + bucket);
        payload.addProperty("item", id);
        payload.addProperty("slot", slot);
        payload.addProperty("remaining", snap.remaining());
        payload.addProperty("max_damage", snap.maxDamage());
        payload.addProperty("durability_pct", snap.durabilityPct());
        payload.addProperty("critical_durability", snap.criticalStop());
        payload.addProperty("message", msg);
        HarnessWakeupService.shared()
            .triggerOrCoalesceWake(
                Store.config.harnessWakeEndpoint,
                Store.config.harnessWakeToken,
                payload,
                Math.max(5, Store.config.harnessWakeCooldownSec),
                () -> Agent.paused,
                w -> false);
      }
    } catch (RuntimeException ignored) {
    }
  }

  public static boolean isBroken(
      boolean damageable,
      int maxDamage,
      int damageValue,
      int minReserve,
      boolean hasBrokenMarker,
      boolean zeroSpeedTool) {
    if (hasBrokenMarker) return true;
    if (!damageable || maxDamage <= 0) return false;
    int remaining = maxDamage - damageValue;
    int floor = maxDamage > 1 ? Math.max(1, minReserve) : Math.max(0, minReserve);
    return remaining <= floor || (remaining <= 2 && zeroSpeedTool);
  }

  public static boolean hasBrokenMarker(
      String tagSnbt, String displayName, Collection<String> loreLines) {
    if (tagSnbt != null && !tagSnbt.isBlank() && BROKEN_TAG.matcher(tagSnbt).find()) {
      return true;
    }
    if (textIndicatesBroken(displayName)) return true;
    if (loreLines != null) {
      for (String line : loreLines) {
        if (textIndicatesBroken(line)) return true;
      }
    }
    return false;
  }

  private static boolean textIndicatesBroken(String text) {
    if (text == null || text.isBlank()) return false;
    if (text.contains("已损坏") || text.contains("已破损")) return true;
    return BROKEN_WORD.matcher(text.toLowerCase(Locale.ROOT)).find();
  }

  public static boolean isBrokenStack(ItemStack stack, int minReserve, BlockState targetState) {
    if (stack == null || stack.isEmpty()) return false;
    String tagSnbt = NeoItemCompat.tagString(stack, 1024);
    String displayName = stack.getHoverName().getString();
    List<String> lore = List.of();
    CompoundTag display = stack.getTagElement("display");
    if (display != null && display.contains("Lore", Tag.TAG_LIST)) {
      ListTag loreList = display.getList("Lore", Tag.TAG_STRING);
      lore = new ArrayList<>(loreList.size());
      for (int i = 0; i < loreList.size(); i++) {
        String raw = loreList.getString(i);
        try {
          Component comp = Component.Serializer.fromJson(raw);
          lore.add(comp != null ? comp.getString() : raw);
        } catch (RuntimeException ignored) {
          lore.add(raw);
        }
      }
    }
    boolean damageable = stack.isDamageableItem();
    boolean zeroSpeedTool =
        targetState != null
            && damageable
            && stack.isCorrectToolForDrops(targetState)
            && stack.getDestroySpeed(targetState) <= 0.0f;
    return isBroken(
        damageable,
        stack.getMaxDamage(),
        stack.getDamageValue(),
        minReserve,
        hasBrokenMarker(tagSnbt, displayName, lore),
        zeroSpeedTool);
  }

  private ToolDurabilityPolicy() {}
}
