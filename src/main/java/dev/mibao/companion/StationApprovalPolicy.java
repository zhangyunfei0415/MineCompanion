package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.util.List;

/** Pure station write ticket used by Agent and testable without a Minecraft runtime. */
final class StationApprovalPolicy {
  record Ticket(String specHash, String context, String scope, long epoch) {
    boolean empty() { return specHash == null || specHash.isEmpty(); }
  }
  static final Ticket NONE = new Ticket("", "", "", -1L);
  private StationApprovalPolicy() {}

  static String ticketHash(JsonObject spec) {
    JsonObject normalized = new JsonObject();
    if (spec != null) {
      for (String key : List.of(
          "items", "blueprint", "quantity_mode", "sources", "staging", "stations",
          "destination", "allow_craft", "allow_world_changes", "exclude_items",
          "machine_process", "machine_skill")) {
        if (spec.has(key) && !spec.get(key).isJsonNull()) normalized.add(key, spec.get(key));
      }
    }
    return CanonicalJson.sha256Hex(CanonicalJson.serialize(normalized));
  }

  static Ticket issue(JsonObject spec, String context, String scope, long epoch) {
    return new Ticket(ticketHash(spec), context == null ? "" : context, scope == null ? "" : scope, epoch);
  }

  static boolean matches(Ticket ticket, JsonObject spec, String context, String scope, long epoch) {
    if (ticket == null || ticket.empty() || ticket.epoch() != epoch) return false;
    return ticket.scope().equals(scope == null ? "" : scope)
        && ticket.context().equals(context == null ? "" : context)
        && ticket.specHash().equals(ticketHash(spec));
  }
}
