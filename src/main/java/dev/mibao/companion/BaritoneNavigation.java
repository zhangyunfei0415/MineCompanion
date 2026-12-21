package dev.mibao.companion;

import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;

/** Inert Baritone stub for the NeoNavigator-only NeoForge 26.2 build. */
public final class BaritoneNavigation implements NavigationEngine {
  public static void stopIfInputBlocked() {}

  @Override
  public String id() {
    return "baritone";
  }

  @Override
  public boolean available() {
    return false;
  }

  @Override
  public boolean start(BlockPos target) {
    return false;
  }

  @Override
  public boolean active() {
    return false;
  }

  @Override
  public void stop() {}

  static void clearAerialAbort() {}

  static boolean isAerialAbortActive() {
    return false;
  }

  static String consumeAerialAbort() {
    return "";
  }

  public static void guardAerial() {}

  public static void cancelActive(String reason) {}

  @Override
  public void cancel(String reason) {}

  @Override
  public boolean consumeCancelled() {
    return false;
  }

  static boolean externalActive() {
    return false;
  }

  @Override
  public JsonObject engineStatus() {
    return status();
  }

  public static JsonObject status() {
    JsonObject result = new JsonObject();
    result.addProperty("configured_engine", NavigationEngine.configured());
    result.addProperty("engine", "baritone");
    result.addProperty("available", false);
    result.addProperty("active", false);
    result.addProperty("allow_break", false);
    result.addProperty("allow_place", false);
    result.addProperty("detail", "neonav_only_build");
    return result;
  }
}
