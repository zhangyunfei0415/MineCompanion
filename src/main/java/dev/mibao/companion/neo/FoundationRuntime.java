package dev.mibao.companion.neo;

import dev.mibao.companion.neo.contract.NeoCapabilityRegistry;
import dev.mibao.companion.neo.contract.NeoSettingsPort;
import dev.mibao.companion.neo.contract.WorkJournalPort;
import dev.mibao.companion.neo.driver.NeoDriverCoordinator;
import dev.mibao.companion.neo.driver.WakeQueue;
import dev.mibao.companion.neo.follow.NeoFollowController;
import dev.mibao.companion.neo.harness.LocalWakeTransport;
import dev.mibao.companion.neo.harness.NeoHarness;
import dev.mibao.companion.neo.logistics.NeoLogisticsEngine;
import dev.mibao.companion.neo.logistics.NeoWorkJournalService;
import dev.mibao.companion.neo.store.NeoSettingsStore;
import dev.mibao.companion.neo.store.NeoWorldStore;
import dev.mibao.companion.neo.triage.MentionTriagePolicy;
import dev.mibao.companion.neo.triage.NeoMentionTriage;
import dev.mibao.companion.neo.ui.NeoHudOverlay;
import dev.mibao.companion.neo.ui.NeoWorkbenchScreen;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.util.Util;

/**
 * Runtime coordinator wiring Wave 1 persistence, logistics, triage/driver, follow, and UI modules
 * around a dynamic world scope and the local Harness registry.
 */
public final class FoundationRuntime {
  private static final long DEFAULT_WAKE_COOLDOWN_MS = 2000L;

  private final Path configDir;
  private final NeoHarness harness;
  private final NeoCapabilityRegistry capabilityRegistry;
  private final NeoFollowController followController;
  private final Runnable stopFollow;
  private final Runnable toggleHarness;
  private final Runnable toggleWatch;
  private final BooleanSupplier watchActiveSupplier;
  private final Supplier<String> noticeSupplier;
  private final Supplier<String> rawScopeSupplier;
  private final AtomicReference<NeoWorldStore> worldStore = new AtomicReference<>();
  private final NeoSettingsStore settingsStore;
  private final NeoWorkJournalService journalService;
  private final NeoSettingsPort settingsPort;
  private final WorkJournalPort journalPort;
  private final NeoMentionTriage mentionTriage;
  private final WakeQueue wakeQueue;
  private final NeoDriverCoordinator driverCoordinator;
  private final NeoLogisticsEngine logisticsEngine;
  private volatile String activeRawScope = "";

  private FoundationRuntime(
      Path configDir,
      NeoHarness harness,
      Executor clientExecutor,
      Runnable toggleHarness,
      Runnable emergencyStop,
      Runnable toggleWatch,
      BooleanSupplier watchActiveSupplier,
      Supplier<String> noticeSupplier,
      Supplier<String> rawScopeSupplier,
      WakeQueue.Transport wakeTransport,
      NeoLogisticsEngine.Menu menuOverride,
      boolean registerFollowController) {
    this.configDir = Objects.requireNonNull(configDir, "configDir").toAbsolutePath();
    this.harness = Objects.requireNonNull(harness, "harness");
    Objects.requireNonNull(clientExecutor, "clientExecutor");
    this.toggleHarness = Objects.requireNonNull(toggleHarness, "toggleHarness");
    this.toggleWatch = Objects.requireNonNull(toggleWatch, "toggleWatch");
    this.watchActiveSupplier = Objects.requireNonNull(watchActiveSupplier, "watchActiveSupplier");
    this.noticeSupplier = Objects.requireNonNull(noticeSupplier, "noticeSupplier");
    this.rawScopeSupplier = Objects.requireNonNull(rawScopeSupplier, "rawScopeSupplier");

    this.capabilityRegistry = new NeoCapabilityRegistry();
    this.worldStore.set(new NeoWorldStore(this.configDir, "disconnected"));
    this.settingsStore =
        new NeoSettingsStore(
            this.configDir,
            this.worldStore::get,
            harness::enabled,
            this.toggleHarness,
            Objects.requireNonNull(emergencyStop, "emergencyStop"));
    this.journalService = new NeoWorkJournalService(this.worldStore::get);
    this.settingsPort = new SyncedSettingsPort();
    this.journalPort = this.journalService;

    if (registerFollowController) {
      this.followController =
          new NeoFollowController(
              () -> "API".equals(settingsPort.snapshot().driver()) || harness.enabled());
      this.stopFollow = this.followController::stop;
    } else {
      this.followController = null;
      this.stopFollow = () -> {};
    }

    this.wakeQueue = new WakeQueue(wakeTransport, DEFAULT_WAKE_COOLDOWN_MS);
    this.mentionTriage =
        new NeoMentionTriage(
            settingsPort::snapshot,
            this::isSpeakerAuthorized,
            request -> CompletableFuture.completedFuture(null),
            request -> CompletableFuture.completedFuture(null),
            clientExecutor,
            this::onMentionResult);
    this.driverCoordinator =
        new NeoDriverCoordinator(
            journalPort,
            settingsPort,
            mentionTriage,
            wakeQueue,
            this::canonicalScope);
    this.logisticsEngine =
        menuOverride == null
            ? new NeoLogisticsEngine(
                journalService,
                this::canonicalScope,
                () -> settingsPort.snapshot().driver())
            : new NeoLogisticsEngine(
                journalService,
                this::canonicalScope,
                () -> settingsPort.snapshot().driver(),
                menuOverride);

    NeoLogisticsEngine.registerTools(harness, logisticsEngine);
    driverCoordinator.register(harness, this::currentHarnessAccess);
  }

  public static FoundationRuntime createForClient(
      Path configDir,
      NeoHarness harness,
      Executor clientExecutor,
      Runnable toggleHarness,
      Runnable emergencyStop,
      Runnable toggleWatch,
      BooleanSupplier watchActiveSupplier,
      Supplier<String> noticeSupplier,
      Supplier<String> rawScopeSupplier) {
    WakeQueue.Transport wakeTransport =
        new LocalWakeTransport(configDir.resolve("harness-neo.json"), clientExecutor);
    return new FoundationRuntime(
        configDir,
        harness,
        clientExecutor,
        toggleHarness,
        emergencyStop,
        toggleWatch,
        watchActiveSupplier,
        noticeSupplier,
        rawScopeSupplier,
        wakeTransport,
        null,
        true);
  }

  static FoundationRuntime createForTesting(
      Path configDir,
      NeoHarness harness,
      Executor clientExecutor,
      Runnable toggleHarness,
      Runnable emergencyStop,
      WakeQueue.Transport wakeTransport,
      NeoLogisticsEngine.Menu menuOverride) {
    AtomicReference<FoundationRuntime> ref = new AtomicReference<>();
    FoundationRuntime runtime =
        new FoundationRuntime(
            configDir,
            harness,
            clientExecutor,
            toggleHarness,
            emergencyStop,
            () -> {},
            () -> false,
            () -> "",
            () -> {
              FoundationRuntime current = ref.get();
              return current == null ? "" : current.activeRawScope;
            },
            wakeTransport,
            menuOverride,
            false);
    ref.set(runtime);
    return runtime;
  }

  public synchronized void bindWorld(String newRawScope) {
    String clean = newRawScope == null ? "" : newRawScope.strip();
    if (clean.isEmpty()) {
      clearWorld();
      return;
    }
    this.activeRawScope = clean;
    String canonical = NeoWorldStore.canonicalWorldScope(clean);
    if (!canonical.isEmpty() && !canonical.equals(worldStore.get().scope())) {
      worldStore.set(new NeoWorldStore(configDir, canonical));
    }
    syncMembersToHarness();
  }

  public synchronized void clearWorld() {
    stopFollow.run();
    wakeQueue.reset();
    mentionTriage.reset();
    activeRawScope = "";
  }

  public void onEmergencyStop() {
    stopFollow.run();
    wakeQueue.reset();
    mentionTriage.reset();
  }

  public void tick(long nowMillis, String mode, boolean paused) {
    String scope = canonicalScope();
    if (scope.isEmpty()) return;
    mentionTriage.tick(nowMillis);
    driverCoordinator.tickWake(nowMillis, scope, mode, paused);
  }

  public boolean submitVerifiedChat(
      UUID sender,
      String senderName,
      String signedContent,
      String localPlayerName,
      Collection<String> onlinePlayers,
      long nowMillis) {
    String scope = canonicalScope();
    if (scope.isEmpty() || sender == null || isRevoked(sender)) return false;
    NeoWorldStore.Role role = roleOf(sender);
    if (role == null) role = NeoWorldStore.Role.GUEST;
    MentionTriagePolicy.Role triageRole = toTriageRole(role);
    var speaker = new NeoMentionTriage.Speaker(scope, sender, senderName == null ? "" : senderName, triageRole);
    return mentionTriage.submitVerified(speaker, signedContent, localPlayerName, onlinePlayers, nowMillis);
  }

  public NeoDriverCoordinator.Access currentHarnessAccess() {
    String scope = canonicalScope();
    if (scope.isEmpty() || !harness.enabled()) return null;
    return new NeoDriverCoordinator.Access(scope, NeoDriverCoordinator.Driver.HARNESS, "harness", null);
  }

  public NeoSettingsPort settings() {
    return settingsPort;
  }

  public WorkJournalPort journal() {
    return journalPort;
  }

  public NeoCapabilityRegistry capabilities() {
    return capabilityRegistry;
  }

  public NeoDriverCoordinator driverCoordinator() {
    return driverCoordinator;
  }

  public NeoMentionTriage mentionTriage() {
    return mentionTriage;
  }

  public NeoLogisticsEngine logisticsEngine() {
    return logisticsEngine;
  }

  public NeoFollowController followController() {
    return followController;
  }

  public String canonicalScope() {
    String scope = activeRawScope;
    if (scope == null || scope.isBlank()) {
      scope = rawScopeSupplier.get();
    }
    return NeoWorldStore.canonicalWorldScope(scope);
  }

  public NeoHudOverlay.HudState hudState(boolean watching, String detail) {
    return NeoHudOverlay.HudState.compact(canonicalScope(), watching, detail);
  }

  public NeoWorkbenchScreen.WorkbenchHost workbenchHost() {
    return new NeoWorkbenchScreen.WorkbenchHost() {
      @Override
      public String buildId() {
        return Foundation.BUILD;
      }

      @Override
      public String worldScope() {
        String raw = rawScopeSupplier.get();
        return raw == null || raw.isBlank() ? canonicalScope() : raw;
      }

      @Override
      public String harnessSummary() {
        String base =
            (harness.enabled() ? "Harness 已启用" : "Harness 待命")
                + " · 授权 "
                + settingsPort.authorizedPlayers().size()
                + " 人";
        String notice = noticeSupplier.get();
        return notice == null || notice.isBlank() ? base : base + " · " + notice;
      }

      @Override
      public boolean watchActive() {
        return watchActiveSupplier.getAsBoolean();
      }

      @Override
      public void toggleWatch() {
        toggleWatch.run();
      }

      @Override
      public void openPersonaFolder() {
        try {
          Files.createDirectories(configDir);
          Util.getPlatform().openFile(configDir.toFile());
        } catch (IOException ignored) {
        }
      }
    };
  }

  private void syncMembersToHarness() {
    NeoWorldStore current = worldStore.get();
    current.read(
        state -> {
          for (UUID member : state.members.keySet()) {
            if (!state.revoked.contains(member)) {
              harness.authorize(member);
            }
          }
          for (UUID revoked : state.revoked) {
            harness.revoke(revoked);
          }
          return null;
        });
  }

  private NeoWorldStore.Role roleOf(UUID id) {
    return worldStore.get().read(s -> s.revoked.contains(id) ? null : s.members.get(id));
  }

  private boolean isRevoked(UUID id) {
    return worldStore.get().read(s -> s.revoked.contains(id));
  }

  private boolean isSpeakerAuthorized(NeoMentionTriage.Speaker speaker) {
    String scope = canonicalScope();
    if (speaker == null || scope.isEmpty() || !scope.equals(speaker.scope()) || isRevoked(speaker.uuid())) {
      return false;
    }
    NeoWorldStore.Role stored = roleOf(speaker.uuid());
    if (stored != null && stored != NeoWorldStore.Role.GUEST) return true;
    return speaker.role() == MentionTriagePolicy.Role.GUEST && settingsPort.snapshot().allowGuestChat();
  }

  private static MentionTriagePolicy.Role toTriageRole(NeoWorldStore.Role role) {
    return switch (role) {
      case OWNER -> MentionTriagePolicy.Role.OWNER;
      case ADMIN -> MentionTriagePolicy.Role.ADMIN;
      case MEMBER -> MentionTriagePolicy.Role.MEMBER;
      case GUEST -> MentionTriagePolicy.Role.GUEST;
    };
  }

  private void onMentionResult(NeoMentionTriage.Result result) {
    if (settingsPort.snapshot().conversationMemory()) {
      try {
        settingsStore.appendDialogue(
            result.speaker().scope(),
            result.decision().intent().name(),
            result.speaker().name() + ": " + result.text());
      } catch (IOException ignored) {
      }
    }
    if (mentionTriage.evaluateActionMention(result) == NeoMentionTriage.ActionDecision.ALLOW) {
      try {
        driverCoordinator.applyMention(result);
      } catch (RuntimeException ignored) {
      }
    }
  }

  private final class SyncedSettingsPort implements NeoSettingsPort {
    @Override
    public SettingsSnapshot snapshot() {
      return settingsStore.snapshot();
    }

    @Override
    public SettingsSnapshot update(Consumer<MutableSettings> mutator) {
      return settingsStore.update(mutator);
    }

    @Override
    public String personaText() {
      return settingsStore.personaText();
    }

    @Override
    public void savePersona(String text) throws Exception {
      settingsStore.savePersona(text);
    }

    @Override
    public String preferencesText() {
      return settingsStore.preferencesText();
    }

    @Override
    public void savePreferences(String text) throws Exception {
      settingsStore.savePreferences(text);
    }

    @Override
    public HistoryView recentDialogue(int limit) {
      return settingsStore.recentDialogue(limit);
    }

    @Override
    public Set<UUID> authorizedPlayers() {
      return settingsStore.authorizedPlayers();
    }

    @Override
    public boolean authorizePlayer(UUID id) {
      boolean added = settingsStore.authorizePlayer(id);
      harness.authorize(id);
      return added;
    }

    @Override
    public boolean revokePlayer(UUID id) {
      boolean revoked = settingsStore.revokePlayer(id);
      harness.revoke(id);
      String scope = canonicalScope();
      if (!scope.isEmpty()) {
        mentionTriage.revoke(scope, id);
      }
      return revoked;
    }

    @Override
    public boolean harnessEnabled() {
      return settingsStore.harnessEnabled();
    }

    @Override
    public void toggleHarness() {
      settingsStore.toggleHarness();
    }

    @Override
    public void emergencyStop() {
      settingsStore.emergencyStop();
    }
  }
}
