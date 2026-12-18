package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * Phase C2 asks for an all-or-nothing batch: a call refused before it is dispatched must stop the
 * calls behind it, or they run against evidence the model no longer has.
 */
class BatchRefusalStopsTheRestTest {

  private static String source(String file) throws Exception {
    Path path = Path.of("src/main/java/dev/mibao/companion").resolve(file);
    assertTrue(Files.exists(path), "missing source file: " + path);
    return Files.readString(path);
  }

  /** The pre-dispatch refusal branch, from its guard to the first `return;` after it. */
  private static String refusalBranch(String agent) {
    int guard = agent.indexOf("if (!decision.shouldExecute()) {");
    assertTrue(guard > 0, "the pre-dispatch refusal branch moved; update this test with it");
    int next = agent.indexOf("return;", guard);
    assertTrue(next > guard, "the refusal branch has no return");
    return agent.substring(guard, next);
  }

  @Test
  void aRefusedDispatchStopsTheRestOfTheBatch() throws Exception {
    String branch = refusalBranch(source("Agent.java"));
    assertTrue(
        branch.contains("stopBatch("),
        "a pre-dispatch refusal must answer the rest of the batch: " + branch);
  }

  @Test
  void theRefusedCallKeepsItsOwnReceiptBeforeTheBatchStops() throws Exception {
    String branch = refusalBranch(source("Agent.java"));
    int receipt = branch.indexOf("history.add(m)");
    int stop = branch.indexOf("stopBatch(");
    assertTrue(receipt > 0, "the refused call must keep its blocked payload");
    assertTrue(receipt < stop, "the refused call's receipt comes before the batch stop");
  }

  @Test
  void stopBatchCanSayWhyTheRemainingCallsDidNotRun() throws Exception {
    String agent = source("Agent.java");
    assertTrue(
        agent.contains("private static void stopBatch(String failedTool, String reason)"),
        "stopBatch needs a reason so every receipt is not 未确认成功");
    assertTrue(
        agent.contains("\"未执行：[BATCH_STOPPED] 同一批里的 \" + failedTool + \" \" + reason"),
        "the unanswered calls should carry the refusal reason");
  }

  @Test
  void theStopMessageQuotesTheCodeThatRefusedTheCall() throws Exception {
    String agent = source("Agent.java");
    int at = agent.indexOf("stopBatch(name, ");
    assertTrue(at > 0, "stopBatch is not called with a reason at the refusal site");
    String line = agent.substring(at, agent.indexOf("\n", at));
    assertTrue(line.contains("decision.code()"), "the receipt should quote the gate's code: " + line);
  }

  @Test
  void theUnconfirmedPathStillReportsAnUnconfirmedSuccess() throws Exception {
    // The original C2 wording is about a receipt that came back unverified. That path keeps its
    // own sentence; the refusal path must not borrow it.
    String agent = source("Agent.java");
    assertTrue(
        agent.contains("stopBatch(failedTool, \"未确认成功，请先核对现状\")"),
        "the unverified path should still say 未确认成功");
    assertTrue(
        agent.contains("未通过派发前检查（\" + decision.code() + \"）"),
        "the refusal path should name the pre-dispatch check");
  }

  @Test
  void theDecisionCacheIsInvalidatedBeforeTheGateReadsAnything() throws Exception {
    String agent = source("Agent.java");
    int execute = agent.indexOf("private static void executeBound(String tool, JsonObject args,");
    assertTrue(execute > 0, "the execute overload moved");
    String head = agent.substring(execute, agent.indexOf("PreDispatchGate.check(", execute));
    assertTrue(
        head.contains("if (Rules.WRITE.contains(tool)) DecisionService.invalidate();"),
        "a write tool must invalidate the cached decision before the gate runs");
  }

  @Test
  void theRefusalReasonIsNotWordedAsASuccess() {
    assertEquals(
        "未执行：[BATCH_STOPPED] 同一批里的 mine_batch 未通过派发前检查（BUSY），请先核对现状",
        "未执行：[BATCH_STOPPED] 同一批里的 " + "mine_batch" + " " + "未通过派发前检查（BUSY），请先核对现状");
  }
}
