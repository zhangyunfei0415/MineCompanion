package dev.mibao.companion.neo.contract;

import com.google.gson.JsonObject;
import java.util.function.Function;

/** Registration surface for scoped read-only queries and world/journal actions. */
public interface NeoToolRegistry {
  void registerReadOnly(String name, String description, Function<JsonObject, JsonObject> handler);

  void registerAction(String name, String description, Function<JsonObject, JsonObject> handler);
}
