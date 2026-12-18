package dev.mibao.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.time.Instant;
import java.util.*;

/**
 * Persists and verifies reusable machine workflows across models ({@code CANDIDATE -> VERIFIED ->
 * INVALIDATED}). Only real execution conservation proof promotes a skill to {@code VERIFIED}, and
 * exported/imported payloads strip local world coordinates, players, and session state. Zero MC deps.
 */
final class MachineSkillStore {
  enum Status {
    CANDIDATE,
    VERIFIED,
    INVALIDATED;

    static Status parse(String raw) {
      if (raw == null || raw.isBlank()) return CANDIDATE;
      return switch (raw.strip().toLowerCase(Locale.ROOT)) {
        case "verified" -> VERIFIED;
        case "invalidated" -> INVALIDATED;
        default -> CANDIDATE;
      };
    }
  }

  record SkillRecord(
      String skillId,
      String profileId,
      String recipeId,
      String machineType,
      String authorModel,
      Status status,
      String layoutHash,
      int verifiedRuns,
      int failedRuns,
      int consecutiveFailures,
      long totalClicks,
      long totalTicks,
      String invalidationReason,
      String updatedAt,
      String verifiedAt,
      GenericMachineSpec.MachineProfile profile,
      GenericMachineSpec.ProcessRecipe recipe) {
    long avgClicks() {
      return verifiedRuns <= 0 ? 0 : Math.round((double) totalClicks / verifiedRuns);
    }

    long avgTicks() {
      return verifiedRuns <= 0 ? 0 : Math.round((double) totalTicks / verifiedRuns);
    }
  }

  private static final Set<String> LOCAL_ONLY_KEYS =
      Set.of(
          "x",
          "y",
          "z",
          "world",
          "scope",
          "dimension",
          "server",
          "task_id",
          "plan_id",
          "player",
          "owner",
          "sender",
          "sources",
          "destination",
          "staging",
          "stations");

  private MachineSkillStore() {}

  static SkillRecord saveCandidate(
      Map<String, JsonObject> store,
      String skillId,
      String authorModel,
      GenericMachineSpec.MachineProfile profile,
      GenericMachineSpec.ProcessRecipe recipe,
      Instant at) {
    if (store == null) {
      throw new IllegalArgumentException("[PERSISTENCE_FAILED] 技能存储尚未加载");
    }
    String cleanId = cleanId(skillId, profile.profileId(), recipe.recipeId());
    String stamp = (at == null ? Instant.now() : at).toString();
    String lHash = GenericMachineSpec.layoutHash(profile);
    String machineType =
        profile.gridOrder() != GenericMachineSpec.GridOrder.EXPLICIT || !recipe.gridPattern().isEmpty()
            ? "grid_craft"
            : "slotted_processor";
    var record =
        new SkillRecord(
            cleanId,
            profile.profileId(),
            recipe.recipeId(),
            machineType,
            Rules.clean(authorModel == null ? "" : authorModel, 64),
            Status.CANDIDATE,
            lHash,
            0,
            0,
            0,
            0,
            0,
            "",
            stamp,
            "",
            profile,
            recipe);
    store.put(cleanId, toJson(record));
    return record;
  }

  static SkillRecord recordRunOutcome(
      Map<String, JsonObject> store,
      String skillId,
      String observedLayoutHash,
      GenericMachineEngine.RunResult run,
      Instant at) {
    if (store == null || skillId == null || skillId.isBlank() || run == null) return null;
    SkillRecord existing = fromJson(store.get(skillId));
    if (existing == null) return null;
    String stamp = (at == null ? Instant.now() : at).toString();

    if (observedLayoutHash != null
        && !observedLayoutHash.isBlank()
        && !existing.layoutHash().equals(observedLayoutHash)) {
      var invalidated =
          new SkillRecord(
              existing.skillId(),
              existing.profileId(),
              existing.recipeId(),
              existing.machineType(),
              existing.authorModel(),
              Status.INVALIDATED,
              existing.layoutHash(),
              existing.verifiedRuns(),
              existing.failedRuns() + 1,
              existing.consecutiveFailures() + 1,
              existing.totalClicks(),
              existing.totalTicks(),
              "layout_mismatch",
              stamp,
              existing.verifiedAt(),
              existing.profile(),
              existing.recipe());
      store.put(skillId, toJson(invalidated));
      return invalidated;
    }

    if (run.success() && run.batchesCompleted() > 0 && run.clicks() > 0) {
      int vRuns = existing.verifiedRuns() + 1;
      String vAt = existing.verifiedAt().isEmpty() ? stamp : existing.verifiedAt();
      var verified =
          new SkillRecord(
              existing.skillId(),
              existing.profileId(),
              existing.recipeId(),
              existing.machineType(),
              existing.authorModel(),
              Status.VERIFIED,
              existing.layoutHash(),
              vRuns,
              existing.failedRuns(),
              0,
              existing.totalClicks() + run.clicks(),
              existing.totalTicks() + run.ticksElapsed(),
              "",
              stamp,
              vAt,
              existing.profile(),
              existing.recipe());
      store.put(skillId, toJson(verified));
      return verified;
    }

    int failures = existing.failedRuns() + 1;
    int consec = existing.consecutiveFailures() + 1;
    Status nextStatus =
        "LAYOUT_UNVERIFIED".equals(run.reasonCode()) || consec >= 2
            ? Status.INVALIDATED
            : existing.status();
    String invReason = nextStatus == Status.INVALIDATED ? run.reasonCode() : existing.invalidationReason();
    var updated =
        new SkillRecord(
            existing.skillId(),
            existing.profileId(),
            existing.recipeId(),
            existing.machineType(),
            existing.authorModel(),
            nextStatus,
            existing.layoutHash(),
            existing.verifiedRuns(),
            failures,
            consec,
            existing.totalClicks(),
            existing.totalTicks(),
            invReason,
            stamp,
            existing.verifiedAt(),
            existing.profile(),
            existing.recipe());
    store.put(skillId, toJson(updated));
    return updated;
  }

  static SkillRecord get(Map<String, JsonObject> store, String skillId) {
    if (store == null || skillId == null || skillId.isBlank()) return null;
    return fromJson(store.get(skillId));
  }

  static SkillRecord findReusableSkill(
      Map<String, JsonObject> store, String skillIdOrNull, String machineIdOrBlock, String outputItem) {
    if (store == null || store.isEmpty()) return null;
    if (skillIdOrNull != null && !skillIdOrNull.isBlank()) {
      SkillRecord direct = fromJson(store.get(skillIdOrNull));
      if (direct != null && direct.status() != Status.INVALIDATED) return direct;
      return null;
    }
    SkillRecord bestCandidate = null;
    for (JsonObject raw : store.values()) {
      SkillRecord r = fromJson(raw);
      if (r == null || r.status() == Status.INVALIDATED) continue;
      boolean matchesMachine =
          machineIdOrBlock == null
              || machineIdOrBlock.isBlank()
              || machineIdOrBlock.equals(r.profileId())
              || r.profile().match().blockIds().contains(machineIdOrBlock)
              || r.profile().match().menuClasses().contains(machineIdOrBlock);
      boolean matchesOutput =
          outputItem == null
              || outputItem.isBlank()
              || r.recipe().outputs().stream().anyMatch(o -> outputItem.equals(o.item()));
      if (!matchesMachine || !matchesOutput) continue;
      if (r.status() == Status.VERIFIED) return r;
      if (bestCandidate == null) bestCandidate = r;
    }
    return bestCandidate;
  }

  static JsonObject exportPortableJson(Map<String, JsonObject> store, String skillId) {
    SkillRecord rec = get(store, skillId);
    if (rec == null) {
      throw new IllegalArgumentException("[SKILL_NOT_FOUND] 未找到机器技能: " + skillId);
    }
    JsonObject raw = toJson(rec);
    stripLocalFields(raw);
    raw.addProperty("portable", true);
    BundleSanitizer.assertClean(raw);
    return raw;
  }

  static SkillRecord importPortableJson(
      Map<String, JsonObject> store, JsonObject raw, String importingModel, Instant at) {
    if (raw == null) throw new IllegalArgumentException("[INVALID_SKILL] 导入技能不能为空");
    JsonObject cleaned = raw.deepCopy();
    stripLocalFields(cleaned);
    BundleSanitizer.assertClean(cleaned);
    var profile = GenericMachineSpec.parseProfile(cleaned.getAsJsonObject("profile"));
    var recipe = GenericMachineSpec.parseRecipe(cleaned.getAsJsonObject("recipe"));
    String skillId = str(cleaned, "skill_id", "");
    SkillRecord saved = saveCandidate(store, skillId, importingModel, profile, recipe, at);
    // Preserve prior verification metadata ONLY when layout_hash matches & verified_runs > 0 from verified package;
    // unverified imports stay CANDIDATE.
    if (Status.parse(str(cleaned, "status", "candidate")) == Status.VERIFIED
        && intVal(cleaned, "verified_runs", 0) > 0
        && GenericMachineSpec.layoutHash(profile).equals(str(cleaned, "layout_hash", ""))) {
      String stamp = (at == null ? Instant.now() : at).toString();
      var carried =
          new SkillRecord(
              saved.skillId(),
              saved.profileId(),
              saved.recipeId(),
              saved.machineType(),
              Rules.clean(str(cleaned, "author_model", importingModel), 64),
              Status.VERIFIED,
              saved.layoutHash(),
              intVal(cleaned, "verified_runs", 1),
              0,
              0,
              longVal(cleaned, "total_clicks", 0),
              longVal(cleaned, "total_ticks", 0),
              "",
              stamp,
              str(cleaned, "verified_at", stamp),
              profile,
              recipe);
      store.put(saved.skillId(), toJson(carried));
      return carried;
    }
    return saved;
  }

  static JsonObject listSummaries(
      Map<String, JsonObject> store, String filterStatus, int offset, int limit) {
    var out = new JsonObject();
    var arr = new JsonArray();
    if (store == null || store.isEmpty()) {
      out.addProperty("total", 0);
      out.add("skills", arr);
      return out;
    }
    int matched = 0;
    int off = Math.max(0, offset);
    int lim = Math.max(1, Math.min(50, limit));
    for (JsonObject raw : store.values()) {
      SkillRecord r = fromJson(raw);
      if (r == null) continue;
      if (filterStatus != null
          && !filterStatus.isBlank()
          && !r.status().name().equalsIgnoreCase(filterStatus.strip())) continue;
      if (matched++ < off) continue;
      if (arr.size() < lim) {
        var row = new JsonObject();
        row.addProperty("skill_id", r.skillId());
        row.addProperty("profile_id", r.profileId());
        row.addProperty("recipe_id", r.recipeId());
        row.addProperty("machine_type", r.machineType());
        row.addProperty("status", r.status().name().toLowerCase(Locale.ROOT));
        row.addProperty("author_model", r.authorModel());
        row.addProperty("verified_runs", r.verifiedRuns());
        row.addProperty("failed_runs", r.failedRuns());
        row.addProperty("avg_clicks", r.avgClicks());
        row.addProperty("avg_ticks", r.avgTicks());
        row.addProperty("layout_hash", r.layoutHash());
        if (!r.invalidationReason().isEmpty()) {
          row.addProperty("invalidation_reason", r.invalidationReason());
        }
        arr.add(row);
      }
    }
    out.addProperty("total", matched);
    out.add("skills", arr);
    return out;
  }

  static JsonObject toJson(SkillRecord r) {
    var o = new JsonObject();
    o.addProperty("schema_version", GenericMachineSpec.SCHEMA_VERSION);
    o.addProperty("skill_id", r.skillId());
    o.addProperty("profile_id", r.profileId());
    o.addProperty("recipe_id", r.recipeId());
    o.addProperty("machine_type", r.machineType());
    o.addProperty("author_model", r.authorModel());
    o.addProperty("status", r.status().name().toLowerCase(Locale.ROOT));
    o.addProperty("layout_hash", r.layoutHash());
    o.addProperty("verified_runs", r.verifiedRuns());
    o.addProperty("failed_runs", r.failedRuns());
    o.addProperty("consecutive_failures", r.consecutiveFailures());
    o.addProperty("total_clicks", r.totalClicks());
    o.addProperty("total_ticks", r.totalTicks());
    o.addProperty("avg_clicks", r.avgClicks());
    o.addProperty("avg_ticks", r.avgTicks());
    if (!r.invalidationReason().isEmpty()) o.addProperty("invalidation_reason", r.invalidationReason());
    o.addProperty("updated_at", r.updatedAt());
    if (!r.verifiedAt().isEmpty()) o.addProperty("verified_at", r.verifiedAt());
    o.add("profile", GenericMachineSpec.toJson(r.profile()));
    o.add("recipe", GenericMachineSpec.toJson(r.recipe()));
    return o;
  }

  static SkillRecord fromJson(JsonObject raw) {
    if (raw == null || !raw.has("profile") || !raw.has("recipe")) return null;
    try {
      var profile = GenericMachineSpec.parseProfile(raw.getAsJsonObject("profile"));
      var recipe = GenericMachineSpec.parseRecipe(raw.getAsJsonObject("recipe"));
      String skillId = cleanId(str(raw, "skill_id", ""), profile.profileId(), recipe.recipeId());
      return new SkillRecord(
          skillId,
          profile.profileId(),
          recipe.recipeId(),
          str(raw, "machine_type", "slotted_processor"),
          str(raw, "author_model", ""),
          Status.parse(str(raw, "status", "candidate")),
          str(raw, "layout_hash", GenericMachineSpec.layoutHash(profile)),
          intVal(raw, "verified_runs", 0),
          intVal(raw, "failed_runs", 0),
          intVal(raw, "consecutive_failures", 0),
          longVal(raw, "total_clicks", 0),
          longVal(raw, "total_ticks", 0),
          str(raw, "invalidation_reason", ""),
          str(raw, "updated_at", ""),
          str(raw, "verified_at", ""),
          profile,
          recipe);
    } catch (RuntimeException invalid) {
      return null;
    }
  }

  private static void stripLocalFields(JsonElement el) {
    if (el == null) return;
    if (el.isJsonArray()) {
      for (JsonElement child : el.getAsJsonArray()) stripLocalFields(child);
    } else if (el.isJsonObject()) {
      JsonObject obj = el.getAsJsonObject();
      boolean keepGuiCoords =
          obj.has("role_id") || obj.has("widget_class") || obj.has("id") && obj.has("width");
      for (String key : List.copyOf(obj.keySet())) {
        if (!keepGuiCoords && LOCAL_ONLY_KEYS.contains(key)) {
          obj.remove(key);
        } else {
          stripLocalFields(obj.get(key));
        }
      }
    }
  }

  private static String cleanId(String raw, String profileId, String recipeId) {
    String base = raw == null || raw.isBlank() ? (profileId + "::" + recipeId) : raw;
    return Rules.clean(base, 128).replaceAll("[^a-zA-Z0-9_:.-]", "_");
  }

  private static String str(JsonObject o, String k, String fallback) {
    return o != null && o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : fallback;
  }

  private static int intVal(JsonObject o, String k, int fallback) {
    return o != null && o.has(k) && o.get(k).isJsonPrimitive() && o.get(k).getAsJsonPrimitive().isNumber()
        ? o.get(k).getAsInt()
        : fallback;
  }

  private static long longVal(JsonObject o, String k, long fallback) {
    return o != null && o.has(k) && o.get(k).isJsonPrimitive() && o.get(k).getAsJsonPrimitive().isNumber()
        ? o.get(k).getAsLong()
        : fallback;
  }
}
