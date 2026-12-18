package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;

/**
 * Pure declarative specification for unfamiliar modded workstations and custom crafting machines.
 * Contains zero mod-specific identifiers or world/Minecraft runtime dependencies.
 */
final class GenericMachineSpec {
  static final int SCHEMA_VERSION = 1;

  enum RoleKind {
    INPUT_GRID,
    INPUT_PRIMARY,
    INPUT_SECONDARY,
    INPUT_FUEL,
    INPUT_CATALYST,
    OUTPUT_PRIMARY,
    OUTPUT_BYPRODUCT,
    OUTPUT_ANY,
    GHOST_OR_LOCKED;

    static RoleKind parse(String raw) {
      if (raw == null || raw.isBlank()) {
        throw new IllegalArgumentException("[INVALID_MACHINE_PROFILE] slot.role_kind 不能为空");
      }
      return switch (raw.strip().toLowerCase(Locale.ROOT)) {
        case "input_grid" -> INPUT_GRID;
        case "input_primary" -> INPUT_PRIMARY;
        case "input_secondary" -> INPUT_SECONDARY;
        case "input_fuel" -> INPUT_FUEL;
        case "input_catalyst" -> INPUT_CATALYST;
        case "output_primary" -> OUTPUT_PRIMARY;
        case "output_byproduct" -> OUTPUT_BYPRODUCT;
        case "output_any" -> OUTPUT_ANY;
        case "ghost_or_locked" -> GHOST_OR_LOCKED;
        default -> throw new IllegalArgumentException("[INVALID_MACHINE_PROFILE] 未知槽位角色: " + raw);
      };
    }

    boolean isInput() {
      return this == INPUT_GRID
          || this == INPUT_PRIMARY
          || this == INPUT_SECONDARY
          || this == INPUT_FUEL
          || this == INPUT_CATALYST;
    }

    boolean isOutput() {
      return this == OUTPUT_PRIMARY || this == OUTPUT_BYPRODUCT || this == OUTPUT_ANY;
    }
  }

  enum GridOrder {
    EXPLICIT,
    ROW_MAJOR,
    COLUMN_MAJOR;

    static GridOrder parse(String raw) {
      if (raw == null || raw.isBlank()) return EXPLICIT;
      return switch (raw.strip().toLowerCase(Locale.ROOT)) {
        case "explicit" -> EXPLICIT;
        case "row_major" -> ROW_MAJOR;
        case "column_major" -> COLUMN_MAJOR;
        default -> throw new IllegalArgumentException("[INVALID_MACHINE_PROFILE] 未知 grid_order: " + raw);
      };
    }
  }

  enum TriggerKind {
    AUTO_ON_FILL,
    BUTTON_CLICK,
    SHIFT_OR_CRAFT,
    REDSTONE_OR_EXTERNAL_WAIT;

    static TriggerKind parse(String raw) {
      if (raw == null || raw.isBlank()) return AUTO_ON_FILL;
      return switch (raw.strip().toLowerCase(Locale.ROOT)) {
        case "auto_on_fill" -> AUTO_ON_FILL;
        case "button_click" -> BUTTON_CLICK;
        case "shift_or_craft" -> SHIFT_OR_CRAFT;
        case "redstone_or_external_wait" -> REDSTONE_OR_EXTERNAL_WAIT;
        default -> throw new IllegalArgumentException("[INVALID_MACHINE_PROFILE] 未知 trigger_kind: " + raw);
      };
    }
  }

  enum ConsumptionTiming {
    ON_COMPLETE,
    IMMEDIATE_ON_INSERT,
    ON_OUTPUT_TAKE,
    GRADUAL;

    static ConsumptionTiming parse(String raw) {
      if (raw == null || raw.isBlank()) return ON_COMPLETE;
      return switch (raw.strip().toLowerCase(Locale.ROOT)) {
        case "on_complete" -> ON_COMPLETE;
        case "immediate_on_insert" -> IMMEDIATE_ON_INSERT;
        case "on_output_take" -> ON_OUTPUT_TAKE;
        case "gradual" -> GRADUAL;
        default -> throw new IllegalArgumentException(
            "[INVALID_MACHINE_PROFILE] 未知 consumption_timing: " + raw);
      };
    }
  }

  enum ProgressKind {
    CONTAINER_DATA,
    SLOT_CHANGE,
    NONE;

    static ProgressKind parse(String raw) {
      if (raw == null || raw.isBlank()) return SLOT_CHANGE;
      return switch (raw.strip().toLowerCase(Locale.ROOT)) {
        case "container_data" -> CONTAINER_DATA;
        case "slot_change" -> SLOT_CHANGE;
        case "none" -> NONE;
        default -> throw new IllegalArgumentException("[INVALID_MACHINE_PROFILE] 未知 progress_kind: " + raw);
      };
    }
  }

  enum ExtractionMode {
    QUICK_MOVE_WITH_PICKUP_FALLBACK,
    PICKUP_ONLY,
    QUICK_MOVE_ONLY;

    static ExtractionMode parse(String raw) {
      if (raw == null || raw.isBlank()) return QUICK_MOVE_WITH_PICKUP_FALLBACK;
      return switch (raw.strip().toLowerCase(Locale.ROOT)) {
        case "quick_move_with_pickup_fallback" -> QUICK_MOVE_WITH_PICKUP_FALLBACK;
        case "pickup_only" -> PICKUP_ONLY;
        case "quick_move_only" -> QUICK_MOVE_ONLY;
        default -> throw new IllegalArgumentException(
            "[INVALID_MACHINE_PROFILE] 未知 extraction_mode: " + raw);
      };
    }
  }

  record MatchSpec(
      List<String> blockIds,
      List<String> menuClasses,
      List<String> portableSignatures,
      List<String> layoutSignatures) {}

  record SlotSpec(
      String roleId,
      RoleKind kind,
      int x,
      int y,
      int containerSlot,
      int menuSlotHint,
      int maxStack,
      boolean draggable,
      boolean required,
      int row,
      int col) {
    boolean hasCoords() {
      return x >= 0 && y >= 0;
    }
  }

  record ControlSpec(
      String id, String text, String widgetClass, int x, int y, int width, int height, int button) {}

  record TriggerSpec(TriggerKind kind, String controlId, int delayTicks) {}

  record ProgressSpec(
      ProgressKind kind,
      int progressDataIndex,
      int maxProgressDataIndex,
      int readinessDataIndex,
      int minReadinessValue,
      int maxStallTicks,
      int maxProcessTicks,
      boolean expectInputRemainingUntilComplete) {}

  record MachineProfile(
      int schemaVersion,
      String profileId,
      String displayName,
      MatchSpec match,
      GridOrder gridOrder,
      List<SlotSpec> slots,
      List<ControlSpec> controls,
      TriggerSpec trigger,
      ConsumptionTiming consumptionTiming,
      ProgressSpec progress,
      ExtractionMode extractionMode,
      Map<String, String> metadata) {}

  record IngredientEntry(String matcher, int count, String targetRole, boolean reusable) {}

  record OutputEntry(String item, int count, String targetRole, boolean byproduct) {}

  record ProcessRecipe(
      String recipeId,
      List<IngredientEntry> inputs,
      List<OutputEntry> outputs,
      List<String> gridPattern,
      Map<String, String> keyMatchers,
      int maxBatchesPerVisit,
      int processTicksHint) {}

  private GenericMachineSpec() {}

  static MachineProfile parseProfile(JsonObject raw) {
    if (raw == null) {
      throw new IllegalArgumentException("[INVALID_MACHINE_PROFILE] machine profile 不能为空");
    }
    BundleSanitizer.assertClean(raw);
    String profileId = clean(str(raw, "profile_id", ""), 80);
    if (profileId.isEmpty()) {
      throw new IllegalArgumentException("[INVALID_MACHINE_PROFILE] 缺少 profile_id");
    }
    int schemaVersion = intVal(raw, "schema_version", SCHEMA_VERSION);
    String displayName = clean(str(raw, "display_name", profileId), 80);
    MatchSpec match = parseMatch(obj(raw, "match"));
    GridOrder gridOrder = GridOrder.parse(str(raw, "grid_order", "explicit"));

    List<SlotSpec> slots = new ArrayList<>();
    Set<String> seenRoles = new HashSet<>();
    JsonArray rawSlots = arr(raw, "slots");
    if (rawSlots == null || rawSlots.isEmpty()) {
      throw new IllegalArgumentException("[INVALID_MACHINE_PROFILE] slots 不能为空");
    }
    boolean hasInput = false;
    boolean hasOutput = false;
    for (var el : rawSlots) {
      if (!el.isJsonObject()) {
        throw new IllegalArgumentException("[INVALID_MACHINE_PROFILE] slot 元素必须为对象");
      }
      var so = el.getAsJsonObject();
      String roleId = clean(str(so, "role_id", ""), 64);
      if (roleId.isEmpty() || !seenRoles.add(roleId)) {
        throw new IllegalArgumentException("[INVALID_MACHINE_PROFILE] slot.role_id 缺失或重复: " + roleId);
      }
      RoleKind kind = RoleKind.parse(str(so, "role_kind", ""));
      hasInput |= kind.isInput();
      hasOutput |= kind.isOutput();
      int x = intVal(so, "x", -1);
      int y = intVal(so, "y", -1);
      int cSlot = intVal(so, "container_slot", -1);
      int mHint = intVal(so, "menu_slot_hint", -1);
      int maxStack = Math.max(1, Math.min(64, intVal(so, "max_stack", 64)));
      boolean draggable = boolVal(so, "draggable", kind == RoleKind.INPUT_GRID);
      boolean required = boolVal(so, "required", kind != RoleKind.GHOST_OR_LOCKED);
      int row = intVal(so, "row", 0);
      int col = intVal(so, "col", 0);
      slots.add(new SlotSpec(roleId, kind, x, y, cSlot, mHint, maxStack, draggable, required, row, col));
    }
    if (!hasInput || !hasOutput) {
      throw new IllegalArgumentException("[INVALID_MACHINE_PROFILE] machine 至少需要 1 个输入槽和 1 个输出槽");
    }

    List<ControlSpec> controls = new ArrayList<>();
    JsonArray rawCtrls = arr(raw, "controls");
    if (rawCtrls != null) {
      for (var el : rawCtrls) {
        if (!el.isJsonObject()) continue;
        var co = el.getAsJsonObject();
        String cid = clean(str(co, "id", ""), 64);
        if (cid.isEmpty()) {
          throw new IllegalArgumentException("[INVALID_MACHINE_PROFILE] control.id 不能为空");
        }
        controls.add(
            new ControlSpec(
                cid,
                clean(str(co, "text", ""), 80),
                clean(str(co, "widget_class", ""), 120),
                intVal(co, "x", -1),
                intVal(co, "y", -1),
                intVal(co, "width", 0),
                intVal(co, "height", 0),
                Math.max(0, Math.min(2, intVal(co, "button", 0)))));
      }
    }

    JsonObject tObj = obj(raw, "trigger");
    TriggerSpec trigger =
        tObj == null
            ? new TriggerSpec(TriggerKind.AUTO_ON_FILL, "", 0)
            : new TriggerSpec(
                TriggerKind.parse(str(tObj, "kind", "auto_on_fill")),
                clean(str(tObj, "control_id", ""), 64),
                Math.max(0, Math.min(200, intVal(tObj, "delay_ticks", 0))));
    if (trigger.kind() == TriggerKind.BUTTON_CLICK && trigger.controlId().isEmpty()) {
      throw new IllegalArgumentException("[INVALID_MACHINE_PROFILE] button_click 必须指定 trigger.control_id");
    }

    ConsumptionTiming timing = ConsumptionTiming.parse(str(raw, "consumption_timing", "on_complete"));
    JsonObject pObj = obj(raw, "progress");
    ProgressSpec progress =
        pObj == null
            ? new ProgressSpec(ProgressKind.SLOT_CHANGE, -1, -1, -1, 0, 200, 1200, true)
            : new ProgressSpec(
                ProgressKind.parse(str(pObj, "kind", "slot_change")),
                intVal(pObj, "progress_data_index", -1),
                intVal(pObj, "max_progress_data_index", -1),
                intVal(pObj, "readiness_data_index", -1),
                intVal(pObj, "min_readiness_value", 0),
                Math.max(10, Math.min(12000, intVal(pObj, "max_stall_ticks", 240))),
                Math.max(20, Math.min(24000, intVal(pObj, "max_process_ticks", 1600))),
                boolVal(pObj, "expect_input_remaining_until_complete", timing != ConsumptionTiming.IMMEDIATE_ON_INSERT));
    ExtractionMode extractionMode =
        ExtractionMode.parse(str(raw, "extraction_mode", "quick_move_with_pickup_fallback"));

    Map<String, String> meta = new TreeMap<>();
    JsonObject rawMeta = obj(raw, "metadata");
    if (rawMeta != null) {
      for (var e : rawMeta.entrySet()) {
        if (e.getValue().isJsonPrimitive()) {
          meta.put(clean(e.getKey(), 64), clean(e.getValue().getAsString(), 160));
        }
      }
    }
    return new MachineProfile(
        schemaVersion,
        profileId,
        displayName,
        match,
        gridOrder,
        List.copyOf(slots),
        List.copyOf(controls),
        trigger,
        timing,
        progress,
        extractionMode,
        Map.copyOf(meta));
  }

  static ProcessRecipe parseRecipe(JsonObject raw) {
    if (raw == null) {
      throw new IllegalArgumentException("[INVALID_MACHINE_PROCESS] machine recipe 不能为空");
    }
    BundleSanitizer.assertClean(raw);
    String recipeId = clean(str(raw, "recipe_id", ""), 120);
    if (recipeId.isEmpty()) {
      throw new IllegalArgumentException("[INVALID_MACHINE_PROCESS] 缺少 recipe_id");
    }

    List<String> gridPattern = new ArrayList<>();
    JsonArray patArr = arr(raw, "grid_pattern");
    if (patArr != null) {
      for (var el : patArr) {
        if (el.isJsonPrimitive()) gridPattern.add(clean(el.getAsString(), 16));
      }
    }
    Map<String, String> keyMatchers = new LinkedHashMap<>();
    JsonObject keysObj = obj(raw, "key_matchers");
    if (keysObj != null) {
      for (var e : keysObj.entrySet()) {
        if (e.getValue().isJsonPrimitive() && !e.getKey().isBlank()) {
          keyMatchers.put(clean(e.getKey(), 4), clean(e.getValue().getAsString(), 160));
        }
      }
    }

    List<IngredientEntry> inputs = new ArrayList<>();
    JsonArray inArr = arr(raw, "inputs");
    if (inArr != null) {
      for (var el : inArr) {
        if (!el.isJsonObject()) continue;
        var io = el.getAsJsonObject();
        String matcher = clean(str(io, "item", str(io, "matcher", "")), 160);
        int count = Math.max(1, Math.min(64, intVal(io, "count", 1)));
        String role = clean(str(io, "target_role", ""), 64);
        boolean reusable = boolVal(io, "reusable", false);
        if (matcher.isEmpty()) {
          throw new IllegalArgumentException("[INVALID_MACHINE_PROCESS] input.matcher/item 不能为空");
        }
        inputs.add(new IngredientEntry(matcher, count, role, reusable));
      }
    }
    if (inputs.isEmpty() && (gridPattern.isEmpty() || keyMatchers.isEmpty())) {
      throw new IllegalArgumentException(
          "[INVALID_MACHINE_PROCESS] inputs 或 (grid_pattern + key_matchers) 至少须提供一种");
    }

    List<OutputEntry> outputs = new ArrayList<>();
    JsonArray outArr = arr(raw, "outputs");
    if (outArr == null || outArr.isEmpty()) {
      throw new IllegalArgumentException("[INVALID_MACHINE_PROCESS] outputs 不能为空");
    }
    boolean hasPrimary = false;
    for (var el : outArr) {
      if (!el.isJsonObject()) continue;
      var oo = el.getAsJsonObject();
      String item = clean(str(oo, "item", ""), 160);
      int count = Math.max(1, Math.min(64, intVal(oo, "count", 1)));
      String role = clean(str(oo, "target_role", ""), 64);
      boolean byproduct = boolVal(oo, "byproduct", false);
      if (item.isEmpty()) {
        throw new IllegalArgumentException("[INVALID_MACHINE_PROCESS] output.item 不能为空");
      }
      if (!byproduct) hasPrimary = true;
      outputs.add(new OutputEntry(item, count, role, byproduct));
    }
    if (!hasPrimary) {
      throw new IllegalArgumentException("[INVALID_MACHINE_PROCESS] 至少需要 1 个主产物 output(byproduct=false)");
    }

    int maxBatches = Math.max(1, Math.min(64, intVal(raw, "max_batches_per_visit", 16)));
    int ticksHint = Math.max(1, Math.min(12000, intVal(raw, "process_ticks_hint", 40)));
    return new ProcessRecipe(
        recipeId,
        List.copyOf(inputs),
        List.copyOf(outputs),
        List.copyOf(gridPattern),
        Map.copyOf(keyMatchers),
        maxBatches,
        ticksHint);
  }

  static JsonObject toJson(MachineProfile p) {
    var o = new JsonObject();
    o.addProperty("schema_version", p.schemaVersion());
    o.addProperty("profile_id", p.profileId());
    o.addProperty("display_name", p.displayName());
    var m = new JsonObject();
    m.add("block_ids", strArray(p.match().blockIds()));
    m.add("menu_classes", strArray(p.match().menuClasses()));
    m.add("portable_signatures", strArray(p.match().portableSignatures()));
    m.add("layout_signatures", strArray(p.match().layoutSignatures()));
    o.add("match", m);
    o.addProperty("grid_order", p.gridOrder().name().toLowerCase(Locale.ROOT));
    var sArr = new JsonArray();
    for (var s : p.slots()) {
      var so = new JsonObject();
      so.addProperty("role_id", s.roleId());
      so.addProperty("role_kind", s.kind().name().toLowerCase(Locale.ROOT));
      so.addProperty("x", s.x());
      so.addProperty("y", s.y());
      so.addProperty("container_slot", s.containerSlot());
      if (s.menuSlotHint() >= 0) so.addProperty("menu_slot_hint", s.menuSlotHint());
      so.addProperty("max_stack", s.maxStack());
      so.addProperty("draggable", s.draggable());
      so.addProperty("required", s.required());
      so.addProperty("row", s.row());
      so.addProperty("col", s.col());
      sArr.add(so);
    }
    o.add("slots", sArr);
    var cArr = new JsonArray();
    for (var c : p.controls()) {
      var co = new JsonObject();
      co.addProperty("id", c.id());
      if (!c.text().isEmpty()) co.addProperty("text", c.text());
      if (!c.widgetClass().isEmpty()) co.addProperty("widget_class", c.widgetClass());
      co.addProperty("x", c.x());
      co.addProperty("y", c.y());
      co.addProperty("width", c.width());
      co.addProperty("height", c.height());
      co.addProperty("button", c.button());
      cArr.add(co);
    }
    o.add("controls", cArr);
    var tObj = new JsonObject();
    tObj.addProperty("kind", p.trigger().kind().name().toLowerCase(Locale.ROOT));
    if (!p.trigger().controlId().isEmpty()) tObj.addProperty("control_id", p.trigger().controlId());
    tObj.addProperty("delay_ticks", p.trigger().delayTicks());
    o.add("trigger", tObj);
    o.addProperty("consumption_timing", p.consumptionTiming().name().toLowerCase(Locale.ROOT));
    var pObj = new JsonObject();
    pObj.addProperty("kind", p.progress().kind().name().toLowerCase(Locale.ROOT));
    pObj.addProperty("progress_data_index", p.progress().progressDataIndex());
    pObj.addProperty("max_progress_data_index", p.progress().maxProgressDataIndex());
    pObj.addProperty("readiness_data_index", p.progress().readinessDataIndex());
    pObj.addProperty("min_readiness_value", p.progress().minReadinessValue());
    pObj.addProperty("max_stall_ticks", p.progress().maxStallTicks());
    pObj.addProperty("max_process_ticks", p.progress().maxProcessTicks());
    pObj.addProperty("expect_input_remaining_until_complete", p.progress().expectInputRemainingUntilComplete());
    o.add("progress", pObj);
    o.addProperty("extraction_mode", p.extractionMode().name().toLowerCase(Locale.ROOT));
    if (!p.metadata().isEmpty()) {
      var meta = new JsonObject();
      p.metadata().forEach(meta::addProperty);
      o.add("metadata", meta);
    }
    return o;
  }

  static JsonObject toJson(ProcessRecipe r) {
    var o = new JsonObject();
    o.addProperty("recipe_id", r.recipeId());
    if (!r.gridPattern().isEmpty()) o.add("grid_pattern", strArray(r.gridPattern()));
    if (!r.keyMatchers().isEmpty()) {
      var km = new JsonObject();
      r.keyMatchers().forEach(km::addProperty);
      o.add("key_matchers", km);
    }
    var inArr = new JsonArray();
    for (var in : r.inputs()) {
      var io = new JsonObject();
      io.addProperty("matcher", in.matcher());
      io.addProperty("count", in.count());
      if (!in.targetRole().isEmpty()) io.addProperty("target_role", in.targetRole());
      io.addProperty("reusable", in.reusable());
      inArr.add(io);
    }
    o.add("inputs", inArr);
    var outArr = new JsonArray();
    for (var out : r.outputs()) {
      var oo = new JsonObject();
      oo.addProperty("item", out.item());
      oo.addProperty("count", out.count());
      if (!out.targetRole().isEmpty()) oo.addProperty("target_role", out.targetRole());
      oo.addProperty("byproduct", out.byproduct());
      outArr.add(oo);
    }
    o.add("outputs", outArr);
    o.addProperty("max_batches_per_visit", r.maxBatchesPerVisit());
    o.addProperty("process_ticks_hint", r.processTicksHint());
    return o;
  }

  static String layoutHash(MachineProfile p) {
    var structural = new JsonObject();
    structural.add("match", toJson(p).get("match"));
    structural.addProperty("grid_order", p.gridOrder().name());
    structural.addProperty("consumption_timing", p.consumptionTiming().name());
    var slots = new JsonArray();
    for (var s : p.slots()) {
      if (s.kind() == RoleKind.GHOST_OR_LOCKED) continue;
      var so = new JsonObject();
      so.addProperty("role_id", s.roleId());
      so.addProperty("role_kind", s.kind().name());
      so.addProperty("x", s.x());
      so.addProperty("y", s.y());
      so.addProperty("container_slot", s.containerSlot());
      slots.add(so);
    }
    structural.add("slots", slots);
    structural.add("trigger", toJson(p).get("trigger"));
    structural.add("progress", toJson(p).get("progress"));
    return CanonicalJson.sha256Hex(CanonicalJson.serialize(structural));
  }

  static boolean matchesItem(
      String matcher, String itemId, String fingerprint, Collection<String> itemTags) {
    if (matcher == null || matcher.isBlank()) return false;
    String m = matcher.trim();
    if (m.startsWith("tag:")) {
      String tag = m.substring(4).trim();
      return itemTags != null && !tag.isEmpty() && itemTags.contains(tag);
    }
    if (m.contains("#")) {
      return m.equals(fingerprint);
    }
    return m.equals(itemId);
  }

  private static MatchSpec parseMatch(JsonObject m) {
    if (m == null) return new MatchSpec(List.of(), List.of(), List.of(), List.of());
    return new MatchSpec(
        stringList(m, "block_ids"),
        stringList(m, "menu_classes"),
        stringList(m, "portable_signatures"),
        stringList(m, "layout_signatures"));
  }

  private static JsonArray strArray(List<String> items) {
    var arr = new JsonArray();
    for (String s : items) arr.add(s);
    return arr;
  }

  private static List<String> stringList(JsonObject o, String key) {
    JsonArray a = arr(o, key);
    if (a == null) return List.of();
    List<String> out = new ArrayList<>();
    for (var el : a) {
      if (el.isJsonPrimitive()) {
        String s = clean(el.getAsString(), 140);
        if (!s.isEmpty()) out.add(s);
      }
    }
    return List.copyOf(out);
  }

  private static String clean(String raw, int max) {
    return Rules.clean(raw == null ? "" : raw, max).trim();
  }

  private static JsonObject obj(JsonObject o, String k) {
    return o != null && o.has(k) && o.get(k).isJsonObject() ? o.getAsJsonObject(k) : null;
  }

  private static JsonArray arr(JsonObject o, String k) {
    return o != null && o.has(k) && o.get(k).isJsonArray() ? o.getAsJsonArray(k) : null;
  }

  private static String str(JsonObject o, String k, String fallback) {
    return o != null && o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : fallback;
  }

  private static int intVal(JsonObject o, String k, int fallback) {
    return o != null && o.has(k) && o.get(k).isJsonPrimitive() && o.get(k).getAsJsonPrimitive().isNumber()
        ? o.get(k).getAsInt()
        : fallback;
  }

  private static boolean boolVal(JsonObject o, String k, boolean fallback) {
    return o != null && o.has(k) && o.get(k).isJsonPrimitive() && o.get(k).getAsJsonPrimitive().isBoolean()
        ? o.get(k).getAsBoolean()
        : fallback;
  }
}
