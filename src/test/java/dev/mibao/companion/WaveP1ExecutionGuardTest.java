package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class WaveP1ExecutionGuardTest {

  private static final class MockWorldExecutor {
    final AtomicInteger calls = new AtomicInteger();
    final AtomicInteger chestIron = new AtomicInteger(8);
    final AtomicInteger deliveredIron = new AtomicInteger(0);

    String executeDeposit(JsonObject args) {
      calls.incrementAndGet();
      int count = args.has("count") ? args.get("count").getAsInt() : 0;
      int moved = Math.min(count, chestIron.get());
      chestIron.addAndGet(-moved);
      deliveredIron.addAndGet(moved);
      JsonObject res = new JsonObject();
      res.addProperty("status", moved > 0 ? "verified" : "rejected");
      res.addProperty("actual", moved);
      res.addProperty("missing", Math.max(0, count - moved));
      return res.toString();
    }
  }

  @Test
  void p1PreDispatchToolCallGateBlocksDuplicatesConflictsCancelsAndLateCallbacks() {
    var gate = new ToolCallGate();
    gate.reset("sess_p1", "CHAT|DEEPSEEK_OFFICIAL|api.deepseek.com|deepseek-flash", 10L);
    var exec = new MockWorldExecutor();

    JsonObject args5 = JsonParser.parseString("{\"place\":\"交付箱\",\"item\":\"minecraft:iron_ingot\",\"count\":5}").getAsJsonObject();
    JsonObject args8 = JsonParser.parseString("{\"place\":\"交付箱\",\"item\":\"minecraft:iron_ingot\",\"count\":8}").getAsJsonObject();

    // 1. First dispatch proceeds -> only 1 execution -> settles with exact 5 delivered
    var d1 = gate.beforeDispatch("call_1", "deposit", args5, 10L);
    assertEquals(ToolCallGate.DecisionKind.PROCEED, d1.kind());
    String r1 = exec.executeDeposit(args5);
    assertTrue(gate.onSettled("call_1", 10L, r1, "rcpt_1"));
    assertEquals(1, exec.calls.get());
    assertEquals(5, exec.deliveredIron.get());
    assertEquals(3, exec.chestIron.get());

    // 2. Duplicate same call_id + same args after settle -> 0 extra executions, returns cached
    var d1Dup = gate.beforeDispatch("call_1", "deposit", args5, 10L);
    assertEquals(ToolCallGate.DecisionKind.REUSE_SETTLED, d1Dup.kind());
    assertEquals(r1, d1Dup.cachedResult());
    assertEquals(1, exec.calls.get());
    assertEquals(5, exec.deliveredIron.get());

    // 3. Same call_id + different args -> protocol conflict, 0 extra executions
    var d1Conflict = gate.beforeDispatch("call_1", "deposit", args8, 10L);
    assertEquals(ToolCallGate.DecisionKind.CONFLICT, d1Conflict.kind());
    assertEquals("CALL_ID_CONFLICT", d1Conflict.code());
    assertEquals(1, exec.calls.get());

    // 4. In-flight call re-sent while pending -> PENDING_QUERY_RECEIPT, 0 extra executions
    var d2 = gate.beforeDispatch("call_2", "deposit", args5, 10L);
    assertEquals(ToolCallGate.DecisionKind.PROCEED, d2.kind());
    var d2InFlight = gate.beforeDispatch("call_2", "deposit", args5, 10L);
    assertEquals(ToolCallGate.DecisionKind.PENDING_QUERY_RECEIPT, d2InFlight.kind());

    // 5. Cancel while in-flight -> late callback rejected & re-dispatch blocked (0 executions)
    gate.cancelPending("call_2");
    assertFalse(gate.onSettled("call_2", 10L, "{\"actual\":3}", "rcpt_late"));
    var d2AfterCancel = gate.beforeDispatch("call_2", "deposit", args5, 10L);
    assertEquals(ToolCallGate.DecisionKind.CANCELLED_NO_REPLAY, d2AfterCancel.kind());
    assertEquals(1, exec.calls.get());
  }

  @Test
  void p1DisconnectRecoveryPartialRestartManualStopAndWorldSwitchZeroDuplicateWrite() {
    // Task submitted -> HTTP disconnects -> restart/epoch change marks interrupted_unknown_result
    JsonObject submittedReceipt =
        JsonParser.parseString(
                "{\"task_id\":\"job_iron_8\",\"tool\":\"run_order\",\"status\":\"submitted\","
                    + "\"scope\":\"singleplayer:w1\",\"dimension\":\"minecraft:overworld\","
                    + "\"epoch\":1,\"active\":false,\"replay_safe\":false}")
            .getAsJsonObject();

    // Same world & epoch but status=submitted/interrupted_unknown_result -> MUST reconcile first, never replay!
    var reconcile =
        LoopGuard.evaluateRecovery(
            submittedReceipt, "singleplayer:w1", "minecraft:overworld", 1L, false);
    assertEquals(LoopGuard.Action.RECONCILE_REQUIRED, reconcile.action());
    assertEquals("RECONCILE_UNKNOWN_RESULT", reconcile.code());

    // Process restart (epoch bump) or same-name world switch -> REOBSERVE_REQUIRED
    var worldSwitch =
        LoopGuard.evaluateRecovery(
            submittedReceipt, "singleplayer:w1_copy", "minecraft:overworld", 2L, false);
    assertEquals(LoopGuard.Action.REOBSERVE_REQUIRED, worldSwitch.action());

    // Manual stop/pause -> HUMAN_PRIORITY stops immediately
    var manualStop =
        LoopGuard.evaluateRecovery(
            submittedReceipt, "singleplayer:w1", "minecraft:overworld", 1L, true);
    assertEquals(LoopGuard.Action.STOP_REPEAT, manualStop.action());
    assertEquals("HUMAN_PRIORITY", manualStop.code());

    // Simulate partial 5/8 + HTTP disconnect + new call_id asking to inspect/resume:
    // Ledger holds 5/8 receipt so resume only dispatches remaining 3 (total = 8, 0 duplicates).
    var exec = new MockWorldExecutor();
    exec.chestIron.set(8);
    var rec = new LogisticsRecord();
    rec.dimension = "minecraft:overworld";
    rec.plan =
        JsonParser.parseString(
                "{\"kind\":\"deliver\",\"item\":\"minecraft:iron_ingot\",\"count\":8,\"source\":\"原料箱\",\"destination\":\"交付箱\"}")
            .getAsJsonObject();
    rec.target = 8;
    String batch5 =
        exec.executeDeposit(JsonParser.parseString("{\"count\":5}").getAsJsonObject());
    int act5 = JsonParser.parseString(batch5).getAsJsonObject().get("actual").getAsInt();
    rec.transfer("tx-5", true, act5, "minecraft:iron_ingot");
    rec.state = "PARTIAL";

    var planRemaining = rec.prepareResumePlan("minecraft:overworld");
    assertEquals(3, planRemaining.get("count").getAsInt());
    String batch3 = exec.executeDeposit(planRemaining);
    int act3 = JsonParser.parseString(batch3).getAsJsonObject().get("actual").getAsInt();
    rec.transfer("tx-3", true, act3, "minecraft:iron_ingot");
    rec.state = "COMPLETE";
    assertEquals(8, exec.deliveredIron.get());
    assertEquals(2, exec.calls.get());
  }

  @Test
  void p1ObservationClockExcludedAndConsecutiveObserveOrSameFailureStopsUntilRealStateChange() {
    JsonObject obsT1 =
        JsonParser.parseString(
                "{\"source\":\"current_client_view\",\"dimension\":\"minecraft:overworld\","
                    + "\"x\":10,\"y\":64,\"z\":20,\"screen\":\"world\",\"observed_at_ms\":1000,"
                    + "\"inventory\":[{\"slot\":0,\"item\":\"minecraft:raw_iron\",\"count\":8,\"fingerprint\":\"raw\"}]}")
            .getAsJsonObject();
    JsonObject obsT2ClockOnly = obsT1.deepCopy();
    obsT2ClockOnly.addProperty("observed_at_ms", 999999L);

    var c1 =
        ObservationCompactor.compact(
            obsT1,
            "交付8铁锭",
            "检查库存",
            Set.of("minecraft:raw_iron", "minecraft:iron_ingot"),
            "",
            List.of("run_order"),
            "",
            0L);
    var c2 =
        ObservationCompactor.compact(
            obsT2ClockOnly,
            "交付8铁锭",
            "检查库存",
            Set.of("minecraft:raw_iron", "minecraft:iron_ingot"),
            "",
            List.of("run_order"),
            c1.domainFingerprint(),
            c1.revision());
    assertFalse(c2.stateChanged(), "Clock tick alone must not change domain fingerprint");
    assertEquals(c1.domainFingerprint(), c2.domainFingerprint());
    assertEquals(c1.revision(), c2.revision());

    var guard = new LoopGuard();
    assertEquals(LoopGuard.Action.ALLOW, guard.recordObserve(c1.domainFingerprint()).action());
    assertEquals(
        LoopGuard.Action.REUSE_OR_WAIT, guard.recordObserve(c2.domainFingerprint()).action());

    // Real inventory change updates domainFingerprint and re-allows observe
    JsonObject obsT3Changed = obsT2ClockOnly.deepCopy();
    obsT3Changed
        .getAsJsonArray("inventory")
        .get(0)
        .getAsJsonObject()
        .addProperty("count", 16);
    var c3 =
        ObservationCompactor.compact(
            obsT3Changed,
            "交付8铁锭",
            "库存变化",
            Set.of("minecraft:raw_iron"),
            "补料+8",
            List.of("run_order"),
            c2.domainFingerprint(),
            c2.revision());
    assertTrue(c3.stateChanged());
    assertEquals(LoopGuard.Action.ALLOW, guard.recordObserve(c3.domainFingerprint()).action());

    // Action failure loop guard: 1st gives minimal example, 2nd with SAME reason & state stops; new state resets!
    JsonObject args = JsonParser.parseString("{\"place\":\"箱子\",\"item\":\"minecraft:raw_iron\",\"count\":8}").getAsJsonObject();
    JsonObject ex = ToolContractValidator.minimalExample("fetch");
    var f1 = guard.recordActionFailure("s1", "fetch", args, "supplies", c2.domainFingerprint(), ex);
    assertEquals(LoopGuard.Action.ALLOW, f1.action());
    assertEquals(ex, f1.minimalExample());
    var f2 = guard.recordActionFailure("s1", "fetch", args, "supplies", c2.domainFingerprint(), ex);
    assertEquals(LoopGuard.Action.STOP_REPEAT, f2.action());

    // Real state change invalidates the failure block
    var fAfterStateChange =
        guard.recordActionFailure("s1", "fetch", args, "supplies", c3.domainFingerprint(), ex);
    assertEquals(LoopGuard.Action.ALLOW, fAfterStateChange.action());

    // Legit furnace wait pauses without consuming turns
    assertTrue(LoopGuard.shouldPauseForLegitWait(true, false));

    // Short receipt projection preserves core fields & replay_safe=false
    JsonObject proj =
        LoopGuard.projectReceipt(
            "run_order", "{\"status\":\"partial\",\"actual\":5,\"missing\":3,\"job_id\":\"ord_1\"}", "rcpt_5");
    assertEquals("partial", proj.get("status").getAsString());
    assertEquals(5L, proj.get("actual").getAsLong());
    assertEquals(3L, proj.get("missing").getAsLong());
    assertEquals("rcpt_5", proj.get("receipt_id").getAsString());
    assertFalse(proj.get("replay_safe").getAsBoolean());
  }

  @Test
  void p1ClaimedCompletionWhileReceiptRunningReportsVerifiedProgressInsteadAndAllowsPureQa() {
    // 1. Text claims done while TaskGateway receipt is still submitted/active and order is 5/8 RUNNING
    LogisticsRecord runningOrder = new LogisticsRecord();
    runningOrder.target = 8;
    runningOrder.plan =
        JsonParser.parseString(
                "{\"kind\":\"deliver\",\"item\":\"minecraft:iron_ingot\",\"count\":8,\"destination\":\"交付箱\"}")
            .getAsJsonObject();
    runningOrder.transfer("tx-5", true, 5, "minecraft:iron_ingot");
    runningOrder.state = "RUNNING";

    JsonObject activeGw =
        JsonParser.parseString("{\"task_id\":\"gw_8\",\"status\":\"submitted\",\"active\":true}")
            .getAsJsonObject();

    CompletionVerifier.VerifiedReport report =
        CompletionVerifier.verify(
            "交付8块铁锭", "我已经全部做完并交付完成了！", false, true, runningOrder, null, activeGw);
    assertEquals(CompletionVerifier.ReportState.WAITING_OR_RUNNING, report.state());
    assertEquals(5L, report.actual());
    assertEquals(8L, report.target());
    assertEquals(3L, report.missing());
    assertTrue(report.outboundText().contains("5/8"));
    assertFalse(report.outboundText().contains("已经全部做完并交付完成了"));

    // 2. Partial complete (5/8 done, stopped) -> PARTIAL
    runningOrder.state = "PARTIAL";
    CompletionVerifier.VerifiedReport partialReport =
        CompletionVerifier.verify("交付8块铁锭", "done", false, false, runningOrder, null, null);
    assertEquals(CompletionVerifier.ReportState.PARTIAL, partialReport.state());
    assertTrue(partialReport.outboundText().contains("部分完成"));

    // 3. Pure Q&A is never blocked or rewritten
    CompletionVerifier.VerifiedReport qa =
        CompletionVerifier.verify("铁锭用什么矿石烧？", "用粗铁或铁矿石在熔炉烧制即可。", false, false, null, null, null);
    assertEquals(CompletionVerifier.ReportState.QA_NATURAL, qa.state());
    assertEquals("用粗铁或铁矿石在熔炉烧制即可。", qa.outboundText());
  }

  @Test
  void p1ManualPauseAndResumeBlocksOldEpochAllowsNewObserveAndRemainingWork() {
    var pipeline = new ToolDispatchPipeline();
    pipeline.reset("sess_pause", "CHAT|DEEPSEEK_OFFICIAL|deepseek-flash", 10L);
    var exec = new MockWorldExecutor();

    // 1. In-flight delivery at epoch 10
    JsonObject order5 =
        JsonParser.parseString(
                "{\"kind\":\"deliver\",\"item\":\"minecraft:iron_ingot\",\"count\":5,\"destination\":\"交付箱\"}")
            .getAsJsonObject();
    var first = pipeline.beforeDispatch("call_1", "deposit", order5, 10L, "fp_chest_1", List.of());
    assertTrue(first.shouldExecute());

    // 2. Manual pause bumps epoch to 11 -> resume syncs epoch -> old call & late callback blocked, new call executes!
    pipeline.advanceEpoch(11L);
    pipeline.syncEpochOnResume(11L);
    assertEquals(11L, pipeline.currentGateEpoch());

    // Late callback from epoch 10 rejected
    assertFalse(
        pipeline.onSettled("call_1", 10L, "deposit", order5, "fp_chest_1", "{\"actual\":5}", "rcpt_old"));
    // Re-dispatching cancelled call_1 at new epoch blocked
    var replayOld =
        pipeline.beforeDispatch("call_1", "deposit", order5, 11L, "fp_chest_1", List.of());
    assertFalse(replayOld.shouldExecute());
    assertEquals("CALL_CANCELLED_NO_REPLAY", replayOld.code());

    // New observe_compact call_2 at epoch 11 is ALLOWED once!
    var obs =
        pipeline.beforeDispatch("call_2", "observe_compact", new JsonObject(), 11L, "fp_after_pause", List.of());
    assertTrue(obs.shouldExecute());
    assertTrue(
        pipeline.onSettled(
            "call_2", 11L, "observe_compact", new JsonObject(), "fp_after_pause", "{\"ok\":true}", "rcpt_obs"));

    // Re-observation alone without reconciling the cancelled call still asks for reconciliation before retrying the same write
    JsonObject order3 =
        JsonParser.parseString(
                "{\"kind\":\"deliver\",\"item\":\"minecraft:iron_ingot\",\"count\":3,\"destination\":\"交付箱\"}")
            .getAsJsonObject();
    var beforeReconcile =
        pipeline.beforeDispatch("call_3_unreconciled", "deposit", order3, 11L, "fp_after_pause", List.of());
    assertFalse(beforeReconcile.shouldExecute());
    assertEquals("UNRESOLVED_WRITE_RECONCILE", beforeReconcile.code());

    // After reconciling the unknown receipt via task_result/markReconciled, the remaining work executes!
    pipeline.markReconciled("deposit", order5, "");
    var remaining =
        pipeline.beforeDispatch("call_3", "deposit", order3, 11L, "fp_after_pause", List.of());
    assertTrue(remaining.shouldExecute());
    String res3 = exec.executeDeposit(order3);
    assertTrue(
        pipeline.onSettled("call_3", 11L, "deposit", order3, "fp_after_pause", res3, "rcpt_3"));
    assertEquals(1, exec.calls.get());
    assertEquals(3, exec.deliveredIron.get());
  }

  @Test
  void p1CompletionVerifierNeverUnboxesNullCountsOnRunningOrBudgetExhausted() {
    // Active job running, ZERO logistics order, ZERO mutating receipt -> must not NPE!
    var runningNoCounts =
        CompletionVerifier.verify("观察周边", "完成", false, true, null, null, null);
    assertEquals(CompletionVerifier.ReportState.WAITING_OR_RUNNING, runningNoCounts.state());
    assertNull(runningNoCounts.actual());
    assertNull(runningNoCounts.target());
    assertTrue(runningNoCounts.outboundText().contains("执行中"));

    // Budget exhausted after observe-only turns, ZERO order, ZERO receipt -> must not NPE!
    var exhaustedNoCounts =
        CompletionVerifier.verify("只做观察", "", true, false, null, null, null);
    assertEquals(CompletionVerifier.ReportState.BUDGET_EXHAUSTED, exhaustedNoCounts.state());
    assertNull(exhaustedNoCounts.actual());
    assertNull(exhaustedNoCounts.target());
    assertTrue(exhaustedNoCounts.outboundText().contains("预算耗尽"));

    // Mutating receipt whose actual is null + budget exhausted -> still no NPE!
    ToolResultLedger.Receipt nullCountReceipt =
        new ToolResultLedger.Receipt(
            "rcpt_nc", "w1", "s1", "deposit", "c_nc", "", "", "unknown", true, false, null, null, "{}", 1L);
    var exhaustedNullReceipt =
        CompletionVerifier.verify("交付铁锭", "", true, false, null, nullCountReceipt, null);
    assertEquals(CompletionVerifier.ReportState.BUDGET_EXHAUSTED, exhaustedNullReceipt.state());
    assertNull(exhaustedNullReceipt.actual());
  }

  @Test
  void p1AllFourOutboundExitsVerifyCompletionAndAllowNumericQa() {
    var order5 = new LogisticsRecord();
    order5.target = 8;
    order5.plan =
        JsonParser.parseString(
                "{\"kind\":\"deliver\",\"item\":\"minecraft:iron_ingot\",\"count\":8,\"destination\":\"交付箱\"}")
            .getAsJsonObject();
    order5.transfer("tx-5", true, 5, "minecraft:iron_ingot");
    order5.state = "PARTIAL";
    JsonObject submittedGw =
        JsonParser.parseString("{\"task_id\":\"gw_1\",\"status\":\"submitted\",\"active\":true}")
            .getAsJsonObject();

    String paraphrasedFalseClaim = "八个铁锭都放进箱子了。";
    // 1. Preface ACK exit + 2. say exit (verifyProgressOrAck) — even WITHOUT fixed phrases, must report 5/8!
    var ackVerified =
        CompletionVerifier.verifyProgressOrAck(
            "交付8块铁锭", paraphrasedFalseClaim, false, order5, null, submittedGw);
    assertEquals(CompletionVerifier.ReportState.WAITING_OR_RUNNING, ackVerified.state());
    assertFalse(ackVerified.outboundText().contains("都放进箱子了"));
    assertTrue(ackVerified.outboundText().contains("5/8"));

    // Even a stopped PARTIAL 5/8 order blocks paraphrased completion on preface ACK / say!
    var partialAck =
        CompletionVerifier.verifyProgressOrAck(
            "交付8块铁锭", paraphrasedFalseClaim, false, order5, null, null);
    assertEquals(CompletionVerifier.ReportState.PARTIAL, partialAck.state());
    assertTrue(partialAck.outboundText().contains("5/8"));
    assertTrue(partialAck.outboundText().contains("缺口=3"));

    // 3. Final natural reply + 4. finish exit (verify)
    var finalVerified =
        CompletionVerifier.verify("交付8块铁锭", paraphrasedFalseClaim, false, false, order5, null, submittedGw);
    assertEquals(CompletionVerifier.ReportState.WAITING_OR_RUNNING, finalVerified.state());
    assertTrue(finalVerified.outboundText().contains("5/8"));

    // Numeric pure Q&A ("8 个铁锭能做什么？") MUST still answer naturally
    var numericQa =
        CompletionVerifier.verify(
            "8 个铁锭能做什么？", "8 个铁锭可以合成一套铁胸甲或矿车加铁轨。", false, false, null, null, null);
    assertEquals(CompletionVerifier.ReportState.QA_NATURAL, numericQa.state());
    assertTrue(numericQa.outboundText().contains("铁胸甲"));
  }

  @Test
  void p1CrossCallIdDuplicateDeliveryWithAmpleStockReconcilesAndResumesOnlyThree() {
    var pipeline = new ToolDispatchPipeline();
    pipeline.reset("sess_cross_id", "CHAT|DEEPSEEK_OFFICIAL|deepseek-flash", 1L);
    var exec = new MockWorldExecutor();
    exec.chestIron.set(20); // Ample stock so naive replay WOULD over-deliver 13 or 16!

    JsonObject orderArgs8 =
        JsonParser.parseString(
                "{\"kind\":\"deliver\",\"item\":\"minecraft:iron_ingot\",\"count\":8,\"destination\":\"交付箱\"}")
            .getAsJsonObject();
    JsonObject depositArgs8 =
        JsonParser.parseString(
                "{\"place\":\"交付箱\",\"item\":\"minecraft:iron_ingot\",\"count\":8}")
            .getAsJsonObject();
    JsonObject deliver5 =
        JsonParser.parseString(
                "{\"kind\":\"deliver\",\"item\":\"minecraft:iron_ingot\",\"count\":5,\"destination\":\"交付箱\"}")
            .getAsJsonObject();

    // 1. Direct deposit (NO LogisticsRecord yet) asks for 8, delivers only 5/8 (actual=5, missing=3), then player moves & re-opens chest (fp changes!)
    assertTrue(
        pipeline
            .beforeDispatch("dep_1", "deposit", depositArgs8, 1L, "minecraft:overworld", "fp_pos_1", List.of())
            .shouldExecute());
    String partial5Raw = exec.executeDeposit(deliver5);
    assertEquals(5, JsonParser.parseString(partial5Raw).getAsJsonObject().get("actual").getAsInt());
    String res5 = "{\"status\":\"partial\",\"actual\":5,\"missing\":3}";
    assertTrue(
        pipeline.onSettled(
            "dep_1", 1L, "deposit", depositArgs8, "minecraft:overworld", "fp_pos_1", res5, "rcpt_5"));

    // Even when domainFingerprint CHANGES completely (fp_pos_1 -> fp_moved_reopened), NEW call_id dep_2 is STILL blocked!
    var crossIdChangedFp =
        pipeline.beforeDispatch(
            "dep_2", "deposit", depositArgs8, 1L, "minecraft:overworld", "fp_moved_reopened", List.of());
    assertFalse(
        crossIdChangedFp.shouldExecute(),
        "Changing domainFingerprint + call_id must NOT bypass unresolved/partial write guard");
    assertEquals("PARTIAL_WRITE_RECONCILE", crossIdChangedFp.code());
    JsonObject partialDupJson = JsonParser.parseString(crossIdChangedFp.blockedPayload()).getAsJsonObject();
    assertEquals(5L, partialDupJson.get("delivered").getAsLong());
    assertEquals(3L, partialDupJson.get("missing").getAsLong());
    assertEquals(1, exec.calls.get());

    // Independent container (object="备用箱") or another dimension IS NOT blocked by 交付箱 overworld guard!
    JsonObject otherChestArgs =
        JsonParser.parseString("{\"object\":\"备用箱\",\"item\":\"minecraft:iron_ingot\",\"count\":4}")
            .getAsJsonObject();
    assertTrue(
        pipeline
            .beforeDispatch("dep_other", "deposit", otherChestArgs, 1L, "minecraft:overworld", "fp_moved_reopened", List.of())
            .shouldExecute());

    // 2. Similarly, run_order 5/8 + different dimension / container isolation check:
    var rec = new LogisticsRecord();
    rec.dimension = "minecraft:overworld";
    rec.plan = orderArgs8.deepCopy();
    rec.target = 8;
    rec.transfer("tx-5", true, 5, "minecraft:iron_ingot");
    rec.state = "PARTIAL";

    // Cross-dimension order in minecraft:the_nether MUST NOT be blocked by overworld order
    var netherRun =
        pipeline.beforeDispatch(
            "call_nether", "run_order", orderArgs8, 1L, "minecraft:the_nether", "fp_nether", List.of(rec));
    assertTrue(netherRun.shouldExecute());

    // Same dimension & destination in overworld IS blocked with EXISTING_ORDER_RECONCILE
    var crossIdOrder =
        pipeline.beforeDispatch(
            "call_2", "run_order", orderArgs8, 1L, "minecraft:overworld", "fp_moved_reopened", List.of(rec));
    assertFalse(crossIdOrder.shouldExecute());
    assertEquals("EXISTING_ORDER_RECONCILE", crossIdOrder.code());

    // 3. Reconcile & resume ONLY remaining 3 -> final delivered strictly 8 (12 left in chest)
    JsonObject resume3 = rec.prepareResumePlan("minecraft:overworld");
    assertEquals(3, resume3.get("count").getAsInt());
    String res3 = exec.executeDeposit(resume3);
    rec.transfer("tx-3", true, JsonParser.parseString(res3).getAsJsonObject().get("actual").getAsInt(), "minecraft:iron_ingot");
    rec.state = "COMPLETE";
    assertEquals(8, exec.deliveredIron.get());
    assertEquals(12, exec.chestIron.get());
    assertEquals(2, exec.calls.get());
  }

  @Test
  void p1RealObservationSchemaDistinguishesChestSwitchFromClockTick() {
    // Matches real Actions.compact() + PauseControl.observe() JSON structure
    JsonObject realObsChest1 =
        JsonParser.parseString(
                "{\"build\":\"0.8.8\",\"epoch\":3,\"connected\":true,\"dimension\":\"minecraft:overworld\","
                    + "\"x\":12.5,\"y\":64.0,\"z\":-4.5,\"job\":\"空闲\",\"paused_by\":\"none\","
                    + "\"pause_reason_code\":\"NONE\",\"can_resume\":false,\"observed_at_ms\":1000,"
                    + "\"menu_summary\":{\"menu_id\":1,\"total_slots\":63,\"container_slots\":27,\"container_empty\":10,\"sync\":\"SYNCED\"},"
                    + "\"inventory\":[{\"slot\":0,\"item\":\"minecraft:iron_ingot\",\"count\":5,\"fingerprint\":\"iron\"}]}")
            .getAsJsonObject();

    // Pair 1: only clock advances +1s -> domainFingerprint and state_revision MUST NOT change
    JsonObject realObsClockTick = realObsChest1.deepCopy();
    realObsClockTick.addProperty("observed_at_ms", 2000L);

    var hints = ObservationCompactor.extractTaskItemHints("交付8铁锭", null);
    var c1 = ObservationCompactor.compact(realObsChest1, "交付8铁锭", "查看箱子", hints, "", List.of("observe_compact"), "", 0L);
    var cTick =
        ObservationCompactor.compact(
            realObsClockTick, "交付8铁锭", "查看箱子", hints, "", List.of("observe_compact"), c1.domainFingerprint(), c1.revision());
    assertFalse(cTick.stateChanged(), "Clock tick alone must keep same revision");
    assertEquals(c1.revision(), cTick.revision());
    assertEquals(c1.domainFingerprint(), cTick.domainFingerprint());

    // Pair 2: opening another identical chest in place changes menu_summary.menu_id (1 -> 2), inventory unchanged
    JsonObject realObsChest2 = realObsClockTick.deepCopy();
    realObsChest2.getAsJsonObject("menu_summary").addProperty("menu_id", 2);

    var pipeline = new ToolDispatchPipeline();
    pipeline.reset("sess_chest_switch", "CHAT|DEEPSEEK_OFFICIAL|deepseek-flash", 3L);
    assertTrue(pipeline.beforeDispatch("o1", "observe_compact", new JsonObject(), 3L, c1.domainFingerprint(), List.of()).shouldExecute());
    pipeline.onSettled("o1", 3L, "observe_compact", new JsonObject(), c1.domainFingerprint(), "{}", "");
    // Second observe with unchanged state is blocked
    var blockedSame = pipeline.beforeDispatch("o2", "observe_compact", new JsonObject(), 3L, cTick.domainFingerprint(), List.of());
    assertFalse(blockedSame.shouldExecute());
    assertEquals("UNCHANGED_OBSERVE_LIMIT", blockedSame.code());

    // Switching chest updates domainFingerprint -> revision increments and observe_compact is allowed again!
    var cChest2 =
        ObservationCompactor.compact(
            realObsChest2, "交付8铁锭", "查看箱子", hints, "", List.of("observe_compact"), cTick.domainFingerprint(), cTick.revision());
    assertTrue(cChest2.stateChanged(), "Switching menu_summary.menu_id must bump domainFingerprint");
    assertEquals(cTick.revision() + 1, cChest2.revision());
    assertTrue(pipeline.beforeDispatch("o3", "observe_compact", new JsonObject(), 3L, cChest2.domainFingerprint(), List.of()).shouldExecute());
  }

  @Test
  void directDepositPartialReconcileAndRemainderChain() {
    var ledger = new ToolResultLedger();
    String scope = "world_direct_deposit_chain";
    String sessionId = "sess_direct_deposit_1";
    var pipeline = new ToolDispatchPipeline();
    pipeline.reset(sessionId, "CHAT|DEEPSEEK_OFFICIAL|deepseek-flash", 1L);

    var inventory = new AtomicInteger(20);
    var chest = new AtomicInteger(0);
    var writeExecutions = new AtomicInteger(0);

    java.util.function.Function<JsonObject, String> overworldResolver =
        a -> {
          String label =
              a.has("place")
                  ? a.get("place").getAsString()
                  : (a.has("object")
                      ? a.get("object").getAsString()
                      : (a.has("destination") ? a.get("destination").getAsString() : ""));
          if ("交付箱".equals(label)) return "minecraft:overworld|10,64,20";
          if ("另一箱子".equals(label)) return "minecraft:overworld|20,64,20";
          return "";
        };

    // Step 1: call_1 deposit(place="交付箱", count=8) -> passes beforeDispatch, moves 5/8 via real ContainerJob.receiptJson
    JsonObject depPlace8 =
        JsonParser.parseString(
                "{\"place\":\"交付箱\",\"item\":\"minecraft:iron_ingot\",\"count\":8}")
            .getAsJsonObject();
    var d1 =
        pipeline.beforeDispatch(
            "call_1",
            "deposit",
            depPlace8,
            1L,
            "minecraft:overworld",
            "fp_before_move",
            List.of(),
            overworldResolver);
    assertTrue(d1.shouldExecute());
    int moved1 = 5;
    writeExecutions.incrementAndGet();
    chest.addAndGet(moved1);
    inventory.addAndGet(-moved1);
    String rawReceipt1 =
        ToolResultLedger.containerReceiptJson(
            true,
            true,
            true,
            false,
            moved1,
            8,
            "minecraft:iron_ingot",
            "minecraft:overworld|10,64,20",
            "背包分批中断");
    String history1 =
        ToolResultSummary.formatToolResultForHistory(
            "deposit", "call_1", rawReceipt1, ledger, scope, sessionId, true);
    String receiptRef1 =
        JsonParser.parseString(history1).getAsJsonObject().get("receipt_ref").getAsString();
    assertTrue(
        pipeline.onSettled(
            "call_1",
            1L,
            "deposit",
            depPlace8,
            "minecraft:overworld",
            "fp_after_move_and_reopen",
            rawReceipt1,
            receiptRef1,
            overworldResolver));

    // Step 2: New call_id + changed domainFingerprint + switched syntax object="交付箱", count=8 -> BLOCKED!
    JsonObject depObj8 =
        JsonParser.parseString(
                "{\"object\":\"交付箱\",\"item\":\"minecraft:iron_ingot\",\"count\":8}")
            .getAsJsonObject();
    var blockedReplay =
        pipeline.beforeDispatch(
            "call_2",
            "deposit",
            depObj8,
            1L,
            "minecraft:overworld",
            "fp_player_walked_and_reopened_chest",
            List.of(),
            overworldResolver);
    assertFalse(blockedReplay.shouldExecute());
    assertEquals("PARTIAL_WRITE_RECONCILE", blockedReplay.code());
    assertEquals(1, writeExecutions.get());
    assertEquals(5, chest.get());
    assertEquals(15, inventory.get());

    // While partial lock is active on overworld|10,64,20, independent chest and nether chest still pass!
    JsonObject otherChest4 =
        JsonParser.parseString(
                "{\"object\":\"另一箱子\",\"item\":\"minecraft:iron_ingot\",\"count\":4}")
            .getAsJsonObject();
    assertTrue(
        pipeline
            .beforeDispatch(
                "call_ctrl_other",
                "deposit",
                otherChest4,
                1L,
                "minecraft:overworld",
                "fp_ctrl",
                List.of(),
                overworldResolver)
            .shouldExecute());
    JsonObject netherSameName4 =
        JsonParser.parseString(
                "{\"place\":\"交付箱\",\"item\":\"minecraft:iron_ingot\",\"count\":4}")
            .getAsJsonObject();
    assertTrue(
        pipeline
            .beforeDispatch(
                "call_ctrl_nether",
                "deposit",
                netherSameName4,
                1L,
                "minecraft:the_nether",
                "fp_ctrl_nether",
                List.of(),
                a -> "minecraft:the_nether|10,64,20")
            .shouldExecute());

    // Step 3: Query task_result -> ledger returns actual=5, missing=3 -> production onReceiptQueried unlocks remainder ONLY
    JsonObject page = ledger.receiptView(scope, receiptRef1, 0, 2000);
    assertNotNull(page);
    assertEquals(5L, page.get("actual").getAsLong());
    assertEquals(3L, page.get("missing").getAsLong());
    assertTrue(pipeline.onReceiptQueried(receiptRef1, ledger.lookup(scope, receiptRef1)));

    // Step 4a: Even after querying task_result, requesting count=8 is STILL blocked!
    var stillOverRequested =
        pipeline.beforeDispatch(
            "call_3",
            "deposit",
            depObj8,
            1L,
            "minecraft:overworld",
            "fp_after_task_result",
            List.of(),
            overworldResolver);
    assertFalse(stillOverRequested.shouldExecute());
    assertEquals("PARTIAL_WRITE_RECONCILE", stillOverRequested.code());
    assertEquals(5, chest.get());

    // Step 4b: Requesting exact remainder deposit(object="交付箱", count=3) passes ONCE and settles to 8/8!
    JsonObject depObj3 =
        JsonParser.parseString(
                "{\"object\":\"交付箱\",\"item\":\"minecraft:iron_ingot\",\"count\":3}")
            .getAsJsonObject();
    var remainderPass =
        pipeline.beforeDispatch(
            "call_4",
            "deposit",
            depObj3,
            1L,
            "minecraft:overworld",
            "fp_after_task_result",
            List.of(),
            overworldResolver);
    assertTrue(remainderPass.shouldExecute());
    int moved2 = 3;
    writeExecutions.incrementAndGet();
    chest.addAndGet(moved2);
    inventory.addAndGet(-moved2);
    String rawReceipt2 =
        ToolResultLedger.containerReceiptJson(
            true,
            true,
            true,
            false,
            moved2,
            3,
            "minecraft:iron_ingot",
            "minecraft:overworld|10,64,20",
            "");
    String history2 =
        ToolResultSummary.formatToolResultForHistory(
            "deposit", "call_4", rawReceipt2, ledger, scope, sessionId, true);
    String receiptRef2 =
        JsonParser.parseString(history2).getAsJsonObject().get("receipt_ref").getAsString();
    assertTrue(
        pipeline.onSettled(
            "call_4",
            1L,
            "deposit",
            depObj3,
            "minecraft:overworld",
            "fp_after_second_move",
            rawReceipt2,
            receiptRef2,
            overworldResolver));

    assertEquals(8, chest.get());
    assertEquals(12, inventory.get());
    assertEquals(2, writeExecutions.get());

    // Step 5: Active run_order(destination="交付箱") also blocks deposit(place=...) & deposit(object=...) on canonical chest!
    LogisticsRecord activeOrder = new LogisticsRecord();
    activeOrder.id = "ord_canon_1";
    activeOrder.dimension = "minecraft:overworld";
    activeOrder.plan =
        JsonParser.parseString(
                "{\"source\":\"原料箱\",\"destination\":\"交付箱\",\"item\":\"minecraft:iron_ingot\",\"count\":8}")
            .getAsJsonObject();
    activeOrder.target = 8;
    activeOrder.delivered = 5;
    activeOrder.state = "PARTIAL";
    var orderBlockPlace =
        pipeline.beforeDispatch(
            "call_5_place",
            "deposit",
            depPlace8,
            1L,
            "minecraft:overworld",
            "fp_order_check",
            List.of(activeOrder),
            overworldResolver);
    assertFalse(orderBlockPlace.shouldExecute());
    assertEquals("EXISTING_ORDER_RECONCILE", orderBlockPlace.code());
    var orderBlockObj =
        pipeline.beforeDispatch(
            "call_5_obj",
            "deposit",
            depObj8,
            1L,
            "minecraft:overworld",
            "fp_order_check_2",
            List.of(activeOrder),
            overworldResolver);
    assertFalse(orderBlockObj.shouldExecute());
    assertEquals("EXISTING_ORDER_RECONCILE", orderBlockObj.code());
  }

  @Test
  void runOrderOmittedDestinationUsesDefaultDeliveryAndBlocksOverDelivery() {
    var ledger = new ToolResultLedger();
    String scope = "world_default_delivery";
    String sessionId = "sess_default_delivery";
    var pipeline = new ToolDispatchPipeline();
    pipeline.reset(sessionId, "CHAT|DEEPSEEK_OFFICIAL|deepseek-flash", 1L);

    var writeExecutions = new AtomicInteger(0);
    String activeMemberDefaultDelivery = "交付箱";
    java.util.function.Function<JsonObject, String> overworldResolver =
        a -> {
          String label =
              a.has("place")
                  ? a.get("place").getAsString()
                  : (a.has("object")
                      ? a.get("object").getAsString()
                      : (a.has("destination") ? a.get("destination").getAsString() : ""));
          return "交付箱".equals(label) ? "minecraft:overworld|10,64,20" : "";
        };

    // 1. Direct deposit(place="交付箱", count=8) -> settles verified partial 5/8
    JsonObject depPlace8 =
        JsonParser.parseString(
                "{\"place\":\"交付箱\",\"item\":\"minecraft:iron_ingot\",\"count\":8}")
            .getAsJsonObject();
    assertTrue(
        pipeline
            .beforeDispatch(
                "call_1",
                "deposit",
                depPlace8,
                1L,
                "minecraft:overworld",
                "fp_1",
                List.of(),
                overworldResolver)
            .shouldExecute());
    writeExecutions.incrementAndGet();
    String raw5 =
        ToolResultLedger.containerReceiptJson(
            true,
            true,
            true,
            false,
            5,
            8,
            "minecraft:iron_ingot",
            "minecraft:overworld|10,64,20",
            "背包不足");
    String hist1 =
        ToolResultSummary.formatToolResultForHistory(
            "deposit", "call_1", raw5, ledger, scope, sessionId, true);
    String ref1 = JsonParser.parseString(hist1).getAsJsonObject().get("receipt_ref").getAsString();
    assertTrue(
        pipeline.onSettled(
            "call_1",
            1L,
            "deposit",
            depPlace8,
            "minecraft:overworld",
            "fp_2",
            raw5,
            ref1,
            overworldResolver));

    // 2. Subsequent run_order omitting destination resolved via active member default BEFORE gate -> BLOCKED!
    JsonObject omittedOrder8Raw =
        JsonParser.parseString(
                "{\"kind\":\"deliver\",\"item\":\"minecraft:iron_ingot\",\"count\":8}")
            .getAsJsonObject();
    JsonObject effectiveOrder8 =
        ToolDispatchPipeline.resolveEffectiveOrderArgs(
            "run_order", omittedOrder8Raw, activeMemberDefaultDelivery);
    assertEquals("交付箱", effectiveOrder8.get("destination").getAsString());
    assertFalse(omittedOrder8Raw.has("destination"));

    var blockedBeforeQuery =
        pipeline.beforeDispatch(
            "call_2",
            "run_order",
            effectiveOrder8,
            1L,
            "minecraft:overworld",
            "fp_3",
            List.of(),
            overworldResolver);
    assertFalse(blockedBeforeQuery.shouldExecute());
    assertEquals("PARTIAL_WRITE_RECONCILE", blockedBeforeQuery.code());
    assertEquals(1, writeExecutions.get());

    // 3. Query receipt -> request count=8 (omitting destination) still blocked; count=3 passes ONCE!
    assertNotNull(ledger.receiptView(scope, ref1, 0, 2000));
    assertTrue(pipeline.onReceiptQueried(ref1, ledger.lookup(scope, ref1)));

    var blockedAfterQuery8 =
        pipeline.beforeDispatch(
            "call_3",
            "run_order",
            effectiveOrder8,
            1L,
            "minecraft:overworld",
            "fp_4",
            List.of(),
            overworldResolver);
    assertFalse(blockedAfterQuery8.shouldExecute());
    assertEquals("PARTIAL_WRITE_RECONCILE", blockedAfterQuery8.code());
    assertEquals(1, writeExecutions.get());

    JsonObject omittedOrder3Raw =
        JsonParser.parseString(
                "{\"kind\":\"deliver\",\"item\":\"minecraft:iron_ingot\",\"count\":3}")
            .getAsJsonObject();
    JsonObject effectiveOrder3 =
        ToolDispatchPipeline.resolveEffectiveOrderArgs(
            "run_order", omittedOrder3Raw, activeMemberDefaultDelivery);
    assertTrue(
        pipeline
            .beforeDispatch(
                "call_4",
                "run_order",
                effectiveOrder3,
                1L,
                "minecraft:overworld",
                "fp_4",
                List.of(),
                overworldResolver)
            .shouldExecute());
    writeExecutions.incrementAndGet();
    assertEquals(2, writeExecutions.get());
  }

  @Test
  void unverifiedReceiptWithPositiveMovedNeverAccumulatesOrUnlocksWrite() {
    var ledger = new ToolResultLedger();
    String scope = "world_unverified_guard";
    String sessionId = "sess_unverified_guard";
    var pipeline = new ToolDispatchPipeline();
    pipeline.reset(sessionId, "CHAT|DEEPSEEK_OFFICIAL|deepseek-flash", 1L);

    java.util.function.Function<JsonObject, String> overworldResolver =
        a ->
            a.has("place") && "交付箱".equals(a.get("place").getAsString())
                ? "minecraft:overworld|10,64,20"
                : (a.has("place") && "备用箱".equals(a.get("place").getAsString())
                    ? "minecraft:overworld|30,64,20"
                    : "");

    // Case A: verified=false with raw moved=5, wanted=8 in production containerReceiptJson -> actual MUST be 0, missing=8
    String unverifiedJson =
        ToolResultLedger.containerReceiptJson(
            false,
            true,
            false,
            true,
            5,
            8,
            "minecraft:iron_ingot",
            "minecraft:overworld|10,64,20",
            "");
    JsonObject unverifiedParsed = JsonParser.parseString(unverifiedJson).getAsJsonObject();
    assertFalse(unverifiedParsed.get("verified").getAsBoolean());
    assertEquals("unverified", unverifiedParsed.get("status").getAsString());
    assertEquals(0, unverifiedParsed.get("actual").getAsInt());
    assertEquals(8, unverifiedParsed.get("target").getAsInt());
    assertEquals(8, unverifiedParsed.get("missing").getAsInt());

    JsonObject dep8 =
        JsonParser.parseString(
                "{\"place\":\"交付箱\",\"item\":\"minecraft:iron_ingot\",\"count\":8}")
            .getAsJsonObject();
    assertTrue(
        pipeline
            .beforeDispatch(
                "u_call_1",
                "deposit",
                dep8,
                1L,
                "minecraft:overworld",
                "fp_u1",
                List.of(),
                overworldResolver)
            .shouldExecute());
    String histA =
        ToolResultSummary.formatToolResultForHistory(
            "deposit", "u_call_1", unverifiedJson, ledger, scope, sessionId, true);
    String refA = JsonParser.parseString(histA).getAsJsonObject().get("receipt_ref").getAsString();
    assertTrue(
        pipeline.onSettled(
            "u_call_1",
            1L,
            "deposit",
            dep8,
            "minecraft:overworld",
            "fp_u2",
            unverifiedJson,
            refA,
            overworldResolver));

    assertNotNull(ledger.receiptView(scope, refA, 0, 2000));
    assertFalse(pipeline.onReceiptQueried(refA, ledger.lookup(scope, refA)));

    var blockAfterQuery8 =
        pipeline.beforeDispatch(
            "u_call_2",
            "deposit",
            dep8,
            1L,
            "minecraft:overworld",
            "fp_u3",
            List.of(),
            overworldResolver);
    assertFalse(blockAfterQuery8.shouldExecute());
    assertEquals("UNRESOLVED_WRITE_RECONCILE", blockAfterQuery8.code());

    JsonObject dep3 =
        JsonParser.parseString(
                "{\"place\":\"交付箱\",\"item\":\"minecraft:iron_ingot\",\"count\":3}")
            .getAsJsonObject();
    var blockAfterQuery3 =
        pipeline.beforeDispatch(
            "u_call_3",
            "deposit",
            dep3,
            1L,
            "minecraft:overworld",
            "fp_u4",
            List.of(),
            overworldResolver);
    assertFalse(blockAfterQuery3.shouldExecute());
    assertEquals("UNRESOLVED_WRITE_RECONCILE", blockAfterQuery3.code());

    // Case B: Defense-in-depth — even if raw receipt has verified=false + actual=5 + target=8 + missing=8,
    // pipeline MUST NOT accumulate 5, MUST NOT inflate target to 13, and querying it MUST NOT unlock writes!
    JsonObject backupDep8 =
        JsonParser.parseString(
                "{\"place\":\"备用箱\",\"item\":\"minecraft:iron_ingot\",\"count\":8}")
            .getAsJsonObject();
    assertTrue(
        pipeline
            .beforeDispatch(
                "b_call_1",
                "deposit",
                backupDep8,
                1L,
                "minecraft:overworld",
                "fp_b1",
                List.of(),
                overworldResolver)
            .shouldExecute());
    String spoofedUnverified =
        "{\"source\":\"container_job\",\"status\":\"unverified\",\"business_success\":false,"
            + "\"verified\":false,\"actual\":5,\"target\":8,\"missing\":8}";
    String histB =
        ToolResultSummary.formatToolResultForHistory(
            "deposit", "b_call_1", spoofedUnverified, ledger, scope, sessionId, true);
    String refB = JsonParser.parseString(histB).getAsJsonObject().get("receipt_ref").getAsString();
    assertTrue(
        pipeline.onSettled(
            "b_call_1",
            1L,
            "deposit",
            backupDep8,
            "minecraft:overworld",
            "fp_b2",
            spoofedUnverified,
            refB,
            overworldResolver));
    assertFalse(pipeline.onReceiptQueried(refB, ledger.lookup(scope, refB)));

    var blockBackup8 =
        pipeline.beforeDispatch(
            "b_call_2",
            "deposit",
            backupDep8,
            1L,
            "minecraft:overworld",
            "fp_b3",
            List.of(),
            overworldResolver);
    assertFalse(blockBackup8.shouldExecute());
    assertEquals("UNRESOLVED_WRITE_RECONCILE", blockBackup8.code());
  }
}
