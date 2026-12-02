package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.mibao.companion.neo.input.InputControl;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CodexReviewABRegressionTest {

  @TempDir Path tempDir;

  @Test
  void discoveryAndWakePayloadIncludeNeoForgePlatformAndServerInstance() throws Exception {
    JsonObject discovery = McpBridge.buildDiscoveryJson(47123, "tok-secret", "srv-inst-1");
    assertEquals("http://127.0.0.1:47123/mcp", discovery.get("url").getAsString());
    assertEquals("tok-secret", discovery.get("token").getAsString());
    assertEquals("neoforge-1.21.1", discovery.get("platform").getAsString());
    assertEquals("srv-inst-1", discovery.get("server_instance").getAsString());
    assertEquals(McpBridge.CONTRACT_VERSION, discovery.get("contract_version").getAsInt());

    Path file = tempDir.resolve("harness.json");
    McpBridge.writeDiscoveryAtomic(file, discovery);
    assertTrue(Files.exists(file));
    assertFalse(Files.exists(tempDir.resolve("harness.json.tmp")));
    JsonObject parsed = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
    assertEquals("neoforge-1.21.1", parsed.get("platform").getAsString());
    assertEquals("srv-inst-1", parsed.get("server_instance").getAsString());

    JsonObject wake =
        HarnessWakeupPolicy.buildWakePayload(
            "scope-overworld",
            4L,
            "work-8",
            "mention-1",
            "Alice",
            "TRUSTED",
            "work",
            "deliver 8 planks",
            "CompanionBot",
            "API",
            47123,
            "neoforge-1.21.1",
            "srv-inst-1");
    assertEquals("neoforge-1.21.1", wake.get("platform").getAsString());
    assertEquals("srv-inst-1", wake.get("server_instance").getAsString());
    assertEquals(47123, wake.get("mcp_port").getAsInt());
    assertEquals("work-8", wake.get("work_id").getAsString());
  }

  @Test
  void handoffMovesActiveWorkToNonTerminalHandoffAndResumable() {
    CommunityBoard board = new CommunityBoard();
    CommunityBoard.Task task =
        board.addWithEvent(
            "Alice",
            "Alice",
            "deliver 8 planks",
            "minecraft:overworld",
            "Chest",
            "scope-1",
            "evt-1",
            1000L);
    board.claim(task.id, "Harness", "Harness", true, "initial", 1001L);
    task.state = "ACTIVE";

    board.pauseForHandoff("Harness", "driver_switch_to_api", true, "req-1", 1002L);
    assertEquals("HANDOFF", task.state);
    assertTrue(task.resume);
    assertTrue(task.pendingVerification);
    assertFalse(CommunityBoard.isTerminal(task.state));

    CommunityBoard.Task next = board.nextResumable("minecraft:overworld");
    assertNotNull(next);
    assertEquals(task.id, next.id);
  }

  @Test
  void mentionProvenanceClassifiesSignedVsSessionVsUnverified() {
    assertEquals(
        MentionPolicy.IdentityTrust.SIGNED_PLAYER_CHAT,
        MentionPolicy.playerChatTrust(true, true));
    assertEquals(
        MentionPolicy.IdentityTrust.SESSION_PLAYER_CHAT,
        MentionPolicy.playerChatTrust(true, false));
    assertEquals(
        MentionPolicy.IdentityTrust.UNVERIFIED_SYSTEM_CHAT,
        MentionPolicy.playerChatTrust(false, false));

    assertTrue(
        MentionPolicy.isVerifiedPlayerTrust(MentionPolicy.IdentityTrust.SIGNED_PLAYER_CHAT));
    assertTrue(
        MentionPolicy.isVerifiedPlayerTrust(MentionPolicy.IdentityTrust.SESSION_PLAYER_CHAT));
    assertTrue(
        MentionPolicy.isVerifiedPlayerTrust(MentionPolicy.IdentityTrust.VERIFIED_PLAYER_CHAT));
    assertFalse(
        MentionPolicy.isVerifiedPlayerTrust(MentionPolicy.IdentityTrust.UNVERIFIED_SYSTEM_CHAT));
    assertFalse(MentionPolicy.isVerifiedPlayerTrust(null));
  }

  @Test
  void idleInputAndPointerOwnershipAreClean() {
    assertFalse(InputControl.hasPointerOverride());
    assertEquals(-1, InputControl.pointerButtonState(0));
    assertEquals(-1, InputControl.pointerButtonState(1));
    AgentPointer.clear();
    assertEquals(-1, InputControl.pointerButtonState(0));
  }
}
