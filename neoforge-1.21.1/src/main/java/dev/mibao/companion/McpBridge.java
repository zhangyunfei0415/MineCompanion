package dev.mibao.companion;

import com.google.gson.*;
import java.nio.file.*;
import java.util.concurrent.*;
import net.minecraft.client.Minecraft;

/** Optional authenticated stateless MCP endpoint, with full local harness tools. */
public final class McpBridge {
  public static final String PLATFORM = "neoforge-1.21.1";
  public static final int CONTRACT_VERSION = 2;
  private static HarnessHttp server;
  private static volatile String serverInstanceId = "";

  private static Path discoveryFile() {
    return Store.ROOT.resolve("harness-connection.json");
  }

  public static String serverInstance() {
    return serverInstanceId;
  }

  public static JsonObject buildDiscoveryJson(int port, String token, String serverInstance) {
    var connection = new JsonObject();
    connection.addProperty("url", "http://127.0.0.1:" + port + "/mcp");
    connection.addProperty("token", token == null ? "" : token);
    connection.addProperty("version", BuildInfo.VERSION);
    connection.addProperty("build", BuildInfo.ID);
    connection.addProperty("platform", PLATFORM);
    connection.addProperty("nav_engine", NavigationEngine.configured());
    connection.addProperty("server_instance", serverInstance == null ? "" : serverInstance);
    connection.addProperty("contract_version", CONTRACT_VERSION);
    return connection;
  }

  public static void writeDiscoveryAtomic(Path target, JsonObject connection) throws java.io.IOException {
    Files.createDirectories(target.toAbsolutePath().getParent());
    Path temporary = Files.createTempFile(target.toAbsolutePath().getParent(), ".harness-conn-", ".tmp");
    try {
      Files.writeString(temporary, connection.toString(), java.nio.charset.StandardCharsets.UTF_8);
      try {
        Files.move(
            temporary,
            target,
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException fallback) {
        Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
      }
    } finally {
      Files.deleteIfExists(temporary);
    }
  }

  public static void restart() {
    if (server != null) server.close();
    server = null;
    serverInstanceId = "";
    sync();
  }

  public static void sync() {
    if (!Store.config.mcp) {
      if (Agent.enabled && Store.config.driver.equals("HARNESS")) Agent.stop("本机Harness接口关闭");
      else HarnessController.interrupted("本机接口关闭");
      if (server != null) server.close();
      server = null;
      serverInstanceId = "";
      try {
        Files.deleteIfExists(discoveryFile());
      } catch (Exception ignored) {
      }
      return;
    }
    if (server != null) return;
    try {
      server =
          new HarnessHttp(Store.config.mcpPort, () -> Store.config.mcpToken, McpBridge::dispatch);
      serverInstanceId = java.util.UUID.randomUUID().toString();
      var connection = buildDiscoveryJson(server.port(), Store.config.mcpToken, serverInstanceId);
      writeDiscoveryAtomic(discoveryFile(), connection);
      Companion.log("本机MCP/Harness接口已启动：" + server.port() + "；认证信息只写入本机连接文件");
    } catch (Exception failed) {
      if (server != null) server.close();
      server = null;
      serverInstanceId = "";
      Companion.notifyUser("本机接口启动失败：" + failed.getClass().getSimpleName());
    }
  }

  private static CompletableFuture<JsonObject> dispatch(JsonObject req) {
    String method = Agent.str(req, "method", "");
    if ("tools/call".equals(method)) {
      var p = Agent.obj(req, "params");
      if ("wait_events".equals(Agent.str(p, "name", ""))) {
        return HarnessController.waitEventsAsync(Agent.obj(p, "arguments"))
            .thenApply(
                page -> {
                  var o = new JsonObject();
                  var content = new JsonArray();
                  var item = new JsonObject();
                  item.addProperty("type", "text");
                  item.addProperty("text", page.toString());
                  content.add(item);
                  o.add("content", content);
                  return o;
                });
      }
    }
    var result = new CompletableFuture<JsonObject>();
    Minecraft.getInstance()
        .execute(
            () -> {
              if (result.isCancelled()) return;
              try {
                switch (method) {
                  case "initialize" -> {
                    var o = new JsonObject();
                    o.addProperty("protocolVersion", "2025-03-26");
                    o.add("capabilities", JsonParser.parseString("{\"tools\":{}}"));
                    var serverInfo = new JsonObject();
                    serverInfo.addProperty("name", "logistics-companion");
                    serverInfo.addProperty("version", BuildInfo.VERSION);
                    o.add("serverInfo", serverInfo);
                    result.complete(o);
                  }
                  case "ping" -> result.complete(new JsonObject());
                  case "tools/list" -> {
                    var o = new JsonObject();
                    o.add("tools", schema());
                    result.complete(o);
                  }
                  case "tools/call" -> {
                    var p = Agent.obj(req, "params");
                    var o = new JsonObject();
                    var content = new JsonArray();
                    var item = new JsonObject();
                    item.addProperty("type", "text");
                    try {
                      item.addProperty(
                          "text",
                          HarnessController.call(
                                  Agent.str(p, "name", ""), Agent.obj(p, "arguments"))
                              .toString());
                    } catch (Exception failure) {
                      o.addProperty("isError", true);
                      o.add("structuredContent", ReasonCodes.error(failure.getMessage()));
                      item.addProperty("text", Rules.clean(failure.getMessage(), 600));
                    }
                    content.add(item);
                    o.add("content", content);
                    result.complete(o);
                  }
                  default -> throw new IllegalArgumentException("Method not found");
                }
              } catch (Exception failed) {
                result.completeExceptionally(failed);
              }
            });
    return result;
  }

  public static JsonArray schema() {
    var a = new JsonArray();
    tool(
        a,
        "status",
        "Read structured client data, epoch/scope, active job, permission wait and runtime hook"
            + " diagnostics");
    tool(
        a,
        "capabilities",
        "Read build/protocol/tool count/lease/receipt/image behavior before integrating a new"
            + " controller");
    tool(
        a,
        "connect",
        "Claim the configured control lease; owner must select HARNESS and enable AI in game");
    tool(a, "heartbeat", "Renew lease; does not trigger actions", "lease:s!");
    tool(a, "stop", "Emergency stop; owner must re-enable AI in game afterward");
    tool(a, "release", "Release this controller and stop current work", "lease:s!");
    tool(a, "task", "Deliver a local task to the current API or HARNESS driver", "text:s!");
    tool(
        a,
        "events",
        "Read local user instructions and action events incrementally; truncated indicates a gap",
        "lease:s",
        "after:i");
    tool(
        a,
        "wait_events",
        "Async long-poll for Harness events such as player_mention without blocking HTTP or game thread",
        "after:i",
        "timeout_ms:i",
        "kinds:s");
    tool(
        a,
        "mentions",
        "List pending or acknowledged multiplayer player_mention dialogues in current scope");
    tool(
        a,
        "work_journal",
        "Read persistent cross-driver work journal (survives mention TTL expiry and driver handoff); filter by date/date_from/date_to/player/status with offset/limit pagination",
        "date:s",
        "date_from:s",
        "date_to:s",
        "player:s",
        "status:s",
        "offset:i",
        "limit:i");
    tool(
        a,
        "claim_work",
        "Atomically claim an open persistent work_id from work_journal (works even after mention TTL expires) and activate it for execution; returns claim_generation",
        "lease:s!",
        "work_id:s!",
        "verified:b",
        "evidence_ref:s");
    tool(
        a,
        "reply",
        "Display a local-only assistant reply; never public chat",
        "lease:s!",
        "text:s!");
    tool(
        a,
        "reply_to_mention",
        "Safely reply to a verified multiplayer @mention or persisted community task through ChatOutbox",
        "lease:s!",
        "mention_id:s",
        "task_id:s",
        "text:s!",
        "phase:s",
        "resolve:b");
    tool(
        a,
        "accept_mention_work",
        "Promote an authorized player_mention (or persisted fallback work_id if expired) into an active claimed task",
        "lease:s!",
        "mention_id:s!",
        "note:s",
        "verified:b",
        "evidence_ref:s");
    tool(
        a,
        "complete_mention_task",
        "Close the active CommunityBoard task with outcome/summary and optional public FINAL reply",
        "lease:s!",
        "task_id:s",
        "outcome:s",
        "summary:s",
        "reply_text:s",
        "claim_generation:i");
    tool(
        a,
        "record",
        "Start/stop bounded local JSONL observations and tool results",
        "lease:s!",
        "mode:s!");
    tool(
        a,
        "receipt",
        "Read original receipt in the current world even after stop; HTTP authentication remains"
            + " required; no action replay or lease renewal",
        "lease:s",
        "request_id:s!");
    tool(
        a,
        "screenshot",
        "Save world/container image locally; separate in-game image permission required",
        "lease:s!");
    var action =
        tool(
            a,
            "action",
            "Execute one existing game tool through normal permissions. Read status and tools"
                + " first. Same request_id+args returns original receipt. Return is not proof of"
                + " success.",
            "lease:s!",
            "request_id:s!",
            "epoch:i!",
            "scope:s!",
            "tool:s!",
            "work_id:s",
            "claim_generation:i",
            "mention_id:s",
            "guest_mode:b");
    var args = new JsonObject();
    args.addProperty("type", "object");
    args.addProperty("additionalProperties", true);
    action.getAsJsonObject("inputSchema").getAsJsonObject("properties").add("args", args);
    tool(a, "game_tools", "List all current game action schemas");
    return a;
  }

  private static JsonObject tool(JsonArray a, String name, String description, String... fields) {
    var t = new JsonObject();
    t.addProperty("name", name);
    t.addProperty("description", description);
    var schema = new JsonObject();
    schema.addProperty("type", "object");
    var props = new JsonObject();
    var required = new JsonArray();
    for (String field : fields) {
      String[] f = field.split(":");
      var p = new JsonObject();
      p.addProperty(
          "type", f[1].startsWith("i") ? "integer" : f[1].startsWith("b") ? "boolean" : "string");
      props.add(f[0], p);
      if (field.endsWith("!")) required.add(f[0]);
    }
    schema.add("properties", props);
    schema.add("required", required);
    t.add("inputSchema", schema);
    a.add(t);
    return t;
  }

  public static String config() {
    var host = new JsonObject();
    var entry = new JsonObject();
    var headers = new JsonObject();
    var servers = new JsonObject();
    entry.addProperty("url", "http://127.0.0.1:" + Store.config.mcpPort + "/mcp");
    headers.addProperty("Authorization", "Bearer " + Store.config.mcpToken);
    entry.add("headers", headers);
    servers.add("logistics-companion", entry);
    host.add("mcpServers", servers);
    return Store.GSON.toJson(host);
  }
}
