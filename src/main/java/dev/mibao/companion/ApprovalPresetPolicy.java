package dev.mibao.companion;

import java.util.Locale;
import java.util.Set;

/**
 * Explicit three-tier approval presets layered over the existing fine-grained grants. Legacy
 * configurations (blank preset) keep their original gate semantics until the player selects one.
 */
public final class ApprovalPresetPolicy {
  public enum Preset {
    REQUEST_EACH("request_each", "请求批准", "写入按已获准范围逐次/按任务审批；超范围仍拒绝"),
    SMART_CUSTODY("smart_custody", "智能托管", "已获准的常规取料、生产、交付自动执行；高影响或歧义操作请求审批"),
    FULL_CUSTODY("full_custody", "完全托管", "玩家已开启的细项内自动执行与恢复，不要求逐批审批；显式禁用仍拒绝");

    private final String id;
    private final String label;
    private final String detail;

    Preset(String id, String label, String detail) {
      this.id = id;
      this.label = label;
      this.detail = detail;
    }

    public String id() {
      return id;
    }

    public String label() {
      return label;
    }

    public String detail() {
      return detail;
    }
  }

  private static final Set<String> HIGH_IMPACT =
      Set.of(
          "drop_inventory",
          "handoff_to_owner",
          "use_entity",
          "terraform_control",
          "terraform_run",
          "blueprint_build",
          "blueprint_rollback",
          "scaffold_build",
          "game_command",
          "write_sign",
          "break_block",
          "place_block",
          "hunt_mobs",
          "use_item_on_block",
          "ae_craft_confirm",
          "ae_pattern_action",
          "game_input",
          "policy_whitelist",
          "mine_area",
          "mine_branch",
          "mine_ore",
          "mine_return",
          "clear_area",
          "flatten_area",
          "dig_shaft",
          "dig_staircase",
          "dig_room",
          "excavate_chamber",
          "place_line",
          "place_wall",
          "place_platform",
          "fill_area",
          "rollback_undo");

  private ApprovalPresetPolicy() {}

  /** Returns the explicitly stored preset, or null for legacy/custom/unknown configuration. */
  public static Preset explicit(String raw) {
    if (raw == null || raw.isBlank()) return null;
    String id = raw.trim().toLowerCase(Locale.ROOT);
    for (var p : Preset.values()) if (p.id.equals(id)) return p;
    return null;
  }

  public static String canonical(String raw) {
    Preset p = explicit(raw);
    return p == null ? "" : p.id();
  }

  /** Legacy configs preserve their actual permission combination and are never upgraded silently. */
  public static boolean legacyCustom(String raw) {
    return explicit(raw) == null;
  }

  public static boolean enforcesFineGrainedGrants(Preset preset) {
    return preset != null;
  }

  public static boolean highImpact(String tool) {
    return tool != null && HIGH_IMPACT.contains(tool);
  }

  /** What the gate should do for an allowed write after all grant checks pass. */
  public static Decision allowedWriteDecision(Preset preset, String tool, boolean askApproved) {
    if (preset == null) return Decision.LEGACY;
    return switch (preset) {
      case REQUEST_EACH -> Decision.NEEDS_APPROVAL;
      case SMART_CUSTODY -> (askApproved || !highImpact(tool)) ? Decision.PASS : Decision.NEEDS_APPROVAL;
      case FULL_CUSTODY -> Decision.PASS;
    };
  }

  public enum Decision {
    LEGACY,
    PASS,
    NEEDS_APPROVAL
  }

  /** Captures the permission/preset/flag context that an approval was requested under. */
  public static String contextSignature(
      String permission,
      String preset,
      boolean fullGameControl,
      boolean allowContainers,
      boolean allowGui,
      boolean allowDrop,
      boolean allowEntityUse,
      boolean allowMine,
      boolean allowPlace,
      boolean allowHunt,
      boolean allowInput) {
    return String.valueOf(permission)
        + "|"
        + canonical(preset)
        + "|"
        + fullGameControl
        + "|"
        + allowContainers
        + "|"
        + allowGui
        + "|"
        + allowDrop
        + "|"
        + allowEntityUse
        + "|"
        + allowMine
        + "|"
        + allowPlace
        + "|"
        + allowHunt
        + "|"
        + allowInput;
  }

  /** Display-only label; does not alter grants or gate behavior. */
  public static String displayLabel(String raw, String permission, boolean fullGameControl) {
    Preset p = explicit(raw);
    if (p != null) return p.label();
    if (fullGameControl || "FULL".equals(permission)) return "旧版完全放权（自定义）";
    if ("LIMITED".equals(permission)) return "旧版有限权限（自定义）";
    if ("ASK".equals(permission)) return "旧版逐次批准（自定义）";
    return "自定义";
  }
}
