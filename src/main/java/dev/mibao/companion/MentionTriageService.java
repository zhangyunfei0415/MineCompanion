package dev.mibao.companion;

import com.google.gson.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;

/**
 * Asynchronous semantic triage service that prioritizes the active Main Model (thinking disabled,
 * compact JSON, zero tools), optionally falls back to / prefers the configured Decision Layer
 * (LOCAL or CLOUD OpenAI-compatible), and degrades deterministically to {@link
 * MentionTriagePolicy#fallbackFromRules}.
 */
public final class MentionTriageService {
  private static final ExecutorService POOL =
      Executors.newFixedThreadPool(
          2,
          r -> {
            Thread t = new Thread(r, "minecompanion-mention-triage");
            t.setDaemon(true);
            return t;
          });
  private static final HttpClient DECISION_HTTP = DecisionTransport.create();

  private static long totalCalls;
  private static long mainModelCalls;
  private static long decisionModelCalls;
  private static long ruleFallbacks;
  private static long lastLatencyMs;
  private static String lastIntent = "";
  private static String lastSource = "";
  private static String lastError = "";

  private MentionTriageService() {}

  public static void triageAsync(
      MentionTriagePolicy.TriageInput input,
      MentionPolicy.ExtractedMention extracted,
      String observedWorldScope,
      long observedWorldGen,
      Consumer<MentionTriagePolicy.TriageResult> onResult) {
    if (input == null || onResult == null) return;
    final String judgeMode = ModelProfileStore.normalizeMentionJudgeMode(Store.config.mentionJudgeMode);
    final MentionTriagePolicy.TriageResult deterministicFallback =
        MentionTriagePolicy.fallbackFromRules(
            input.rawMessage(),
            extracted,
            input.followup(),
            input.pendingDraft(),
            input.relatedWorkId());

    if ("RULES_ONLY".equals(judgeMode)) {
      recordResult(deterministicFallback, 0L, "");
      onResult.accept(deterministicFallback);
      return;
    }

    final boolean mainConfigured = isMainModelConfigured();
    final boolean decisionConfigured = isDecisionOpenAiConfigured();
    if (!mainConfigured && !decisionConfigured) {
      recordResult(deterministicFallback, 0L, "未配置主模型或OpenAI判断层密钥，已使用本地规则");
      onResult.accept(deterministicFallback);
      return;
    }

    final long startMs = System.currentTimeMillis();
    POOL.submit(
        () -> {
          MentionTriagePolicy.TriageResult chosen = null;
          String errNote = "";
          List<String> order =
              "DECISION_FIRST".equals(judgeMode)
                  ? List.of("DECISION", "MAIN")
                  : List.of("MAIN", "DECISION");
          for (String lane : order) {
            if ("MAIN".equals(lane) && mainConfigured) {
              try {
                String sys = MentionTriagePolicy.buildSystemPrompt(input.botName());
                String usr = MentionTriagePolicy.buildUserPayload(input);
                String raw = Agent.callMainShortBlocking(sys, usr, 320);
                chosen = MentionTriagePolicy.parseDecision(raw, "main_model");
                if (chosen != null) break;
                errNote = "主模型返回非标准JSON";
              } catch (Exception ex) {
                errNote = "主模型裁决失败:" + Rules.clean(ex.getMessage(), 80);
              }
            } else if ("DECISION".equals(lane) && decisionConfigured) {
              try {
                chosen = callDecisionOpenAi(input);
                if (chosen != null) break;
                errNote = "判断层返回非标准JSON";
              } catch (Exception ex) {
                errNote = "判断层裁决失败:" + Rules.clean(ex.getMessage(), 80);
              }
            }
          }
          if (chosen == null) {
            chosen = deterministicFallback;
          }
          long latency = Math.max(1L, System.currentTimeMillis() - startMs);
          recordResult(chosen, latency, errNote);
          final MentionTriagePolicy.TriageResult finalChosen = chosen;
          Minecraft.getInstance()
              .execute(
                  () -> {
                    if (!Agent.enabled) return;
                    if (!CompanionJournal.scopesMatch(observedWorldScope, Store.scope())) return;
                    if (observedWorldGen != HarnessController.worldGeneration()) return;
                    onResult.accept(finalChosen);
                  });
        });
  }

  private static MentionTriagePolicy.TriageResult callDecisionOpenAi(
      MentionTriagePolicy.TriageInput input) throws Exception {
    boolean local = "LOCAL".equals(Store.config.decisionMode);
    String protocol = local ? Store.config.decisionLocalProtocol : Store.config.decisionCloudProvider;
    String endpoint = local ? Store.config.decisionLocalEndpoint : Store.config.decisionCloudEndpoint;
    String model = local ? Store.config.decisionLocalModel : Store.config.decisionCloudModel;
    String key = local ? Store.config.decisionLocalKey : Store.config.decisionCloudKey;
    if (!"OPENAI".equals(protocol) || endpoint == null || endpoint.isBlank() || model == null || model.isBlank()) {
      return null;
    }
    var msgs = new JsonArray();
    var sys = new JsonObject();
    sys.addProperty("role", "system");
    sys.addProperty("content", MentionTriagePolicy.buildSystemPrompt(input.botName()));
    msgs.add(sys);
    var usr = new JsonObject();
    usr.addProperty("role", "user");
    usr.addProperty("content", MentionTriagePolicy.buildUserPayload(input));
    msgs.add(usr);

    var reqBody = new JsonObject();
    reqBody.addProperty("model", model);
    reqBody.add("messages", msgs);
    reqBody.addProperty("stream", false);
    reqBody.addProperty("max_tokens", 320);

    var reqBuilder =
        HttpRequest.newBuilder(URI.create(endpoint.trim()))
            .timeout(Duration.ofSeconds(8))
            .header("Content-Type", "application/json; charset=utf-8")
            .POST(HttpRequest.BodyPublishers.ofString(reqBody.toString()));
    if (key != null && !key.isBlank()) {
      reqBuilder.header("Authorization", "Bearer " + key.trim());
    }
    HttpResponse<String> resp =
        DECISION_HTTP.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
    if (resp.statusCode() != 200) {
      throw new IllegalStateException("HTTP " + resp.statusCode());
    }
    JsonObject parsed = JsonParser.parseString(resp.body()).getAsJsonObject();
    String content =
        parsed
            .getAsJsonArray("choices")
            .get(0)
            .getAsJsonObject()
            .getAsJsonObject("message")
            .get("content")
            .getAsString();
    return MentionTriagePolicy.parseDecision(content, local ? "decision_local" : "decision_cloud");
  }

  private static boolean isMainModelConfigured() {
    return Store.config.endpoint != null
        && !Store.config.endpoint.isBlank()
        && Store.config.model != null
        && !Store.config.model.isBlank()
        && Store.config.apiKey != null
        && !Store.config.apiKey.isBlank();
  }

  private static boolean isDecisionOpenAiConfigured() {
    String mode = Store.config.decisionMode;
    if (!"LOCAL".equals(mode) && !"CLOUD".equals(mode)) return false;
    String protocol = "LOCAL".equals(mode) ? Store.config.decisionLocalProtocol : Store.config.decisionCloudProvider;
    String ep = "LOCAL".equals(mode) ? Store.config.decisionLocalEndpoint : Store.config.decisionCloudEndpoint;
    String mod = "LOCAL".equals(mode) ? Store.config.decisionLocalModel : Store.config.decisionCloudModel;
    return "OPENAI".equals(protocol) && ep != null && !ep.isBlank() && mod != null && !mod.isBlank();
  }

  private static synchronized void recordResult(
      MentionTriagePolicy.TriageResult result, long latencyMs, String errNote) {
    totalCalls++;
    lastLatencyMs = latencyMs;
    lastIntent = result != null ? result.intent().name() : "";
    lastSource = result != null ? result.sourceTag() : "";
    lastError = errNote == null ? "" : errNote;
    if ("main_model".equals(lastSource)) mainModelCalls++;
    else if (lastSource.startsWith("decision_")) decisionModelCalls++;
    else ruleFallbacks++;
  }

  public static synchronized String statusSummary() {
    String activeEngine =
        switch (ModelProfileStore.normalizeMentionJudgeMode(Store.config.mentionJudgeMode)) {
          case "DECISION_FIRST" -> "优先判断层";
          case "RULES_ONLY" -> "仅本地规则";
          default -> "优先主模型 (" + (Store.config.model == null ? "未填" : Store.config.model) + ")";
        };
    return "当前引擎："
        + activeEngine
        + " · 裁决 "
        + totalCalls
        + " 次（主模型 "
        + mainModelCalls
        + " / 判断层 "
        + decisionModelCalls
        + " / 规则 "
        + ruleFallbacks
        + "）"
        + (lastLatencyMs > 0 ? " · 最近 " + lastLatencyMs + "ms [" + lastIntent + "]" : "")
        + (lastError.isBlank() ? "" : " · 备注：" + lastError);
  }
}
