package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.core.BlockPos;

/** Pluggable external navigation backend seam (Edition 1: Baritone; Edition 2: NeoNavigator). */
public interface NavigationEngine {
  AtomicReference<NavigationEngine> ACTIVE = new AtomicReference<>();

  NavigationEngine NONE =
      new NavigationEngine() {
        @Override
        public String id() {
          return "local";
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
        public boolean consumeCancelled() {
          return false;
        }

        @Override
        public void stop() {}
      };

  String id();

  boolean available();

  boolean start(BlockPos target);

  boolean active();

  boolean consumeCancelled();

  void stop();

  default void cancel(String reason) {
    stop();
  }

  default JsonObject engineStatus() {
    var out = new JsonObject();
    out.addProperty("configured_engine", configured());
    out.addProperty("engine", id());
    out.addProperty("available", available());
    out.addProperty("active", active());
    return out;
  }

  static void registerActive(NavigationEngine engine) {
    if (engine != null && engine != NONE) {
      ACTIVE.set(engine);
    }
  }

  static void clearActive(NavigationEngine engine) {
    if (engine != null) {
      ACTIVE.compareAndSet(engine, null);
    }
  }

  static NavigationEngine activeEngine() {
    return ACTIVE.get();
  }

  static void cancelActive(String reason) {
    NavigationEngine current = ACTIVE.get();
    if (current != null && !(current instanceof BaritoneNavigation)) {
      try {
        current.cancel(reason);
      } catch (RuntimeException | LinkageError ignored) {
      }
    }
    BaritoneNavigation.cancelActive(reason);
  }

  static boolean anyExternalActive() {
    if (BaritoneNavigation.externalActive()) return true;
    NavigationEngine current = ACTIVE.get();
    return current != null && current.active();
  }

  static JsonObject currentStatus() {
    if ("baritone".equals(configured())) {
      return BaritoneNavigation.status();
    }
    NavigationEngine current = ACTIVE.get();
    if (current != null) {
      return current.engineStatus();
    }
    NavigationEngine created = Navigator.createExternalEngine();
    if (created != null && created != NONE) {
      return created.engineStatus();
    }
    var out = new JsonObject();
    out.addProperty("configured_engine", configured());
    out.addProperty("available", false);
    out.addProperty("backend", "unregistered");
    out.addProperty("allow_break", NavigationPermissions.canBreak());
    out.addProperty("allow_place", NavigationPermissions.canPlace());
    return out;
  }

  /**
   * Resolves the build-configured navigation engine ("baritone" or "neonav"). Uses
   * BuildInfo.navEngine() if present, falling back to /minecompanion-build.properties.
   */
  static String configured() {
    try {
      Object v = BuildInfo.class.getMethod("navEngine").invoke(null);
      if (v instanceof String s && !s.isBlank()) {
        return s.trim().toLowerCase(java.util.Locale.ROOT);
      }
    } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
      // BuildInfo.navEngine() may not be present; fall through to resource properties.
    }
    try (var input = BuildInfo.class.getResourceAsStream("/minecompanion-build.properties")) {
      if (input != null) {
        var props = new java.util.Properties();
        props.load(input);
        String v = props.getProperty("navEngine", "baritone");
        if (v != null && !v.isBlank() && !v.startsWith("${")) {
          return v.trim().toLowerCase(java.util.Locale.ROOT);
        }
      }
    } catch (java.io.IOException | RuntimeException ignored) {
    }
    return "baritone";
  }
}
