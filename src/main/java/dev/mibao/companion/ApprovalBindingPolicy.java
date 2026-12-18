package dev.mibao.companion;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Immutable binding for one pending approval. Exact canonical tool arguments bind scope, material,
 * position, count and plan version together; world/dimension, epoch and a short validity window
 * prevent an approval from being reused for another request or environment.
 */
final class ApprovalBindingPolicy {
  static final long TTL_MS = 120_000L;

  record Binding(
      String scope,
      String dimension,
      long epoch,
      String tool,
      String argsHash,
      String material,
      String position,
      String count,
      String planVersion,
      long createdAt,
      long expiresAt) {}

  private ApprovalBindingPolicy() {}

  static Binding bind(
      String scope,
      String dimension,
      long epoch,
      String tool,
      JsonObject args,
      long now) {
    JsonObject safe = args == null ? new JsonObject() : args;
    String position =
        first(safe, "x", "")
            + "/"
            + first(safe, "y", "")
            + "/"
            + first(safe, "z", "");
    if ("//".equals(position)) {
      position = firstCoord(safe, "destination");
      if (position.isEmpty()) position = firstCoord(safe, "source");
      if (position.isEmpty()) position = firstCoord(safe, "furnace");
      if (position.isEmpty()) position = firstCoord(safe, "table");
      if (position.isEmpty()) {
        JsonElement stations = safe.get("stations");
        if (stations != null && stations.isJsonArray() && !stations.getAsJsonArray().isEmpty()) {
          var firstStation = stations.getAsJsonArray().get(0);
          if (firstStation != null && firstStation.isJsonObject()) {
            position = coordsOf(firstStation.getAsJsonObject());
          }
        }
      }
      if (position.isEmpty()) {
        position =
            first(
                safe,
                "place",
                first(safe, "object", first(safe, "source", first(safe, "destination", ""))));
      }
    }
    JsonElement rawItems = safe.get("items");
    JsonObject firstItem = null;
    if (rawItems != null && rawItems.isJsonArray() && rawItems.getAsJsonArray().size() > 0) {
      var el = rawItems.getAsJsonArray().get(0);
      if (el != null && el.isJsonObject()) firstItem = el.getAsJsonObject();
    }
    String material =
        first(safe, "item", first(safe, "block", first(safe, "recipe", first(safe, "recipe_id", ""))));
    if (material.isEmpty() && firstItem != null) material = first(firstItem, "item", "");
    String count = first(safe, "count", first(safe, "target", first(safe, "amount", "")));
    if (count.isEmpty() && firstItem != null) {
      count = first(firstItem, "count", first(firstItem, "target", first(firstItem, "amount", "")));
    }
    return new Binding(
        scope == null ? "" : scope,
        dimension == null ? "" : dimension,
        epoch,
        tool == null ? "" : tool,
        argsHash(safe),
        material,
        position,
        count,
        first(safe, "plan_hash", first(safe, "plan_id", "")),
        now,
        now + TTL_MS);
  }

  static String argsHash(JsonObject args) {
    return CanonicalJson.sha256Hex(
        CanonicalJson.serialize(args == null ? new JsonObject() : args));
  }

  static String check(
      Binding binding,
      String scope,
      String dimension,
      long epoch,
      String tool,
      JsonObject args,
      long now) {
    if (binding == null) return "APPROVAL_BINDING_MISSING";
    if (now < binding.createdAt()) return "APPROVAL_CLOCK_INVALID";
    if (now >= binding.expiresAt()) return "APPROVAL_EXPIRED";
    if (!binding.scope().equals(scope == null ? "" : scope)) return "APPROVAL_SCOPE_CHANGED";
    if (!binding.dimension().equals(dimension == null ? "" : dimension)) {
      return "APPROVAL_DIMENSION_CHANGED";
    }
    if (binding.epoch() != epoch) return "APPROVAL_EPOCH_CHANGED";
    if (!binding.tool().equals(tool == null ? "" : tool)) return "APPROVAL_TOOL_CHANGED";
    if (!binding.argsHash().equals(argsHash(args))) return "APPROVAL_ARGS_CHANGED";
    return "";
  }

  private static String first(JsonObject args, String key, String fallback) {
    JsonElement value = args.get(key);
    if (value == null || value.isJsonNull() || !value.isJsonPrimitive()) return fallback;
    return value.getAsString();
  }

  private static String firstCoord(JsonObject args, String key) {
    if (args == null || !args.has(key) || !args.get(key).isJsonObject()) return "";
    return coordsOf(args.getAsJsonObject(key));
  }

  private static String coordsOf(JsonObject obj) {
    if (obj == null) return "";
    String x = first(obj, "x", ""), y = first(obj, "y", ""), z = first(obj, "z", "");
    if (!x.isEmpty() && !y.isEmpty() && !z.isEmpty()) return x + "/" + y + "/" + z;
    return first(obj, "ref", "");
  }
}
