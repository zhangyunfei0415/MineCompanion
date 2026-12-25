package dev.mibao.companion;

import com.google.gson.JsonObject;

/**
 * The access-control checks a call must pass before anything in the batch runs.
 *
 * <p>Phase C2 asks for an all-or-nothing batch. Running these checks inside {@code perform} answers
 * the call that was refused and then keeps executing the calls behind it, against a world the
 * refusal just said the model may not touch. Checking them first lets the loop answer every
 * remaining call instead.
 *
 * <p>{@link Kind#NEEDS_APPROVAL} is deliberately not a refusal: the player may still approve the
 * action, so the rest of the batch waits with it.
 */
public final class PreDispatchGate {
  private PreDispatchGate() {}

  public enum Kind {
    PASS,
    NEEDS_APPROVAL,
    REFUSED
  }

  public record Verdict(Kind kind, String message) {}

  /** Supplies the state the checks read; the live implementation lives in {@link Agent}. */
  public interface Env {
    /** Whether AI control is currently granted. */
    boolean enabled();

    default boolean inputFocusPermitted() {
      return true;
    }

    default boolean respondingToThreat() {
      return false;
    }

    /** Whether the health-recovery restriction is in force. */
    boolean recovering();

    /** The permission settings in force. */
    Store.Config config();

    /** The command profile used by the player-command exception. */
    CommandProfile commands();

    /** Whether {@code tool} is in the allowlist that health recovery still permits. */
    boolean recoveryAllows(String tool);

    /** Whether limited mode must ask before this tool may send raw input. */
    boolean needsInputPermission(String tool);

    /** Whether this command is one the player may always run. */
    boolean playerCommand(String command, CommandProfile profile);

    /** Whether the player already approved this task in the current epoch. */
    boolean askApproved();

    default boolean resumeRemoves(JsonObject args) {
      return true;
    }
  }

  /** Tools the loop may still answer while the player is recovering. */
  private static final java.util.Set<String> REMAINS_ALLOWED_DURING_RECOVERY =
      java.util.Set.of("task_cancel", "decision_status", "permission_status");

  private static final Verdict PASS = new Verdict(Kind.PASS, "");
  private static final Verdict ASK = new Verdict(Kind.NEEDS_APPROVAL, "");

  private static Verdict refuse(String message) {
    return new Verdict(Kind.REFUSED, message);
  }

  /**
   * Decides whether one call may run now.
   *
   * @param tool the tool name the model asked for
   * @param args the call arguments, which some permission families inspect
   * @param env the current control and permission state
   * @return the verdict; only {@link Kind#PASS} permits dispatch
   */
  public static Verdict check(String tool, JsonObject args, Env env) {
    JsonObject safeArgs = args == null ? new JsonObject() : args;
    Store.Config cfg = env.config();
    if (!Rules.TOOLS.contains(tool)) return refuse("错误：未知工具");
    if (!env.enabled()) return refuse("失败：AI 没有控制权");
    if ("gui_distribute".equals(tool)) {
      try {
        GuiDistributeArgs.parse(safeArgs);
      } catch (IllegalArgumentException invalid) {
        return refuse("失败：" + invalid.getMessage());
      }
    }
    if ("craft_grid".equals(tool)) {
      try {
        CraftGridArgs.parse(safeArgs);
      } catch (IllegalArgumentException invalid) {
        return refuse("失败：" + invalid.getMessage());
      }
    }
    if ("configure_pipe".equals(tool)) {
      try {
        PipezCompat.parseDirection(string(safeArgs, "side", ""));
        PipezCompat.TargetMode.parse(string(safeArgs, "mode", ""));
      } catch (IllegalArgumentException invalid) {
        return refuse("失败：" + invalid.getMessage());
      }
    }
    String error = BlueprintOperations.validate(tool, safeArgs);
    if (!error.isEmpty()) return refuse("失败：" + error);
    var op = BlueprintOperations.classify(tool, safeArgs);
    if (op == BlueprintOperations.Kind.STOP || op == BlueprintOperations.Kind.READ) return PASS;
    if ("material_prep".equals(tool)
        && (MaterialPrepArgs.isReadOnly(safeArgs)
            || MaterialPrepArgs.isStop(safeArgs)
            || "reconcile".equals(MaterialPrepArgs.action(safeArgs)))) {
      return PASS;
    }
    if (env.recovering()
        && !env.recoveryAllows(tool)
        && !REMAINS_ALLOWED_DURING_RECOVERY.contains(tool)) {
      return refuse("失败：[RECOVERY_REQUIRED] 生命恢复中，请先观察、进食或等待恢复。");
    }
    if (!writeGated(tool, safeArgs)) return PASS;
    if (!env.inputFocusPermitted()) {
      return refuse("失败：[INPUT_FOCUS] 窗口失焦且后台操作未启用");
    }
    if (env.respondingToThreat()) {
      return refuse("失败：[THREAT_ACTIVE] 正在本地避险，请查看 status 和原请求回执");
    }
    ApprovalPresetPolicy.Preset preset =
        ApprovalPresetPolicy.explicit(cfg.approvalPreset);
    if (cfg.fullGameControl) return PASS;
    if (preset == null && "FULL".equals(cfg.permission)) return PASS;
    if (preset == null && "ASK".equals(cfg.permission) && env.askApproved()) return PASS;

    // Explicit presets change approval behavior only; they never bypass the player's existing
    // fine-grained grants, so grant checks use the LIMITED family policy for them as well.
    String familyDenial =
        PermissionPolicy.denial(
            tool,
            new PermissionPolicy.Grants(
                preset == null ? cfg.permission : "LIMITED",
                cfg.allowContainers,
                cfg.allowGui,
                cfg.allowDrop,
                cfg.allowEntityUse));
    if (!familyDenial.isBlank()) return refuse(familyDenial);

    boolean limited = preset != null || "LIMITED".equals(cfg.permission);
    // Reconciliation only reads original evidence and updates the local ledger. No menu is opened.
    if (limited && "material_prep".equals(tool)) {
      String matAct = MaterialPrepArgs.action(safeArgs);
      if ("save_machine_skill".equals(matAct)) {
        // Local skill persistence writes no world blocks or container GUIs.
      } else {
        if (!"reconcile".equals(matAct) && !cfg.allowContainers) {
          return refuse("失败：[PERMISSION_REQUIRED] material_prep 写操作未获容器权限");
        }
        if (!cfg.allowGui) return refuse("失败：[PERMISSION_REQUIRED] 备料需要 GUI 操作权限");
      }
      boolean needsWorldPlace =
          safeArgs.has("allow_world_changes")
              && safeArgs.get("allow_world_changes").isJsonPrimitive()
              && safeArgs.get("allow_world_changes").getAsBoolean();
      if (!needsWorldPlace && safeArgs.has("stations") && safeArgs.get("stations").isJsonArray()) {
        for (var st : safeArgs.getAsJsonArray("stations")) {
          if (!st.isJsonObject()) continue;
          String kind = string(st.getAsJsonObject(), "kind", "");
          if ("water_source".equals(kind) || "water_cauldron".equals(kind)) {
            needsWorldPlace = true;
            break;
          }
        }
      }
      if (needsWorldPlace && !cfg.allowPlace) {
        return refuse("失败：[PERMISSION_REQUIRED] 备料放置工位或取水操作需要放置权限");
      }
    } else if (limited && op == BlueprintOperations.Kind.PREPARE) {
      boolean needsContainers =
          (safeArgs.has("sources") && !safeArgs.get("sources").isJsonNull())
              || (safeArgs.has("destination") && !safeArgs.get("destination").isJsonNull())
              || safeArgs.has("furnace")
              || safeArgs.has("table");
      if (needsContainers && !cfg.allowContainers)
        return refuse("失败：[PERMISSION_REQUIRED] 备料未获容器权限");
      if (!cfg.allowGui) return refuse("失败：[PERMISSION_REQUIRED] 备料需要 GUI 操作权限");
    }
    if (limited && op == BlueprintOperations.Kind.RESUME
        && !cfg.allowMine && env.resumeRemoves(safeArgs))
      return refuse("失败：[PERMISSION_REQUIRED] 断点需要拆架，未获采集权限，可显式保留临设");
    if (limited && env.needsInputPermission(tool) && !cfg.allowInput) {
      return refuse("失败：有限模式尚未允许通用按键，请在背包与操作页授权");
    }
    if (limited) {
      if ("auto_action".equals(tool)) {
        try {
          var autoMode = GeneratorPolicy.AutoMode.parse(string(safeArgs, "mode", ""));
          if (autoMode == GeneratorPolicy.AutoMode.MINE_HOLD && !cfg.allowMine)
            return refuse("失败：当前禁止采集；请在权限面板授权");
          if (autoMode == GeneratorPolicy.AutoMode.ATTACK_CLICK && !cfg.allowHunt)
            return refuse("失败：当前禁止主动清怪；请在权限面板授权");
          if ((autoMode == GeneratorPolicy.AutoMode.USE_HOLD
                  || autoMode == GeneratorPolicy.AutoMode.USE_CLICK)
              && !cfg.allowPlace
              && !cfg.allowContainers)
            return refuse("失败：[PERMISSION_REQUIRED] 有限模式未允许方块交互/放置");
        } catch (IllegalArgumentException ignored) {
          // Invalid mode strings are handled by the tool's own validator/executor.
        }
      }
      String denial =
          Rules.limitedDenial(tool, safeArgs, cfg.allowMine, cfg.allowPlace, cfg.allowHunt);
      if (!denial.isEmpty()
          && !("game_command".equals(tool)
              && env.playerCommand(string(safeArgs, "command", ""), env.commands()))) {
        return refuse(denial);
      }
    }
    var decision =
        ApprovalPresetPolicy.allowedWriteDecision(preset, tool, env.askApproved());
    if (decision == ApprovalPresetPolicy.Decision.PASS) return PASS;
    if (decision == ApprovalPresetPolicy.Decision.NEEDS_APPROVAL) return ASK;
    return limited ? PASS : ASK;
  }

  private static boolean writeGated(String tool, JsonObject args) {
    if ("policy_whitelist".equals(tool)) {
      String act = string(args, "action", "list").strip().toLowerCase(java.util.Locale.ROOT);
      return !act.isBlank() && !"list".equals(act);
    }
    if (!BlueprintOperations.writes(tool, args)) return false;
    return !("terraform_control".equals(tool)
        && java.util.Set.of("", "status")
            .contains(
                string(args, "action", "status").strip().toLowerCase(java.util.Locale.ROOT)));
  }

  private static String string(JsonObject object, String key, String fallback) {
    var value = object.get(key);
    return value == null || value.isJsonNull() || !value.isJsonPrimitive()
        ? fallback
        : value.getAsString();
  }
}
