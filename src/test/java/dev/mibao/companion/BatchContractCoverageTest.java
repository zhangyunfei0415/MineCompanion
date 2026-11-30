package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Phase C2 requires the checks a batch could fail to run before any call in it does. These are the
 * shapes the contract validator covers today; the permission half is {@link PreDispatchGateTest}.
 */
class BatchContractCoverageTest {

  private static JsonArray calls(String... toolNames) {
    JsonArray arr = new JsonArray();
    for (int i = 0; i < toolNames.length; i++) {
      JsonObject call = new JsonObject();
      call.addProperty("id", "call_" + i);
      JsonObject fn = new JsonObject();
      fn.addProperty("name", toolNames[i]);
      fn.addProperty("arguments", "{}");
      call.add("function", fn);
      arr.add(call);
    }
    return arr;
  }

  private static ToolContractValidator.ValidationResult check(JsonArray arr, int limit) {
    return ToolContractValidator.validateBatch(arr, Map.of(), Set.of(), false, limit);
  }

  @Test
  void aBatchLongerThanTheLimitRunsNothing() {
    var result = check(calls("observe_compact", "observe_compact", "observe_compact"), 2);
    assertFalse(result.ok());
    assertEquals("BATCH_TOO_LONG", result.errorCode());
    assertTrue(result.message().contains("整批未执行"), result.message());
  }

  @Test
  void oneUnknownNameRejectsTheWholeBatch() {
    var result = check(calls("observe_compact", "no_such_tool"), 8);
    assertFalse(result.ok());
    assertEquals("UNKNOWN_TOOL", result.errorCode());
    assertTrue(result.message().contains("整批未执行"), result.message());
  }

  @Test
  void aCallThatIsNotAnObjectRejectsTheWholeBatch() {
    JsonArray arr = calls("observe_compact");
    arr.add(JsonParser.parseString("\"not-an-object\""));
    var result = check(arr, 8);
    assertFalse(result.ok());
    assertEquals("INVALID_CALL_SHAPE", result.errorCode());
  }

  @Test
  void everyRunnableBatchPasses() {
    var result = check(calls("observe_compact", "task_status"), 8);
    assertTrue(result.ok(), result.message());
  }

  @Test
  void theLimitIsSmallEnoughToReadInOneTurn() {
    assertTrue(ToolContractValidator.BATCH_LIMIT > 0);
    assertTrue(ToolContractValidator.BATCH_LIMIT <= 8, "a batch has to stay reviewable");
  }

  @Test
  void theValidatorStillDoesNotCoverPermissions() throws Exception {
    // Recorded so the gap is visible: the batch validator knows about shapes and menus, and the
    // permission families are checked by PreDispatchGate instead. If this ever changes, this test
    // and the C2 wording in BLOCKERS.md move together.
    java.nio.file.Path path =
        java.nio.file.Path.of("src/main/java/dev/mibao/companion/ToolContractValidator.java");
    String source = java.nio.file.Files.readString(path);
    assertFalse(source.contains("PermissionPolicy"), "the permission table moved into the validator");
    assertFalse(source.contains("PreDispatchGate"), "the gate is called from the loop, not here");
  }
}
