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
    if (cfg.fullGameControl || "FULL".equals(cfg.permission)) return PASS;
    if ("ASK".equals(cfg.permission) && env.askApproved()) return PASS;

    String familyDenial =
        PermissionPolicy.denial(
            tool,
            new PermissionPolicy.Grants(
                cfg.permission,
                cfg.allowContainers,
                cfg.allowGui,
                cfg.allowDrop,
                cfg.allowEntityUse));
    if (!familyDenial.isBlank()) return refuse(familyDenial);

    boolean limited = "LIMITED".equals(cfg.permission);
    if (limited && env.needsInputPermission(tool) && !cfg.allowInput) {
      return refuse("失败：有限模式尚未允许通用按键，请在背包与操作页授权");
    }
    if (limited) {
      String denial =
          Rules.limitedDenial(tool, safeArgs, cfg.allowMine, cfg.allowPlace, cfg.allowHunt);
      if (!denial.isEmpty()
          && !("game_command".equals(tool)
              && env.playerCommand(string(safeArgs, "command", ""), env.commands()))) {
        return refuse(denial);
      }
    }
    return limited ? PASS : ASK;
  }

  private static boolean writeGated(String tool, JsonObject args) {
    if (!Rules.WRITE.contains(tool)) return false;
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
