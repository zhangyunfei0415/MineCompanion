package dev.mibao.companion.neo.harness;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

record HarnessConfig(
    String alias, String aliases, Map<String, Set<UUID>> members,
    Map<String, Set<UUID>> revoked, String wakeUrl, String wakeToken) {
  static HarnessConfig read(Path path) throws IOException {
    if (!Files.exists(path)) {
      return new HarnessConfig("小勤", "", Map.of(), Map.of(), "", "");
    }
    try {
      JsonObject data = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
      String url = NeoHarness.string(data, "wake_url", "").strip();
      String token = NeoHarness.string(data, "wake_token", "").strip();
      if (!url.isBlank()) {
        var endpoint = URI.create(url);
        if (token.isBlank() || !"http".equals(endpoint.getScheme())
            || !"127.0.0.1".equals(endpoint.getHost()) || endpoint.getPort() < 1
            || endpoint.getPort() > 65535 || !"/wake".equals(endpoint.getRawPath())
            || endpoint.getRawQuery() != null || endpoint.getUserInfo() != null
            || endpoint.getRawFragment() != null) {
          throw new IllegalArgumentException("Invalid wake endpoint");
        }
      }
      return new HarnessConfig(
          NeoHarness.string(data, "alias", "小勤"),
          NeoHarness.string(data, "aliases", ""),
          identities(data, "members"), identities(data, "revoked"), url, token);
    } catch (RuntimeException invalid) {
      throw new IOException("Invalid harness-neo.json");
    }
  }

  private static Map<String, Set<UUID>> identities(JsonObject data, String field) {
    if (!data.has(field)) return Map.of();
    var identities = new HashMap<String, Set<UUID>>();
    for (var scope : data.getAsJsonObject(field).entrySet()) {
      var ids = new HashSet<UUID>();
      for (var value : scope.getValue().getAsJsonArray()) {
        ids.add(UUID.fromString(value.getAsString()));
      }
      identities.put(scope.getKey(), Set.copyOf(ids));
    }
    return Map.copyOf(identities);
  }

  boolean authorized(String scope, UUID sender) {
    return !revoked.getOrDefault(scope, Set.of()).contains(sender)
        && members.getOrDefault(scope, Set.of()).contains(sender);
  }
}
