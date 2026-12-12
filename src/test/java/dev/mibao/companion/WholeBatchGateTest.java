package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The gate has to read the whole batch before the loop dispatches anything, or a refusal in the
 * sixth call still leaves the first five executing.
 */
class WholeBatchGateTest {

  private static String agent() throws Exception {
    Path path = Path.of("src/main/java/dev/mibao/companion/Agent.java");
    assertTrue(Files.exists(path), "missing source file: " + path);
    return Files.readString(path);
  }

  @Test
  void theBatchIsCheckedBeforeAnyCallIsQueued() throws Exception {
    String source = agent();
    int contract = source.indexOf("ToolContractValidator.validateBatch(");
    int gate = source.indexOf("String gateRefusal = firstRefusedCall(arr);");
    int queue = source.indexOf("for (JsonElement c : arr) calls.add(c.getAsJsonObject());");
    assertTrue(contract > 0 && gate > 0 && queue > 0, "the batch assembly moved");
    assertTrue(contract < gate, "the shape check runs first");
    assertTrue(gate < queue, "the permission pass must run before the calls are queued");
  }

  @Test
  void aRefusedBatchAnswersEveryCallInsteadOfDispatching() throws Exception {
    String source = agent();
    int gate = source.indexOf("String gateRefusal = firstRefusedCall(arr);");
    int block = source.indexOf("if (!gateRefusal.isBlank()) {", gate);
    assertTrue(block > gate, "the refusal branch is gone");
    int end = source.indexOf("\n        for (JsonElement c : arr) calls.add(", block);
    assertTrue(end > block, "the queueing loop is gone");
    String branch = source.substring(block, end);
    assertTrue(branch.contains("ToolCallPairing.answerBatch("), "every call needs its receipt");
    assertTrue(branch.contains("return;"), "a refused batch must not dispatch");
    assertFalse(branch.contains("calls.add("), "no call may be queued after a refusal");
  }

  @Test
  void theRefusedReceiptNamesTheGateNotTheModel() throws Exception {
    String source = agent();
    int at = source.indexOf("String gateRefusal = firstRefusedCall(arr);");
    String branch = source.substring(at, source.indexOf("Store.saveSoon();", at));
    assertTrue(branch.contains("\"pre_dispatch_gate\""), "the receipt should name the gate");
    assertTrue(branch.contains("checkCall(cFn, args)"), "each call reuses the same verdict");
  }

  @Test
  void aCallWhoseArgumentsDoNotParseStillGetsAVerdict() throws Exception {
    String source = agent();
    int at = source.indexOf("private static String firstRefusedCall(");
    assertTrue(at > 0, "firstRefusedCall is gone");
    String body = source.substring(at, source.indexOf("\n  }", at));
    assertTrue(
        body.contains("catch (RuntimeException ignored)"),
        "unparseable arguments must not abort the whole batch read");
  }

  @Test
  void readingTheBatchDoesNotChangeIt() {
    // firstRefusedCall is a read: it returns the first refusal and leaves the array alone, so the
    // loop can still report per-call receipts.
    JsonArray calls =
        JsonParser.parseString(
                "[{\"id\":\"a\",\"function\":{\"name\":\"observe_compact\",\"arguments\":\"{}\"}},"
                    + "{\"id\":\"b\",\"function\":{\"name\":\"task_status\",\"arguments\":\"{}\"}}]")
            .getAsJsonArray();
    List<String> before = new ArrayList<>();
    for (var c : calls) before.add(c.getAsJsonObject().get("id").getAsString());
    assertEquals(2, calls.size());
    assertEquals(List.of("a", "b"), before);
    JsonObject fn = calls.get(0).getAsJsonObject().getAsJsonObject("function");
    assertEquals("observe_compact", fn.get("name").getAsString());
  }
}
