package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Phase C2 wants the whole batch refused together. These checks therefore have to answer before
 * the loop dispatches anything, not inside the action that already ran.
 */
class PreDispatchGateTest {

  /** Fixed settings and a fixed player state, so the permission table can be read on its own. */
  private static final class FakeEnv implements PreDispatchGate.Env {
    boolean enabled = true;
    boolean recovering = false;
    boolean askApproved = false;
    boolean focused = true, threat;
    Store.Config config = new Store.Config();
    CommandProfile commands = new CommandProfile();

    @Override
    public boolean enabled() {
      return enabled;
    }

    @Override
    public boolean inputFocusPermitted() {
      return focused;
    }

    @Override
    public boolean respondingToThreat() {
      return threat;
    }

    @Override
    public boolean recovering() {
      return recovering;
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
      return Set.of("observe_compact", "task_status", "task_cancel").contains(tool);
    }

    @Override
    public boolean needsInputPermission(String tool) {
      return Set.of("press_key", "look_at").contains(tool);
    }

    @Override
    public boolean playerCommand(String command, CommandProfile profile) {
      return command != null && command.startsWith("msg ");
    }

    @Override
    public boolean askApproved() {
      return askApproved;
    }
  }

  private static JsonObject json(String text) {
    return JsonParser.parseString(text).getAsJsonObject();
  }

  private static PreDispatchGate.Kind kind(String tool, JsonObject args, FakeEnv env) {
    return PreDispatchGate.check(tool, args, env).kind();
  }

  @Test
  void previewAndEmergencyStopDoNotGrantWriteOrReconcilePrivileges() {
    var env = new FakeEnv();
    env.config.permission = "LIMITED";
    env.config.fullGameControl = false;
    env.config.allowMine = env.config.allowPlace = env.config.allowContainers = false;
    env.config.allowGui = true;
    var preview = json("{\"name\":\"hut\",\"x\":0,\"y\":70,\"z\":0,\"dry_run\":true}");
    assertEquals(PreDispatchGate.Kind.PASS, kind("blueprint_build", preview, env));
    preview.addProperty("resume", true);
    assertEquals(PreDispatchGate.Kind.REFUSED, kind("blueprint_build", preview, env));
    preview.remove("resume");
    preview.remove("dry_run");
    assertEquals(PreDispatchGate.Kind.REFUSED, kind("blueprint_build", preview, env));
    assertEquals(PreDispatchGate.Kind.REFUSED, kind("blueprint_status", json("{\"action\":\"resume\"}"), env));
    preview.add("sources", JsonParser.parseString("[{\"x\":1,\"y\":70,\"z\":0}]"));
    assertEquals(PreDispatchGate.Kind.REFUSED, kind("blueprint_prepare", preview, env));
    env.config.allowContainers = true;
    assertEquals(PreDispatchGate.Kind.PASS, kind("blueprint_prepare", preview, env));
    env.config.allowGui = false;
    assertEquals(PreDispatchGate.Kind.REFUSED, kind("blueprint_prepare", preview, env));
    preview.remove("sources");
    preview.addProperty("reconcile", "12345678-1234-1234-1234-123456789abc");
    env.config.allowContainers = false;
    assertEquals(PreDispatchGate.Kind.PASS, kind("blueprint_prepare", preview, env));
    env.config.permission = "ASK";
    assertEquals(PreDispatchGate.Kind.NEEDS_APPROVAL, kind("blueprint_prepare", preview, env));
    env.recovering = true;
    assertEquals(PreDispatchGate.Kind.PASS, kind("blueprint_status", json("{\"action\":\"pause\"}"), env));
    env.recovering = false;
    env.config.permission = "FULL";
    assertEquals(PreDispatchGate.Kind.REFUSED, kind("gui_distribute",
        json("{\"gui_view\":1,\"source_slot\":3,\"target_slots\":[4]}"), env));
  }

  @Test
  void focusAndDefenseKeepObserveAvailableButGateWorldWritesEvenWithFullControl() {
    var env = new FakeEnv();
    env.config.permission = "FULL";
    env.focused = false;
    assertEquals(PreDispatchGate.Kind.PASS, kind("observe_compact", json("{}"), env));
    assertTrue(PreDispatchGate.check("break_block", json("{}"), env).message().contains("INPUT_FOCUS"));
    env.focused = true;
    env.threat = true;
    assertEquals(PreDispatchGate.Kind.PASS, kind("task_cancel", json("{}"), env));
    assertTrue(PreDispatchGate.check("deposit", json("{}"), env).message().contains("THREAT_ACTIVE"));
  }

  @Test
  void aCallNeedingApprovalIsNotARefusal() {
    FakeEnv env = new FakeEnv();
    env.config.permission = "ASK";
    // The player can still approve this one, so the batch waits instead of being torn down.
    assertEquals(PreDispatchGate.Kind.NEEDS_APPROVAL, kind("break_block", json("{}"), env));
    env.askApproved = true;
    assertEquals(PreDispatchGate.Kind.PASS, kind("break_block", json("{}"), env));
  }

  @Test
  void onlyTheLimitedFamiliesAreRefusedOutright() {
    FakeEnv env = new FakeEnv();
    env.config.permission = "LIMITED";
    env.config.allowMine = false;
    env.config.allowPlace = false;
    assertEquals(PreDispatchGate.Kind.REFUSED, kind("break_block", json("{}"), env));
    assertEquals(PreDispatchGate.Kind.REFUSED, kind("place_block", json("{}"), env));
    env.config.allowMine = true;
    assertEquals(PreDispatchGate.Kind.PASS, kind("break_block", json("{}"), env));
  }

  @Test
  void fullControlPassesWithoutTouchingTheFamilyTable() {
    FakeEnv env = new FakeEnv();
    env.config.permission = "LIMITED";
    env.config.fullGameControl = true;
    env.config.allowDrop = false;
    assertEquals(PreDispatchGate.Kind.PASS, kind("drop_inventory", json("{}"), env));
  }

  @Test
  void recoveryStopsDangerousCallsButKeepsTheStatusTools() {
    FakeEnv env = new FakeEnv();
    env.recovering = true;
    assertEquals(PreDispatchGate.Kind.REFUSED, kind("break_block", json("{}"), env));
    assertEquals(PreDispatchGate.Kind.PASS, kind("observe_compact", json("{}"), env));
    assertEquals(PreDispatchGate.Kind.PASS, kind("task_cancel", json("{}"), env));
  }

  @Test
  void disabledControlRefusesEverything() {
    FakeEnv env = new FakeEnv();
    env.enabled = false;
    assertEquals(PreDispatchGate.Kind.REFUSED, kind("observe_compact", json("{}"), env));
    assertTrue(PreDispatchGate.check("observe_compact", json("{}"), env).message().contains("没有控制权"));
  }

  @Test
  void anUnknownToolIsNotDispatchedUnderAnyPermission() {
    FakeEnv env = new FakeEnv();
    env.config.permission = "FULL";
    assertEquals(PreDispatchGate.Kind.REFUSED, kind("no_such_tool", json("{}"), env));
  }

  @Test
  void askModeAsksInsteadOfReadingTheLimitedFamilyTable() {
    FakeEnv env = new FakeEnv();
    env.config.permission = "ASK";
    env.config.allowDrop = false;
    // PermissionPolicy.denial only speaks for LIMITED; ASK means "ask the player", not "refuse".
    assertEquals(
        PreDispatchGate.Kind.NEEDS_APPROVAL, kind("drop_inventory", json("{}"), env));
  }

  @Test
  void limitedModeStillReportsTheFamilyDenial() {
    FakeEnv env = new FakeEnv();
    env.config.permission = "LIMITED";
    env.config.allowDrop = false;
    PreDispatchGate.Verdict verdict = PreDispatchGate.check("drop_inventory", json("{}"), env);
    assertEquals(PreDispatchGate.Kind.REFUSED, verdict.kind());
    assertTrue(verdict.message().contains("[PERMISSION_REQUIRED]"), verdict.message());
  }

  @Test
  void aPlayerCommandSurvivesTheLimitedMiningBan() {
    FakeEnv env = new FakeEnv();
    env.config.permission = "LIMITED";
    env.config.allowMine = false;
    // game_command is write-gated, and limited mode normally refuses it.
    assertEquals(
        PreDispatchGate.Kind.PASS,
        kind("game_command", json("{\"command\":\"msg hello\"}"), env));
    assertEquals(
        PreDispatchGate.Kind.REFUSED,
        kind("game_command", json("{\"command\":\"setblock ~ ~ ~ stone\"}"), env));
  }

  @Test
  void readingStatusIsNeverBehindTheApprovalPrompt() {
    FakeEnv env = new FakeEnv();
    env.config.permission = "ASK";
    assertEquals(PreDispatchGate.Kind.PASS, kind("task_status", json("{}"), env));
    assertEquals(PreDispatchGate.Kind.PASS, kind("observe_compact", json("{}"), env));
  }
}
