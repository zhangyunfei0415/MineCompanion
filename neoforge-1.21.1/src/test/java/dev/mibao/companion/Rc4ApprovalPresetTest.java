package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** W7 rc4 explicit approval presets keep fine-grained grants while changing approval behavior. */
class Rc4ApprovalPresetTest {
  private static final class FakeEnv implements PreDispatchGate.Env {
    final Store.Config config = new Store.Config();
    boolean askApproved;
    boolean enabled = true;
    final CommandProfile commands = new CommandProfile();

    @Override
    public boolean enabled() {
      return enabled;
    }

    @Override
    public boolean respondingToThreat() {
      return false;
    }

    @Override
    public boolean recovering() {
      return false;
    }

    @Override
    public Store.Config config() {
      return config;
    }

    @Override
    public CommandProfile commands() {
      return commands;
    }

    @Override
    public boolean recoveryAllows(String tool) {
      return true;
    }

    @Override
    public boolean needsInputPermission(String tool) {
      return false;
    }

    @Override
    public boolean playerCommand(String command, CommandProfile profile) {
      return false;
    }

    @Override
    public boolean askApproved() {
      return askApproved;
    }
  }

  private static PreDispatchGate.Kind kind(String tool, FakeEnv env) {
    return PreDispatchGate.check(tool, new JsonObject(), env).kind();
  }

  private static FakeEnv enabledGrants(String preset) {
    var env = new FakeEnv();
    env.config.approvalPreset = preset;
    env.config.allowContainers = true;
    env.config.allowGui = true;
    env.config.allowMine = true;
    env.config.allowPlace = true;
    env.config.allowDrop = true;
    env.config.allowEntityUse = true;
    return env;
  }

  @Test
  void legacyBlankPresetKeepsOriginalPermissionSemantics() {
    var env = new FakeEnv();
    env.config.permission = "LIMITED";
    env.config.allowDrop = false;
    env.config.approvalPreset = "";
    assertEquals(PreDispatchGate.Kind.REFUSED, kind("drop_inventory", env));
    env.config.permission = "ASK";
    assertEquals(PreDispatchGate.Kind.NEEDS_APPROVAL, kind("drop_inventory", env));
    env.config.permission = "FULL";
    assertEquals(PreDispatchGate.Kind.PASS, kind("drop_inventory", env));
    assertTrue(ApprovalPresetPolicy.legacyCustom(null));
    assertEquals("自定义", ApprovalPresetPolicy.displayLabel("", "OTHER", false));
  }

  @Test
  void requestPresetEnforcesGrantsThenAsksForAllowedWrites() {
    var env = enabledGrants("request_each");
    env.config.permission = "ASK";
    env.config.allowContainers = false;
    assertEquals(PreDispatchGate.Kind.REFUSED, kind("fetch", env));
    env.config.allowContainers = true;
    assertEquals(PreDispatchGate.Kind.NEEDS_APPROVAL, kind("fetch", env));
    assertEquals(PreDispatchGate.Kind.PASS, kind("task_status", env));
    env.askApproved = true;
    assertEquals(PreDispatchGate.Kind.NEEDS_APPROVAL, kind("fetch", env));
  }

  @Test
  void smartPresetRunsRoutineWritesButAsksForHighImpactTools() {
    var env = enabledGrants("smart_custody");
    env.config.permission = "LIMITED";
    assertEquals(PreDispatchGate.Kind.PASS, kind("fetch", env));
    assertEquals(PreDispatchGate.Kind.NEEDS_APPROVAL, kind("drop_inventory", env));
    env.config.allowDrop = false;
    assertEquals(PreDispatchGate.Kind.REFUSED, kind("drop_inventory", env));
    env.config.allowDrop = true;
    env.askApproved = true;
    assertEquals(PreDispatchGate.Kind.PASS, kind("drop_inventory", env));
  }

  @Test
  void fullCustodyAutoRunsOnlyWithinExplicitGrants() {
    var env = enabledGrants("full_custody");
    env.config.permission = "LIMITED";
    assertEquals(PreDispatchGate.Kind.PASS, kind("fetch", env));
    assertEquals(PreDispatchGate.Kind.PASS, kind("drop_inventory", env));
    env.config.allowDrop = false;
    assertEquals(PreDispatchGate.Kind.REFUSED, kind("drop_inventory", env));
    // Even a legacy permission label must not bypass an explicit preset's grant checks.
    env.config.permission = "FULL";
    assertEquals(PreDispatchGate.Kind.REFUSED, kind("drop_inventory", env));
    env.config.fullGameControl = true;
    assertEquals(PreDispatchGate.Kind.PASS, kind("drop_inventory", env));
  }

  @Test
  void preDispatchFullControlToggleIsStillTheExplicitGlobalOverride() {
    var env = enabledGrants("smart_custody");
    env.config.fullGameControl = true;
    env.config.allowDrop = false;
    assertEquals(PreDispatchGate.Kind.PASS, kind("drop_inventory", env));
    assertEquals("smart_custody", ApprovalPresetPolicy.canonical(" SMART_CUSTODY "));
    assertEquals("", ApprovalPresetPolicy.canonical("unknown"));
    String before =
        ApprovalPresetPolicy.contextSignature(
            "LIMITED", "smart_custody", false, true, true, true, true, true, true, true, false);
    String changedPreset =
        ApprovalPresetPolicy.contextSignature(
            "LIMITED", "request_each", false, true, true, true, true, true, true, true, false);
    String changedDrop =
        ApprovalPresetPolicy.contextSignature(
            "LIMITED", "smart_custody", false, true, true, false, true, true, true, true, false);
    assertNotEquals(before, changedPreset);
    assertNotEquals(before, changedDrop);
    assertEquals(
        before,
        ApprovalPresetPolicy.contextSignature(
            "LIMITED", "smart_custody", false, true, true, true, true, true, true, true, false));
  }

  @Test
  void autoActionWhitelistCraftBatchReconcileAndPermissionViewEnforceBoundaries() {
    var env = enabledGrants("smart_custody");
    env.config.permission = "ASK";

    var mineArgs = new JsonObject();
    mineArgs.addProperty("mode", "mine_hold");
    env.config.allowMine = false;
    assertEquals(PreDispatchGate.Kind.REFUSED, PreDispatchGate.check("auto_action", mineArgs, env).kind());
    env.config.allowMine = true;
    assertEquals(PreDispatchGate.Kind.PASS, PreDispatchGate.check("auto_action", mineArgs, env).kind());

    var wlList = new JsonObject();
    wlList.addProperty("action", "list");
    env.config.allowContainers = false;
    env.config.allowGui = false;
    assertEquals(PreDispatchGate.Kind.PASS, PreDispatchGate.check("policy_whitelist", wlList, env).kind());
    var wlAdd = new JsonObject();
    wlAdd.addProperty("action", "add");
    assertEquals(PreDispatchGate.Kind.NEEDS_APPROVAL, PreDispatchGate.check("policy_whitelist", wlAdd, env).kind());

    env.config.allowContainers = true;
    env.config.allowGui = false;
    assertEquals(PreDispatchGate.Kind.REFUSED, PreDispatchGate.check("craft_batch", new JsonObject(), env).kind());
    env.config.allowGui = true;
    assertEquals(PreDispatchGate.Kind.PASS, PreDispatchGate.check("craft_batch", new JsonObject(), env).kind());

    env.config.allowContainers = false;
    env.config.allowGui = false;
    var reconcileArgs = new JsonObject();
    reconcileArgs.addProperty("action", "reconcile");
    reconcileArgs.addProperty("task_id", "task-1");
    assertEquals(PreDispatchGate.Kind.PASS, PreDispatchGate.check("material_prep", reconcileArgs, env).kind());

    env.config.allowContainers = true;
    env.config.allowGui = true;
    env.config.allowPlace = false;
    var worldArgs = new JsonObject();
    worldArgs.addProperty("action", "start");
    worldArgs.addProperty("plan_id", "plan-1");
    worldArgs.addProperty("allow_world_changes", true);
    assertEquals(PreDispatchGate.Kind.REFUSED, PreDispatchGate.check("material_prep", worldArgs, env).kind());
    env.config.allowPlace = true;
    assertEquals(PreDispatchGate.Kind.PASS, PreDispatchGate.check("material_prep", worldArgs, env).kind());
    env.config.approvalPreset = "request_each";
    assertEquals(PreDispatchGate.Kind.NEEDS_APPROVAL, PreDispatchGate.check("material_prep", worldArgs, env).kind());
    env.config.approvalPreset = "smart_custody";

    var savedCfg = Store.config;
    try {
      Store.config = env.config;
      env.config.permission = "ASK";
      env.config.approvalPreset = "smart_custody";
      env.config.fullGameControl = false;
      JsonObject view = PermissionView.current();
      assertEquals("LIMITED", view.get("mode").getAsString());
      assertEquals("ASK", view.get("configured_mode").getAsString());
      assertEquals("smart_custody", view.get("approval_preset").getAsString());
      assertFalse(view.get("approval_preset_label").getAsString().isBlank());
      assertFalse(view.get("game_freedom").getAsBoolean());
    } finally {
      Store.config = savedCfg;
    }
  }
}
