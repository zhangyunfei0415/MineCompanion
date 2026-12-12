package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;
import java.util.function.Supplier;

/**
 * Deterministic outgoing context reduction, preserving every assistant/tool-call pairing, plus
 * stable-prefix closed-boundary budgeting and post-replay final-wire hard limit checks for DeepSeek.
 */
public final class ModelContext {
  public static final int IMAGE_BUDGET_CHARS = 4000;
  public static final int CHARS_PER_OUTPUT_TOKEN = 4;

  public record WireEstimate(
      int toolsChars,
      int textChars,
      int reasoningChars,
      int imageBudgetChars,
      int outputReserveChars) {
    public int total() {
      return toolsChars + textChars + reasoningChars + imageBudgetChars + outputReserveChars;
    }
  }

  public record StableRequest(
      JsonObject fixedSystem,
      JsonObject taskInitialFacts,
      List<JsonObject> conversation,
      JsonObject latestScene,
      JsonArray tools,
      int maxOutputTokens,
      int softBudgetChars,
      int hardBudgetChars,
      ReasoningVault vault,
      ProviderCapabilities.Profile profile,
      String sessionId,
      String goalSummary,
      ToolResultLedger ledger,
      String worldScope,
      String declaredPlanAdvisory) {
    public StableRequest(
        JsonObject fixedSystem,
        JsonObject taskInitialFacts,
        List<JsonObject> conversation,
        JsonObject latestScene,
        JsonArray tools,
        int maxOutputTokens,
        int softBudgetChars,
        int hardBudgetChars,
        ReasoningVault vault,
        ProviderCapabilities.Profile profile,
        String sessionId,
        String goalSummary) {
      this(
          fixedSystem,
          taskInitialFacts,
          conversation,
          latestScene,
          tools,
          maxOutputTokens,
          softBudgetChars,
          hardBudgetChars,
          vault,
          profile,
          sessionId,
          goalSummary,
          null,
          "",
          "");
    }
  }

  public record StableResult(
      boolean ok,
      boolean checkpointed,
      int compactedUnits,
      JsonArray messages,
      WireEstimate estimate,
      String errorCode,
      List<String> pendingReceiptRefs) {}

  public record PreparedWire(
      boolean ok,
      boolean rebuiltCheckpoint,
      String sessionId,
      JsonObject wireBody,
      PlanningPolicy.ThinkingContract thinkingContract,
      WireEstimate finalEstimate,
      String errorCode,
      List<String> pendingReceiptRefs,
      List<JsonObject> updatedHistory) {}

  @FunctionalInterface
  public interface WireSender {
    ModelRequest.Result send(JsonObject wireBody, boolean strictFinish) throws Exception;
  }

  public record DispatchResult(PreparedWire prepared, ModelRequest.Result exchangeResult) {}

  /**
   * One recorded tool-menu transition. Records why the menu changed, so a task never silently sees a
   * different tool set: every profile or signature change leaves an auditable trace.
   */
  public record MenuSwitch(
      String reason,
      String previousProfile,
      String previousSignature,
      String profile,
      String signature,
      int toolCount,
      int previousToolCount,
      int serializedBytes,
      long atMs) {}

  /** Freezes tool definitions per task stage so consecutive requests emit byte-identical tools. */
  public static final class StageToolSnapshot {
    private static final int MAX_SWITCHES = 16;
    /**
     * Upper bound on the monotonically growing tool set, in serialized characters. Below it, a menu
     * switch only appends the tools that were never announced before, which keeps the already
     * cached prefix intact; above it the set is replaced, trading one cache miss for a bounded
     * per-turn context.
     */
    public static final int MAX_UNION_CHARS = 36_000;

    private String stageKey = "";
    private String menuSession = "";
    private boolean menuDeepSeek;
    private Set<String> menuMods = Set.of();
    private String activeProfile = "";
    private String activeMenuKind = "";
    private JsonArray frozen;
    private boolean frozenCompact;
    private boolean lastAppendOnly;
    private long lastUseSeq;
    private final ArrayList<MenuSwitch> switches = new ArrayList<>();
    private int switchMark = 0;

    public synchronized void reset() {
      stageKey = "";
      menuSession = "";
      menuDeepSeek = false;
      menuMods = Set.of();
      activeProfile = "";
      activeMenuKind = "";
      frozen = null;
      frozenCompact = false;
      lastAppendOnly = false;
      lastUseSeq = ToolMenu.useSequence();
      switches.clear();
      switchMark = 0;
    }

    public synchronized String currentProfile() {
      return activeProfile;
    }

    public synchronized String currentSignature() {
      return frozen == null ? "" : ToolMenu.signature(frozen);
    }

    /** Returns every menu transition recorded for this task, oldest first, initial freeze included. */
    public synchronized List<MenuSwitch> switchHistory() {
      return List.copyOf(switches);
    }

    /** Number of menu changes after the initial freeze; 0 means the menu never changed mid-task. */
    public synchronized int switchCount() {
      return switchMark;
    }

    /** True when the menu changed after the first freeze; the caller must surface the switch. */
    public synchronized boolean switchedSinceFreeze() {
      return switchMark > 0;
    }

    /**
     * True when the most recent switch removed tools the model was already told about (overflow or
     * an explicit shrink). Only then may the menu note enter the model-visible runtime policy: a
     * pure append keeps every announced tool usable, so telling the model "tools changed" is noise
     * that costs attention on every container switch.
     *
     * @return true when announced tool names may have disappeared
     */
    public synchronized boolean lastSwitchDestructive() {
      return switchMark > 0 && !lastAppendOnly;
    }

    /**
     * Records one menu transition. {@code reason} is {@code initial_freeze} (first freeze of a task),
     * {@code explicit_profile} (the resolved profile name changed), or {@code task_text_drift} (the
     * same profile name produced a different menu, e.g. the task text changed and a different
     * regex branch matched).
     */
    private void recordSwitch(
        String reason,
        String previousProfile,
        String previousSignature,
        int previousToolCount,
        String profile,
        JsonArray tools) {
      if (switches.size() >= MAX_SWITCHES) switches.remove(0);
      String signature = ToolMenu.signature(tools);
      int toolCount = tools == null ? 0 : tools.size();
      int bytes = tools == null ? 0 : tools.toString().length();
      boolean first = switches.isEmpty();
      switches.add(
          new MenuSwitch(
              reason,
              previousProfile == null ? "" : previousProfile,
              previousSignature == null ? "" : previousSignature,
              profile == null ? "" : profile,
              signature,
              toolCount,
              previousToolCount,
              bytes,
              System.currentTimeMillis()));
      if (!first) switchMark++;
    }

    /** Renders the most recent menu change for a model-visible or log-visible note; "" if none. */
    public synchronized String switchNote() {
      if (switchMark <= 0 || switches.isEmpty()) return "";
      MenuSwitch last = switches.get(switches.size() - 1);
      String effect =
          lastAppendOnly
              ? "，工具集只增不减：已公布的工具仍然可用"
              : "，上一轮公布的部分工具名可能已失效，请按本轮工具表调用";
      return "工具菜单已切换("
          + last.reason()
          + ") "
          + last.previousProfile()
          + "→"
          + last.profile()
          + "，工具数 "
          + last.previousToolCount()
          + "→"
          + last.toolCount()
          + effect;
    }

    public synchronized JsonArray resolve(
        String sessionId,
        boolean configuredCompact,
        String task,
        Set<String> installedMods,
        Supplier<JsonArray> fullSchemas) {
      return resolve(sessionId, configuredCompact, task, () -> installedMods, fullSchemas, false);
    }

    public synchronized JsonArray resolve(
        String sessionId,
        boolean configuredCompact,
        String task,
        Supplier<Set<String>> installedModsSupplier,
        Supplier<JsonArray> fullSchemas) {
      return resolve(sessionId, configuredCompact, task, installedModsSupplier, fullSchemas, false);
    }

    public synchronized JsonArray resolve(
        String sessionId,
        boolean configuredCompact,
        String task,
        Supplier<Set<String>> installedModsSupplier,
        Supplier<JsonArray> fullSchemas,
        boolean deepSeekContractView) {
      return resolve(
          sessionId,
          configuredCompact,
          task,
          "",
          installedModsSupplier,
          fullSchemas,
          deepSeekContractView);
    }

    public synchronized JsonArray resolve(
        String sessionId,
        boolean configuredCompact,
        String task,
        String activeMenuKind,
        Supplier<Set<String>> installedModsSupplier,
        Supplier<JsonArray> fullSchemas,
        boolean deepSeekContractView) {
      String session = sessionId == null ? "" : sessionId;
      if (frozen != null && (!menuSession.equals(session) || menuDeepSeek != deepSeekContractView))
        reset();
      if (frozen == null) {
        frozenCompact = configuredCompact;
      }
      String prospectiveProfile = frozenCompact
          ? ToolMenu.resolveProfile(sessionId, task, activeMenuKind) : "all";
      boolean reuseMods = frozen != null && configuredCompact != frozenCompact
          && prospectiveProfile.equals(activeProfile);
      Set<String> installed = reuseMods ? menuMods
          : (frozenCompact && installedModsSupplier != null ? installedModsSupplier.get() : Set.of());
      Set<String> detected = installed == null ? Set.of() : Set.copyOf(installed);
      if (frozen != null && !menuMods.equals(detected)) reset();
      if (frozen == null) frozenCompact = configuredCompact;
      menuSession = session;
      menuDeepSeek = deepSeekContractView;
      menuMods = detected;
      String cleanMenuKind = activeMenuKind == null ? "" : activeMenuKind.trim();
      String profile =
          frozenCompact ? ToolMenu.resolveProfile(sessionId, task, cleanMenuKind) : "all";
      String key =
          (sessionId == null ? "" : sessionId)
              + "|"
              + frozenCompact
              + "|"
              + profile
              + "|"
              + deepSeekContractView;
      if (frozen == null || !key.equals(stageKey)) {
        String previousProfile = activeProfile;
        String previousMenuKind = this.activeMenuKind;
        String previousSignature = currentSignature();
        int previousToolCount = frozen == null ? 0 : frozen.size();
        JsonArray all = fullSchemas.get();
        JsonArray selected;
        if (frozenCompact) {
          selected =
              ToolMenu.select(
                  all,
                  sessionId,
                  task,
                  cleanMenuKind,
                  detected,
                  deepSeekContractView);
        } else {
          selected = deepSeekContractView ? ToolSchemas.deepSeekContractView(all) : all.deepCopy();
        }
        boolean[] unionFlag = {false};
        long useSeq = ToolMenu.useSequence();
        boolean explicitRequest = useSeq != lastUseSeq;
        lastUseSeq = useSeq;
        int frozenChars = frozen == null ? 0 : frozen.toString().length();
        // An explicit profile request must be able to shrink again: after "all" grew the frozen set
        // past the union budget, a later select_tool_profile("logistics"|"auto") would otherwise
        // return the superset forever, because a narrow menu is a subset of it.
        boolean explicitShrink = frozen != null && explicitRequest && frozenChars > MAX_UNION_CHARS;
        JsonArray next =
            explicitShrink
                ? selected.deepCopy()
                : (frozen == null ? selected : unionTools(frozen, selected, unionFlag));
        boolean appendOnly = !explicitShrink && frozen != null && unionFlag[0];
        String reason =
            previousSignature.isBlank()
                ? "initial_freeze"
                : (explicitShrink
                    ? "explicit_shrink"
                    : (!appendOnly
                        ? "menu_union_overflow"
                        : (!cleanMenuKind.equals(previousMenuKind) && !previousProfile.equals(profile)
                            ? "menu_context_switch"
                            : (!previousProfile.equals(profile)
                                ? "explicit_profile"
                                : "task_text_drift"))));
        stageKey = key;
        activeProfile = profile;
        this.activeMenuKind = cleanMenuKind;
        if (!ToolMenu.signature(next).equals(previousSignature)) {
          frozen = next;
          lastAppendOnly = appendOnly;
          recordSwitch(reason, previousProfile, previousSignature, previousToolCount, profile, next);
        }
      } else {
        this.activeMenuKind = cleanMenuKind;
      }
      return frozen.deepCopy();
    }

    /**
     * Keeps every tool already announced and appends only the newly selected ones.
     *
     * <p>The tool array sits at the front of a DeepSeek request, so replacing it invalidates the
     * prefix cache for the system rules, the task facts and the whole history behind it. Appending
     * keeps those bytes identical: the new tools are the only uncached tokens. A switch that adds
     * nothing returns the frozen array unchanged, so repeated container/AE toggling costs nothing.
     *
     * @param current the frozen tool set
     * @param selected the menu the current stage resolved to
     * @return {@code current} when nothing is missing, otherwise current plus the new tools
     */
    private static JsonArray unionTools(JsonArray current, JsonArray selected, boolean[] appendOnly) {
      JsonArray out = new JsonArray();
      Map<String, JsonElement> present = new HashMap<>();
      int size = 1;
      for (JsonElement el : current) {
        out.add(el.deepCopy());
        size += el.toString().length() + 1;
        String name = toolName(el);
        if (!name.isBlank()) present.put(name, el);
      }
      boolean added = false;
      for (JsonElement el : selected) {
        String name = toolName(el);
        if (name.isBlank()) continue;
        JsonElement prior = present.putIfAbsent(name, el);
        if (prior != null) {
          if (!prior.equals(el)) return selected.deepCopy();
          continue;
        }
        out.add(el.deepCopy());
        size += el.toString().length() + 1;
        added = true;
        if (size > MAX_UNION_CHARS) {
          appendOnly[0] = false;
          return selected.deepCopy();
        }
      }
      if (!added) return current;
      appendOnly[0] = true;
      return out;
    }

    private static String toolName(JsonElement el) {
      if (el == null || !el.isJsonObject()) return "";
      JsonObject fn = el.getAsJsonObject().getAsJsonObject("function");
      if (fn == null || !fn.has("name") || !fn.get("name").isJsonPrimitive()) return "";
      return fn.get("name").getAsString();
    }
  }

  private record Unit(int start, int end, boolean closed, List<JsonObject> messages) {}

  public static WireEstimate estimateWire(
      JsonArray tools,
      List<JsonObject> messages,
      ReasoningVault vault,
      ProviderCapabilities.Profile profile,
      String sessionId,
      int maxOutputTokens) {
    int toolsChars = tools == null ? 0 : tools.toString().length();
    int textChars = 0;
    int reasoningChars = 0;
    int imageChars = 0;
    if (messages != null) {
      for (JsonObject m : messages) {
        if (m == null) continue;
        JsonObject copy = m.deepCopy();
        String turnRef = str(copy, ReasoningVault.TURN_REF_KEY);
        copy.remove(ReasoningVault.TURN_REF_KEY);
        if (copy.has("content") && copy.get("content").isJsonArray()) {
          JsonArray filtered = new JsonArray();
          for (var el : copy.getAsJsonArray("content")) {
            if (el.isJsonObject()) {
              var p = el.getAsJsonObject();
              String t = str(p, "type");
              if ("image_url".equals(t)
                  || "input_image".equals(t)
                  || "image".equals(t)
                  || p.has("inlineData")) {
                imageChars += IMAGE_BUDGET_CHARS;
                continue;
              }
            }
            filtered.add(el);
          }
          copy.add("content", filtered);
        }
        textChars += copy.toString().length();
        if ("assistant".equals(str(copy, "role"))
            && vault != null
            && profile != null
            && profile.replayReasoningInTools()
            && !turnRef.isBlank()) {
          ReasoningVault.Entry entry = vault.lookup(sessionId, profile, turnRef);
          if (entry != null) {
            if (entry.payload().reasoningPresent()
                && entry.payload().reasoningContent() != null) {
              reasoningChars +=
                  new JsonPrimitive(entry.payload().reasoningContent()).toString().length() + 20;
            }
            if (entry.payload().calls() != null) {
              for (var rc : entry.payload().calls()) {
                int rawEscLen = new JsonPrimitive(rc.rawArguments()).toString().length();
                int normEscLen = new JsonPrimitive(rc.normalizedArguments()).toString().length();
                textChars += Math.max(0, rawEscLen - normEscLen);
              }
            }
          }
        }
      }
    }
    int outputReserve = Math.max(0, maxOutputTokens) * CHARS_PER_OUTPUT_TOKEN;
    return new WireEstimate(toolsChars, textChars, reasoningChars, imageChars, outputReserve);
  }

  /**
   * Estimates the exact serialized JSON length of the final outgoing wireBody (including escaped
   * reasoning_content, raw arguments, and all outer request fields, replacing only base64 image
   * blobs with IMAGE_BUDGET_CHARS).
   */
  public static WireEstimate estimateFinalWire(JsonObject wireBody, int maxOutputTokens) {
    int outputReserve = Math.max(0, maxOutputTokens) * CHARS_PER_OUTPUT_TOKEN;
    if (wireBody == null) return new WireEstimate(0, 0, 0, 0, outputReserve);

    JsonObject stripped = wireBody.deepCopy();
    int reasoningChars = 0;
    int imageChars = 0;

    for (String listKey : List.of("messages", "input", "contents")) {
      if (!stripped.has(listKey) || !stripped.get(listKey).isJsonArray()) continue;
      for (var el : stripped.getAsJsonArray(listKey)) {
        if (!el.isJsonObject()) continue;
        JsonObject msg = el.getAsJsonObject();
        if (msg.has("reasoning_content")
            && msg.get("reasoning_content").isJsonPrimitive()
            && msg.getAsJsonPrimitive("reasoning_content").isString()) {
          reasoningChars +=
              new JsonPrimitive(msg.get("reasoning_content").getAsString()).toString().length();
        }
        for (String partsKey : List.of("content", "parts")) {
          if (!msg.has(partsKey) || !msg.get(partsKey).isJsonArray()) continue;
          JsonArray filtered = new JsonArray();
          for (var partEl : msg.getAsJsonArray(partsKey)) {
            if (partEl.isJsonObject()) {
              var p = partEl.getAsJsonObject();
              String t = str(p, "type");
              if ("image_url".equals(t)
                  || "input_image".equals(t)
                  || "image".equals(t)
                  || p.has("inlineData")) {
                imageChars += IMAGE_BUDGET_CHARS;
                continue;
              }
            }
            filtered.add(partEl);
          }
          msg.add(partsKey, filtered);
        }
      }
    }

    int toolsChars =
        stripped.has("tools") && stripped.get("tools").isJsonArray()
            ? stripped.getAsJsonArray("tools").toString().length()
            : 0;
    int totalNonImageJsonChars = stripped.toString().length();
    int textChars = Math.max(0, totalNonImageJsonChars - toolsChars - reasoningChars);
    return new WireEstimate(toolsChars, textChars, reasoningChars, imageChars, outputReserve);
  }

  public static DispatchResult dispatchPreparedDeepSeek(
      StableRequest req,
      String model,
      String thinkingMode,
      String thinkingEffort,
      String planningEffort,
      boolean legacyNative,
      WireSender sender)
      throws Exception {
    return dispatchPreparedDeepSeek(
        req, model, thinkingMode, thinkingEffort, planningEffort, legacyNative, false, sender);
  }

  public static DispatchResult dispatchPreparedDeepSeek(
      StableRequest req,
      String model,
      String thinkingMode,
      String thinkingEffort,
      String planningEffort,
      boolean legacyNative,
      boolean streaming,
      WireSender sender)
      throws Exception {
    PreparedWire prepared =
        prepareFinalDeepSeekWire(
            req, model, thinkingMode, thinkingEffort, planningEffort, legacyNative, streaming);
    if (!prepared.ok()) {
      return new DispatchResult(prepared, null);
    }
    boolean strict = req.profile() != null && req.profile().strictFinishReason();
    ModelRequest.Result res = sender.send(prepared.wireBody(), strict);
    return new DispatchResult(prepared, res);
  }

  public static PreparedWire prepareFinalDeepSeekWire(
      StableRequest req,
      String model,
      String thinkingMode,
      String thinkingEffort,
      String planningEffort,
      boolean legacyNative) {
    return prepareFinalWire(
        req, model, thinkingMode, thinkingEffort, planningEffort, legacyNative, false);
  }

  public static PreparedWire prepareFinalDeepSeekWire(
      StableRequest req,
      String model,
      String thinkingMode,
      String thinkingEffort,
      String planningEffort,
      boolean legacyNative,
      boolean streaming) {
    return prepareFinalWire(
        req, model, thinkingMode, thinkingEffort, planningEffort, legacyNative, streaming);
  }

  public static PreparedWire prepareFinalWire(
      StableRequest req,
      String model,
      String thinkingMode,
      String thinkingEffort,
      String planningEffort,
      boolean legacyNative,
      boolean streaming) {
    boolean hasTools = req.tools() != null && req.tools().size() > 0;
    // Semantic gate before the shape repair: a turn that lost both its reasoning replay and its
    // receipt is an *unclosed* replay gap and must refuse to send. Repair closes the group for
    // provider-shape reasons; running it first would downgrade that hard refusal into a checkpoint
    // rebuild and silently continue.
    boolean semanticGate =
        req.vault() != null
            && req.profile() != null
            && req.profile().replayReasoningInTools()
            && hasTools;
    if (!ToolCallPairing.declarationsValid(req.conversation())) {
      return new PreparedWire(false, false, req.sessionId(), null, null, null,
          "INVALID_TOOL_CALL_HISTORY", List.of(), null);
    }
    if (semanticGate) {
      var pre =
          req.vault()
              .verifyHistory(
                  req.sessionId(), req.profile(), toJsonArray(req.conversation()), true);
      if (pre.status() == ReasoningVault.IntegrityStatus.UNCLOSED_MISSING_REPLAY) {
        return new PreparedWire(
            false,
            false,
            req.sessionId(),
            null,
            null,
            null,
            pre.reasonCode(),
            pre.unresolvedToolIds(),
            null);
      }
    }
    // Cheap safety net for the provider's strict pairing rule: a history poisoned by any earlier
    // exception would otherwise fail every following request with HTTP 400.
    ToolCallPairing.RepairResult pairing = ToolCallPairing.repair(req.conversation());
    StableRequest cleanReq = pairing.changed() ? withConversation(req, pairing.messages()) : req;
    List<JsonObject> historyUpdate = pairing.changed() ? pairing.messages() : null;
    StableResult stable = buildStable(cleanReq);
    if (!stable.ok()) {
      return new PreparedWire(
          false,
          false,
          req.sessionId(),
          null,
          null,
          stable.estimate(),
          stable.errorCode(),
          stable.pendingReceiptRefs(),
          null);
    }

    String activeSessionId = req.sessionId();
    boolean rebuiltCheckpoint = false;
    JsonArray finalMessages = stable.messages();
    List<String> finalRefs = new ArrayList<>(stable.pendingReceiptRefs());
    List<JsonObject> updatedHistory = null;

    if (req.vault() != null
        && req.profile() != null
        && req.profile().replayReasoningInTools()
        && hasTools) {
      var report = req.vault().verifyHistory(activeSessionId, req.profile(), finalMessages, true);
      if (report.status() == ReasoningVault.IntegrityStatus.UNCLOSED_MISSING_REPLAY) {
        return new PreparedWire(
            false,
            false,
            activeSessionId,
            null,
            null,
            stable.estimate(),
            report.reasonCode(),
            report.unresolvedToolIds(),
            null);
      }
      if (report.status() == ReasoningVault.IntegrityStatus.REBUILD_CHECKPOINT_REQUIRED) {
        rebuiltCheckpoint = true;
        activeSessionId = UUID.randomUUID().toString();
        List<String> allRefs = new ArrayList<>();
        if (req.conversation() != null) collectRefs(req.conversation(), allRefs);
        ToolResultLedger.EvidenceSummary ev =
            req.ledger() == null
                ? new ToolResultLedger.EvidenceSummary("", allRefs)
                : req.ledger().summarizeEvidence(req.worldScope(), req.sessionId(), allRefs);
        List<String> checkpointRefs =
            ev.receiptRefs().isEmpty() ? allRefs : ev.receiptRefs();
        JsonObject checkpoint =
            ReasoningVault.semanticCheckpointMessage(
                req.goalSummary(),
                ev.text(),
                req.declaredPlanAdvisory(),
                checkpointRefs,
                "先按需调用 task_result 查清未决回执或重新观察现场，再继续未完成部分");
        updatedHistory = new ArrayList<>();
        if (req.fixedSystem() != null) updatedHistory.add(req.fixedSystem().deepCopy());
        updatedHistory.add(checkpoint);
        var rebuilt =
            buildStable(
                new StableRequest(
                    req.fixedSystem(),
                    req.taskInitialFacts(),
                    updatedHistory,
                    req.latestScene(),
                    req.tools(),
                    req.maxOutputTokens(),
                    req.softBudgetChars(),
                    req.hardBudgetChars(),
                    req.vault(),
                    req.profile(),
                    activeSessionId,
                    req.goalSummary(),
                    req.ledger(),
                    req.worldScope(),
                    req.declaredPlanAdvisory()));
        if (!rebuilt.ok()) {
          return new PreparedWire(
              false,
              true,
              activeSessionId,
              null,
              null,
              rebuilt.estimate(),
              rebuilt.errorCode(),
              checkpointRefs.isEmpty() ? rebuilt.pendingReceiptRefs() : checkpointRefs,
              null);
        }
        finalMessages = rebuilt.messages();
        finalRefs = checkpointRefs.isEmpty() ? rebuilt.pendingReceiptRefs() : checkpointRefs;
        if (updatedHistory != null) historyUpdate = updatedHistory;
      }
    }

    JsonObject canonical = new JsonObject();
    canonical.addProperty("model", model);
    canonical.add("messages", finalMessages);
    canonical.add("tools", req.tools() == null ? new JsonArray() : req.tools().deepCopy());
    canonical.addProperty("tool_choice", "auto");
    canonical.addProperty("max_tokens", req.maxOutputTokens());
    canonical.addProperty("stream", false);

    JsonObject wireBody =
        ProviderWire.request(
            req.profile(),
            canonical,
            rebuiltCheckpoint ? null : req.vault(),
            activeSessionId);
    PlanningPolicy.ThinkingContract contract =
        PlanningPolicy.applyThinking(
            wireBody,
            req.profile(),
            thinkingMode,
            thinkingEffort,
            planningEffort,
            legacyNative,
            false);

    if (streaming && req.profile() != null && req.profile().deepSeekChat()) {
      wireBody = ProviderStream.request(req.profile().protocol(), wireBody);
    }

    WireEstimate finalEst = estimateFinalWire(wireBody, req.maxOutputTokens());
    if (finalEst.total() > req.hardBudgetChars()) {
      return new PreparedWire(
          false,
          rebuiltCheckpoint,
          activeSessionId,
          null,
          contract,
          finalEst,
          "CONTEXT_OVER_BUDGET",
          List.copyOf(finalRefs),
          null);
    }
    return new PreparedWire(
        true,
        rebuiltCheckpoint,
        activeSessionId,
        wireBody,
        contract,
        finalEst,
        "",
        List.copyOf(finalRefs),
        historyUpdate);
  }

  private static StableRequest withConversation(
      StableRequest r, List<JsonObject> conversation) {    return new StableRequest(
        r.fixedSystem(),
        r.taskInitialFacts(),
        conversation,
        r.latestScene(),
        r.tools(),
        r.maxOutputTokens(),
        r.softBudgetChars(),
        r.hardBudgetChars(),
        r.vault(),
        r.profile(),
        r.sessionId(),
        r.goalSummary(),
        r.ledger(),
        r.worldScope(),
        r.declaredPlanAdvisory());
  }

  public static StableResult buildStable(StableRequest req) {
    List<JsonObject> conv = new ArrayList<>();
    if (req.conversation() != null) {
      for (JsonObject m : req.conversation()) {
        if (m == null) continue;
        String role = str(m, "role");
        if ("system".equals(role)) continue;
        if ("user".equals(role) && str(m, "content").startsWith("当前真实游戏状态：")) continue;
        conv.add(m.deepCopy());
      }
    }
    List<Unit> units = partitionUnits(conv);
    List<JsonObject> candidate =
        assemble(req.fixedSystem(), req.taskInitialFacts(), units, null, req.latestScene());
    WireEstimate est =
        estimateWire(
            req.tools(),
            candidate,
            req.vault(),
            req.profile(),
            req.sessionId(),
            req.maxOutputTokens());

    if (est.total() <= req.softBudgetChars()) {
      List<String> refs = new ArrayList<>();
      for (Unit u : units) collectRefs(u.messages(), refs);
      return new StableResult(
          true, false, 0, toJsonArray(candidate), est, "", List.copyOf(refs));
    }

    int compactCount = 0;
    List<String> compactedRefs = new ArrayList<>();
    for (int i = 0; i < units.size(); i++) {
      Unit u = units.get(i);
      if (!u.closed()) break;
      if (i == units.size() - 1) break;
      compactCount++;
      collectRefs(u.messages(), compactedRefs);
      List<Unit> remaining = units.subList(compactCount, units.size());
      ToolResultLedger.EvidenceSummary ev =
          req.ledger() == null
              ? new ToolResultLedger.EvidenceSummary(
                  "已于闭合边界折叠 " + compactCount + " 组已完成对话/工具轮；原始回执已入账本。", compactedRefs)
              : req.ledger().summarizeEvidence(req.worldScope(), req.sessionId(), compactedRefs);
      String evidenceText =
          ev.text().isBlank()
              ? "已于闭合边界折叠 " + compactCount + " 组已完成对话/工具轮；原始回执已入账本。"
              : "已折叠 " + compactCount + " 组历史；账本实证：" + ev.text();
      JsonObject checkpoint =
          ReasoningVault.semanticCheckpointMessage(
              req.goalSummary(),
              evidenceText,
              req.declaredPlanAdvisory(),
              ev.receiptRefs().isEmpty() ? compactedRefs : ev.receiptRefs(),
              "结合最新现场继续执行，如需历史原始回执请调用 task_result");
      candidate =
          assemble(
              req.fixedSystem(), req.taskInitialFacts(), remaining, checkpoint, req.latestScene());
      est =
          estimateWire(
              req.tools(),
              candidate,
              req.vault(),
              req.profile(),
              req.sessionId(),
              req.maxOutputTokens());
      if (est.total() <= req.softBudgetChars()) break;
    }

    List<Unit> retained = units.subList(compactCount, units.size());
    List<String> pendingRefs = new ArrayList<>();
    for (Unit u : retained) {
      collectRefs(u.messages(), pendingRefs);
    }
    for (String r : compactedRefs) {
      if (!pendingRefs.contains(r)) pendingRefs.add(r);
    }

    if (est.total() > req.hardBudgetChars()) {
      return new StableResult(
          false,
          compactCount > 0,
          compactCount,
          new JsonArray(),
          est,
          "CONTEXT_OVER_BUDGET",
          List.copyOf(pendingRefs));
    }
    return new StableResult(
        true,
        compactCount > 0,
        compactCount,
        toJsonArray(candidate),
        est,
        "",
        List.copyOf(pendingRefs));
  }

  private static List<Unit> partitionUnits(List<JsonObject> conv) {
    List<Unit> units = new ArrayList<>();
    int i = 0;
    while (i < conv.size()) {
      JsonObject cur = conv.get(i);
      String role = str(cur, "role");
      if ("assistant".equals(role)
          && cur.has("tool_calls")
          && cur.get("tool_calls").isJsonArray()
          && !cur.getAsJsonArray("tool_calls").isEmpty()) {
        int next = i + 1;
        while (next < conv.size() && "tool".equals(str(conv.get(next), "role"))) next++;
        boolean closed = completeGroup(conv, i, next);
        units.add(new Unit(i, next, closed, List.copyOf(conv.subList(i, next))));
        i = next;
      } else {
        units.add(new Unit(i, i + 1, true, List.of(cur)));
        i++;
      }
    }
    return units;
  }

  private static List<JsonObject> assemble(
      JsonObject fixedSystem,
      JsonObject taskInitialFacts,
      List<Unit> units,
      JsonObject checkpoint,
      JsonObject latestScene) {
    List<JsonObject> out = new ArrayList<>();
    if (fixedSystem != null) out.add(fixedSystem.deepCopy());
    if (taskInitialFacts != null) out.add(taskInitialFacts.deepCopy());
    if (checkpoint != null) out.add(checkpoint.deepCopy());
    for (Unit u : units) {
      for (JsonObject m : u.messages()) out.add(m.deepCopy());
    }
    if (latestScene != null) out.add(latestScene.deepCopy());
    return out;
  }

  private static void collectRefs(List<JsonObject> msgs, List<String> out) {
    for (JsonObject m : msgs) {
      if ("tool".equals(str(m, "role"))) {
        String content = str(m, "content");
        if (content.startsWith("{")) {
          try {
            JsonObject obj = JsonParser.parseString(content).getAsJsonObject();
            for (String k : List.of("receipt_ref", "request_id", "job_id", "call_id")) {
              String v = str(obj, k);
              if (!v.isBlank() && !out.contains(v)) out.add(v);
            }
          } catch (Exception ignored) {
          }
        }
        String callId = str(m, "tool_call_id");
        if (!callId.isBlank() && !out.contains(callId)) out.add(callId);
      } else if ("assistant".equals(str(m, "role"))
          && m.has("tool_calls")
          && m.get("tool_calls").isJsonArray()) {
        for (var el : m.getAsJsonArray("tool_calls")) {
          if (el.isJsonObject()) {
            String id = str(el.getAsJsonObject(), "id");
            if (!id.isBlank() && !out.contains(id)) out.add(id);
          }
        }
      }
    }
  }

  private static JsonArray toJsonArray(List<JsonObject> list) {
    JsonArray arr = new JsonArray();
    list.forEach(arr::add);
    return arr;
  }

  /**
   * Legacy, unordered path: keeps everything it can and only trims when the budget forces it. The
   * provider cache cannot survive it because the excerpt decision depends on how many tool results
   * already exist, so a receipt silently changes bytes as newer turns arrive. DeepSeek Chat uses
   * {@link #buildStable} instead, which decides every message's final form once.
   */
  public static JsonArray build(List<JsonObject> history, int maxChars) {
    var keep = new ArrayList<JsonObject>();
    for (var m : history) {
      if (str(m, "role").equals("user") && str(m, "content").startsWith("当前真实游戏状态：")) continue;
      keep.add(m.deepCopy());
    }
    // Old tool output is an excerpt, never a fabricated summary. Latest four remain complete.
    int tools = 0;
    for (int i = keep.size() - 1; i >= 0; i--) {
      var m = keep.get(i);
      if (!str(m, "role").equals("tool")) continue;
      String value = str(m, "content");
      if (++tools > 4 && value.length() > 1600)
        m.addProperty(
            "content",
            value.substring(0, 900)
                + "\n[历史回执已节选；不能据此核实当前库存。task_timeline查记录或重新观察。]\n"
                + value.substring(value.length() - 500));
    }
    int removed = 0;
    while (size(keep) > maxChars) {
      int start = -1, end = -1;
      for (int i = 0; i < keep.size(); i++) {
        if (!str(keep.get(i), "role").equals("assistant")) continue;
        int next = i + 1;
        while (next < keep.size() && str(keep.get(next), "role").equals("tool")) next++;
        // The last assistant and its calls remain, even when the requested budget is tiny.
        if (next >= keep.size() || !completeGroup(keep, i, next)) continue;
        start = i;
        end = next;
        break;
      }
      if (start < 0) break;
      removed += end - start;
      keep.subList(start, end).clear();
    }
    var out = new JsonArray();
    if (removed > 0) {
      var note = new JsonObject();
      note.addProperty("role", "system");
      note.addProperty(
          "content", "较早的" + removed + "条工具对话已从本次请求移出；未决任务仍查询原ID，不能因缺少历史而重放。长期技能/账本与当前观察独立保存。");
      out.add(note);
    }
    keep.forEach(out::add);
    return out;
  }

  private static boolean completeGroup(List<JsonObject> messages, int start, int end) {
    return ToolCallPairing.completeGroup(messages, start, end);
  }

  private static int size(List<JsonObject> values) {
    return values.stream().mapToInt(v -> v.toString().length()).sum();
  }

  private static String str(JsonObject o, String k) {
    return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
  }

  private ModelContext() {}
}
