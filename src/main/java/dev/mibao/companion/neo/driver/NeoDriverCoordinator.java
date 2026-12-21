package dev.mibao.companion.neo.driver;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mibao.companion.neo.contract.NeoSettingsPort;
import dev.mibao.companion.neo.contract.NeoToolRegistry;
import dev.mibao.companion.neo.contract.WorkJournalPort;
import dev.mibao.companion.neo.contract.WorkJournalPort.WorkOrder;
import dev.mibao.companion.neo.triage.MentionTriagePolicy.Decision;
import dev.mibao.companion.neo.triage.MentionTriagePolicy.Role;
import dev.mibao.companion.neo.triage.NeoMentionTriage;
import dev.mibao.companion.neo.triage.NeoMentionTriage.ActionDecision;
import dev.mibao.companion.neo.triage.NeoMentionTriage.Result;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** A shared synchronization point for API and Harness journal operations. */
public final class NeoDriverCoordinator {
  public enum Driver { API, HARNESS }

  /** Supplied by the authenticated caller/session, never decoded from tool arguments. */
  public record Access(String scope, Driver driver, String owner, Result mention) {
    public Access {
      if (scope == null || scope.isBlank() || owner == null || owner.isBlank()) {
        throw new IllegalArgumentException("Missing driver scope or owner");
      }
      Objects.requireNonNull(driver);
    }
  }

  public record WakeEvent(String mentionId, String serverInstance, long epoch) {
    public WakeEvent {
      if (mentionId == null || mentionId.isBlank() || serverInstance == null || serverInstance.isBlank()) {
        throw new IllegalArgumentException("Missing published Harness event identity");
      }
    }
  }

  /** Optional journal capability. Implementations persist the edit against this exact order
   * and generation in one operation, including any change to count, destination or constraints. */
  public interface AmendmentPort extends WorkJournalPort {
    WorkOrder amend(WorkOrder expected, UUID actor, Decision amendment);
  }

  private static final Gson GSON = new Gson();
  private final WorkJournalPort journal;
  private final NeoSettingsPort settings;
  private final NeoMentionTriage triage;
  private final WakeQueue wake;
  private final Supplier<String> currentScope;
  private final WeakHashMap<Result, WorkOrder> applied = new WeakHashMap<>();
  private String wakeScope;

  public NeoDriverCoordinator(WorkJournalPort journal, NeoSettingsPort settings,
      NeoMentionTriage triage, WakeQueue wake, Supplier<String> currentScope) {
    this.journal = Objects.requireNonNull(journal);
    this.settings = Objects.requireNonNull(settings);
    this.triage = Objects.requireNonNull(triage);
    this.wake = Objects.requireNonNull(wake);
    this.currentScope = Objects.requireNonNull(currentScope);
  }

  public void register(NeoToolRegistry tools, Supplier<Access> authenticatedHarness) {
    tools.registerReadOnly("work_journal", "List work in the authenticated world scope",
        args -> list(harnessAccess(authenticatedHarness), args));
    tools.registerAction("claim_work", "Claim scoped work at the observed claim_generation",
        args -> orderView(claim(harnessAccess(authenticatedHarness), text(args, "work_id"),
            number(args, "claim_generation", 0))));
    tools.registerAction("complete_mention_task", "Close claimed work at its current claim_generation",
        args -> {
          String id = text(args, "task_id");
          return orderView(complete(harnessAccess(authenticatedHarness),
              id.isBlank() ? text(args, "work_id") : id, number(args, "claim_generation", 0),
              text(args, "outcome"), text(args, "summary")));
        });
  }

  private static Access harnessAccess(Supplier<Access> supplier) {
    Access access = supplier.get();
    if (access == null || access.driver() != Driver.HARNESS) throw rejected("NO_HARNESS_SESSION");
    return access;
  }

  public JsonObject list(Access access, JsonObject args) {
    synchronized (journal) {
      requireDriver(access);
      String requestedScope = text(args, "world_scope");
      if (!requestedScope.isBlank() && !access.scope().equals(requestedScope)) throw rejected("WORLD_SCOPE_MISMATCH");
      String player = access.mention() == null ? text(args, "player")
          : access.mention().speaker().uuid().toString();
      int offset = (int) Math.clamp(number(args, "offset", 0), 0, Integer.MAX_VALUE);
      int limit = (int) Math.clamp(number(args, "limit", 25), 1, 100);
      var rows = new JsonArray();
      for (WorkOrder order : journal.list(access.scope(), player, text(args, "status"), offset, limit)) {
        if (inScope(order, access.scope())
            && (access.mention() == null || player.equals(order.senderUuid()))) {
          rows.add(orderView(order));
        }
      }
      var out = new JsonObject();
      out.addProperty("world_scope", access.scope());
      out.add("orders", rows);
      return out;
    }
  }

  /** Both drivers call this same check-and-claim operation. A different driver's claim can only
   * be transferred after the selected driver changes and the exact old generation is supplied. */
  public WorkOrder claim(Access access, String workId, long expectedGeneration) {
    synchronized (journal) {
      requireMutation(access);
      WorkOrder before = openOrder(access.scope(), workId);
      requireMentionOwner(access, before);
      if (before.claimGeneration() != expectedGeneration) throw rejected("WORK_CLAIM_SUPERSEDED");
      boolean claimed = before.claimOwner() != null && !before.claimOwner().isBlank();
      if (claimed && access.driver().name().equals(before.driver())) {
        if (!access.owner().equals(before.claimOwner())) throw rejected("WORK_ALREADY_CLAIMED");
        return before;
      }
      // Port implementations must atomically move the claim and advance its stored generation.
      WorkOrder after = journal.claim(workId, access.scope(), access.owner(), access.driver().name());
      if (!inScope(after, access.scope()) || !workId.equals(after.workId())
          || !access.owner().equals(after.claimOwner()) || !access.driver().name().equals(after.driver())
          || after.claimGeneration() <= expectedGeneration) throw rejected("INVALID_CLAIM_RECEIPT");
      return after;
    }
  }

  public WorkOrder complete(Access access, String workId, long generation, String outcome, String summary) {
    return withClaim(access, workId, generation, () -> {
      String requested = outcome == null || outcome.isBlank() ? "COMPLETED" : outcome.toUpperCase(Locale.ROOT);
      if (!Set.of("COMPLETED", "FAILED", "CANCELLED").contains(requested)) throw rejected("INVALID_OUTCOME");
      return journal.complete(workId, access.owner(), generation, requested, summary);
    });
  }

  /** Use for claimed synchronous mutations, so validation and dispatch cannot straddle a handoff. */
  public <T> T withClaim(Access access, String workId, long generation, Supplier<T> mutation) {
    synchronized (journal) {
      requireMutation(access);
      WorkOrder order = openOrder(access.scope(), workId);
      requireMentionOwner(access, order);
      if (generation <= 0 || generation != order.claimGeneration()
          || !access.driver().name().equals(order.driver())
          || !access.owner().equals(order.claimOwner())) throw rejected("WORK_CLAIM_SUPERSEDED");
      return mutation.get();
    }
  }

  /** Handles admitted player work. Read-only, social and guest mentions cannot write the journal. */
  public WorkOrder applyMention(Result mention) {
    synchronized (journal) {
      if (triage.evaluateActionMention(mention) != ActionDecision.ALLOW) throw rejected("MENTION_SANDBOX");
      var speaker = mention.speaker();
      requireCurrentScope(speaker.scope());
      WorkOrder previous = applied.get(mention);
      if (previous != null) return previous;
      Decision result = mention.decision();
      String driver = settings.snapshot().driver();
      if (!"API".equals(driver) && !"HARNESS".equals(driver)) throw rejected("DRIVER_INACTIVE");
      WorkOrder changed = switch (result.intent()) {
        case CREATE_ORDER -> {
          var draft = result.order();
          String text = mention.text();
          // Keep the original request including constraints even when the model's summary omits them.
          if (draft != null && !draft.summary().isBlank() && !text.equals(draft.summary())) {
            text += "\n" + draft.summary();
          }
          yield journal.createOrder(speaker.scope(), speaker.uuid().toString(), speaker.name(),
              speaker.role().name(), text, draft == null ? "" : draft.item(),
              draft == null ? 0 : draft.count(), driver);
        }
        case CANCEL_ORDER -> {
          WorkOrder order = resolveTarget(mention);
          yield journal.cancel(order.workId(), speaker.uuid().toString(), privileged(speaker.role()), mention.text());
        }
        case AMEND_ORDER -> {
          WorkOrder order = resolveTarget(mention);
          if (!(journal instanceof AmendmentPort editor)) throw rejected("AMEND_NOT_SUPPORTED");
          yield editor.amend(order, speaker.uuid(), result);
        }
        default -> throw rejected("MENTION_SANDBOX");
      };
      if (!inScope(changed, speaker.scope())) throw rejected("INVALID_MENTION_RECEIPT");
      applied.put(mention, changed);
      triage.rememberWork(mention, WorkJournalPort.isTerminal(changed.state()) ? "" : changed.workId());
      return changed;
    }
  }

  private WorkOrder resolveTarget(Result mention) {
    String explicit = mention.decision().targetWorkId();
    var speaker = mention.speaker();
    String sender = speaker.uuid().toString();
    if (explicit != null && !explicit.isBlank()) {
      WorkOrder order = openOrder(speaker.scope(), explicit);
      if (!sender.equals(order.senderUuid()) && !privileged(speaker.role())) throw rejected("WORK_PLAYER_MISMATCH");
      return order;
    }
    // Implicit references may only select the issuing player's latest open order.
    return journal.list(speaker.scope(), sender, "", 0, 100).stream()
        .filter(order -> inScope(order, speaker.scope()) && sender.equals(order.senderUuid())
            && !WorkJournalPort.isTerminal(order.state()))
        .max(java.util.Comparator.comparingLong(WorkOrder::updatedAt))
        .orElseThrow(() -> rejected("WORK_NOT_FOUND"));
  }

  /** Queue only a published event for this player's current, still-authorized scope. */
  public void enqueueWake(Result mention, WakeEvent event, String mode, boolean paused,
      Predicate<Result> stillVisibleInHarness) {
    var config = settings.snapshot();
    if (!WakeQueue.isWakeEligible(settings.harnessEnabled() && config.harnessWakeEnabled(),
        config.driver(), mode, paused) || config.harnessWakeUrl() == null || config.harnessWakeUrl().isBlank()
        || !stillVisibleInHarness.test(mention)) return;
    String scope = mention.speaker().scope();
    if (!scope.equals(currentScope.get())) return;
    setWakeScope(scope);
    var payload = new JsonObject();
    payload.addProperty("event", "player_mention");
    payload.addProperty("scope", scope);
    payload.addProperty("mention_id", event.mentionId());
    payload.addProperty("server_instance", event.serverInstance());
    payload.addProperty("epoch", event.epoch());
    wake.enqueue(scope + "/" + mention.speaker().uuid(), payload,
        () -> stillVisibleInHarness.test(mention));
  }

  public void tickWake(long nowMillis, String scope, String mode, boolean paused) {
    setWakeScope(scope);
    var config = settings.snapshot();
    wake.tick(nowMillis, config.harnessWakeUrl(), scope != null && !scope.isBlank()
        && WakeQueue.isWakeEligible(settings.harnessEnabled() && config.harnessWakeEnabled(),
            config.driver(), mode, paused));
  }

  private void setWakeScope(String scope) {
    if (!Objects.equals(wakeScope, scope)) wake.reset();
    wakeScope = scope;
  }

  private void requireDriver(Access access) {
    if (access == null || !access.driver().name().equals(settings.snapshot().driver())
        || access.driver() == Driver.HARNESS && !settings.harnessEnabled()) throw rejected("DRIVER_INACTIVE");
    requireCurrentScope(access.scope());
    if (access.mention() != null && !access.scope().equals(access.mention().speaker().scope())) {
      throw rejected("WORLD_SCOPE_MISMATCH");
    }
    if (access.mention() != null
        && triage.evaluateActionMention(access.mention()) == ActionDecision.STALE_OR_CLOSED) {
      throw rejected("MENTION_STALE_OR_CLOSED");
    }
  }

  private void requireCurrentScope(String scope) {
    if (!scope.equals(currentScope.get())) throw rejected("WORLD_SCOPE_MISMATCH");
  }

  private void requireMutation(Access access) {
    requireDriver(access);
    if (access.mention() != null && triage.evaluateActionMention(access.mention()) != ActionDecision.ALLOW) {
      throw rejected("MENTION_SANDBOX");
    }
  }

  private static void requireMentionOwner(Access access, WorkOrder order) {
    if (access.mention() != null && !access.mention().speaker().uuid().toString().equals(order.senderUuid())) {
      throw rejected("WORK_PLAYER_MISMATCH");
    }
  }

  private WorkOrder openOrder(String scope, String id) {
    WorkOrder order = id == null || id.isBlank() ? null : journal.byId(id);
    if (order == null || !id.equals(order.workId())) throw rejected("WORK_NOT_FOUND");
    if (!inScope(order, scope)) throw rejected("WORLD_SCOPE_MISMATCH");
    if (WorkJournalPort.isTerminal(order.state())) throw rejected("WORK_ALREADY_CLOSED");
    return order;
  }

  private static boolean inScope(WorkOrder order, String scope) {
    return order != null && scope.equals(order.worldScope());
  }

  private static boolean privileged(Role role) {
    return role == Role.OWNER || role == Role.ADMIN;
  }

  private static IllegalArgumentException rejected(String message) {
    return new IllegalArgumentException(message);
  }

  private JsonObject orderView(WorkOrder order) {
    var out = new JsonObject();
    out.addProperty("work_id", order.workId());
    out.addProperty("world_scope", order.worldScope());
    out.addProperty("sender_uuid", order.senderUuid());
    out.addProperty("sender_name", order.senderName());
    out.addProperty("text", order.text());
    out.addProperty("state", order.state());
    out.addProperty("driver", order.driver());
    out.addProperty("claim_generation", order.claimGeneration());
    out.addProperty("requested_outcome", order.requestedOutcome());
    out.add("progress", GSON.toJsonTree(journal.progressOf(order)));
    return out;
  }

  private static String text(JsonObject args, String key) {
    if (args == null || !args.has(key) || args.get(key).isJsonNull()) return "";
    if (!args.get(key).isJsonPrimitive() || !args.get(key).getAsJsonPrimitive().isString()) {
      throw rejected("INVALID_" + key.toUpperCase(Locale.ROOT));
    }
    return args.get(key).getAsString().strip();
  }

  private static long number(JsonObject args, String key, long fallback) {
    if (args == null || !args.has(key)) return fallback;
    try {
      return Long.parseLong(textNumber(args, key));
    } catch (NumberFormatException invalid) {
      throw rejected("INVALID_" + key.toUpperCase(Locale.ROOT));
    }
  }

  private static String textNumber(JsonObject args, String key) {
    var value = args.get(key);
    return value.isJsonPrimitive() ? value.getAsString() : "";
  }
}
