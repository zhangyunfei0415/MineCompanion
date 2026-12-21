package dev.mibao.companion.neo;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.mibao.companion.neo.driver.NeoDriverCoordinator;
import dev.mibao.companion.neo.driver.NeoDriverCoordinator.Driver;
import dev.mibao.companion.neo.harness.NeoHarness;
import dev.mibao.companion.neo.logistics.NeoLogisticsEngine;
import dev.mibao.companion.neo.receipt.ChestEvidence;
import dev.mibao.companion.neo.receipt.ContainerTransfer.Direction;
import dev.mibao.companion.neo.receipt.ContainerTransfer.Ticket;
import dev.mibao.companion.neo.receipt.StorageInteraction;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NeoWave1IntegrationTest {
  @TempDir Path configDir;

  private static final class SimulatedMenu implements NeoLogisticsEngine.Menu {
    int view = 1;
    int revision = 1;
    int source = 20;
    int destination = 0;
    int bag = 0;
    int staged = 0;
    boolean atSource = true;

    @Override
    public boolean armed() {
      return true;
    }

    @Override
    public long epoch() {
      return 1L;
    }

    void open(boolean sourceChest) {
      view++;
      atSource = sourceChest;
    }

    @Override
    public JsonObject snapshot() {
      var out = new JsonObject();
      out.addProperty("source", "server_menu_packet");
      out.addProperty("status", "observed");
      out.addProperty("view", view);
      out.addProperty("menu_id", view);
      out.addProperty("slot_count", 27);
      out.addProperty("server_state", revision);
      out.addProperty("sync_revision", revision);
      int count = atSource ? source : destination;
      var items = new JsonArray();
      if (count > 0) {
        var slot = new JsonObject();
        slot.addProperty("slot", 0);
        slot.addProperty("fingerprint", "stone-key");
        slot.addProperty("count", count);
        items.add(slot);
      }
      out.add("items", items);
      return out;
    }

    @Override
    public Ticket dispatch(Direction direction, int slot, int count, String item) {
      assertEquals("minecraft:stone", item);
      assertEquals(atSource ? Direction.TAKE : Direction.DEPOSIT, direction);
      assertTrue(atSource ? source >= count : bag >= count);
      staged = atSource ? -count : count;
      return new Ticket(
          UUID.randomUUID().toString(),
          direction,
          item,
          "stone-key",
          count,
          epoch(),
          snapshot(),
          Map.of(0, staged));
    }

    void receive() {
      if (atSource) {
        source += staged;
      } else {
        destination += staged;
      }
      bag -= staged;
      staged = 0;
      revision++;
    }
  }

  private static JsonObject rpcCall(
      HttpClient http, String url, String token, String toolName, JsonObject args)
      throws Exception {
    var params = new JsonObject();
    params.addProperty("name", toolName);
    params.add("arguments", args == null ? new JsonObject() : args);
    var req = new JsonObject();
    req.addProperty("jsonrpc", "2.0");
    req.addProperty("id", 1);
    req.addProperty("method", "tools/call");
    req.add("params", params);
    var httpReq =
        HttpRequest.newBuilder(URI.create(url))
            .header("Authorization", "Bearer " + token)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(req.toString()))
            .build();
    var resp = http.send(httpReq, HttpResponse.BodyHandlers.ofString());
    assertEquals(200, resp.statusCode(), resp.body());
    return JsonParser.parseString(resp.body()).getAsJsonObject().getAsJsonObject("result");
  }

  private static JsonObject parseToolResult(JsonObject result) {
    String text =
        result
            .getAsJsonArray("content")
            .get(0)
            .getAsJsonObject()
            .get("text")
            .getAsString();
    return JsonParser.parseString(text).getAsJsonObject();
  }

  private static JsonObject runAction(
      HttpClient http,
      String url,
      String token,
      String lease,
      String scope,
      long epoch,
      String tool,
      JsonObject toolArgs)
      throws Exception {
    var args = new JsonObject();
    args.addProperty("lease", lease);
    args.addProperty("scope", scope);
    args.addProperty("epoch", epoch);
    args.addProperty("request_id", UUID.randomUUID().toString());
    args.addProperty("tool", tool);
    args.add("args", toolArgs);
    return rpcCall(http, url, token, "action", args);
  }

  private static JsonObject runActionResult(
      HttpClient http,
      String url,
      String token,
      String lease,
      String scope,
      long epoch,
      String tool,
      JsonObject toolArgs)
      throws Exception {
    JsonObject resp = runAction(http, url, token, lease, scope, epoch, tool, toolArgs);
    assertFalse(
        resp.has("isError") && resp.get("isError").getAsBoolean(),
        () -> "Action " + tool + " failed: " + resp);
    JsonObject envelope = parseToolResult(resp);
    assertEquals("returned", envelope.get("state").getAsString(), () -> envelope.toString());
    return envelope.getAsJsonObject("result");
  }

  @Test
  void wave1EndToEndToolsHandoffAndRevocation() throws Exception {
    var stopped = new AtomicBoolean(false);
    var menu = new SimulatedMenu();
    try (NeoHarness harness =
        new NeoHarness(
            configDir, Foundation.BUILD, Runnable::run, () -> stopped.set(true))) {
      harness.registerReadOnly("chest_receipt", "Read vanilla chest", args -> ChestEvidence.snapshot());
      harness.registerInteraction("open_nearby_storage", "Open storage", StorageInteraction::open);
      harness.registerInteraction("close_storage", "Close storage", StorageInteraction::close);

      FoundationRuntime runtime =
          FoundationRuntime.createForTesting(
              configDir,
              harness,
              Runnable::run,
              () -> {},
              () -> stopped.set(true),
              (url, payload, auth) -> CompletableFuture.completedFuture(200),
              menu);

      // Verify defaults and unverified M3 capability entries.
      assertEquals("小勤", runtime.settings().snapshot().name());
      assertEquals("霓虹", runtime.settings().snapshot().theme());
      assertEquals("HARNESS", runtime.settings().snapshot().driver());
      assertEquals("MAIN_FIRST", runtime.settings().snapshot().mentionJudgeMode());
      assertEquals(90, runtime.settings().snapshot().mentionFollowupSeconds());
      assertEquals(7, runtime.capabilities().all().size());
      assertTrue(runtime.capabilities().all().stream().allMatch(c -> !c.available() && !c.verified()));

      String serverScope = "server/atm10.local";
      String dimension = "minecraft:overworld";
      String fullScope = serverScope + "|" + dimension;
      harness.tick(serverScope, dimension);
      runtime.bindWorld(fullScope);
      harness.enable();

      UUID playerId = UUID.randomUUID();
      assertTrue(runtime.settings().authorizePlayer(playerId));
      assertTrue(harness.authorizedPlayers().contains(playerId));

      var discovery =
          JsonParser.parseString(Files.readString(configDir.resolve("harness-connection.json")))
              .getAsJsonObject();
      String url = discovery.get("url").getAsString();
      String token = discovery.get("token").getAsString();
      assertEquals(Foundation.BUILD, discovery.get("build").getAsString());

      HttpClient http = HttpClient.newHttpClient();
      JsonObject catalog = parseToolResult(rpcCall(http, url, token, "game_tools", null));
      Set<String> readOnlyNames = new HashSet<>();
      catalog
          .getAsJsonArray("tools")
          .forEach(e -> readOnlyNames.add(e.getAsJsonObject().get("name").getAsString()));
      assertTrue(readOnlyNames.containsAll(Set.of("chest_receipt", "storage_observe", "work_journal")));

      Set<String> actionNames = new HashSet<>();
      catalog
          .getAsJsonArray("interactions")
          .forEach(e -> actionNames.add(e.getAsJsonObject().get("name").getAsString()));
      assertTrue(
          actionNames.containsAll(
              Set.of(
                  "open_nearby_storage",
                  "close_storage",
                  "storage_take",
                  "storage_deposit",
                  "storage_verify",
                  "claim_work",
                  "complete_mention_task")));

      JsonObject connect = parseToolResult(rpcCall(http, url, token, "connect", null));
      String lease = connect.get("lease").getAsString();
      String scope = connect.get("scope").getAsString();
      long epoch = connect.get("epoch").getAsLong();

      // 20 -> order 8 -> deliver 5 HARNESS -> switch API -> observe 5/8 -> deliver 3 -> COMPLETED.
      var order =
          runtime
              .journal()
              .createOrder(
                  fullScope,
                  playerId.toString(),
                  "Alice",
                  "MEMBER",
                  "deliver 8 stone",
                  "minecraft:stone",
                  8,
                  "HARNESS");

      var claimArgs = new JsonObject();
      claimArgs.addProperty("work_id", order.workId());
      claimArgs.addProperty("claim_generation", 0);
      JsonObject claimed =
          runActionResult(http, url, token, lease, scope, epoch, "claim_work", claimArgs);
      assertEquals(1L, claimed.get("claim_generation").getAsLong());
      assertEquals("HARNESS", claimed.get("driver").getAsString());

      // Take 8 from source (20 -> 12).
      var takeArgs = new JsonObject();
      takeArgs.addProperty("source_slot", 0);
      takeArgs.addProperty("count", 8);
      takeArgs.addProperty("work_id", order.workId());
      takeArgs.addProperty("claim_generation", 1);
      JsonObject takePending =
          runActionResult(http, url, token, lease, scope, epoch, "storage_take", takeArgs);
      assertEquals("pending", takePending.get("status").getAsString());
      menu.receive();
      var takeVerifyArgs = new JsonObject();
      takeVerifyArgs.addProperty("transfer_id", takePending.get("transfer_id").getAsString());
      assertEquals(
          "verified",
          runActionResult(http, url, token, lease, scope, epoch, "storage_verify", takeVerifyArgs)
              .get("status")
              .getAsString());

      // Deposit 5 under HARNESS.
      menu.open(false);
      var dep5Args = new JsonObject();
      dep5Args.addProperty("source_slot", 27);
      dep5Args.addProperty("count", 5);
      dep5Args.addProperty("work_id", order.workId());
      dep5Args.addProperty("claim_generation", 1);
      JsonObject dep5Pending =
          runActionResult(http, url, token, lease, scope, epoch, "storage_deposit", dep5Args);
      assertEquals("pending", dep5Pending.get("status").getAsString());
      menu.receive();
      var dep5VerifyArgs = new JsonObject();
      dep5VerifyArgs.addProperty("transfer_id", dep5Pending.get("transfer_id").getAsString());
      assertEquals(
          "verified",
          runActionResult(http, url, token, lease, scope, epoch, "storage_verify", dep5VerifyArgs)
              .get("status")
              .getAsString());

      // Switch active driver to API.
      runtime.settings().update(s -> s.driver = "API");

      var staleComplete = new JsonObject();
      staleComplete.addProperty("work_id", order.workId());
      staleComplete.addProperty("claim_generation", 1);
      staleComplete.addProperty("outcome", "COMPLETED");
      JsonObject rejectedHarness =
          runAction(http, url, token, lease, scope, epoch, "complete_mention_task", staleComplete);
      assertTrue(rejectedHarness.get("isError").getAsBoolean());
      assertTrue(parseToolResult(rejectedHarness).get("reason_detail").getAsString().contains("DRIVER_INACTIVE"));

      var apiAccess =
          new NeoDriverCoordinator.Access(
              runtime.canonicalScope(), Driver.API, "api-driver", null);
      assertThrows(
          IllegalArgumentException.class,
          () -> runtime.driverCoordinator().claim(apiAccess, order.workId(), 0));
      var handed = runtime.driverCoordinator().claim(apiAccess, order.workId(), 1);
      assertEquals(2L, handed.claimGeneration());
      assertEquals("API", handed.driver());

      var midProgress = runtime.journal().progressOf(handed);
      assertEquals(5, midProgress.verifiedDelivered());
      assertEquals(8, midProgress.target());
      assertEquals(3, midProgress.remaining());

      // Deposit remaining 3 via API driver & complete.
      var dep3Args = new JsonObject();
      dep3Args.addProperty("source_slot", 27);
      dep3Args.addProperty("count", 3);
      dep3Args.addProperty("work_id", order.workId());
      dep3Args.addProperty("claim_generation", 2);
      JsonObject dep3Pending =
          runActionResult(http, url, token, lease, scope, epoch, "storage_deposit", dep3Args);
      menu.receive();
      var dep3VerifyArgs = new JsonObject();
      dep3VerifyArgs.addProperty("transfer_id", dep3Pending.get("transfer_id").getAsString());
      assertEquals(
          "verified",
          runActionResult(http, url, token, lease, scope, epoch, "storage_verify", dep3VerifyArgs)
              .get("status")
              .getAsString());

      var completed =
          runtime.driverCoordinator().complete(apiAccess, order.workId(), 2, "COMPLETED", "done");
      assertEquals("COMPLETED", completed.state());
      assertEquals(8, completed.deliveredCount());
      assertEquals(12, menu.source);
      assertEquals(8, menu.destination);
      assertEquals(0, menu.bag);

      // Revoke player -> synced to Harness + denied on new work & chat even with guest chat enabled.
      runtime.settings().update(s -> s.allowGuestChat = true);
      assertTrue(runtime.settings().revokePlayer(playerId));
      assertFalse(harness.authorizedPlayers().contains(playerId));
      assertFalse(
          runtime.submitVerifiedChat(
              playerId,
              "Alice",
              "@小勤 帮我拿8个石头",
              "LocalPlayer",
              java.util.List.of("Alice"),
              1000L));
      var denied =
          assertThrows(
              SecurityException.class,
              () ->
                  runtime
                      .journal()
                      .createOrder(
                          fullScope,
                          playerId.toString(),
                          "Alice",
                          "MEMBER",
                          "another",
                          "minecraft:stone",
                          4,
                          "API"));
      assertEquals("[PERMISSION_DENIED]", denied.getMessage());
    }
  }
}
