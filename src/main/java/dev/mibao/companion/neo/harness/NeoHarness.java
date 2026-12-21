package dev.mibao.companion.neo.harness;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import dev.mibao.companion.HarnessEventPage;
import dev.mibao.companion.HarnessHttp;
import dev.mibao.companion.neo.contract.NeoToolRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Comparator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Client-thread owner of the Phase 1 local read-only Harness. */
public final class NeoHarness implements AutoCloseable, NeoToolRegistry {
  private static final long LEASE_MS = 3_600_000L;
  private static final int HISTORY_LIMIT = 128;
  private static final int INTERACTION_LIMIT = 1024;
  private static final Set<String> STORAGE_INTERACTIONS =
      Set.of("open_nearby_storage", "close_storage");

  private record Tool(String description, Function<JsonObject, JsonObject> handler) {}
  private record Mention(UUID sender, AtomicBoolean valid) {}
  private record Intent(String tool, JsonObject args) {}
  private record Receipt(Intent intent, JsonObject result) {}

  private final Path configDirectory;
  private final String buildId;
  private final Executor clientExecutor;
  private final Runnable emergencyStop;
  private final Map<String, Tool> tools = new LinkedHashMap<>();
  private final Map<String, Tool> interactions = new LinkedHashMap<>();
  private final Map<String, Tool> actions = new LinkedHashMap<>();
  private final Map<String, Set<UUID>> runtimeMembers = new HashMap<>();
  private final Map<String, Set<UUID>> runtimeRevoked = new HashMap<>();
  private final LinkedHashMap<String, Mention> mentions = new LinkedHashMap<>();
  private final LinkedHashMap<String, Receipt> receipts = new LinkedHashMap<>();
  private final Map<String, Receipt> interactionReceipts = new HashMap<>();
  private final Deque<JsonObject> events = new ArrayDeque<>();
  private final LocalWake wake = new LocalWake();

  private HarnessConfig config;
  private HarnessHttp http;
  private String instance = "";
  private String serverScope = "";
  private String dimension = "";
  private String lease = "";
  private long leaseUntil;
  private volatile long epoch;
  private long sequence;
  private long unverifiedSystemMentions;
  private long nextWakeAt;
  private boolean armed;

  public NeoHarness(Path configDirectory, String buildId, Executor clientExecutor,
      Runnable emergencyStop) {
    this.configDirectory = configDirectory;
    this.buildId = buildId;
    this.clientExecutor = clientExecutor;
    this.emergencyStop = emergencyStop;
  }

  @Override
  public void registerReadOnly(String name, String description,
      Function<JsonObject, JsonObject> handler) {
    if (!name.matches("[a-z][a-z0-9_]*") || nativeTools().containsKey(name)
        || STORAGE_INTERACTIONS.contains(name)
        || actions.containsKey(name)
        || tools.putIfAbsent(name, new Tool(description, handler)) != null) {
      throw new IllegalArgumentException("Invalid or duplicate read-only tool: " + name);
    }
  }

  @Override
  public void registerAction(String name, String description,
      Function<JsonObject, JsonObject> handler) {
    if (name == null || !name.matches("[a-z][a-z0-9_]*") || nativeTools().containsKey(name)
        || STORAGE_INTERACTIONS.contains(name)
        || tools.containsKey(name)
        || interactions.containsKey(name)
        || actions.putIfAbsent(name, new Tool(description, handler)) != null) {
      throw new IllegalArgumentException("Invalid or duplicate action tool: " + name);
    }
  }

  public void registerInteraction(String name, String description,
      Function<JsonObject, JsonObject> handler) {
    if (!STORAGE_INTERACTIONS.contains(name)
        || interactions.putIfAbsent(name, new Tool(description, handler)) != null) {
      throw new IllegalArgumentException("Invalid or duplicate storage interaction: " + name);
    }
  }

  public boolean enabled() {
    return armed;
  }

  public void enable() throws IOException {
    HarnessConfig settings = HarnessConfig.read(configDirectory.resolve("harness-neo.json"));
    if (http != null) {
      config = settings;
      reset();
      armed = true;
      return;
    }

    Files.createDirectories(configDirectory);
    String serverInstance = UUID.randomUUID().toString();
    String token = UUID.randomUUID() + "." + UUID.randomUUID();
    Path temporary = Files.createTempFile(configDirectory, ".neo-harness-", ".tmp");
    HarnessHttp created = null;
    try {
      created = new HarnessHttp(0, () -> token, req -> dispatch(req, serverInstance));
      var discovery = new JsonObject();
      discovery.addProperty("url", "http://127.0.0.1:" + created.port() + "/mcp");
      discovery.addProperty("token", token);
      discovery.addProperty("build", buildId);
      discovery.addProperty("platform", "neoforge-1.21.1");
      discovery.addProperty("server_instance", serverInstance);
      Files.writeString(temporary, discovery.toString());
      Files.move(temporary, discoveryPath(), StandardCopyOption.REPLACE_EXISTING,
          StandardCopyOption.ATOMIC_MOVE);
      http = created;
      instance = serverInstance;
      config = settings;
      reset();
      armed = true;
    } catch (Exception failure) {
      if (created != null) created.close();
      throw new IOException("Could not start local Harness", failure);
    } finally {
      Files.deleteIfExists(temporary);
    }
  }

  public void tick(String newServerScope, String newDimension) {
    String server = newServerScope == null ? "" : newServerScope;
    String worldDimension = newDimension == null ? "" : newDimension;
    if (serverScope.equals(server) && dimension.equals(worldDimension)) return;
    boolean disconnect = !serverScope.isBlank() && server.isBlank();
    serverScope = server;
    dimension = worldDimension;
    if (disconnect) armed = false;
    reset();
  }

  public boolean authorize(UUID sender) {
    if (!inWorld() || sender == null) return false;
    Set<UUID> denied = runtimeRevoked.get(serverScope);
    if (denied != null) denied.remove(sender);
    runtimeMembers.computeIfAbsent(serverScope, ignored -> new HashSet<>()).add(sender);
    return isAuthorized(sender);
  }

  public boolean revoke(UUID sender) {
    if (!inWorld() || sender == null) return false;
    runtimeRevoked.computeIfAbsent(serverScope, ignored -> new HashSet<>()).add(sender);
    mentions.values().stream().filter(mention -> mention.sender.equals(sender))
        .forEach(mention -> mention.valid.set(false));
    return true;
  }

  public Set<UUID> authorizedPlayers() {
    Set<UUID> ids = new HashSet<>(runtimeMembers.getOrDefault(serverScope, Set.of()));
    if (config != null) ids.addAll(config.members().getOrDefault(serverScope, Set.of()));
    ids.removeIf(id -> !isAuthorized(id));
    return Set.copyOf(ids);
  }

  public void playerChat(UUID sender, String name, String signedContent, String localPlayerName,
      Collection<String> otherPlayerNames) {
    if (!armed || !inWorld() || sender == null || !isAuthorized(sender)) return;
    String body = leadingMention(signedContent, localPlayerName, otherPlayerNames);
    if (body.isBlank() || body.startsWith("/")) return;
    String id = UUID.randomUUID().toString();
    var grant = new Mention(sender, new AtomicBoolean(true));
    mentions.put(id, grant);
    if (mentions.size() > HISTORY_LIMIT) mentions.pollFirstEntry().getValue().valid.set(false);

    var event = new JsonObject();
    event.addProperty("type", "player_mention");
    event.addProperty("sequence", ++sequence);
    event.addProperty("scope", scope());
    event.addProperty("epoch", epoch);
    event.addProperty("mention_id", id);
    event.addProperty("sender_uuid", sender.toString());
    event.addProperty("sender_name", name);
    event.addProperty("trust", "VERIFIED_PLAYER_CHAT");
    event.addProperty("role", "MEMBER");
    event.addProperty("kind", "UNCLASSIFIED_MENTION");
    event.addProperty("text", body);
    events.addLast(event);
    if (events.size() > HISTORY_LIMIT) events.removeFirst();

    long now = System.nanoTime();
    if (config.wakeUrl().isBlank() || (nextWakeAt != 0 && now - nextWakeAt < 0)) return;
    nextWakeAt = now + 2_000_000_000L;
    var payload = new JsonObject();
    payload.addProperty("schema", 1);
    payload.addProperty("event", "player_mention");
    payload.addProperty("scope", scope());
    payload.addProperty("epoch", epoch);
    payload.addProperty("mention_id", id);
    payload.addProperty("server_instance", instance);
    payload.addProperty("platform", "neoforge-1.21.1");
    wake.send(config.wakeUrl(), config.wakeToken(), payload, grant.valid::get, clientExecutor);
  }

  public void systemChat(String text) {
    systemChat(text, "");
  }

  public void systemChat(String text, String localPlayerName) {
    if (armed && inWorld() && text != null && aliases(localPlayerName).stream()
        .anyMatch(alias -> mentionPattern(alias).matcher(text).find())) {
      unverifiedSystemMentions++;
    }
  }

  private String leadingMention(String text, String playerName, Collection<String> others) {
    if (text == null) return "";
    String clean = text.stripLeading();
    for (String alias : aliases(playerName).stream()
        .sorted(Comparator.comparingInt(String::length).reversed()).toList()) {
      var match = mentionPattern(alias).matcher(clean);
      if (!match.lookingAt()) continue;
      if (others != null && others.stream().anyMatch(name -> name != null
          && name.length() > alias.length() && clean.regionMatches(true, 1, name, 0, name.length()))) {
        continue;
      }
      return clean.substring(match.end()).replaceFirst("^[\\s：:,，]+", "").strip();
    }
    return "";
  }

  private Set<String> aliases(String playerName) {
    var aliases = new LinkedHashSet<String>();
    aliases.add(config.alias().strip());
    if (playerName != null) aliases.add(playerName.strip());
    for (String alias : config.aliases().split("[,，;；]+")) aliases.add(alias.strip());
    aliases.remove("");
    return aliases;
  }

  private static Pattern mentionPattern(String alias) {
    return Pattern.compile("[@＠]" + Pattern.quote(alias) + "(?![A-Za-z0-9_])",
        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
  }

  public void stop() {
    armed = false;
    reset();
    emergencyStop.run();
  }

  public void disable() {
    stop();
    if (http != null) {
      http.close();
      http = null;
      try {
        Files.deleteIfExists(discoveryPath());
      } catch (IOException ignored) {
        // Closed HTTP server and its old token are unusable even if discovery cleanup fails.
      }
    }
  }

  @Override
  public void close() {
    disable();
  }

  private void reset() {
    epoch++;
    lease = "";
    leaseUntil = 0;
    mentions.values().forEach(mention -> mention.valid.set(false));
    mentions.clear();
    events.clear();
    receipts.clear();
    interactionReceipts.clear();
    unverifiedSystemMentions = 0;
    nextWakeAt = 0;
    wake.reset();
  }

  private boolean isAuthorized(UUID sender) {
    return !runtimeRevoked.getOrDefault(serverScope, Set.of()).contains(sender)
        && (config == null || !config.revoked().getOrDefault(serverScope, Set.of()).contains(sender))
        && (runtimeMembers.getOrDefault(serverScope, Set.of()).contains(sender)
            || (config != null && config.authorized(serverScope, sender)));
  }

  private boolean inWorld() {
    return !serverScope.isBlank() && !dimension.isBlank();
  }

  private String scope() {
    return serverScope + "|" + dimension;
  }

  private Path discoveryPath() {
    return configDirectory.resolve("harness-connection.json");
  }

  private CompletableFuture<JsonObject> dispatch(JsonObject request, String serverInstance) {
    var response = new CompletableFuture<JsonObject>();
    long intakeEpoch = epoch;
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
    clientExecutor.execute(() -> {
      if (response.isCancelled()) return;
      try {
        if (deadline - System.nanoTime() <= 0) {
          throw new IllegalStateException("Request expired before the client could accept it");
        }
        if (http == null || !instance.equals(serverInstance) || epoch != intakeEpoch) {
          throw new IllegalStateException("Harness endpoint closed");
        }
        JsonObject result = switch (string(request, "method", "")) {
          case "initialize" -> initialize();
          case "ping" -> new JsonObject();
          case "tools/list" -> toolList();
          case "tools/call" -> callTool(object(request, "params"));
          default -> throw new IllegalArgumentException("Unsupported local Harness method");
        };
        response.complete(result);
      } catch (RuntimeException failure) {
        response.completeExceptionally(failure);
      }
    });
    return response;
  }

  private JsonObject initialize() {
    var info = new JsonObject();
    info.addProperty("name", "logistics-companion-neoforge-phase1");
    info.addProperty("version", buildId);
    var capabilities = new JsonObject();
    capabilities.add("tools", new JsonObject());
    var out = new JsonObject();
    out.addProperty("protocolVersion", "2025-03-26");
    out.add("capabilities", capabilities);
    out.add("serverInfo", info);
    return out;
  }

  private JsonObject callTool(JsonObject params) {
    JsonObject value;
    boolean error = false;
    try {
      value = invoke(string(params, "name", ""), object(params, "arguments"));
    } catch (IllegalArgumentException | IllegalStateException rejected) {
      value = new JsonObject();
      value.addProperty("reason_detail", rejected.getMessage());
      error = true;
    }
    var item = new JsonObject();
    item.addProperty("type", "text");
    item.addProperty("text", value.toString());
    var content = new JsonArray();
    content.add(item);
    var out = new JsonObject();
    out.add("content", content);
    if (error) {
      out.addProperty("isError", true);
      out.add("structuredContent", value);
    }
    return out;
  }

  private JsonObject invoke(String name, JsonObject args) {
    return switch (name) {
      case "status" -> status();
      case "connect" -> {
        requireArmed();
        if (leaseActive()) throw new IllegalStateException("Harness lease already active");
        lease = UUID.randomUUID().toString();
        yield renew();
      }
      case "heartbeat" -> {
        requireLease(args);
        renew();
        yield status();
      }
      case "release" -> {
        requireLease(args);
        lease = "";
        leaseUntil = 0;
        yield status();
      }
      case "stop" -> {
        stop();
        yield status();
      }
      case "capabilities" -> capabilities();
      case "game_tools" -> toolList();
      case "events" -> eventPage(args);
      case "mentions" -> eventPage(args);
      case "action" -> action(args);
      case "receipt" -> {
        Receipt receipt = lookupReceipt(string(args, "request_id", ""));
        if (receipt == null) throw new IllegalArgumentException("Unknown request_id in this scope");
        yield receipt.result.deepCopy();
      }
      default -> {
        requireLease(args);
        yield readOnly(name, args);
      }
    };
  }

  private JsonObject eventPage(JsonObject args) {
    requireArmed();
    long after = args.has("after") ? args.get("after").getAsLong() : 0L;
    Deque<JsonObject> authorized = new ArrayDeque<>();
    for (JsonObject event : events) {
      Mention mention = mentions.get(event.get("mention_id").getAsString());
      if (mention != null && mention.valid.get() && isAuthorized(mention.sender)) {
        authorized.addLast(event);
      }
    }
    JsonObject page = HarnessEventPage.read(authorized, scope(), after, sequence);
    page.addProperty("epoch", epoch);
    page.addProperty("server_instance", instance);
    return page;
  }

  private JsonObject action(JsonObject args) {
    requireLease(args);
    String name = string(args, "tool", "");
    String id = string(args, "request_id", "");
    if (id.isBlank() || id.length() > 128 || !scope().equals(string(args, "scope", ""))
        || !args.has("epoch") || args.get("epoch").getAsLong() != epoch) {
      throw new IllegalArgumentException("Expected current scope, epoch and valid request_id");
    }
    JsonObject options = object(args, "args");
    var intent = new Intent(name, options.deepCopy());
    Receipt existing = lookupReceipt(id);
    if (existing != null) {
      if (!existing.intent.equals(intent)) throw new IllegalArgumentException("request_id conflict");
      return existing.result.deepCopy();
    }
    var out = new JsonObject();
    out.addProperty("state", "returned");
    out.addProperty("request_id", id);
    out.addProperty("scope", scope());
    out.addProperty("epoch", epoch);
    Tool interaction = interactions.get(name);
    if (interaction == null) interaction = actions.get(name);
    if (interaction != null) {
      if (interactionReceipts.size() >= INTERACTION_LIMIT) {
        throw new IllegalStateException("Storage interaction limit reached for this epoch");
      }
      // Reserve before dispatch. A failure after sending a vanilla use packet cannot be retried
      // automatically with the same ID.
      out.addProperty("state", "outcome_unknown");
      interactionReceipts.put(id, new Receipt(intent, out.deepCopy()));
      JsonObject result = interaction.handler.apply(options);
      out.addProperty("state", "returned");
      out.add("result", result);
      interactionReceipts.put(id, new Receipt(intent, out.deepCopy()));
      return out;
    }
    out.add("result", readOnly(name, options));
    receipts.put(id, new Receipt(intent, out.deepCopy()));
    if (receipts.size() > HISTORY_LIMIT) receipts.pollFirstEntry();
    return out;
  }

  private Receipt lookupReceipt(String id) {
    return interactionReceipts.getOrDefault(id, receipts.get(id));
  }

  private JsonObject readOnly(String name, JsonObject args) {
    Tool tool = tools.get(name);
    if (tool == null) throw new IllegalArgumentException("Unsupported direct read-only tool");
    return tool.handler.apply(args);
  }

  private void requireArmed() {
    if (!armed || !inWorld()) {
      throw new IllegalStateException("Enable Harness in an active world");
    }
  }

  private void requireLease(JsonObject args) {
    requireArmed();
    if (!leaseActive() || !lease.equals(string(args, "lease", ""))) {
      throw new IllegalStateException("Expired or invalid Harness lease");
    }
  }

  private boolean leaseActive() {
    return !lease.isEmpty() && leaseUntil - System.nanoTime() > 0;
  }

  private JsonObject renew() {
    leaseUntil = System.nanoTime() + LEASE_MS * 1_000_000L;
    var out = new JsonObject();
    out.addProperty("lease", lease);
    out.addProperty("scope", scope());
    out.addProperty("epoch", epoch);
    out.addProperty("server_instance", instance);
    out.addProperty("ttl_seconds", LEASE_MS / 1000);
    return out;
  }

  public JsonObject status() {
    var out = new JsonObject();
    out.addProperty("build", buildId);
    out.addProperty("server_instance", instance);
    out.addProperty("server_scope", serverScope);
    out.addProperty("dimension", dimension);
    out.addProperty("epoch", epoch);
    out.addProperty("enabled", armed);
    out.addProperty("paused", !armed);
    out.addProperty("in_world", inWorld());
    out.addProperty("busy", false);
    out.addProperty("lease_active", leaseActive());
    out.addProperty("lease_ttl_seconds", LEASE_MS / 1000);
    out.addProperty("lease_remaining_ms",
        leaseActive() ? Math.max(0, (leaseUntil - System.nanoTime()) / 1_000_000) : 0);
    out.addProperty("unverified_system_mentions", unverifiedSystemMentions);
    out.addProperty("authorized_players", authorizedPlayers().size());
    out.add("wake", wake.statusJson());
    return out;
  }

  private JsonObject capabilities() {
    var out = new JsonObject();
    out.addProperty("profile", "neoforge-phase1-local-harness");
    out.addProperty("protocol", "local JSON-RPC Harness subset");
    out.addProperty("world_write", false);
    out.addProperty("work_orders", false);
    out.addProperty("item_transfer", false);
    var supported = new JsonArray();
    interactions.keySet().forEach(supported::add);
    out.add("storage_interactions_via_action", supported);
    out.addProperty("active_wake_configured", config != null && !config.wakeUrl().isBlank());
    out.add("tools", toolList().get("tools"));
    return out;
  }

  private JsonObject toolList() {
    var list = new JsonArray();
    nativeTools().forEach((name, description) -> list.add(toolSchema(name, description)));
    tools.forEach((name, tool) -> list.add(toolSchema(name, tool.description)));
    var out = new JsonObject();
    out.add("tools", list);
    var scopedInteractions = new JsonArray();
    interactions.forEach((name, tool) -> {
      var schema = toolSchema(name, tool.description);
      schema.addProperty("dispatch", "action");
      schema.addProperty("lease_required", true);
      schema.addProperty("scope_and_epoch_required", true);
      schema.addProperty("request_id_required", true);
      scopedInteractions.add(schema);
    });
    actions.forEach((name, tool) -> {
      var schema = toolSchema(name, tool.description);
      schema.addProperty("dispatch", "action");
      schema.addProperty("lease_required", true);
      schema.addProperty("scope_and_epoch_required", true);
      schema.addProperty("request_id_required", true);
      scopedInteractions.add(schema);
    });
    out.add("interactions", scopedInteractions);
    return out;
  }

  private static Map<String, String> nativeTools() {
    return Map.ofEntries(
        Map.entry("status", "Connection, scope and permission state"),
        Map.entry("connect", "Acquire a local read-only lease"),
        Map.entry("heartbeat", "Renew the read-only lease"),
        Map.entry("release", "Release the read-only lease"),
        Map.entry("stop", "Emergency stop. Explicit in-game re-enable is required"),
        Map.entry("capabilities", "Phase 1 limits and tool catalog"),
        Map.entry("game_tools", "List available tools"),
        Map.entry("events", "Read scoped events"),
        Map.entry("mentions", "Read currently authorized mentions in this scope"),
        Map.entry("action", "Run a scoped observation or explicitly supported storage interaction"),
        Map.entry("receipt", "Read an observation request receipt"));
  }

  private static JsonObject toolSchema(String name, String description) {
    var tool = new JsonObject();
    tool.addProperty("name", name);
    tool.addProperty("description", description);
    var input = new JsonObject();
    input.addProperty("type", "object");
    tool.add("inputSchema", input);
    return tool;
  }

  static String string(JsonObject item, String field, String fallback) {
    JsonElement value = item.get(field);
    return value instanceof JsonPrimitive primitive && primitive.isString()
        ? primitive.getAsString() : fallback;
  }

  private static JsonObject object(JsonObject item, String field) {
    JsonElement value = item.get(field);
    if (value == null || value instanceof JsonNull) return new JsonObject();
    if (value instanceof JsonObject object) return object;
    throw new IllegalArgumentException("Expected object for " + field);
  }
}
