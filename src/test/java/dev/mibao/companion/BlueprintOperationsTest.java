package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;
import com.google.gson.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class BlueprintOperationsTest {
  private static final String REF = "12345678-1234-1234-1234-123456789abc";

  private static JsonObject site() {
    return JsonParser.parseString("{\"name\":\"shop.nbt\",\"x\":2,\"y\":72,\"z\":-3}").getAsJsonObject();
  }

  @Test void noAmbiguousPreviewOrResume() {
    var args = site();
    args.addProperty("dry_run", true);
    assertEquals("", BlueprintOperations.validate("blueprint_build", args));
    assertEquals("", Rules.limitedDenial("blueprint_build", args, false, false, false));
    args.addProperty("resume", true);
    assertFalse(BlueprintOperations.validate("blueprint_build", args).isEmpty());
    assertTrue(BlueprintOperations.writes("blueprint_build", args));
    args.remove("dry_run");
    assertFalse(BlueprintOperations.validate("blueprint_build", args).isEmpty());
    args.remove("resume");
    args.addProperty("x", 1.2);
    assertFalse(BlueprintOperations.validate("blueprint_build", args).isEmpty());
    args.addProperty("x", 12);
    args.addProperty("dry_run", "false");
    assertFalse(BlueprintOperations.validate("blueprint_build", args).isEmpty());
    args.remove("dry_run");
    args.addProperty("typo", true);
    assertFalse(BlueprintOperations.validate("blueprint_build", args).isEmpty());
  }

  @Test void budgetAndReceiptsClassifyActionNotJustToolName() {
    var session = new HarnessSession();
    session.connect("world-a", 1000);
    var ledger = new ToolResultLedger();
    var scan = new JsonObject();
    scan.addProperty("preview_id", REF);
    var save = scan.deepCopy();
    save.addProperty("action", "save");
    save.addProperty("name", "new.nbt");
    var preview = site();
    preview.addProperty("dry_run", true);
    var reconcile = site();
    reconcile.addProperty("reconcile", REF);
    String[] tools = {"blueprint_capture", "blueprint_build", "blueprint_status",
        "blueprint_capture", "blueprint_build", "blueprint_prepare", "blueprint_status"};
    JsonObject[] calls = {scan, preview, new JsonObject(), save, site(), reconcile,
        JsonParser.parseString("{\"action\":\"abort\"}").getAsJsonObject()};
    for (int i = 0; i < calls.length; i++) {
      var call = calls[i];
      String id = "req" + i, tool = tools[i];
      assertEquals("", BlueprintOperations.validate(tool, call));
      session.begin(id, id, 4, tool, call);
      var ref = ledger.record("world-a", "job", tool, id, "{}", call);
      assertEquals(i >= 3, ledger.lookup("world-a", ref).mayMutate(), tool);
      assertEquals(Math.max(0, i - 2), session.actionsTotal());
    }
    assertTrue(BlueprintOperations.classify("blueprint_status", calls[6]).whileBusy());
    assertFalse(BlueprintOperations.classify("blueprint_prepare", reconcile).whileBusy());
  }

  @Test void compactHistoryKeepsNextDecisionAndNegativeFacts() {
    var capture = new JsonObject();
    capture.addProperty("preview_id", REF);
    capture.addProperty("complete", false);
    capture.addProperty("can_save", false);
    capture.addProperty("unknown", 5);
    var detail = ToolResultSummary.structuredDetail("blueprint_capture", capture);
    for (var expected : List.of(REF, "complete", "can_save", "false", "unknown", "5"))
      assertTrue(detail.contains(expected), detail);
    var evidence = new JsonObject();
    var pending = new JsonObject();
    pending.addProperty("operation", REF);
    evidence.add("pending", pending);
    evidence.addProperty("business_success", false);
    evidence.addProperty("status", "unverified");
    var summary = ToolResultSummary.structuredDetail("blueprint_prepare", evidence);
    assertTrue(summary.contains(REF) && summary.contains("false") && summary.contains("unverified"), summary);
  }

  @Test void wrenchOnlyTriesKnownHorizontalTransitionsAndStopsOnCycles() {
    String id = "create:encased_fan";
    var target = Map.of("facing", "west");
    var now = Map.of("facing", "east");
    assertTrue(BlueprintFinishPolicy.canTurn(id, "facing", now, target, Set.of(), 0));
    assertFalse(BlueprintFinishPolicy.canTurn(id, "facing", now, target, Set.of("east"), 1));
    assertFalse(BlueprintFinishPolicy.canTurn(id, "facing", now, target, Set.of(), 4));
    assertFalse(BlueprintFinishPolicy.canTurn(id, "facing", target, target, Set.of(), 0));
    assertFalse(BlueprintFinishPolicy.canTurn(id, "facing", Map.of("facing", "up"), target, Set.of(), 0));
    assertEquals("", BlueprintFinishPolicy.property("other:encased_fan", target));
    assertEquals("", BlueprintFinishPolicy.property("create:encased_chain_drive", Map.of("axis","y")));
    assertEquals("axis", BlueprintFinishPolicy.property("create:encased_chain_drive", Map.of("axis","x")));
  }

  @Test void queuedApprovalCannotOutliveOriginalRequestOrRenewItsLease() {
    var session = new HarnessSession();
    var lease = session.connect("a", 1000);
    var ticket = session.begin("r", "sig", 7, "blueprint_build", site());
    long expiry = 1000 + session.ttlSeconds() * 1000;
    session.requirePending(lease, "a", 7, "r", ticket, 5000);
    assertThrows(IllegalArgumentException.class,
        () -> session.requirePending(lease, "a", 8, "r", ticket, 5000));
    assertThrows(IllegalArgumentException.class,
        () -> session.requirePending(lease, "other", 7, "r", ticket, 5000));
    assertThrows(IllegalArgumentException.class,
        () -> session.requirePending(lease, "a", 7, "r", ticket, expiry));
    session.markInflight("r", 7);
    assertTrue(session.cancelRunning("r", "a", 7, "cancel"));
    assertThrows(IllegalArgumentException.class,
        () -> session.requirePending(lease, "a", 7, "r", ticket, 5000));
  }

  @Test void interruptedRotationRequiresEvidenceOfANewQuarterTurn() {
    var id = "create:encased_fan";
    var goal = Map.of("facing", "south");
    var before = List.of("north");
    var east = Map.of("facing", "east");
    assertTrue(BlueprintFinishPolicy.confirmedIntermediate(id, id, goal, east, before, true));
    assertFalse(BlueprintFinishPolicy.confirmedIntermediate(id, id, goal, east, before, false));
    assertFalse(BlueprintFinishPolicy.confirmedIntermediate(id, "other:fan", goal, east, before, true));
    assertFalse(BlueprintFinishPolicy.confirmedIntermediate(id, id, goal, east, List.of("east", "north"), true));
    assertFalse(BlueprintFinishPolicy.confirmedIntermediate(id, id, goal, east, List.of("west"), true));
    assertFalse(BlueprintFinishPolicy.confirmedIntermediate(id, id, goal, Map.of("facing","up"), before, true));
  }

  @Test void explicitBlueprintRestockBeatsGeneralRestockWithoutAssumingAnAeNetwork() {
    var tools = Set.of("restock", "blueprint_prepare", "craft_item", "ae_craft_plan");
    assertEquals("blueprint_prepare", IntentRouter.route("蓝图补料", tools).intentId());
    assertEquals("craft", IntentRouter.route("请自动合成木板", tools).intentId());
    assertEquals("ae_craft", IntentRouter.route("AE 自动合成木板", tools).intentId());
  }

  @Test void materialEstimateAndNewBuildCanPinTheReviewedFile() {
    var args = site();
    var hash = "ab".repeat(32);
    args.addProperty("expected_sha256", hash);
    assertEquals("", BlueprintOperations.validate("blueprint_prepare", args));
    assertEquals("", BlueprintOperations.validate("blueprint_build", args));
    assertDoesNotThrow(() -> BlueprintOperations.checkHash(hash, hash.toUpperCase(Locale.ROOT)));
    assertThrows(IllegalArgumentException.class,
        () -> BlueprintOperations.checkHash(hash, "de".repeat(32)));
    args.addProperty("dry_run", true);
    assertFalse(BlueprintOperations.validate("blueprint_build", args).isEmpty());
    args.remove("dry_run");
    args.addProperty("expected_sha256", "truncated");
    assertFalse(BlueprintOperations.validate("blueprint_prepare", args).isEmpty());
  }

  @Test void threeWaterCellsRequireOneBucketAndDoNotHideUnknownOrObstructedTargets() {
    int sources = 0;
    for (var level : List.of("0", "8", "8", "3")) {
      var step = BlueprintPlanner.target(new BlueprintFormat.Voxel(0,0,0,"minecraft:water",
          Map.of("level",level)), 0,0,0);
      assertEquals(!level.equals("3"), BlueprintPlanner.pendingWater(step, BlueprintPlanner.MatchStatus.MISSING));
      assertFalse(BlueprintPlanner.pendingWater(step, BlueprintPlanner.MatchStatus.MATCHED));
      assertFalse(BlueprintPlanner.pendingWater(step, BlueprintPlanner.MatchStatus.BLOCKED_EXISTING));
      assertFalse(BlueprintPlanner.pendingWater(step, null));
      if (BlueprintPlanner.pendingWater(step, BlueprintPlanner.MatchStatus.MISSING)
          && BlueprintFinishPolicy.waterSource(step.targetState())) sources++;
    }
    assertEquals(1, sources);
  }

  @Test void compactAndLedgerAgreeOnPreviewAndAlreadyMatchingStructure() {
    var args = site();
    args.addProperty("dry_run", true);
    var ledger = new ToolResultLedger();
    var preview = JsonParser.parseString(ToolResultSummary.formatToolResultForHistory(
        "blueprint_build", "preview", "{\"dry_run\":true}", ledger, "world", "task", true, args))
        .getAsJsonObject();
    assertFalse(preview.get("may_mutate").getAsBoolean());
    assertTrue(preview.get("replay_safe").getAsBoolean());
    args.remove("dry_run");
    var proof = new JsonObject();
    proof.addProperty("checkpoint_schema", 2);
    proof.addProperty("verified_mutated", false);
    proof.addProperty("state", "complete");
    proof.addProperty("structure_verification", "verified");
    proof.addProperty("blueprint_sha256", "a".repeat(64));
    String raw = "成功：蓝图结构已核验。" + proof;
    var out = JsonParser.parseString(ToolResultSummary.formatToolResultForHistory(
        "blueprint_build", "built", raw, ledger, "world", "task", true, args)).getAsJsonObject();
    assertFalse(out.get("verified_mutated").getAsBoolean());
    assertFalse(ledger.lookup("world", out.get("receipt_ref").getAsString()).verifiedMutated());
    assertNull(ToolResultLedger.parseToolReceipt("deposit", raw));
  }

  @Test void fallingWaterRequiresContainmentAtEveryHeight() {
    assertTrue(BlueprintFinishPolicy.waterSource(Map.of("level", "0")));
    assertFalse(BlueprintFinishPolicy.waterSource(Map.of("level", "8")));
    assertTrue(BlueprintFinishPolicy.falling(Map.of("level", "8")));
    assertFalse(BlueprintFinishPolicy.shellReady(3,4,4,11,false,true,true,false));
    assertTrue(BlueprintFinishPolicy.shellReady(3,4,4,12,false,true,true,false));
    assertTrue(BlueprintFinishPolicy.shellReady(3,4,4,1,true,true,true,false));
    assertFalse(BlueprintFinishPolicy.shellReady(3,3,4,1,true,true,true,false));
    assertFalse(BlueprintFinishPolicy.shellReady(3,4,4,12,false,false,true,false));
    assertFalse(BlueprintFinishPolicy.shellReady(3,4,4,12,false,true,false,false));
    assertFalse(BlueprintFinishPolicy.shellReady(3,4,4,12,false,true,true,true));
    assertFalse(BlueprintFinishPolicy.shellReady(17,4,4,68,true,true,true,false));
  }
}
