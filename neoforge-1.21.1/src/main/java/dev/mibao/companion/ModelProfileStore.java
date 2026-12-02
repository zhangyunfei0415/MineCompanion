package dev.mibao.companion;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.util.*;

/**
 * Named model and decision-layer configuration profiles with host-bound credential references and
 * rollback-safe atomic persistence. Switching profiles never modifies autonomy/permission settings.
 */
public final class ModelProfileStore {
  private static final Gson SNAPSHOT_GSON = new GsonBuilder().disableHtmlEscaping().create();
  private static final Set<String> LOOPBACK_HOSTS =
      Set.of("localhost", "127.0.0.1", "[::1]", "::1");
  private static final int MAX_PROFILES = 24;

  @FunctionalInterface
  public interface ThrowingRunnable {
    void run() throws Exception;
  }

  public static final class MainProfile {
    public String id = "";
    public String displayName = "";
    public String endpoint = "https://api.deepseek.com";
    public String model = "deepseek-flash";
    public String apiProtocol = "CHAT";
    public String providerProfile = "AUTO";
    public String planningEffort = "MEDIUM";
    public String thinkingMode = "DEFAULT";
    public String thinkingEffort = "";
    public boolean nativeReasoning = false;
    public boolean adaptiveVerification = true;
    public int contextChars = 80000;
    public int maxOutput = 2400;
    public int maxTurns = 24;
    public String credentialId = "";
    public String expectedOrigin = "";
    public long updatedAt;
  }

  public static final class DecisionProfile {
    public String id = "";
    public String displayName = "";
    public String mode = "OFF";
    public String protocol = "OPENAI";
    public String endpoint = "";
    public String model = "";
    public String credentialId = "";
    public String expectedOrigin = "";
    public long updatedAt;
  }

  public static final class CredentialEntry {
    public String id = "";
    public String scope = "main";
    public String origin = "";
    public String secret = "";
    public long updatedAt;
  }

  private ModelProfileStore() {}

  public static String originOf(String endpoint) {
    if (endpoint == null || endpoint.isBlank()) return "";
    try {
      URI uri = URI.create(endpoint.trim());
      String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
      String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
      if (scheme.isBlank() || host.isBlank()) return "";
      int port = uri.getPort();
      if (port <= 0) port = "https".equals(scheme) ? 443 : "http".equals(scheme) ? 80 : -1;
      return port > 0 ? scheme + "://" + host + ":" + port : scheme + "://" + host;
    } catch (Exception e) {
      return "";
    }
  }

  public static void ensureInitialized(Store.Config cfg) {
    if (cfg == null) return;
    if (cfg.modelProfiles == null) cfg.modelProfiles = new LinkedHashMap<>();
    if (cfg.decisionProfiles == null) cfg.decisionProfiles = new LinkedHashMap<>();
    if (cfg.localCredentials == null) cfg.localCredentials = new LinkedHashMap<>();
    cfg.modelProfiles.entrySet().removeIf(e -> e.getKey() == null || e.getValue() == null);
    cfg.decisionProfiles.entrySet().removeIf(e -> e.getKey() == null || e.getValue() == null);
    cfg.localCredentials.entrySet().removeIf(e -> e.getKey() == null || e.getValue() == null);

    if (cfg.modelProfiles.isEmpty()) {
      MainProfile def = captureCurrentMain(cfg, "default", "默认主模型");
      cfg.modelProfiles.put(def.id, def);
      cfg.activeMainProfileId = def.id;
    } else if (cfg.activeMainProfileId == null
        || !cfg.modelProfiles.containsKey(cfg.activeMainProfileId)) {
      cfg.activeMainProfileId = cfg.modelProfiles.keySet().iterator().next();
    }

    if (cfg.decisionProfiles.isEmpty()) {
      DecisionProfile def = captureCurrentDecision(cfg, "default-decision", "默认判断层");
      cfg.decisionProfiles.put(def.id, def);
      cfg.activeDecisionProfileId = def.id;
    } else if (cfg.activeDecisionProfileId == null
        || !cfg.decisionProfiles.containsKey(cfg.activeDecisionProfileId)) {
      cfg.activeDecisionProfileId = cfg.decisionProfiles.keySet().iterator().next();
    }

    for (MainProfile p : cfg.modelProfiles.values()) normalizeMain(p);
    for (DecisionProfile p : cfg.decisionProfiles.values()) normalizeDecision(p);
    normalize(cfg);
  }

  public static void normalize(Store.Config cfg) {
    if (cfg == null) return;
    cfg.harnessWakeEndpoint = cleanUrl(cfg.harnessWakeEndpoint);
    cfg.harnessWakeMode = normalizeWakeMode(cfg.harnessWakeMode);
    cfg.harnessWakeCooldownSec = Rules.bounded(cfg.harnessWakeCooldownSec, 2, 120);
    cfg.mentionTtlSeconds = Rules.bounded(cfg.mentionTtlSeconds, 60, 3600);
    cfg.mentionJudgeMode = normalizeMentionJudgeMode(cfg.mentionJudgeMode);
    cfg.mentionFollowupSeconds = normalizeMentionFollowupSeconds(cfg.mentionFollowupSeconds);
    cfg.mentionAliases = cfg.mentionAliases == null ? "" : Rules.clean(cfg.mentionAliases, 120).trim();
    if (cfg.name == null || cfg.name.isBlank()) cfg.name = "小勤";
    if (cfg.owner == null) cfg.owner = "";
    if (cfg.goal == null) cfg.goal = "";
    if (cfg.avatar == null || cfg.avatar.isBlank()) cfg.avatar = "DEEPSEEK";
    if (cfg.avatarStyle == null || cfg.avatarStyle.isBlank()) cfg.avatarStyle = "MOE";
    if (cfg.harnessWakeToken == null) cfg.harnessWakeToken = "";
  }

  public static MainProfile activeMain(Store.Config cfg) {
    ensureInitialized(cfg);
    return cfg.modelProfiles.get(cfg.activeMainProfileId);
  }

  public static DecisionProfile activeDecision(Store.Config cfg) {
    ensureInitialized(cfg);
    return cfg.decisionProfiles.get(cfg.activeDecisionProfileId);
  }

  public static MainProfile captureCurrentMain(Store.Config cfg, String id, String displayName) {
    MainProfile p = new MainProfile();
    p.id = cleanId(id, "main");
    p.displayName = cleanName(displayName, "主模型配置");
    p.endpoint = cfg.endpoint == null ? "" : cfg.endpoint.trim();
    p.model = cfg.model == null ? "" : cfg.model.trim();
    p.apiProtocol = safeProtocol(cfg.apiProtocol);
    p.providerProfile = ProviderCapabilities.normalizeProfile(cfg.providerProfile);
    p.planningEffort = PlanningPolicy.effort(cfg.planningEffort);
    p.thinkingMode = PlanningPolicy.thinkingMode(cfg.thinkingMode);
    p.thinkingEffort = PlanningPolicy.normalizeDeepSeekEffort(cfg.thinkingEffort);
    p.nativeReasoning = cfg.nativeReasoning;
    p.adaptiveVerification = cfg.adaptiveVerification;
    p.contextChars = Rules.bounded(cfg.contextChars, 4000, 1000000);
    p.maxOutput = Rules.bounded(cfg.maxOutput, 256, 65536);
    p.maxTurns = Rules.bounded(cfg.maxTurns, 1, 96);
    p.expectedOrigin = originOf(p.endpoint);
    if (cfg.apiKey != null && !cfg.apiKey.isBlank() && !p.expectedOrigin.isEmpty()) {
      p.credentialId = bindCredential(cfg, "main", "", p.endpoint, cfg.apiKey);
    }
    p.updatedAt = System.currentTimeMillis();
    return p;
  }

  public static DecisionProfile captureCurrentDecision(
      Store.Config cfg, String id, String displayName) {
    DecisionProfile p = new DecisionProfile();
    p.id = cleanId(id, "decision");
    p.displayName = cleanName(displayName, "判断层配置");
    p.mode = normalizeDecisionMode(cfg.decisionMode);
    boolean local = "LOCAL".equals(p.mode);
    p.protocol = local ? safeDecisionProtocol(cfg.decisionLocalProtocol)
        : safeDecisionProtocol(cfg.decisionCloudProvider);
    p.endpoint = local
        ? (cfg.decisionLocalEndpoint == null ? "" : cfg.decisionLocalEndpoint.trim())
        : (cfg.decisionCloudEndpoint == null ? "" : cfg.decisionCloudEndpoint.trim());
    p.model = local
        ? (cfg.decisionLocalModel == null ? "" : cfg.decisionLocalModel.trim())
        : (cfg.decisionCloudModel == null ? "" : cfg.decisionCloudModel.trim());
    p.expectedOrigin = originOf(p.endpoint);
    String secret = local ? cfg.decisionLocalKey : cfg.decisionCloudKey;
    if (secret != null && !secret.isBlank() && !p.expectedOrigin.isEmpty()) {
      p.credentialId = bindCredential(cfg, "decision", "", p.endpoint, secret);
    }
    p.updatedAt = System.currentTimeMillis();
    return p;
  }

  public static String bindCredential(
      Store.Config cfg, String scope, String existingCredId, String endpoint, String rawSecret) {
    if (cfg.localCredentials == null) cfg.localCredentials = new LinkedHashMap<>();
    String origin = originOf(endpoint);
    if (rawSecret == null || rawSecret.isBlank() || origin.isEmpty()) return "";
    String cleanSecret = rawSecret.trim();
    if (existingCredId != null && !existingCredId.isBlank()) {
      CredentialEntry prev = cfg.localCredentials.get(existingCredId);
      if (prev != null && origin.equals(prev.origin) && scope.equals(prev.scope)) {
        prev.secret = cleanSecret;
        prev.updatedAt = System.currentTimeMillis();
        return prev.id;
      }
    }
    String newId = "cred-" + scope + "-" + UUID.randomUUID().toString().substring(0, 8);
    CredentialEntry entry = new CredentialEntry();
    entry.id = newId;
    entry.scope = scope;
    entry.origin = origin;
    entry.secret = cleanSecret;
    entry.updatedAt = System.currentTimeMillis();
    cfg.localCredentials.put(newId, entry);
    return newId;
  }

  public static String resolveCredential(Store.Config cfg, String credentialId, String endpoint) {
    if (cfg == null || cfg.localCredentials == null || credentialId == null || credentialId.isBlank()) {
      return "";
    }
    CredentialEntry entry = cfg.localCredentials.get(credentialId);
    if (entry == null || entry.secret == null || entry.secret.isBlank()) return "";
    String currentOrigin = originOf(endpoint);
    if (currentOrigin.isEmpty() || !currentOrigin.equals(entry.origin)) return "";
    return entry.secret;
  }

  public static MainProfile saveAsMain(
      Store.Config cfg, MainProfile draft, String rawSecret, boolean setActive) {
    ensureInitialized(cfg);
    MainProfile validated = validateMain(draft);
    if (cfg.modelProfiles.size() >= MAX_PROFILES) {
      throw new IllegalArgumentException("[PROFILE_LIMIT] 主模型配置档数量已达上限(" + MAX_PROFILES + ")");
    }
    String id = uniqueId(cfg.modelProfiles.keySet(), validated.displayName, "main");
    validated.id = id;
    validated.credentialId = bindCredential(cfg, "main", "", validated.endpoint, rawSecret);
    validated.updatedAt = System.currentTimeMillis();
    cfg.modelProfiles.put(id, validated);
    if (setActive) applyMain(cfg, id);
    return validated;
  }

  public static MainProfile updateMain(
      Store.Config cfg,
      String id,
      MainProfile draft,
      String rawSecret,
      boolean replaceSecret) {
    ensureInitialized(cfg);
    MainProfile existing = cfg.modelProfiles.get(id);
    if (existing == null) throw new IllegalArgumentException("[PROFILE_NOT_FOUND] 未找到主模型配置档: " + id);
    MainProfile validated = validateMain(draft);
    validated.id = id;
    boolean sameOrigin = validated.expectedOrigin.equals(existing.expectedOrigin);
    if (replaceSecret) {
      validated.credentialId =
          bindCredential(cfg, "main", existing.credentialId, validated.endpoint, rawSecret);
    } else if (sameOrigin) {
      validated.credentialId = existing.credentialId;
    } else {
      // Origin changed without explicit new key -> isolate credential so old key is never sent to new host.
      validated.credentialId = "";
    }
    validated.updatedAt = System.currentTimeMillis();
    cfg.modelProfiles.put(id, validated);
    if (id.equals(cfg.activeMainProfileId)) applyMain(cfg, id);
    return validated;
  }

  public static void renameMain(Store.Config cfg, String id, String newName) {
    ensureInitialized(cfg);
    MainProfile existing = cfg.modelProfiles.get(id);
    if (existing == null) throw new IllegalArgumentException("[PROFILE_NOT_FOUND] 未找到主模型配置档: " + id);
    String cleaned = cleanRequiredName(newName, "主模型配置档名称不能为空");
    existing.displayName = cleaned;
    existing.updatedAt = System.currentTimeMillis();
  }

  public static void deleteMain(Store.Config cfg, String id) {
    ensureInitialized(cfg);
    if (!cfg.modelProfiles.containsKey(id)) {
      throw new IllegalArgumentException("[PROFILE_NOT_FOUND] 未找到主模型配置档: " + id);
    }
    if (cfg.modelProfiles.size() <= 1) {
      throw new IllegalArgumentException("[PROFILE_LAST] 至少保留一个主模型配置档");
    }
    cfg.modelProfiles.remove(id);
    if (id.equals(cfg.activeMainProfileId)) {
      String nextId = cfg.modelProfiles.keySet().iterator().next();
      applyMain(cfg, nextId);
    }
    pruneUnusedCredentials(cfg);
  }

  public static MainProfile applyMain(Store.Config cfg, String id) {
    ensureInitialized(cfg);
    MainProfile p = cfg.modelProfiles.get(id);
    if (p == null) throw new IllegalArgumentException("[PROFILE_NOT_FOUND] 未找到主模型配置档: " + id);
    MainProfile checked = validateMain(p);
    String secret = resolveCredential(cfg, p.credentialId, checked.endpoint);
    if (!checked.expectedOrigin.equals(p.expectedOrigin) || secret.isEmpty()) {
      // If origin drifted without matching credential, keep key empty rather than leaking.
      if (!checked.expectedOrigin.equals(originOf(p.endpoint))) p.credentialId = "";
    }
    cfg.activeMainProfileId = id;
    cfg.endpoint = checked.endpoint;
    cfg.model = checked.model;
    cfg.apiProtocol = checked.apiProtocol;
    cfg.providerProfile = checked.providerProfile;
    cfg.planningEffort = checked.planningEffort;
    cfg.thinkingMode = checked.thinkingMode;
    cfg.thinkingEffort = checked.thinkingEffort;
    cfg.nativeReasoning = checked.nativeReasoning;
    cfg.adaptiveVerification = checked.adaptiveVerification;
    cfg.contextChars = checked.contextChars;
    cfg.maxOutput = checked.maxOutput;
    cfg.maxTurns = checked.maxTurns;
    cfg.apiKey = secret;
    return p;
  }

  public static DecisionProfile saveAsDecision(
      Store.Config cfg, DecisionProfile draft, String rawSecret, boolean setActive) {
    ensureInitialized(cfg);
    DecisionProfile validated = validateDecision(draft);
    if (cfg.decisionProfiles.size() >= MAX_PROFILES) {
      throw new IllegalArgumentException("[PROFILE_LIMIT] 判断层配置档数量已达上限(" + MAX_PROFILES + ")");
    }
    String id = uniqueId(cfg.decisionProfiles.keySet(), validated.displayName, "decision");
    validated.id = id;
    validated.credentialId = bindCredential(cfg, "decision", "", validated.endpoint, rawSecret);
    validated.updatedAt = System.currentTimeMillis();
    cfg.decisionProfiles.put(id, validated);
    if (setActive) applyDecision(cfg, id);
    return validated;
  }

  public static DecisionProfile updateDecision(
      Store.Config cfg,
      String id,
      DecisionProfile draft,
      String rawSecret,
      boolean replaceSecret) {
    ensureInitialized(cfg);
    DecisionProfile existing = cfg.decisionProfiles.get(id);
    if (existing == null) throw new IllegalArgumentException("[PROFILE_NOT_FOUND] 未找到判断层配置档: " + id);
    DecisionProfile validated = validateDecision(draft);
    validated.id = id;
    boolean sameOrigin = validated.expectedOrigin.equals(existing.expectedOrigin);
    if (replaceSecret) {
      validated.credentialId =
          bindCredential(cfg, "decision", existing.credentialId, validated.endpoint, rawSecret);
    } else if (sameOrigin) {
      validated.credentialId = existing.credentialId;
    } else {
      validated.credentialId = "";
    }
    validated.updatedAt = System.currentTimeMillis();
    cfg.decisionProfiles.put(id, validated);
    if (id.equals(cfg.activeDecisionProfileId)) applyDecision(cfg, id);
    return validated;
  }

  public static void renameDecision(Store.Config cfg, String id, String newName) {
    ensureInitialized(cfg);
    DecisionProfile existing = cfg.decisionProfiles.get(id);
    if (existing == null) throw new IllegalArgumentException("[PROFILE_NOT_FOUND] 未找到判断层配置档: " + id);
    existing.displayName = cleanRequiredName(newName, "判断层配置档名称不能为空");
    existing.updatedAt = System.currentTimeMillis();
  }

  public static void deleteDecision(Store.Config cfg, String id) {
    ensureInitialized(cfg);
    if (!cfg.decisionProfiles.containsKey(id)) {
      throw new IllegalArgumentException("[PROFILE_NOT_FOUND] 未找到判断层配置档: " + id);
    }
    if (cfg.decisionProfiles.size() <= 1) {
      throw new IllegalArgumentException("[PROFILE_LAST] 至少保留一个判断层配置档");
    }
    cfg.decisionProfiles.remove(id);
    if (id.equals(cfg.activeDecisionProfileId)) {
      String nextId = cfg.decisionProfiles.keySet().iterator().next();
      applyDecision(cfg, nextId);
    }
    pruneUnusedCredentials(cfg);
  }

  public static DecisionProfile applyDecision(Store.Config cfg, String id) {
    ensureInitialized(cfg);
    DecisionProfile p = cfg.decisionProfiles.get(id);
    if (p == null) throw new IllegalArgumentException("[PROFILE_NOT_FOUND] 未找到判断层配置档: " + id);
    DecisionProfile checked = validateDecision(p);
    String secret = resolveCredential(cfg, p.credentialId, checked.endpoint);
    cfg.activeDecisionProfileId = id;
    cfg.decisionMode = checked.mode;
    if ("LOCAL".equals(checked.mode)) {
      cfg.decisionLocalProtocol = checked.protocol;
      cfg.decisionLocalEndpoint = checked.endpoint;
      cfg.decisionLocalModel = checked.model;
      cfg.decisionLocalKey = secret;
    } else if ("CLOUD".equals(checked.mode)) {
      cfg.decisionCloudProvider = checked.protocol;
      cfg.decisionCloudEndpoint = checked.endpoint;
      cfg.decisionCloudModel = checked.model;
      cfg.decisionCloudKey = secret;
    }
    return p;
  }

  /**
   * Executes a profile mutation + persistence check transactionally; rolls back all fields on
   * {@code cfg} if validation fails OR disk persistence throws.
   */
  public static void runWithRollback(
      Store.Config cfg, Runnable mutation, ThrowingRunnable persist) throws Exception {
    if (cfg == null) throw new IllegalArgumentException("配置对象为空");
    String snapshot = SNAPSHOT_GSON.toJson(cfg);
    try {
      mutation.run();
      if (persist != null) persist.run();
    } catch (Exception | Error e) {
      Store.Config restored = SNAPSHOT_GSON.fromJson(snapshot, Store.Config.class);
      if (restored != null) copyFields(restored, cfg);
      throw e;
    }
  }

  /** Safe summary for diagnostics / UI / RPC; never includes API keys or Harness tokens. */
  public static JsonObject sanitizedSummary(Store.Config cfg) {
    ensureInitialized(cfg);
    var out = new JsonObject();
    out.addProperty("active_main_profile_id", cfg.activeMainProfileId);
    out.addProperty("active_decision_profile_id", cfg.activeDecisionProfileId);
    var mains = new JsonArray();
    for (MainProfile p : cfg.modelProfiles.values()) {
      var item = new JsonObject();
      item.addProperty("id", p.id);
      item.addProperty("name", p.displayName);
      item.addProperty("protocol", p.apiProtocol);
      item.addProperty("model", p.model);
      item.addProperty("origin", originOf(p.endpoint));
      item.addProperty("has_credential", !resolveCredential(cfg, p.credentialId, p.endpoint).isEmpty());
      item.addProperty("active", p.id.equals(cfg.activeMainProfileId));
      mains.add(item);
    }
    out.add("main_profiles", mains);
    var decisions = new JsonArray();
    for (DecisionProfile p : cfg.decisionProfiles.values()) {
      var item = new JsonObject();
      item.addProperty("id", p.id);
      item.addProperty("name", p.displayName);
      item.addProperty("mode", p.mode);
      item.addProperty("protocol", p.protocol);
      item.addProperty("model", p.model);
      item.addProperty("origin", originOf(p.endpoint));
      item.addProperty("has_credential", !resolveCredential(cfg, p.credentialId, p.endpoint).isEmpty());
      item.addProperty("active", p.id.equals(cfg.activeDecisionProfileId));
      decisions.add(item);
    }
    out.add("decision_profiles", decisions);
    out.addProperty("wakeup_enabled", cfg.harnessWakeEnabled);
    out.addProperty("wakeup_mode", cfg.harnessWakeMode);
    out.addProperty("wakeup_endpoint_loopback", isLoopbackUrl(cfg.harnessWakeEndpoint));
    return out;
  }

  public static boolean isLoopbackUrl(String endpoint) {
    if (endpoint == null || endpoint.isBlank()) return false;
    try {
      URI uri = URI.create(endpoint.trim());
      String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
      return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
          && LOOPBACK_HOSTS.contains(host);
    } catch (Exception e) {
      return false;
    }
  }

  private static MainProfile validateMain(MainProfile raw) {
    if (raw == null) throw new IllegalArgumentException("[PROFILE_INVALID] 主模型配置为空");
    MainProfile out = new MainProfile();
    out.id = cleanId(raw.id, "main");
    out.displayName = cleanRequiredName(raw.displayName, "主模型配置名称不能为空");
    out.apiProtocol = ProviderWire.protocol(raw.apiProtocol);
    out.providerProfile = ProviderCapabilities.normalizeProfile(raw.providerProfile);
    out.planningEffort = PlanningPolicy.effort(raw.planningEffort);
    out.thinkingMode = PlanningPolicy.thinkingMode(raw.thinkingMode);
    out.thinkingEffort = PlanningPolicy.normalizeDeepSeekEffort(raw.thinkingEffort);
    out.nativeReasoning = raw.nativeReasoning;
    out.adaptiveVerification = raw.adaptiveVerification;
    out.contextChars = Rules.bounded(raw.contextChars, 4000, 1000000);
    out.maxOutput = Rules.bounded(raw.maxOutput, 256, 65536);
    out.maxTurns = Rules.bounded(raw.maxTurns, 1, 96);
    out.endpoint = raw.endpoint == null ? "" : raw.endpoint.trim();
    if (out.endpoint.isEmpty()) throw new IllegalArgumentException("[PROFILE_ENDPOINT] 请填写模型接口地址");
    URI uri;
    try {
      uri = URI.create(out.endpoint);
    } catch (Exception e) {
      throw new IllegalArgumentException("[PROFILE_ENDPOINT] 接口地址格式不正确");
    }
    if (uri.getQuery() != null && !uri.getQuery().isBlank()) {
      throw new IllegalArgumentException("[PROFILE_ENDPOINT] 接口地址不能包含查询参数");
    }
    ApiWire.validate(uri);
    out.model = raw.model == null ? "" : raw.model.trim();
    if (out.model.isEmpty()) throw new IllegalArgumentException("[PROFILE_MODEL] 请填写模型名称");
    out.credentialId = raw.credentialId == null ? "" : raw.credentialId.trim();
    out.expectedOrigin = originOf(out.endpoint);
    out.updatedAt = raw.updatedAt;
    return out;
  }

  private static DecisionProfile validateDecision(DecisionProfile raw) {
    if (raw == null) throw new IllegalArgumentException("[DECISION_INVALID] 判断层配置为空");
    DecisionProfile out = new DecisionProfile();
    out.id = cleanId(raw.id, "decision");
    out.displayName = cleanRequiredName(raw.displayName, "判断层配置名称不能为空");
    out.mode = normalizeDecisionMode(raw.mode);
    out.protocol = safeDecisionProtocol(raw.protocol);
    out.endpoint = raw.endpoint == null ? "" : raw.endpoint.trim();
    out.model = raw.model == null ? "" : raw.model.trim();
    out.credentialId = raw.credentialId == null ? "" : raw.credentialId.trim();
    out.expectedOrigin = originOf(out.endpoint);
    out.updatedAt = raw.updatedAt;
    if (!"OFF".equals(out.mode)) {
      Store.Config probe = new Store.Config();
      probe.decisionMode = out.mode;
      if ("LOCAL".equals(out.mode)) {
        probe.decisionLocalProtocol = out.protocol;
        probe.decisionLocalEndpoint = out.endpoint;
        probe.decisionLocalModel = out.model;
      } else {
        probe.decisionCloudProvider = out.protocol;
        probe.decisionCloudEndpoint = out.endpoint;
        probe.decisionCloudModel = out.model;
      }
      DecisionWire.profile(probe);
    }
    return out;
  }

  private static void normalizeMain(MainProfile p) {
    p.id = cleanId(p.id, "main");
    p.displayName = cleanName(p.displayName, "主模型配置");
    try {
      p.apiProtocol = ProviderWire.protocol(p.apiProtocol);
    } catch (Exception e) {
      p.apiProtocol = "CHAT";
    }
    p.providerProfile = ProviderCapabilities.normalizeProfile(p.providerProfile);
    p.planningEffort = PlanningPolicy.effort(p.planningEffort);
    p.thinkingMode = PlanningPolicy.thinkingMode(p.thinkingMode);
    p.thinkingEffort = PlanningPolicy.normalizeDeepSeekEffort(p.thinkingEffort);
    p.contextChars = Rules.bounded(p.contextChars, 4000, 1000000);
    p.maxOutput = Rules.bounded(p.maxOutput, 256, 65536);
    p.maxTurns = Rules.bounded(p.maxTurns, 1, 96);
    if (p.endpoint == null) p.endpoint = "";
    if (p.model == null) p.model = "";
    if (p.credentialId == null) p.credentialId = "";
    p.expectedOrigin = originOf(p.endpoint);
  }

  private static void normalizeDecision(DecisionProfile p) {
    p.id = cleanId(p.id, "decision");
    p.displayName = cleanName(p.displayName, "判断层配置");
    p.mode = normalizeDecisionMode(p.mode);
    p.protocol = safeDecisionProtocol(p.protocol);
    if (p.endpoint == null) p.endpoint = "";
    if (p.model == null) p.model = "";
    if (p.credentialId == null) p.credentialId = "";
    p.expectedOrigin = originOf(p.endpoint);
  }

  private static void pruneUnusedCredentials(Store.Config cfg) {
    Set<String> keep = new HashSet<>();
    for (MainProfile p : cfg.modelProfiles.values()) {
      if (p.credentialId != null && !p.credentialId.isBlank()) keep.add(p.credentialId);
    }
    for (DecisionProfile p : cfg.decisionProfiles.values()) {
      if (p.credentialId != null && !p.credentialId.isBlank()) keep.add(p.credentialId);
    }
    cfg.localCredentials.keySet().retainAll(keep);
  }

  private static String uniqueId(Set<String> existing, String displayName, String fallbackPrefix) {
    String base = cleanId(displayName.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "-"), fallbackPrefix);
    String candidate = base;
    int idx = 2;
    while (existing.contains(candidate)) candidate = base + "-" + (idx++);
    return candidate;
  }

  private static String cleanId(String id, String fallback) {
    if (id == null) return fallback;
    String s = id.trim().replaceAll("[^A-Za-z0-9_.-]+", "-").replaceAll("^-+|-+$", "");
    return s.isEmpty() ? fallback : s.substring(0, Math.min(48, s.length()));
  }

  private static String cleanName(String name, String fallback) {
    String s = name == null ? "" : Rules.clean(name, 48).trim();
    return s.isEmpty() ? fallback : s;
  }

  private static String cleanRequiredName(String name, String errMsg) {
    String s = name == null ? "" : Rules.clean(name, 48).trim();
    if (s.isEmpty()) throw new IllegalArgumentException("[PROFILE_NAME] " + errMsg);
    return s;
  }

  private static String safeProtocol(String value) {
    try {
      return ProviderWire.protocol(value);
    } catch (Exception e) {
      return "CHAT";
    }
  }

  private static String normalizeDecisionMode(String mode) {
    if ("LOCAL".equals(mode) || "CLOUD".equals(mode)) return mode;
    return "OFF";
  }

  private static String safeDecisionProtocol(String protocol) {
    if ("GOOGLE".equals(protocol) || "JEV".equals(protocol)) return protocol;
    return "OPENAI";
  }

  private static String normalizeWakeMode(String mode) {
    if (mode == null || mode.isBlank()) return "POLL_ONLY";
    return switch (mode.trim().toUpperCase(Locale.ROOT)) {
      case "ACTIVE_WAKE", "LOOPBACK_HTTP" -> "ACTIVE_WAKE";
      case "UNVERIFIED" -> "UNVERIFIED";
      default -> "POLL_ONLY";
    };
  }

  public static String normalizeMentionJudgeMode(String mode) {
    if (mode == null || mode.isBlank()) return "MAIN_FIRST";
    return switch (mode.trim().toUpperCase(Locale.ROOT)) {
      case "DECISION_FIRST" -> "DECISION_FIRST";
      case "RULES_ONLY" -> "RULES_ONLY";
      default -> "MAIN_FIRST";
    };
  }

  public static int normalizeMentionFollowupSeconds(int seconds) {
    if (seconds <= 0) return 0;
    return Rules.bounded(seconds, 15, 3600);
  }

  private static String cleanUrl(String url) {
    return url == null ? "" : Rules.clean(url, 256).trim();
  }

  private static void copyFields(Store.Config from, Store.Config to) {
    for (Field f : Store.Config.class.getDeclaredFields()) {
      if (Modifier.isStatic(f.getModifiers()) || Modifier.isFinal(f.getModifiers())) continue;
      try {
        f.set(to, f.get(from));
      } catch (IllegalAccessException ignored) {
      }
    }
  }
}
