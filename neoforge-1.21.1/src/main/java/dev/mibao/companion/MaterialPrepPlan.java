package dev.mibao.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * Unified pure-Java logistics & material-list planner supporting {@code target_stock}, {@code
 * delta_delivery}, and {@code cannon_consumption} accounting, container alias resolution,
 * scope-revision exclusions, and zero-dependency {@code S0} vanilla execution.
 */
public final class MaterialPrepPlan {
  public enum QuantityMode {
    TARGET_STOCK,
    DELTA_DELIVERY,
    CANNON_CONSUMPTION;

    public static QuantityMode parse(String raw) {
      if (raw == null || raw.isBlank()) return TARGET_STOCK;
      return switch (raw.strip().toLowerCase(Locale.ROOT)) {
        case "target_stock" -> TARGET_STOCK;
        case "delta_delivery" -> DELTA_DELIVERY;
        case "cannon_consumption" -> CANNON_CONSUMPTION;
        default -> throw new IllegalArgumentException(
            "[INVALID_ARGUMENT] quantity_mode 需为 target_stock、delta_delivery 或 cannon_consumption");
      };
    }
  }

  public enum LineStatus {
    COMPLETE,
    READY,
    PARTIAL,
    BLOCKED,
    MANUAL_FINISH,
    EXCLUDED
  }

  public record PhysicalContainer(
      String ref,
      String dimension,
      int x,
      int y,
      int z,
      String blockId,
      boolean observed,
      Map<String, Integer> stock) {
    public String canonicalKey() {
      return (dimension == null ? "" : dimension) + "|" + x + "," + y + "," + z;
    }
  }

  public record LineLedger(
      String item,
      int target,
      int destinationPreexisting,
      int destinationCurrent,
      int aiVerifiedDelivered,
      int playerContribution,
      int verifiedCannonConsumed,
      int unattributedRemoval,
      int inBag,
      int inGridOrCursor,
      int inTransitProduction,
      int readyToDeliver,
      int sourcePendingAudit) {
    public LineLedger(
        String item,
        int target,
        int destinationPreexisting,
        int destinationCurrent,
        int aiVerifiedDelivered,
        int playerContribution,
        int verifiedCannonConsumed,
        int unattributedRemoval) {
      this(
          item,
          target,
          destinationPreexisting,
          destinationCurrent,
          aiVerifiedDelivered,
          playerContribution,
          verifiedCannonConsumed,
          unattributedRemoval,
          0,
          0,
          0,
          0,
          0);
    }
  }

  public record PlannedLine(
      String item,
      LineStatus status,
      int target,
      int netDeficit,
      int sourceAvailable,
      int craftableBatches,
      int missingCount,
      List<RecipeDagPlanner.DagStep> craftSteps,
      String blockReason) {}

  public record PlanReport(
      String planId,
      String planHash,
      QuantityMode quantityMode,
      int scopeRevision,
      List<PlannedLine> lines,
      Map<String, Integer> missing,
      Map<String, Integer> reserved,
      Map<String, String> blocked,
      List<String> excluded,
      Map<String, Integer> manualFinish,
      List<String> unknownSources,
      int estimatedTrips,
      boolean circularAliasDetected,
      String error) {
    PlanReport bind(String inputs) {
      return new PlanReport(planId, CanonicalJson.sha256Hex(planHash + "|" + inputs),
          quantityMode, scopeRevision, lines, missing, reserved, blocked, excluded, manualFinish,
          unknownSources, estimatedTrips, circularAliasDetected, error);
    }

    public JsonObject toJson() {
      var o = new JsonObject();
      o.addProperty("plan_id", planId);
      o.addProperty("plan_hash", planHash);
      o.addProperty("quantity_mode", quantityMode.name().toLowerCase(Locale.ROOT));
      o.addProperty("scope_revision", scopeRevision);
      o.addProperty("estimated_trips", estimatedTrips);
      var missingObj = new JsonObject();
      missing.forEach(missingObj::addProperty);
      o.add("missing", missingObj);
      var reservedObj = new JsonObject();
      reserved.forEach(reservedObj::addProperty);
      o.add("reserved", reservedObj);
      var blockedObj = new JsonObject();
      blocked.forEach(blockedObj::addProperty);
      o.add("blocked", blockedObj);
      var exArr = new JsonArray();
      excluded.forEach(exArr::add);
      o.add("excluded", exArr);
      var mfObj = new JsonObject();
      manualFinish.forEach(mfObj::addProperty);
      o.add("manual_finish", mfObj);
      var unkArr = new JsonArray();
      unknownSources.forEach(unkArr::add);
      o.add("unknown_sources", unkArr);
      var linesArr = new JsonArray();
      for (var line : lines) {
        var lo = new JsonObject();
        lo.addProperty("item", line.item());
        lo.addProperty("status", line.status().name().toLowerCase(Locale.ROOT));
        lo.addProperty("target", line.target());
        lo.addProperty("deficit", line.netDeficit());
        lo.addProperty("missing", line.missingCount());
        if (!line.blockReason().isBlank()) lo.addProperty("block_reason", line.blockReason());
        linesArr.add(lo);
      }
      o.add("lines", linesArr);
      if (!error.isBlank()) o.addProperty("error", error);
      return o;
    }
  }

  private MaterialPrepPlan() {}

  public static int computeLineDeficit(QuantityMode mode, LineLedger line) {
    if (line == null || line.target() <= 0) return 0;
    return switch (mode) {
      case TARGET_STOCK -> Math.max(0, line.target() - Math.max(0, line.destinationCurrent()));
      case DELTA_DELIVERY -> Math.max(0, line.target() - Math.max(0, line.aiVerifiedDelivered()));
      case CANNON_CONSUMPTION -> {
        int remainingProjectStock = Math.max(0, line.destinationCurrent());
        int accounted =
            Math.addExact(remainingProjectStock, Math.max(0, line.verifiedCannonConsumed()));
        yield Math.max(0, line.target() - accounted);
      }
    };
  }

  public static String detectAmbiguousRef(
      String ref, List<PhysicalContainer> candidates) {
    if (ref == null || ref.isBlank() || candidates == null || candidates.size() < 2) return "";
    String clean = ref.strip();
    Set<String> distinctLocations = new LinkedHashSet<>();
    for (var c : candidates) {
      if (c != null && clean.equals(c.ref()) && hasKnownCoordinates(c)) {
        distinctLocations.add(c.canonicalKey());
      }
    }
    if (distinctLocations.size() > 1) {
      return "[CONTAINER_ALIAS_AMBIGUOUS] 容器名 "
          + clean
          + " 匹配多个不同物理位置/维度 "
          + distinctLocations
          + "；请用明确坐标或重命名解除歧义";
    }
    return "";
  }

  private static boolean hasKnownCoordinates(PhysicalContainer c) {
    return c != null && (c.observed() || c.x() != 0 || c.y() != 0 || c.z() != 0);
  }

  public static PlanReport build(
      String planId,
      QuantityMode quantityMode,
      int scopeRevision,
      List<LineLedger> rawLines,
      Set<String> excludedItems,
      Map<String, Integer> manualFinishGoals,
      List<PhysicalContainer> sources,
      PhysicalContainer destination,
      Map<String, Integer> heldBagUsable,
      Map<String, Integer> reservedStock,
      List<RecipePlanner.Recipe> recipes,
      boolean tableAvailable,
      boolean allowCraft,
      RecipeDagPlanner.EffectiveRecipeCache sampleCache,
      String scope,
      long reloadGeneration) {
    if (destination != null && sources != null && hasKnownCoordinates(destination)) {
      String destKey = destination.canonicalKey();
      for (var src : sources) {
        if (src != null && hasKnownCoordinates(src) && src.canonicalKey().equals(destKey)) {
          return new PlanReport(
              planId,
              "",
              quantityMode,
              scopeRevision,
              List.of(),
              Map.of(),
              Map.of(),
              Map.of("_container", "[CONTAINER_SELF_ALIAS] 取料源与交付箱指向相同物理容器 " + destKey),
              List.of(),
              Map.of(),
              List.of(),
              0,
              true,
              "[CONTAINER_SELF_ALIAS] 取料源与交付箱相同，禁止循环搬运");
        }
      }
    }

    List<String> unknownSources = new ArrayList<>();
    Map<String, Integer> sharedSourcePool = new LinkedHashMap<>();
    if (heldBagUsable != null) {
      heldBagUsable.forEach((k, v) -> {
        if (k != null && v != null && v > 0) sharedSourcePool.merge(k, v, Math::addExact);
      });
    }
    if (sources != null) {
      Set<String> seenPositions = new HashSet<>();
      for (var src : sources) {
        if (src == null) continue;
        if (!src.observed()) {
          unknownSources.add(src.ref().isBlank() ? src.canonicalKey() : src.ref());
          continue;
        }
        if (seenPositions.add(src.canonicalKey()) && src.stock() != null) {
          src.stock().forEach((k, v) -> {
            if (k != null && v != null && v > 0) sharedSourcePool.merge(k, v, Math::addExact);
          });
        }
      }
    }
    if (destination != null && !destination.observed()) {
      unknownSources.add("destination:" + (destination.ref().isBlank() ? destination.canonicalKey() : destination.ref()));
    }

    Set<String> excludedSet = excludedItems == null ? Set.of() : excludedItems;
    List<PlannedLine> plannedLines = new ArrayList<>();
    Map<String, Integer> totalMissing = new TreeMap<>();
    Map<String, String> blocked = new LinkedHashMap<>();
    List<String> excludedOut = new ArrayList<>();
    int totalItemsToMove = 0;

    List<LineLedger> sortedLines = new ArrayList<>(rawLines == null ? List.of() : rawLines);
    sortedLines.sort(Comparator.comparing(LineLedger::item));

    for (var line : sortedLines) {
      String item = line.item();
      if (excludedSet.contains(item)) {
        excludedOut.add(item);
        plannedLines.add(
            new PlannedLine(
                item, LineStatus.EXCLUDED, line.target(), 0, 0, 0, 0, List.of(), "范围修订已排除"));
        continue;
      }
      int deficit = computeLineDeficit(quantityMode, line);
      if (deficit == 0) {
        plannedLines.add(
            new PlannedLine(item, LineStatus.COMPLETE, line.target(), 0, 0, 0, 0, List.of(), ""));
        continue;
      }
      totalItemsToMove += deficit;
      int directAvail = Math.min(deficit, Math.max(0, sharedSourcePool.getOrDefault(item, 0)));
      int remainingAfterDirect = deficit - directAvail;
      if (remainingAfterDirect == 0) {
        sharedSourcePool.put(item, sharedSourcePool.get(item) - directAvail);
        plannedLines.add(
            new PlannedLine(item, LineStatus.READY, line.target(), deficit, directAvail, 0, 0, List.of(), ""));
        continue;
      }
      if (!allowCraft) {
        if (directAvail > 0) sharedSourcePool.put(item, sharedSourcePool.get(item) - directAvail);
        totalMissing.merge(item, remainingAfterDirect, Math::addExact);
        String msg = "禁用合成且源库存不足，缺 " + item + " ×" + remainingAfterDirect;
        blocked.put(item, msg);
        plannedLines.add(
            new PlannedLine(
                item,
                directAvail > 0 ? LineStatus.PARTIAL : LineStatus.BLOCKED,
                line.target(),
                deficit,
                directAvail,
                0,
                remainingAfterDirect,
                List.of(),
                msg));
        continue;
      }

      if (directAvail > 0) sharedSourcePool.put(item, sharedSourcePool.get(item) - directAvail);
      var dag =
          RecipeDagPlanner.expandTargets(
              Map.of(item, remainingAfterDirect),
              sharedSourcePool,
              recipes,
              tableAvailable,
              true,
              sampleCache,
              scope,
              reloadGeneration);
      sharedSourcePool.clear();
      sharedSourcePool.putAll(dag.remainingSurplus());
      int missCount = 0;
      for (var me : dag.rawDeficits().entrySet()) {
        totalMissing.merge(me.getKey(), me.getValue(), Math::addExact);
        missCount += me.getValue();
      }
      int batches = dag.steps().stream().mapToInt(RecipeDagPlanner.DagStep::batches).sum();
      if (dag.feasible()) {
        plannedLines.add(
            new PlannedLine(
                item, LineStatus.READY, line.target(), deficit, directAvail, batches, 0, dag.steps(), ""));
      } else {
        String why =
            dag.rawDeficits().isEmpty()
                ? "无可用配方或工作站"
                : "缺料：" + dag.rawDeficits();
        blocked.put(item, why);
        LineStatus st = (directAvail > 0 || batches > 0) ? LineStatus.PARTIAL : LineStatus.BLOCKED;
        plannedLines.add(
            new PlannedLine(
                item, st, line.target(), deficit, directAvail, batches, missCount, dag.steps(), why));
      }
    }

    int trips = Math.max(totalItemsToMove == 0 ? 0 : 1, (totalItemsToMove + 511) / 512);
    String hash =
        computeHash(quantityMode, scopeRevision, plannedLines, excludedOut, destination);
    return new PlanReport(
        planId,
        hash,
        quantityMode,
        scopeRevision,
        List.copyOf(plannedLines),
        Map.copyOf(totalMissing),
        reservedStock == null ? Map.of() : Map.copyOf(reservedStock),
        Map.copyOf(blocked),
        List.copyOf(excludedOut),
        manualFinishGoals == null ? Map.of() : Map.copyOf(manualFinishGoals),
        List.copyOf(unknownSources),
        trips,
        false,
        "");
  }

  public static String computeHash(
      QuantityMode mode,
      int scopeRevision,
      List<PlannedLine> lines,
      List<String> excluded,
      PhysicalContainer dest) {
    StringBuilder raw = new StringBuilder();
    raw.append(mode.name()).append('|').append(scopeRevision).append('|');
    if (dest != null) raw.append(dest.canonicalKey()).append('|');
    for (var l : lines) {
      raw.append(l.item()).append('=').append(l.target()).append(',');
    }
    raw.append('|');
    for (var e : excluded) raw.append(e).append(',');
    try {
      byte[] d =
          MessageDigest.getInstance("SHA-256")
              .digest(raw.toString().getBytes(StandardCharsets.UTF_8));
      StringBuilder hex = new StringBuilder(16);
      for (int i = 0; i < 8; i++) {
        hex.append(Character.forDigit((d[i] >> 4) & 0xF, 16));
        hex.append(Character.forDigit(d[i] & 0xF, 16));
      }
      return hex.toString();
    } catch (NoSuchAlgorithmException impossible) {
      return "unknown";
    }
  }
}
