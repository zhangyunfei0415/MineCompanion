package dev.mibao.companion.neo.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NeoHarnessTest {
  @TempDir Path config;

  @Test
  void authenticatesScopesAndStopsRegisteredObservations() throws Exception {
    var stopped = new AtomicBoolean();
    try (var clientThread = Executors.newSingleThreadExecutor();
         var http = HttpClient.newHttpClient();
         var harness = new NeoHarness(config, "test", clientThread, () -> stopped.set(true))) {
      harness.registerReadOnly("inspect_test", "Test observation", ignored -> json("{\"count\":3}"));
      harness.tick("remote:test:25565", "minecraft:overworld");
      harness.enable();
      JsonObject discovery = json(Files.readString(config.resolve("harness-connection.json")));
      assertEquals(401, rpc(http, discovery, "status", new JsonObject(), "wrong").statusCode());

      JsonObject status = call(http, discovery, "status", new JsonObject());
      assertTrue(status.get("enabled").getAsBoolean());
      JsonObject claim = call(http, discovery, "connect", new JsonObject());
      var action = new JsonObject();
      action.add("epoch", claim.get("epoch"));
      action.add("scope", claim.get("scope"));
      action.add("lease", claim.get("lease"));
      action.addProperty("tool", "inspect_test");
      action.addProperty("request_id", "inspect-1");
      JsonObject receipt = call(http, discovery, "action", action);
      assertEquals(3, receipt.getAsJsonObject("result").get("count").getAsInt());
      assertEquals(receipt, call(http, discovery, "action", action));
      action.addProperty("tool", "place_block");
      action.addProperty("request_id", "unsupported-1");
      assertTrue(toolResult(http, discovery, "action", action).get("isError").getAsBoolean());

      call(http, discovery, "stop", new JsonObject());
      assertTrue(stopped.get());
      assertFalse(call(http, discovery, "status", new JsonObject()).get("enabled").getAsBoolean());
      assertTrue(toolResult(http, discovery, "connect", new JsonObject()).get("isError").getAsBoolean());
    }
    assertFalse(Files.exists(config.resolve("harness-connection.json")));
  }

  @Test
  void storageInteractionRequiresScopedActionAndDispatchesOnce() throws Exception {
    var opens = new AtomicInteger();
    try (var clientThread = Executors.newSingleThreadExecutor();
         var http = HttpClient.newHttpClient();
         var harness = new NeoHarness(config, "test", clientThread, () -> {})) {
      harness.registerInteraction("open_nearby_storage", "Open one local test container", args -> {
        opens.incrementAndGet();
        return json("{\"sent\":true}");
      });
      harness.tick("remote:one", "minecraft:overworld");
      harness.enable();
      JsonObject discovery = json(Files.readString(config.resolve("harness-connection.json")));
      JsonObject claim = call(http, discovery, "connect", new JsonObject());
      JsonObject args = actionArguments(claim, "open_nearby_storage", "open-1");
      assertTrue(toolResult(http, discovery, "open_nearby_storage", args)
          .get("isError").getAsBoolean());
      args.remove("lease");
      assertTrue(toolResult(http, discovery, "action", args).get("isError").getAsBoolean());
      assertEquals(0, opens.get());

      args.add("lease", claim.get("lease"));
      JsonObject opened = call(http, discovery, "action", args);
      assertTrue(opened.getAsJsonObject("result").get("sent").getAsBoolean());
      assertEquals(opened, call(http, discovery, "action", args));
      args.add("args", json("{\"target\":\"different\"}"));
      assertTrue(toolResult(http, discovery, "action", args).get("isError").getAsBoolean());
      assertEquals(1, opens.get());
    }
  }

  @Test
  void queuedStorageActionCannotOutliveItsEpoch() throws Exception {
    var queue = new LinkedBlockingQueue<Runnable>();
    var opened = new AtomicBoolean();
    try (var calls = Executors.newSingleThreadExecutor();
         var http = HttpClient.newHttpClient();
         var harness = new NeoHarness(config, "test", queue::add, () -> {})) {
      harness.registerInteraction("open_nearby_storage", "Open one local test container", args -> {
        opened.set(true);
        return new JsonObject();
      });
      harness.tick("remote:one", "minecraft:overworld");
      harness.enable();
      JsonObject discovery = json(Files.readString(config.resolve("harness-connection.json")));
      var pendingClaim = calls.submit(() -> call(http, discovery, "connect", new JsonObject()));
      runQueued(queue);
      var args = actionArguments(pendingClaim.get(3, TimeUnit.SECONDS),
          "open_nearby_storage", "old-world");
      var pendingAction = calls.submit(
          () -> rpc(http, discovery, "action", args, discovery.get("token").getAsString()));
      Runnable delayed = queue.poll(3, TimeUnit.SECONDS);
      assertNotNull(delayed);
      harness.tick("remote:one", "minecraft:the_nether");
      delayed.run();
      var response = pendingAction.get(3, TimeUnit.SECONDS);
      assertEquals(200, response.statusCode());
      JsonObject error = json(response.body()).getAsJsonObject("error");
      assertNotNull(error);
      assertEquals(-32602, error.get("code").getAsInt());
      assertEquals("Harness endpoint closed", error.get("message").getAsString());
      assertFalse(opened.get());
    }
  }

  private static void runQueued(LinkedBlockingQueue<Runnable> queue) throws InterruptedException {
    Runnable next = queue.poll(3, TimeUnit.SECONDS);
    assertNotNull(next);
    next.run();
  }

  private static JsonObject actionArguments(JsonObject claim, String tool, String id) {
    var args = new JsonObject();
    args.add("epoch", claim.get("epoch"));
    args.add("scope", claim.get("scope"));
    args.add("lease", claim.get("lease"));
    args.addProperty("tool", tool);
    args.addProperty("request_id", id);
    return args;
  }

  @Test
  void acceptsOnlyLeadingMentionsFromCurrentScopedUuid() throws Exception {
    try (var clientThread = Executors.newSingleThreadExecutor();
         var http = HttpClient.newHttpClient();
         var harness = new NeoHarness(config, "test", clientThread, () -> {})) {
      harness.tick("remote:one", "minecraft:overworld");
      harness.enable();
      JsonObject discovery = json(Files.readString(config.resolve("harness-connection.json")));
      UUID allowed = UUID.randomUUID();
      UUID sameName = UUID.randomUUID();
      assertTrue(harness.authorize(allowed));
      harness.systemChat("[Trusted] @小勤 查询");
      harness.playerChat(sameName, "Trusted", "@小勤 查询", "Companion", List.of());
      harness.playerChat(allowed, "Trusted", "之前说过 @小勤 查询", "Companion", List.of());
      assertEquals(0, eventCount(http, discovery));
      assertEquals(1, call(http, discovery, "status", new JsonObject())
          .get("unverified_system_mentions").getAsInt());

      harness.playerChat(allowed, "Trusted", "@小勤 查询", "Companion", List.of());
      JsonObject event = call(http, discovery, "mentions", new JsonObject())
          .getAsJsonArray("events").get(0).getAsJsonObject();
      assertEquals(allowed.toString(), event.get("sender_uuid").getAsString());
      assertEquals("VERIFIED_PLAYER_CHAT", event.get("trust").getAsString());
      assertTrue(harness.revoke(allowed));
      assertEquals(0, eventCount(http, discovery));

      assertTrue(harness.authorize(allowed));
      harness.tick("remote:one", "minecraft:the_nether");
      assertTrue(harness.authorizedPlayers().contains(allowed));
      assertEquals(0, eventCount(http, discovery));
      harness.tick("remote:two", "minecraft:overworld");
      assertFalse(harness.authorizedPlayers().contains(allowed));
      harness.playerChat(allowed, "Trusted", "@小勤 查询", "Companion", List.of());
      assertEquals(0, eventCount(http, discovery));
    }
  }

  private static int eventCount(HttpClient http, JsonObject discovery) throws Exception {
    return call(http, discovery, "mentions", new JsonObject()).getAsJsonArray("events").size();
  }

  private static JsonObject call(HttpClient http, JsonObject discovery, String name,
      JsonObject arguments) throws Exception {
    JsonObject result = toolResult(http, discovery, name, arguments);
    assertFalse(result.has("isError"), result.toString());
    return json(result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString());
  }

  private static JsonObject toolResult(HttpClient http, JsonObject discovery, String name,
      JsonObject arguments) throws Exception {
    var response = rpc(http, discovery, name, arguments, discovery.get("token").getAsString());
    assertEquals(200, response.statusCode());
    return json(response.body()).getAsJsonObject("result");
  }

  private static HttpResponse<String> rpc(HttpClient http, JsonObject discovery, String name,
      JsonObject arguments, String token) throws Exception {
    JsonObject envelope = json("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\"}");
    var params = new JsonObject();
    params.addProperty("name", name);
    params.add("arguments", arguments);
    envelope.add("params", params);
    var request = HttpRequest.newBuilder(URI.create(discovery.get("url").getAsString()))
        .timeout(Duration.ofSeconds(4))
        .header("Content-Type", "application/json")
        .header("Authorization", "Bearer " + token)
        .POST(HttpRequest.BodyPublishers.ofString(envelope.toString()))
        .build();
    return http.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private static JsonObject json(String value) {
    return JsonParser.parseString(value).getAsJsonObject();
  }
}
