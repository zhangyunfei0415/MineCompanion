package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.mibao.companion.neo.input.InputControl;
import dev.mibao.companion.neo.receipt.StorageInteraction;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.ToggleKeyMapping;
import net.minecraft.client.gui.screens.Screen;
import net.neoforged.neoforge.client.event.ScreenEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.glfw.GLFW;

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

  @Test
  void storageAliasesShareContainerPermissionsAndPreDispatchGating() {
    var denied = new PermissionPolicy.Grants("LIMITED", false, true, true, true);
    var allowed = new PermissionPolicy.Grants("LIMITED", true, true, true, true);
    var full = new PermissionPolicy.Grants("FULL", false, false, false, false);

    String expected = PermissionPolicy.denial("open_container", denied);
    assertTrue(expected.contains("[PERMISSION_REQUIRED]"));
    for (String alias : List.of("open_container", "open_nearby_storage", "close_storage", "chest_receipt")) {
      assertTrue(Rules.TOOLS.contains(alias), alias + " must be in Rules.TOOLS");
      assertEquals(expected, PermissionPolicy.denial(alias, denied), alias + " denied when containers=false");
      assertEquals("", PermissionPolicy.denial(alias, allowed), alias + " allowed when containers=true");
      assertEquals("", PermissionPolicy.denial(alias, full), alias + " allowed in FULL mode");
    }
    assertTrue(Rules.WRITE.contains("open_container"));
    assertTrue(Rules.WRITE.contains("open_nearby_storage"));
    assertTrue(Rules.WRITE.contains("close_storage"));
    assertFalse(Rules.WRITE.contains("chest_receipt"), "chest_receipt stays read-only");

    PreDispatchGate.Env limitedNoContainers = gateEnv(false);
    for (String writeTool : List.of("open_container", "open_nearby_storage", "close_storage")) {
      var verdict = PreDispatchGate.check(writeTool, new JsonObject(), limitedNoContainers);
      assertEquals(PreDispatchGate.Kind.REFUSED, verdict.kind(), writeTool + " refused by PreDispatchGate");
      assertEquals(expected, verdict.message());
    }
    assertEquals(
        PreDispatchGate.Kind.PASS,
        PreDispatchGate.check("chest_receipt", new JsonObject(), limitedNoContainers).kind());

    PreDispatchGate.Env limitedWithContainers = gateEnv(true);
    for (String tool : List.of("open_container", "open_nearby_storage", "close_storage", "chest_receipt")) {
      assertEquals(
          PreDispatchGate.Kind.PASS,
          PreDispatchGate.check(tool, new JsonObject(), limitedWithContainers).kind());
    }
  }

  @Test
  void handoffVerificationScopesOnlyInFlightWorkAndBlocksUnverifiedClaims() {
    CommunityBoard board = new CommunityBoard();
    CommunityBoard.Task active =
        board.addWithEvent(
            "Alice", "Alice", "deliver 8 planks", "minecraft:overworld", "Chest", "scope-1", "evt-1", 1000L);
    CommunityBoard.Task queued =
        board.addWithEvent(
            "Bob", "Bob", "deliver 4 glass", "minecraft:overworld", "Chest", "scope-1", "evt-2", 1001L);
    CommunityBoard.Task waitingMat =
        board.addWithEvent(
            "Cara", "Cara", "deliver 2 iron", "minecraft:overworld", "Chest", "scope-1", "evt-3", 1002L);
    waitingMat.state = "WAITING_MATERIALS";

    board.claim(active.id, "HARNESS:lease-1", "HARNESS", true, "initial", 1003L);
    active.state = "ACTIVE";

    board.pauseForHandoff("HARNESS", "driver_switch_to_api", true, "req-42", 1004L);

    assertEquals("HANDOFF", active.state);
    assertTrue(active.pendingVerification);
    assertEquals("req-42", active.pendingRequestId);
    assertEquals("", active.claimOwner);

    assertEquals("WAITING", queued.state);
    assertFalse(queued.pendingVerification, "unrelated queued task must not inherit pendingVerification");
    assertEquals("", queued.pendingRequestId);

    assertEquals("WAITING_MATERIALS", waitingMat.state);
    assertFalse(waitingMat.pendingVerification, "unrelated WAITING_MATERIALS task must stay clean");

    CommunityBoard.Task autoNext = board.nextAutoDispatchable("minecraft:overworld");
    assertNotNull(autoNext);
    assertEquals(queued.id, autoNext.id, "auto-dispatch must skip unverified HANDOFF work");

    IllegalArgumentException unverifiedClaim =
        assertThrows(
            IllegalArgumentException.class,
            () -> board.claim(active.id, "API", "API", false, "", 1005L));
    assertTrue(unverifiedClaim.getMessage().contains("[WORK_PENDING_VERIFICATION]"));
    assertTrue(active.pendingVerification);
    assertEquals("req-42", active.pendingRequestId);

    IllegalArgumentException emptyOwnerClaim =
        assertThrows(
            IllegalArgumentException.class,
            () -> board.claim(active.id, "", "API", false, "", 1005L));
    assertTrue(emptyOwnerClaim.getMessage().contains("[WORK_PENDING_VERIFICATION]"));

    IllegalArgumentException verifyBlocked =
        assertThrows(
            IllegalArgumentException.class,
            () -> board.verifyClaim(active.id, "API", 0L));
    assertTrue(verifyBlocked.getMessage().contains("[WORK_PENDING_VERIFICATION]"));

    assertNotNull(board.firstPendingVerification("scope-1"));

    long gen = board.claim(active.id, "API", "API", true, "obs-5-of-8", 1006L);
    active.state = "ACTIVE";
    assertFalse(active.pendingVerification);
    assertEquals("", active.pendingRequestId);
    assertEquals("obs-5-of-8", active.verifiedRef);
    board.verifyClaim(active.id, "API", gen);
    assertNull(board.firstPendingVerification("scope-1"));
  }

  @Test
  void journalHandoffTracksPartialProgressAndBothDirections() {
    CommunityBoard board = new CommunityBoard();
    var ledger = new CompanionJournal.Ledger();
    var records = new LinkedHashMap<String, LogisticsRecord>();

    CommunityBoard.Task task =
        board.addWithEvent(
            "Alice", "Alice", "deliver 8 oak_planks", "minecraft:overworld", "Chest", "scope-1", "evt-8", 1000L);
    var rec = new LogisticsRecord();
    rec.id = "ord-8";
    rec.dimension = "minecraft:overworld";
    rec.target = 8;
    rec.state = "RUNNING";
    rec.plan.addProperty("item", "minecraft:oak_planks");
    rec.transfer("rcpt-5", true, 5, "minecraft:oak_planks");
    records.put(rec.id, rec);
    task.orders.add(rec.id);

    CompanionJournal.claimWork(board, ledger, records, "scope-1", task.id, "API", "API", true, "init", 1001L);
    task.state = "ACTIVE";
    CompanionJournal.syncTask(ledger, task, records, "scope-1");
    assertEquals(5, CompanionJournal.computeProgress(task.orders, records).verifiedDelivered);
    assertEquals(3, CompanionJournal.computeProgress(task.orders, records).remaining);

    // API -> HARNESS with in-flight action
    CompanionJournal.handoffDriver(
        board, ledger, records, "scope-1", "API", "HARNESS", "switch_to_harness", true, "api-req-1", 1002L);
    assertEquals("HANDOFF", task.state);
    assertTrue(task.pendingVerification);
    assertEquals("api-req-1", task.pendingRequestId);

    assertThrows(
        IllegalArgumentException.class,
        () -> CompanionJournal.claimWork(
            board, ledger, records, "scope-1", task.id, "HARNESS:1", "HARNESS", false, "", 1003L));

    // Verified claim after observation; duplicate receipt does not inflate total above 5
    CompanionJournal.claimWork(
        board, ledger, records, "scope-1", task.id, "HARNESS:1", "HARNESS", true, "obs-5", 1004L);
    task.state = "ACTIVE";
    assertThrows(
        IllegalArgumentException.class,
        () -> rec.transfer("rcpt-5", true, 5, "minecraft:oak_planks"));
    assertEquals(5, CompanionJournal.computeProgress(task.orders, records).verifiedDelivered);

    // HARNESS -> API with pending request id
    CompanionJournal.handoffDriver(
        board, ledger, records, "scope-1", "HARNESS", "API", "switch_to_api", true, "mcp-req-9", 1005L);
    assertEquals("HANDOFF", task.state);
    assertTrue(task.pendingVerification);
    assertEquals("mcp-req-9", task.pendingRequestId);
    assertNull(board.nextAutoDispatchable("minecraft:overworld"));

    // After observation, API claims with evidence and delivers remaining 3 -> exact total 8
    CompanionJournal.claimWork(
        board, ledger, records, "scope-1", task.id, "API", "API", true, "obs-mcp-req-9", 1006L);
    task.state = "ACTIVE";
    rec.transfer("rcpt-3", true, 3, "minecraft:oak_planks");
    assertEquals(8, CompanionJournal.computeProgress(task.orders, records).verifiedDelivered);
    assertEquals(0, CompanionJournal.computeProgress(task.orders, records).remaining);
  }

  @Test
  void stopAndReconnectCoverHandoffPausedAndSuspendedStates() {
    CommunityBoard board = new CommunityBoard();
    CommunityBoard.Task handoff =
        board.addWithEvent("A", "A", "t1", "minecraft:overworld", "", "scope-1", "e1", 1000L);
    handoff.state = "HANDOFF";
    handoff.pendingVerification = true;
    handoff.pendingRequestId = "req-h";
    CommunityBoard.Task paused =
        board.addWithEvent("B", "B", "t2", "minecraft:overworld", "", "scope-1", "e2", 1001L);
    paused.state = "PAUSED";
    CommunityBoard.Task suspended =
        board.addWithEvent("C", "C", "t3", "minecraft:overworld", "", "scope-1", "e3", 1002L);
    suspended.state = "SUSPENDED";

    board.stop();
    assertEquals("STOPPED", handoff.state);
    assertEquals("STOPPED", paused.state);
    assertEquals("STOPPED", suspended.state);
    assertTrue(handoff.pendingVerification);
    assertEquals("req-h", handoff.pendingRequestId);
    assertNull(board.nextResumable("minecraft:overworld"));

    CommunityBoard board2 = new CommunityBoard();
    CommunityBoard.Task handoff2 =
        board2.addWithEvent("A", "A", "t1", "minecraft:overworld", "", "scope-1", "e4", 1003L);
    handoff2.state = "HANDOFF";
    handoff2.pendingVerification = true;
    board2.reconnect();
    assertEquals("SUSPENDED", handoff2.state);
    assertTrue(handoff2.pendingVerification);
    assertNull(board2.nextResumable("minecraft:overworld"));
    assertEquals("", HarnessController.activeRequestId());
  }

  @Test
  void chatSignatureLedgerBindsTrustPerMessageAndRejectsMixedBursts() {
    var ledger = new CommunityTasks.ChatSignatureLedger();
    String key = "scope-1|uuid-alice";
    long t = 1_000_000L;

    ledger.record(key, "@bot hi", true, t);
    ledger.record(key, "@bot deliver 8 planks", false, t + 10);
    assertTrue(ledger.signedFor(key, "@bot hi", t + 20));
    assertFalse(
        ledger.signedFor(key, "@bot deliver 8 planks", t + 20),
        "prior signed message must not leak trust to a later unsigned mention");

    // Re-sending identical text unsigned revokes signed status; later signed restores it
    ledger.record(key, "@bot hi", false, t + 30);
    assertFalse(ledger.signedFor(key, "@bot hi", t + 40));
    ledger.record(key, "@bot hi", true, t + 50);
    assertTrue(ledger.signedFor(key, "@bot hi", t + 60));

    // Burst aggregation: both signed -> true; one unsigned -> false
    ledger.record(key, "@bot fetch 8 iron", true, t + 70);
    ledger.record(key, "into east chest", true, t + 80);
    assertTrue(ledger.signedFor(key, "@bot fetch 8 iron；into east chest", t + 90));

    ledger.record(key, "and smelt it", false, t + 100);
    assertFalse(ledger.signedFor(key, "@bot fetch 8 iron；and smelt it", t + 110));

    // Short unsigned word must not falsely match a longer unrelated signed message
    ledger.record(key, "do", false, t + 120);
    ledger.record(key, "@bot do craft", true, t + 130);
    assertTrue(ledger.signedFor(key, "@bot do craft", t + 140));
    assertFalse(ledger.signedFor(key, "@bot unknown message", t + 140));

    ledger.clear();
    assertFalse(ledger.signedFor(key, "@bot do craft", t + 150));
  }

  @Test
  void focusPolicyAndVirtualInputLeaseContractsEnforceContinuousFocusCheck() throws Exception {
    assertFalse(PermissionPolicy.inputFocusPermitted(false, false));
    assertTrue(PermissionPolicy.inputFocusPermitted(false, true));
    assertTrue(PermissionPolicy.inputFocusPermitted(true, false));
    assertTrue(PermissionPolicy.inputFocusPermitted(true, true));

    // Verify Companion / PlayerControls / VirtualInput entrypoints without running MC-dependent <clinit>
    ClassLoader cl = CodexReviewABRegressionTest.class.getClassLoader();
    Class<?> companionCls = Class.forName("dev.mibao.companion.Companion", false, cl);
    var focusMethod = companionCls.getDeclaredMethod("inputFocusPermitted");
    assertTrue(Modifier.isPublic(focusMethod.getModifiers()));
    assertTrue(Modifier.isStatic(focusMethod.getModifiers()));
    assertEquals(boolean.class, focusMethod.getReturnType());

    var releaseHandler =
        companionCls.getDeclaredMethod("manualMenuRelease", ScreenEvent.MouseButtonReleased.Pre.class);
    assertTrue(Modifier.isPublic(releaseHandler.getModifiers()));

    VirtualKeyState keyState = new VirtualKeyState();
    long now = 10_000_000L;
    keyState.begin(1L, 7L, now, List.of(GLFW.GLFW_KEY_W));
    assertEquals(1, keyState.query(1L, 7L, now + 100L, GLFW.GLFW_KEY_W));
    keyState.clear();
    assertTrue(keyState.empty());
    assertEquals(-1, keyState.query(1L, 7L, now + 200L, GLFW.GLFW_KEY_W));

    PointerState pointer = new PointerState();
    Object screen = new Object();
    pointer.begin(screen, 3L, 200, 100, 50.0, 60.0, now);
    pointer.button(0, true);
    assertTrue(pointer.down(0));
    assertFalse(pointer.down(1));
    pointer.clear();
    assertFalse(pointer.active(screen, 3L, 200, 100, now + 10L));
  }

  @Test
  void storageInteractionDispatchedReceiptsCarryNextToolCorrelationAndUnverifiedPos() {
    JsonObject open1 = StorageInteraction.dispatchedOpenResult(10, 64, -20);
    JsonObject open2 = StorageInteraction.dispatchedOpenResult(10, 64, -20);
    assertEquals("dispatched", open1.get("status").getAsString());
    assertEquals("AWAIT_CHEST_RECEIPT", open1.get("reason").getAsString());
    assertEquals("chest_receipt", open1.get("next_tool").getAsString());
    assertFalse(open1.get("block_position_verified").getAsBoolean());
    String corr1 = open1.get("correlation_id").getAsString();
    String corr2 = open2.get("correlation_id").getAsString();
    assertFalse(corr1.isBlank());
    assertFalse(corr1.equals(corr2), "open correlation_id must be unique across calls");

    JsonObject close1 = StorageInteraction.dispatchedCloseResult();
    assertEquals("dispatched", close1.get("status").getAsString());
    assertEquals("CLOSE_REQUESTED", close1.get("reason").getAsString());
    assertEquals("observe", close1.get("next_tool").getAsString());
    assertTrue(close1.get("await_world_state").getAsBoolean());
    String corr3 = close1.get("correlation_id").getAsString();
    assertFalse(corr3.isBlank());
    assertFalse(corr2.equals(corr3), "close correlation_id must be distinct and monotonic");
  }

  @Test
  void mouseInputArbitrationHandlesDualHoldersIdenticalCoordsOppositeButtonsAndScreenOrEditBoxSwitch() {
    long now = 50_000_000L;
    Object screenA = new Object();
    Object screenB = new Object();
    PointerState inputTrack = new PointerState();
    PointerState agentTrack = new PointerState();

    // Dual holders active: InputControl track takes strict precedence over AgentPointer track
    inputTrack.begin(screenA, 1L, 400, 300, 120.0, 80.0, now);
    agentTrack.begin(screenA, 2L, 400, 300, 220.0, 180.0, now);
    assertEquals(120.0, resolveAxis(inputTrack, agentTrack, screenA, 1L, 2L, now, true, 10.0));
    assertEquals(80.0, resolveAxis(inputTrack, agentTrack, screenA, 1L, 2L, now, false, 20.0));

    // Identical coordinates across both holders and matching real mouse coordinate
    agentTrack.move(120.0, 80.0, now + 10L);
    assertEquals(120.0, resolveAxis(inputTrack, agentTrack, screenA, 1L, 2L, now + 10L, true, 120.0));
    assertEquals(80.0, resolveAxis(inputTrack, agentTrack, screenA, 1L, 2L, now + 10L, false, 80.0));

    // Opposite button states across left(0), right(1), middle(2):
    // InputControl=0 (released) vs AgentPointer=1 (pressed) must resolve false (no bleed-through)
    inputTrack.button(0, false);
    agentTrack.button(0, true);
    assertFalse(resolveButton(inputTrack, agentTrack, screenA, 1L, 2L, now + 10L, 0, true));
    // InputControl=1 (pressed) vs AgentPointer=0 (released) must resolve true
    inputTrack.button(1, true);
    agentTrack.button(1, false);
    assertTrue(resolveButton(inputTrack, agentTrack, screenA, 1L, 2L, now + 10L, 1, false));
    // Middle button: InputControl=0 vs AgentPointer=1 -> false
    inputTrack.button(2, false);
    agentTrack.button(2, true);
    assertFalse(resolveButton(inputTrack, agentTrack, screenA, 1L, 2L, now + 10L, 2, true));

    // When InputControl clears, AgentPointer fallback takes over cleanly
    inputTrack.clear();
    assertTrue(resolveButton(inputTrack, agentTrack, screenA, 1L, 2L, now + 20L, 0, false));
    assertFalse(resolveButton(inputTrack, agentTrack, screenA, 1L, 2L, now + 20L, 1, true));
    assertTrue(resolveButton(inputTrack, agentTrack, screenA, 1L, 2L, now + 20L, 2, false));

    // Screen switch releases both tracks + HoverProbe immediately -> raw physical state passes through
    assertFalse(agentTrack.active(screenB, 2L, 400, 300, now + 20L));
    assertEquals(33.0, resolveAxis(inputTrack, agentTrack, screenB, 1L, 2L, now + 20L, true, 33.0));
    assertTrue(resolveButton(inputTrack, agentTrack, screenB, 1L, 2L, now + 20L, 0, true));
    assertFalse(resolveButton(inputTrack, agentTrack, screenB, 1L, 2L, now + 20L, 0, false));

    PointerState.HoverProbe probe = new PointerState.HoverProbe();
    probe.begin(screenA, 2L, 400, 300, 90.0, 70.0, 5.0, 5.0, now);
    assertTrue(probe.active(screenA, 2L, 400, 300, now + 10L));
    assertFalse(probe.active(screenB, 2L, 400, 300, now + 10L));

    // Edit-box / idle state: LocalDialogue.editing disables AgentPointer override and passes real values
    boolean prevEditing = LocalDialogue.editing;
    try {
      LocalDialogue.editing = true;
      assertFalse(AgentPointer.active());
      assertFalse(AgentPointer.hasPointerOverride());
      assertFalse(InputControl.hasPointerOverride());
      for (int btn = 0; btn <= 2; btn++) {
        assertEquals(-1, InputControl.pointerButtonState(btn));
        assertEquals(-1, AgentPointer.pointerButtonState(btn));
      }
      assertEquals(144.5, AgentPointer.mouseX(144.5));
      assertEquals(88.25, AgentPointer.mouseY(88.25));
      assertEquals(144.5, InputControl.mouseX(144.5));
      assertEquals(88.25, InputControl.mouseY(88.25));
    } finally {
      LocalDialogue.editing = prevEditing;
    }
  }

  @Test
  void modifierKeyIsolationOrdinaryMappingAndSneakOverlayBaseline() {
    assertTrue(PlayerControls.isModifierKeyCode(GLFW.GLFW_KEY_LEFT_SHIFT));
    assertTrue(PlayerControls.isModifierKeyCode(GLFW.GLFW_KEY_RIGHT_SHIFT));
    assertTrue(PlayerControls.isModifierKeyCode(GLFW.GLFW_KEY_LEFT_CONTROL));
    assertTrue(PlayerControls.isModifierKeyCode(GLFW.GLFW_KEY_RIGHT_CONTROL));
    assertTrue(PlayerControls.isModifierKeyCode(GLFW.GLFW_KEY_LEFT_ALT));
    assertTrue(PlayerControls.isModifierKeyCode(GLFW.GLFW_KEY_RIGHT_ALT));
    assertTrue(PlayerControls.isModifierKeyCode(GLFW.GLFW_KEY_LEFT_SUPER));
    assertTrue(PlayerControls.isModifierKeyCode(GLFW.GLFW_KEY_RIGHT_SUPER));
    assertFalse(PlayerControls.isModifierKeyCode(GLFW.GLFW_KEY_W));
    assertFalse(PlayerControls.isModifierKeyCode(GLFW.GLFW_KEY_SPACE));
    assertFalse(PlayerControls.isModifierKeyCode(GLFW.GLFW_KEY_UNKNOWN));

    var cat = net.minecraft.client.KeyMapping.Category.MISC;
    var ordinaryMove = new KeyMapping("key.test.move", GLFW.GLFW_KEY_W, cat);
    var modifierBound = new KeyMapping("key.test.mod", GLFW.GLFW_KEY_LEFT_SHIFT, cat);
    var toggleSneak =
        new ToggleKeyMapping("key.test.toggle_sneak", GLFW.GLFW_KEY_LEFT_SHIFT, cat, () -> true, true);

    assertTrue(PlayerControls.ordinaryMapping(ordinaryMove));
    assertFalse(PlayerControls.ordinaryMapping(modifierBound));
    assertFalse(PlayerControls.ordinaryMapping(toggleSneak));
    assertFalse(PlayerControls.ordinaryMapping(null));

    // Vanilla sneak baseline (physical hold or toggle) must never be cleared when AI sneak is false.
    assertTrue(PlayerControls.mergedSneak(true, false));
    assertTrue(PlayerControls.mergedSneak(true, true));
    assertTrue(PlayerControls.mergedSneak(false, true));
    assertFalse(PlayerControls.mergedSneak(false, false));
  }

  @Test
  void virtualInputFrameStackEnforcesLifoContextAndExceptionRestore() {
    var stack = new VirtualInput.FrameStack();
    Object screenA = new Object();
    Object screenB = new Object();
    Object player = new Object();
    Object level = new Object();
    var ctxA = new VirtualInput.FrameContext(10L, screenA, player, level, 3L, 1L);
    var ctxWrongScreen = new VirtualInput.FrameContext(10L, screenB, player, level, 3L, 1L);
    var ctxWrongEpoch = new VirtualInput.FrameContext(10L, screenA, player, level, 4L, 1L);
    var ctxWrongGen = new VirtualInput.FrameContext(10L, screenA, player, level, 3L, 2L);

    assertEquals(-1, stack.query(ctxA, GLFW.GLFW_KEY_LEFT_SHIFT));

    try (var outer = stack.push(ctxA, List.of(GLFW.GLFW_KEY_LEFT_CONTROL, GLFW.GLFW_KEY_LEFT_SUPER, GLFW.GLFW_KEY_W))) {
      assertEquals(1, stack.query(ctxA, GLFW.GLFW_KEY_LEFT_CONTROL));
      assertEquals(0, stack.query(ctxA, GLFW.GLFW_KEY_LEFT_SHIFT));
      assertEquals(-1, stack.query(ctxA, GLFW.GLFW_KEY_LEFT_SUPER), "Super keys never fabricated");
      assertEquals(-1, stack.query(ctxA, GLFW.GLFW_KEY_W), "non-modifiers never handled by modifier frame");
      assertEquals(-1, stack.query(ctxWrongScreen, GLFW.GLFW_KEY_LEFT_CONTROL));
      assertEquals(-1, stack.query(ctxWrongEpoch, GLFW.GLFW_KEY_LEFT_CONTROL));
      assertEquals(-1, stack.query(ctxWrongGen, GLFW.GLFW_KEY_LEFT_CONTROL));

      assertThrows(
          IllegalStateException.class,
          () -> {
            try (var inner = stack.push(ctxA, List.of(GLFW.GLFW_KEY_LEFT_SHIFT))) {
              assertEquals(1, stack.query(ctxA, GLFW.GLFW_KEY_LEFT_SHIFT));
              assertEquals(0, stack.query(ctxA, GLFW.GLFW_KEY_LEFT_CONTROL));
              throw new IllegalStateException("simulated callback failure");
            }
          });
      // Outer scope is cleanly restored even after inner scope exited via exception
      assertEquals(1, stack.query(ctxA, GLFW.GLFW_KEY_LEFT_CONTROL));
      assertEquals(0, stack.query(ctxA, GLFW.GLFW_KEY_LEFT_SHIFT));
    }
    assertEquals(-1, stack.query(ctxA, GLFW.GLFW_KEY_LEFT_CONTROL));
  }

  @Test
  void virtualKeyStateBeatIfActiveNeverRevivesExpiredOrClearedLease() {
    var keyState = new VirtualKeyState();
    long now = 1_000_000_000L;
    keyState.begin(1L, 5L, now, List.of(GLFW.GLFW_KEY_W));
    assertTrue(keyState.beatIfActive(1L, 5L, now + 100_000_000L));
    assertEquals(1, keyState.query(1L, 5L, now + 550_000_000L, GLFW.GLFW_KEY_W));

    // Wrong window or epoch or expired lease cannot be revived by beatIfActive
    assertFalse(keyState.beatIfActive(2L, 5L, now + 200_000_000L));
    assertFalse(keyState.beatIfActive(1L, 6L, now + 200_000_000L));
    assertFalse(keyState.beatIfActive(1L, 5L, now + 700_000_000L));

    keyState.clear();
    assertFalse(keyState.beatIfActive(1L, 5L, now + 200_000_000L));
  }

  @Test
  void pressLedgerTracksUnknownKeyScanFallbackAndReleaseDisposition() {
    var ledger = new WatchMode.PressLedger();
    long w = 77L;
    Object screenA = new Object();

    // Forwarded world press followed by release after entering overlay/watch stays forwarded once
    ledger.record(w, GLFW.GLFW_KEY_LEFT_SHIFT, 42, true, null);
    var rep = ledger.query(w, GLFW.GLFW_KEY_LEFT_SHIFT, 42, false);
    assertNotNull(rep);
    assertTrue(rep.forwarded());
    assertNull(rep.screen());
    var rel = ledger.query(w, GLFW.GLFW_KEY_LEFT_SHIFT, 42, true);
    assertNotNull(rel);
    assertTrue(rel.forwarded());
    assertNull(ledger.query(w, GLFW.GLFW_KEY_LEFT_SHIFT, 42, true), "release consumes entry once");

    // Consumed press stays consumed even if mode exited before release
    ledger.record(w, GLFW.GLFW_KEY_W, 17, false, screenA);
    var consumedRel = ledger.query(w, GLFW.GLFW_KEY_W, 17, true);
    assertNotNull(consumedRel);
    assertFalse(consumedRel.forwarded());
    assertEquals(screenA, consumedRel.screen());

    // Distinct scancodes with GLFW_KEY_UNKNOWN (-1) stay isolated
    ledger.record(w, GLFW.GLFW_KEY_UNKNOWN, 56, true, null);
    ledger.record(w, GLFW.GLFW_KEY_UNKNOWN, 57, false, null);
    var scan56 = ledger.query(w, GLFW.GLFW_KEY_UNKNOWN, 56, true);
    var scan57 = ledger.query(w, GLFW.GLFW_KEY_UNKNOWN, 57, true);
    assertNotNull(scan56);
    assertTrue(scan56.forwarded());
    assertNotNull(scan57);
    assertFalse(scan57.forwarded());

    // IME layout mismatch: pressed as KEY_A(65, scan=30), released as UNKNOWN(-1, scan=30)
    ledger.record(w, GLFW.GLFW_KEY_A, 30, true, screenA);
    var fallbackRel = ledger.query(w, GLFW.GLFW_KEY_UNKNOWN, 30, true);
    assertNotNull(fallbackRel);
    assertTrue(fallbackRel.forwarded());
    assertEquals(screenA, fallbackRel.screen());
  }

  @Test
  void cooperationPanelMarkersAndPinnedPhase2SignaturesArePresent() throws Exception {
    assertFalse(Cooperation.physicalKeyCode(GLFW.GLFW_KEY_UNKNOWN));
    assertFalse(Cooperation.physicalKeyCode(0));
    assertFalse(Cooperation.physicalKeyCode(31));
    assertTrue(Cooperation.physicalKeyCode(GLFW.GLFW_KEY_SPACE));
    assertTrue(Cooperation.physicalKeyCode(GLFW.GLFW_KEY_A));
    assertTrue(Cooperation.physicalKeyCode(GLFW.GLFW_KEY_F9));

    ClassLoader cl = CodexReviewABRegressionTest.class.getClassLoader();
    for (String clsName :
        List.of(
            "dev.mibao.companion.WorkbenchScreen",
            "dev.mibao.companion.TaskTimelineScreen",
            "dev.mibao.companion.FollowTargetScreen",
            "dev.mibao.companion.ExplorationMapScreen",
            "dev.mibao.companion.HudLayoutEditor",
            "dev.mibao.companion.NoticeScreen",
            "dev.mibao.companion.RecipeBrowserScreen",
            "dev.mibao.companion.CompanionHistoryScreen",
            "dev.mibao.companion.neo.ui.NeoWorkbenchScreen",
            "dev.mibao.companion.neo.ui.NeoNoticeScreen",
            "dev.mibao.companion.neo.FoundationScreen")) {
      Class<?> screenCls = Class.forName(clsName, false, cl);
      assertTrue(
          Panel.ManagedScreen.class.isAssignableFrom(screenCls),
          clsName + " must implement Panel.ManagedScreen");
    }

    Class<?> companionCls = Class.forName("dev.mibao.companion.Companion", false, cl);
    assertEquals(boolean.class, companionCls.getDeclaredMethod("physicalWindowFocused").getReturnType());
    assertEquals(boolean.class, companionCls.getDeclaredMethod("inputFocusPermitted").getReturnType());

    assertEquals(
        VirtualInput.Scope.class,
        VirtualInput.class.getDeclaredMethod("modifierScope", Screen.class, java.util.Collection.class)
            .getReturnType());
    assertEquals(
        long.class,
        VirtualInput.class
            .getDeclaredMethod("acquireOwnerLease", String.class, java.util.Collection.class)
            .getReturnType());
    assertEquals(boolean.class, VirtualInput.class.getDeclaredMethod("beatOwner", long.class).getReturnType());
    assertEquals(void.class, VirtualInput.class.getDeclaredMethod("releaseOwner", long.class).getReturnType());

    assertEquals(long.class, PlayerControls.class.getDeclaredMethod("requestSneak", String.class).getReturnType());
    assertEquals(boolean.class, PlayerControls.class.getDeclaredMethod("sneakTickApplied", long.class).getReturnType());
    assertEquals(void.class, PlayerControls.class.getDeclaredMethod("releaseSneak", long.class).getReturnType());
    assertEquals(
        boolean.class,
        PlayerControls.class.getDeclaredMethod("pressMod", String.class, String.class).getReturnType());
  }

  private static double resolveAxis(
      PointerState input,
      PointerState agent,
      Object screen,
      long inputEpoch,
      long agentEpoch,
      long now,
      boolean xAxis,
      double original) {
    if (input.active(screen, inputEpoch, 400, 300, now)) {
      return xAxis ? input.x() : input.y();
    }
    if (agent.active(screen, agentEpoch, 400, 300, now)) {
      return xAxis ? agent.x() : agent.y();
    }
    return original;
  }

  private static boolean resolveButton(
      PointerState input,
      PointerState agent,
      Object screen,
      long inputEpoch,
      long agentEpoch,
      long now,
      int button,
      boolean original) {
    int inputState = input.active(screen, inputEpoch, 400, 300, now) ? (input.down(button) ? 1 : 0) : -1;
    if (inputState >= 0) return inputState == 1;
    int agentState = agent.active(screen, agentEpoch, 400, 300, now) ? (agent.down(button) ? 1 : 0) : -1;
    if (agentState >= 0) return agentState == 1;
    return original;
  }

  private static PreDispatchGate.Env gateEnv(boolean allowContainers) {
    Store.Config cfg = new Store.Config();
    cfg.permission = "LIMITED";
    cfg.fullGameControl = false;
    cfg.allowContainers = allowContainers;
    cfg.allowGui = true;
    cfg.allowDrop = true;
    cfg.allowEntityUse = true;
    cfg.allowInput = true;
    cfg.allowMine = true;
    cfg.allowPlace = true;
    cfg.allowHunt = true;
    return new PreDispatchGate.Env() {
      @Override
      public boolean enabled() {
        return true;
      }

      @Override
      public boolean recovering() {
        return false;
      }

      @Override
      public Store.Config config() {
        return cfg;
      }

      @Override
      public CommandProfile commands() {
        return new CommandProfile();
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
        return false;
      }
    };
  }
}
