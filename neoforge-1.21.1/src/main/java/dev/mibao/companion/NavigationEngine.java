package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.core.BlockPos;

/** Pluggable external navigation backend seam (Edition 1: Baritone; Edition 2: NeoNavigator). */
public interface NavigationEngine {
  AtomicReference<NavigationEngine> ACTIVE = new AtomicReference<>();
  AtomicReference<JsonObject> LAST_STATUS = new AtomicReference<>();
  /** Monotonic count of registerActive() calls; lets holders tell newer navigation from older. */
  AtomicLong GENERATION = new AtomicLong();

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

  /**
   * Handle of the navigation task currently owned by this engine. Zero means the engine does not
   * support session handles (stops then apply unconditionally).
   */
  default long session() {
    return 0L;
  }

  /**
   * Stops only when {@code expectedSession} still identifies the running task, so a stale holder
   * can never cancel a newer navigation. A zero handle falls back to an unconditional stop.
   */
  default boolean stopIfSession(long expectedSession, String reason) {
    if (expectedSession != 0L && session() != expectedSession) return false;
    stop();
    return true;
  }

  /** Session-aware variant of {@link #consumeCancelled()}; zero consumes unconditionally. */
  default boolean consumeCancelledIfSession(long expectedSession) {
    return consumeCancelled();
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
      GENERATION.incrementAndGet();
      NavigationEngine prev = ACTIVE.getAndSet(engine);
      if (prev != null && prev != engine) {
        try {
          prev.cancel("replaced_by_new_navigation");
        } catch (RuntimeException | LinkageError ignored) {
        }
      }
    }
  }

  static void recordStatus(JsonObject status) {
    if (status != null) {
      LAST_STATUS.set(status.deepCopy());
    }
  }

  static void clearActive(NavigationEngine engine) {
    if (engine != null) {
      if (ACTIVE.get() == engine) {
        try {
          recordStatus(engine.engineStatus());
        } catch (RuntimeException | LinkageError ignored) {
        }
      }
      ACTIVE.compareAndSet(engine, null);
    }
  }

  static long generation() {
    return GENERATION.get();
  }

  static NavigationEngine activeEngine() {
    return ACTIVE.get();
  }

  static void cancelActive(String reason) {
    NavigationEngine current = ACTIVE.getAndSet(null);
    if (current != null && !(current instanceof BaritoneNavigation)) {
      try {
        current.cancel(reason);
        recordStatus(current.engineStatus());
      } catch (RuntimeException | LinkageError ignored) {
      }
    }
    BaritoneNavigation.cancelActive(reason);
  }

  static void guardAerial() {
    BaritoneNavigation.guardAerial();
    dev.mibao.companion.neo.nav.client.NeoNavController.guardAerialIfActive();
  }

  static boolean isAerialAbortActive() {
    return BaritoneNavigation.isAerialAbortActive()
        || dev.mibao.companion.neo.nav.client.NeoNavController.isAerialAbortActive();
  }

  static String consumeAerialAbort() {
    String b = BaritoneNavigation.consumeAerialAbort();
    if (!b.isEmpty()) return b;
    return dev.mibao.companion.neo.nav.client.NeoNavController.consumeAerialAbort();
  }

  static void clearAerialAbort() {
    BaritoneNavigation.clearAerialAbort();
    dev.mibao.companion.neo.nav.client.NeoNavController.clearAerialAbort();
  }

  static boolean anyExternalActive() {
    if (BaritoneNavigation.externalActive()) return true;
    NavigationEngine current = ACTIVE.get();
    return current != null && current.active();
  }

  static JsonObject currentStatus() {
    // The registered owner wins over the build-configured backend: a flight engine can be active
    // on a Baritone build, and a Baritone owner reports its own status.
    NavigationEngine current = ACTIVE.get();
    if (current != null) {
      JsonObject s = current.engineStatus();
      recordStatus(s);
      return s;
    }
    if ("baritone".equals(configured())) {
      return BaritoneNavigation.status();
    }
    JsonObject recorded = LAST_STATUS.get();
    if (recorded != null) {
      JsonObject copy = recorded.deepCopy();
      copy.addProperty("active", false);
      return copy;
    }
    var out = new JsonObject();
    out.addProperty("configured_engine", configured());
    out.addProperty("engine", configured());
    out.addProperty("available", "neonav".equals(configured()));
    out.addProperty("active", false);
    out.addProperty("phase", "idle");
    out.addProperty("allow_break", "baritone".equals(configured()) && NavigationPermissions.canBreak());
    out.addProperty("allow_place", "baritone".equals(configured()) && NavigationPermissions.canPlace());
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
