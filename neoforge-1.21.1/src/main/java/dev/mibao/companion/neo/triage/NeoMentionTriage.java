package dev.mibao.companion.neo.triage;

import com.google.gson.JsonObject;
import dev.mibao.companion.neo.contract.NeoSettingsPort;
import dev.mibao.companion.neo.triage.MentionTriagePolicy.Decision;
import dev.mibao.companion.neo.triage.MentionTriagePolicy.Intent;
import dev.mibao.companion.neo.triage.MentionTriagePolicy.Role;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Owner-thread state machine. Only verified player chat belongs at the submission boundary. */
public final class NeoMentionTriage {
  public static final int DEFAULT_FOLLOWUP_SECONDS = 90;
  private static final long BURST_MILLIS = 1000;
  private static final int MAX_CONVERSATIONS = 256;

  public record Speaker(String scope, UUID uuid, String name, Role role) {
    public Speaker {
      if (scope == null || scope.isBlank()) throw new IllegalArgumentException("Missing world scope");
      Objects.requireNonNull(uuid);
      Objects.requireNonNull(role);
    }
  }

  public record Result(Speaker speaker, long playerSeq, String text, Decision decision) {}

  /** The provider adapter must honor the requested JSON, token limit, thinking and tool settings. */
  public record ModelRequest(String profileId, String system, String user) {
    public int maxTokens() { return 320; }
    public boolean jsonObject() { return true; }
    public boolean thinkingEnabled() { return false; }
    public List<String> tools() { return List.of(); }
  }

  @FunctionalInterface
  public interface Model {
    CompletableFuture<String> classify(ModelRequest request);
  }

  public enum ActionDecision { ALLOW, READ_ONLY, GUEST_SANDBOX, STALE_OR_CLOSED }

  private record Key(String scope, UUID player) {}
  private record Burst(Speaker speaker, long seq, long due, String raw, String text, boolean followup,
                       String question, String draft, String relatedWork) {}

  private static final class Dialogue {
    long seq;
    long followupAt;
    boolean open;
    String question = "";
    String draft = "";
    String work = "";
    Burst burst;
    Result result;
  }

  private final Supplier<NeoSettingsPort.SettingsSnapshot> settings;
  private final Predicate<Speaker> stillAuthorized;
  private final Model main;
  private final Model decision;
  private final Executor owner;
  private final Consumer<Result> onResult;
  private final LinkedHashMap<Key, Dialogue> dialogues = new LinkedHashMap<>(16, 0.75f, true);
  private long sequence;
  private long now;

  public NeoMentionTriage(Supplier<NeoSettingsPort.SettingsSnapshot> settings,
      Predicate<Speaker> stillAuthorized, Model main, Model decision, Executor owner,
      Consumer<Result> onResult) {
    this.settings = Objects.requireNonNull(settings);
    this.stillAuthorized = Objects.requireNonNull(stillAuthorized);
    this.main = main;
    this.decision = decision;
    this.owner = Objects.requireNonNull(owner);
    this.onResult = Objects.requireNonNull(onResult);
  }

  public boolean submitVerified(Speaker speaker, String raw, String localPlayerName,
      Collection<String> onlinePlayerNames, long nowMillis) {
    now = nowMillis;
    if (raw == null || raw.isBlank() || !stillAuthorized.test(speaker)) return false;
    var config = settings.get();
    if (speaker.role() == Role.GUEST && !config.allowGuestChat()) return false;
    List<String> aliases = new ArrayList<>();
    aliases.add(config.name());
    aliases.add(localPlayerName);
    if (config.mentionAliases() != null) {
      aliases.addAll(List.of(config.mentionAliases().split("[,，;；]")));
    }
    var mention = MentionTriagePolicy.extract(raw, aliases, onlinePlayerNames);
    if (mention != null && mention.quoted()) return false;
    var key = key(speaker);
    var previous = dialogues.get(key);
    int window = normalizeFollowupSeconds(config.mentionFollowupSeconds());
    boolean merge = config.mentionBurstMerge() && previous != null && previous.burst != null
        && nowMillis < previous.burst.due() && previous.burst.speaker().role() == speaker.role();
    boolean followup = mention == null && previous != null && previous.open && window > 0
        && nowMillis - previous.followupAt < window * 1000L && nowMillis >= previous.followupAt
        && previous.result != null && previous.result.speaker().role() == speaker.role();
    if (mention == null && ((!merge && !followup) || raw.matches("(?s).*[@＠].*"))) return false;
    String text = MentionTriagePolicy.clean(mention == null ? raw : mention.body(), 320);
    if (text.isBlank() || MentionTriagePolicy.safeChat(text).isBlank()) return false;
    var state = dialogues.computeIfAbsent(key, ignored -> new Dialogue());
    if (dialogues.size() > MAX_CONVERSATIONS) dialogues.pollFirstEntry();
    long seq = ++sequence;
    state.seq = seq;
    state.result = null;
    var batch = new Burst(speaker, seq, nowMillis + (config.mentionBurstMerge() ? BURST_MILLIS : 0),
        raw, text, followup, followup ? state.question : "", followup ? state.draft : "", state.work);
    if (merge) {
      var old = state.burst;
      batch = new Burst(speaker, seq, old.due(), MentionTriagePolicy.clean(old.raw() + "\n" + raw, 640),
          MentionTriagePolicy.clean(old.text() + "，" + text, 320), old.followup(),
          old.question(), old.draft(), old.relatedWork());
    }
    state.open = false;
    state.burst = batch;
    if (!config.mentionBurstMerge()) tick(nowMillis);
    return true;
  }

  public void tick(long nowMillis) {
    now = nowMillis;
    var due = new ArrayList<Burst>();
    for (var state : dialogues.values()) {
      if (state.burst != null && nowMillis >= state.burst.due()) {
        due.add(state.burst);
        state.burst = null;
      }
    }
    for (Burst batch : due) {
      if (!eligible(batch.speaker(), batch.seq())) continue;
      classify(batch, settings.get()).thenAcceptAsync(result -> publish(batch, result), owner);
    }
  }

  public void reset() {
    dialogues.clear();
  }

  public void revoke(String scope, UUID player) {
    dialogues.remove(new Key(scope, player));
  }

  /** Called by the order handler after the journal accepts a create, amend or cancellation. */
  public void rememberWork(Result result, String workId) {
    if (!eligible(result.speaker(), result.playerSeq())) return;
    var state = dialogues.get(key(result.speaker()));
    if (state.result == result) state.work = workId == null ? "" : workId;
  }

  public ActionDecision evaluateActionMention(Result result) {
    if (result == null || !eligible(result.speaker(), result.playerSeq())
        || dialogues.get(key(result.speaker())).result != result) return ActionDecision.STALE_OR_CLOSED;
    return evaluateActionMention(result.speaker().role(), result.decision().intent());
  }

  public static ActionDecision evaluateActionMention(Role role, Intent intent) {
    if (role == null || intent == null || intent == Intent.IGNORED) return ActionDecision.STALE_OR_CLOSED;
    if (role == Role.GUEST) return ActionDecision.GUEST_SANDBOX;
    return switch (intent) {
      case CREATE_ORDER, AMEND_ORDER, CANCEL_ORDER -> ActionDecision.ALLOW;
      default -> ActionDecision.READ_ONLY;
    };
  }

  public static int normalizeFollowupSeconds(int seconds) {
    return seconds == 0 || seconds >= 15 && seconds <= 3600 ? seconds : DEFAULT_FOLLOWUP_SECONDS;
  }

  private boolean eligible(Speaker speaker, long seq) {
    var state = dialogues.get(key(speaker));
    return state != null && state.seq == seq && stillAuthorized.test(speaker)
        && (speaker.role() != Role.GUEST || settings.get().allowGuestChat());
  }

  private static Key key(Speaker speaker) {
    return new Key(speaker.scope(), speaker.uuid());
  }

  private void publish(Burst batch, Decision chosen) {
    if (!eligible(batch.speaker(), batch.seq())) return;
    var state = dialogues.get(key(batch.speaker()));
    if (chosen.intent() == Intent.IGNORED) return;
    state.open = chosen.intent() == Intent.NEED_CLARIFY;
    state.followupAt = now;
    state.question = state.open ? chosen.question() : "";
    state.draft = state.open
        ? (chosen.order() == null || chosen.order().summary().isBlank()
            ? (batch.draft().isBlank() ? batch.text() : batch.draft() + "，" + batch.text())
            : chosen.order().summary()) : "";
    state.draft = MentionTriagePolicy.clean(state.draft, 320);
    var result = new Result(batch.speaker(), batch.seq(), batch.text(), chosen);
    state.result = result;
    onResult.accept(result);
  }

  private CompletableFuture<Decision> classify(Burst batch, NeoSettingsPort.SettingsSnapshot config) {
    var fallback = MentionTriagePolicy.rules(batch.text(), false, batch.draft(), batch.relatedWork());
    String mode = config.mentionJudgeMode() == null ? "MAIN_FIRST"
        : config.mentionJudgeMode().strip().toUpperCase(Locale.ROOT);
    if ("RULES_ONLY".equals(mode)) return CompletableFuture.completedFuture(fallback);
    var payload = new JsonObject();
    payload.addProperty("bot_name", MentionTriagePolicy.clean(config.name(), 32));
    payload.addProperty("sender", MentionTriagePolicy.clean(batch.speaker().name(), 32));
    payload.addProperty("role", batch.speaker().role().name());
    payload.addProperty("raw_message", MentionTriagePolicy.clean(batch.raw(), 640));
    payload.addProperty("extracted_text", batch.text());
    payload.addProperty("is_followup", batch.followup());
    payload.addProperty("pending_question", batch.question());
    payload.addProperty("pending_draft", batch.draft());
    payload.addProperty("related_work_id", batch.relatedWork());
    String user = payload.toString();
    var mainRequest = new ModelRequest(config.activeMainProfileId(), MentionTriagePolicy.SYSTEM_PROMPT, user);
    var decisionRequest = new ModelRequest(config.activeDecisionProfileId(), MentionTriagePolicy.SYSTEM_PROMPT, user);
    boolean decisionFirst = "DECISION_FIRST".equals(mode);
    var primary = decisionFirst ? attempt(decision, decisionRequest, "decision_model")
        : attempt(main, mainRequest, "main_model");
    return primary.thenComposeAsync(result -> {
      if (result != null || !eligible(batch.speaker(), batch.seq())) {
        return CompletableFuture.completedFuture(result);
      }
      return decisionFirst ? attempt(main, mainRequest, "main_model")
          : attempt(decision, decisionRequest, "decision_model");
    }, owner)
        .thenApply(result -> {
          if (result == null) return fallback;
          String explicit = MentionTriagePolicy.explicitWorkId(batch.text());
          if (!explicit.isBlank() && (result.intent() == Intent.CANCEL_ORDER || result.intent() == Intent.AMEND_ORDER)) {
            return new Decision(result.intent(), result.reply(), result.question(), explicit,
                result.delta(), result.newCount(), result.order(), result.source());
          }
          return result;
        });
  }

  private static CompletableFuture<Decision> attempt(Model model, ModelRequest request, String source) {
    if (model == null || request.profileId() == null || request.profileId().isBlank()) {
      return CompletableFuture.completedFuture(null);
    }
    try {
      return model.classify(request).copy().orTimeout(8, TimeUnit.SECONDS)
          .handle((raw, error) -> error == null ? MentionTriagePolicy.parseDecision(raw, source) : null);
    } catch (RuntimeException unavailable) {
      return CompletableFuture.completedFuture(null);
    }
  }
}
