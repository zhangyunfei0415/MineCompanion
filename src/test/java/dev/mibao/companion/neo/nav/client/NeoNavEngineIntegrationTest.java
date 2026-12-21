package dev.mibao.companion.neo.nav.client;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import dev.mibao.companion.BaritoneNavigation;
import dev.mibao.companion.MiningExpedition;
import dev.mibao.companion.NavigationEngine;
import dev.mibao.companion.Navigator;
import dev.mibao.companion.neo.nav.core.NavContext;
import dev.mibao.companion.neo.nav.core.NavGoal;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class NeoNavEngineIntegrationTest {

  @AfterEach
  void cleanupActiveEngine() {
    NavigationEngine active = NavigationEngine.activeEngine();
    if (active != null) {
      NavigationEngine.clearActive(active);
    }
    Navigator.registerEngine("neonav", NeoNavController::shared);
  }

  @Test
  void configuredAndRegistryCreateExternalEngineLifecycle() {
    String configured = NavigationEngine.configured();
    assertTrue("baritone".equals(configured) || "neonav".equals(configured));
    assertEquals(configured, Navigator.configuredEngine());

    AtomicInteger factoryCalls = new AtomicInteger(0);
    Navigator.registerEngine(
        "neonav",
        () -> {
          factoryCalls.incrementAndGet();
          return new NeoNavController(false, true);
        });

    NavigationEngine created = Navigator.createExternalEngine();
    assertNotNull(created);
    if ("neonav".equals(configured)) {
      assertEquals("neonav", created.id());
      assertTrue(created.available());
      assertEquals(1, factoryCalls.get());
    } else {
      assertEquals("baritone", created.id());
    }
    if (created instanceof NeoNavController neo) {
      neo.close();
    }
  }

  @Test
  void registerActiveCancelConsumeAndClearLifecycle() {
    AtomicBoolean active = new AtomicBoolean(true);
    AtomicBoolean cancelled = new AtomicBoolean(false);
    NavigationEngine activeStub =
        new NavigationEngine() {
          @Override
          public String id() {
            return "neonav";
          }

          @Override
          public boolean available() {
            return true;
          }

          @Override
          public boolean start(BlockPos target) {
            active.set(true);
            return true;
          }

          @Override
          public boolean active() {
            return active.get();
          }

          @Override
          public boolean consumeCancelled() {
            return cancelled.getAndSet(false);
          }

          @Override
          public void stop() {
            active.set(false);
            NavigationEngine.clearActive(this);
          }

          @Override
          public void cancel(String reason) {
            cancelled.set(true);
            stop();
          }

          @Override
          public JsonObject engineStatus() {
            try (NeoNavController delegate = new NeoNavController(false, true)) {
              JsonObject status = delegate.engineStatus();
              status.addProperty("active", active());
              return status;
            }
          }
        };

    NavigationEngine.registerActive(activeStub);
    assertSame(activeStub, NavigationEngine.activeEngine());
    assertTrue(NavigationEngine.anyExternalActive());

    NavigationEngine.cancelActive("test");
    assertFalse(NavigationEngine.anyExternalActive());
    assertNull(NavigationEngine.activeEngine());
    assertTrue(activeStub.consumeCancelled());
    assertFalse(activeStub.consumeCancelled());

    NavigationEngine.registerActive(activeStub);
    assertSame(activeStub, NavigationEngine.activeEngine());
    NavigationEngine.clearActive(activeStub);
    assertNull(NavigationEngine.activeEngine());
  }

  @Test
  void statusJsonFieldsForNeoNavActiveAndAfterCancel() {
    try (NeoNavController controller = new NeoNavController(false, true)) {
      assertEquals("neonav", controller.id());
      assertTrue(controller.available());
      assertTrue(controller.availableWhenForced());

      NavigationEngine.registerActive(controller);
      JsonObject status = controller.engineStatus();
      assertEquals(NavigationEngine.configured(), status.get("configured_engine").getAsString());
      assertEquals("neonav", status.get("engine").getAsString());
      assertTrue(status.get("available").getAsBoolean());
      assertFalse(status.get("active").getAsBoolean());
      assertEquals("idle", status.get("phase").getAsString());
      assertEquals(0, status.get("cursor").getAsInt());
      assertEquals(0, status.get("path_length").getAsInt());
      assertEquals(0, status.get("nodes_expanded").getAsInt());
      assertFalse(status.get("can_fly").getAsBoolean());
      assertEquals(0.6f, status.get("step_height").getAsFloat(), 1e-4f);
      assertFalse(status.get("allow_break").getAsBoolean());
      assertFalse(status.get("allow_place").getAsBoolean());

      if ("neonav".equals(NavigationEngine.configured())) {
        JsonObject globalStatus = NavigationEngine.currentStatus();
        assertEquals("neonav", globalStatus.get("engine").getAsString());
        assertFalse(globalStatus.get("allow_break").getAsBoolean());
        assertFalse(globalStatus.get("allow_place").getAsBoolean());
      }

      NavigationEngine.cancelActive("test");
      assertTrue(controller.consumeCancelled());
      assertFalse(controller.consumeCancelled());
      assertNull(NavigationEngine.activeEngine());

      JsonObject afterCancel = controller.engineStatus();
      assertEquals("cancelled", afterCancel.get("phase").getAsString());
      assertFalse(afterCancel.get("active").getAsBoolean());
      assertFalse(afterCancel.get("allow_break").getAsBoolean());
      assertFalse(afterCancel.get("allow_place").getAsBoolean());
    }
  }

  @Test
  void rejectsStartSafelyInHeadlessEnvWithoutThrowing() {
    try (NeoNavController controller = new NeoNavController(false, true)) {
      assertFalse(controller.start(new BlockPos(10, 64, 10)));
      assertFalse(controller.start(null));
      assertFalse(controller.active());
      assertNull(NavigationEngine.activeEngine());
      assertDoesNotThrow(controller::stop);
      assertDoesNotThrow(() -> controller.cancel("headless"));
      assertTrue(controller.consumeCancelled());
      assertFalse(controller.consumeCancelled());
    }

    try (NeoNavController defaultController = new NeoNavController(false)) {
      assertEquals(
          "neonav".equals(NavigationEngine.configured()), defaultController.available());
      assertTrue(defaultController.availableWhenForced());
      assertFalse(defaultController.start(new BlockPos(0, 64, 0)));
    }

    NavContext fallbackCtx = ChunkNavSnapshotBuilder.captureContext(null, null);
    assertFalse(fallbackCtx.allowBreak());
    assertFalse(fallbackCtx.allowPlace());
    assertEquals(0.6f, fallbackCtx.stepHeight(), 1e-4f);

    NavGoal.InteractStand goal =
        ChunkNavSnapshotBuilder.buildInteractStandGoal(null, null, new BlockPos(5, 64, 5), 4.5);
    assertEquals(5, goal.targetX());
    assertEquals(64, goal.targetY());
    assertEquals(5, goal.targetZ());
    assertTrue(goal.candidates().isEmpty());
  }

  @Test
  void idleStatusQueryDoesNotAllocateOrInvokeFactoryAndTerminalStatusPersists() {
    AtomicInteger factoryCalls = new AtomicInteger();
    String previousEngine = NavigationEngine.configured();
    try {
      Navigator.registerEngine(
          "neonav",
          () -> {
            factoryCalls.incrementAndGet();
            return NeoNavController.shared();
          });

      if ("neonav".equals(previousEngine)) {
        JsonObject idle = NavigationEngine.currentStatus();
        assertFalse(idle.get("active").getAsBoolean());
        assertEquals(0, factoryCalls.get(), "Idle status query must not construct a controller");
      }

      NeoNavController closedController;
      try (NeoNavController controller = new NeoNavController(false, true)) {
        closedController = controller;
        NavigationEngine.registerActive(controller);
        controller.cancel("regression_cancel");
        NavigationEngine.clearActive(controller);
      }
      assertEquals("cancelled", closedController.engineStatus().get("phase").getAsString());
      assertEquals(0, factoryCalls.get(), "Status checks must not invoke engine factory");

      if ("neonav".equals(previousEngine)) {
        JsonObject afterCancel = NavigationEngine.currentStatus();
        assertFalse(afterCancel.get("active").getAsBoolean());
        assertEquals("cancelled", afterCancel.get("phase").getAsString());
      }

      for (int i = 0; i < 100; i++) {
        try (NeoNavController cycle = new NeoNavController(false, true)) {
          assertFalse(cycle.start(new BlockPos(i, 64, 0)));
          cycle.stop();
          assertFalse(cycle.active());
        }
      }
      assertNull(NavigationEngine.activeEngine());
    } finally {
      Navigator.registerEngine("neonav", NeoNavController::shared);
      assertEquals(previousEngine, NavigationEngine.configured());
    }
  }

  @Test
  void availableMiningModesMatchesConfiguredEngine() {
    List<String> modes = MiningExpedition.availableMiningModes();
    assertTrue(modes.contains("surface"));
    assertTrue(modes.contains("vein"));
    boolean expectBaritone =
        "baritone".equals(NavigationEngine.configured()) && new BaritoneNavigation().available();
    assertEquals(expectBaritone, modes.contains("baritone"));
  }

  @Test
  void sessionHandlesGuardAgainstStaleStopsAndCurrentStatusPrefersActiveEngine() {
    AtomicBoolean active = new AtomicBoolean(true);
    AtomicBoolean cancelled = new AtomicBoolean(false);
    AtomicInteger stopCalls = new AtomicInteger(0);
    NavigationEngine stub =
        new NavigationEngine() {
          private volatile long session = 1L;
          private volatile long cancelledSession = 0L;

          @Override
          public String id() {
            return "neonav";
          }

          @Override
          public boolean available() {
            return true;
          }

          @Override
          public boolean start(BlockPos target) {
            session++;
            active.set(true);
            return true;
          }

          @Override
          public boolean active() {
            return active.get();
          }

          @Override
          public long session() {
            return session;
          }

          @Override
          public boolean consumeCancelled() {
            return cancelled.getAndSet(false);
          }

          @Override
          public boolean consumeCancelledIfSession(long expectedSession) {
            if (expectedSession != 0L && cancelledSession != expectedSession) {
              return false;
            }
            return consumeCancelled();
          }

          @Override
          public void stop() {
            stopCalls.incrementAndGet();
            active.set(false);
            session++;
            NavigationEngine.clearActive(this);
          }

          @Override
          public void cancel(String reason) {
            cancelledSession = session;
            cancelled.set(true);
            stop();
          }
        };

    long genBefore = NavigationEngine.generation();
    NavigationEngine.registerActive(stub);
    assertTrue(NavigationEngine.generation() > genBefore);

    // Active registered flight/NeoNav engine must win over build-configured baritone status
    JsonObject status = NavigationEngine.currentStatus();
    assertEquals("neonav", status.get("engine").getAsString());
    assertTrue(status.get("active").getAsBoolean());

    // Stale session stop must be ignored
    assertFalse(stub.stopIfSession(999L, "stale_holder"));
    assertTrue(stub.active());
    assertEquals(0, stopCalls.get());

    // Matching session stop succeeds
    assertTrue(stub.stopIfSession(1L, "owner_stop"));
    assertFalse(stub.active());
    assertEquals(1, stopCalls.get());

    // Session-scoped cancellation does not leak across sessions
    stub.start(new BlockPos(5, 64, 5));
    long s2 = stub.session();
    NavigationEngine.registerActive(stub);
    stub.cancel("takeover");
    assertFalse(stub.consumeCancelledIfSession(1L));
    assertTrue(stub.consumeCancelledIfSession(s2));
    assertFalse(stub.consumeCancelledIfSession(s2));

    // Navigator session handle increments monotonically and rejects stale stops
    Navigator nav = new Navigator();
    long navSession = nav.session();
    assertFalse(nav.stopIfSession(navSession + 1, "stale"));
    assertEquals(navSession, nav.session());
    assertTrue(nav.stopIfSession(navSession, "current"));
    assertTrue(nav.session() > navSession);
  }

  @Test
  void worldMovementBlocksTextOverlayAndUsesAnAdditiveSneakSample() {
    assertTrue(Navigator.acceptsWorldMovement(false, true, true));
    assertFalse(Navigator.acceptsWorldMovement(true, true, true));
    assertFalse(Navigator.acceptsWorldMovement(false, true, false));
    assertFalse(Navigator.acceptsWorldMovement(false, false, true));

    var input = new net.minecraft.client.player.ClientInput();
    input.keyPresses = new net.minecraft.world.entity.player.Input(false, false, false, false, false, true, false); // Vanilla sample from physical Shift or Toggle Sneak.
    Navigator.addSneakIntent(input, false);
    assertTrue(input.keyPresses.shift());
    input.keyPresses = net.minecraft.world.entity.player.Input.EMPTY; // A new vanilla sample after release.
    Navigator.addSneakIntent(input, true);
    assertTrue(input.keyPresses.shift());
    input.keyPresses = net.minecraft.world.entity.player.Input.EMPTY; // A new vanilla sample after revoking AI sneak.
    Navigator.addSneakIntent(input, false);
    assertFalse(input.keyPresses.shift());
  }

  @Test
  void strictFlightAuthorizationRejectsBareSurvivalAndRequiresAuthoritativeCapability() {
    assertFalse(ChunkNavSnapshotBuilder.hasFlightCapability(null));
    assertFalse(ChunkNavSnapshotBuilder.hasAuthoritativeFlight(false, false, false, false, 0.0));
    assertTrue(ChunkNavSnapshotBuilder.hasAuthoritativeFlight(false, true, false, false, 0.0));
    assertTrue(ChunkNavSnapshotBuilder.hasAuthoritativeFlight(false, false, true, false, 0.0));
    assertTrue(ChunkNavSnapshotBuilder.hasAuthoritativeFlight(false, false, false, true, 0.0));
    assertTrue(ChunkNavSnapshotBuilder.hasAuthoritativeFlight(false, false, false, false, 1.0));
    assertFalse(ChunkNavSnapshotBuilder.hasAuthoritativeFlight(true, true, true, true, 1.0));
  }
}
