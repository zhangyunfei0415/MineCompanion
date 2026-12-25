package dev.mibao.companion;

import com.google.gson.*;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

public final class Store {
  public static final Gson GSON =
      new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
  private static boolean minecraftClassPresent() {
    try {
      Class.forName("net.minecraft.client.Minecraft", false, Store.class.getClassLoader());
      return true;
    } catch (ClassNotFoundException | LinkageError unavailable) {
      return false;
    }
  }

  /** Direct references stay visible to Forge reobfJar: SRG m_91087_ / f_91069_. */
  private static Path forgeGameRoot() {
    var mc = Minecraft.getInstance();
    if (mc != null && mc.gameDirectory != null)
      return mc.gameDirectory.toPath().resolve("config/logistics-companion");
    return Path.of("config/logistics-companion");
  }

  private static Path initialRoot() {
    if (minecraftClassPresent()) {
      try {
        return forgeGameRoot();
      } catch (LinkageError unavailable) {
        // Headless Forge unit tests do not carry Minecraft; mirror the null-client fallback.
      }
    }
    return Path.of("config/logistics-companion");
  }

  public static final Path ROOT = initialRoot();
  public static Config config = new Config();
  private static JsonObject lastSavedConfig;
  public static Data data = new Data();
  private static final Map<String, Skill> sharedSkills = new LinkedHashMap<>();
  private static boolean libraryReadable = true;
  private static boolean legacySkillsRead;
  private static boolean worldReadable = true;
  private static String worldKey = "disconnected";
  private static FileChannel controlChannel;
  private static FileLock controlLock;
  private static boolean presetsWritten;
  private static String lastSavedSkillsJson;
  private static volatile boolean dirty;

  public static boolean hasControl() {
    return controlLock != null && controlLock.isValid();
  }

  public static boolean claimControl() {
    if (controlLock != null && controlLock.isValid()) return true;
    try {
      Files.createDirectories(ROOT);
      controlChannel =
          FileChannel.open(
              ROOT.resolve("controller.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
      controlLock = controlChannel.tryLock();
      if (controlLock == null) {
        controlChannel.close();
        controlChannel = null;
        return false;
      }
      return true;
    } catch (Exception e) {
      try {
        if (controlChannel != null) controlChannel.close();
      } catch (Exception ignored) {
      }
      controlChannel = null;
      return false;
    }
  }

  public static class Config {
    public boolean huntResources = true;
    public String deathRecovery = "PAUSE";
    public int harnessLeaseSeconds = 3600;
    public boolean autoOpenDoors = true;
    public boolean navigationBreak = false, navigationPlace = false;
    public boolean navigationDetourOnly = false, harnessResumeHumanPause = false;
    public boolean followSprint = true, allowClimb = true, wadeWater = true;
    public String parkourMode = "SAFE";
    public boolean watchLimitFps = false, watchMuteAudio = false;
    public int watchFpsCap = 20;
    public String decisionMode = "OFF", decisionCloudProvider = "GOOGLE";
    public String decisionCloudEndpoint =
        "https://generativelanguage.googleapis.com/v1beta/decisions";
    public String decisionCloudModel = "gemini-decision-1", decisionCloudKey = "";
    public String decisionLocalEndpoint = "http://127.0.0.1:11434/v1/chat/completions";
    public String decisionLocalModel = "", decisionLocalKey = "";
    public String decisionLocalProtocol = "OPENAI";
    public boolean decisionAutoSubmit = false;
    public boolean safeTeleport = true;
    public boolean protectCriticalCommandBlocks = true;
    public boolean apiStreaming = true, processDetailed = false;
    public boolean craftGestures = true;
    public boolean multiBatchCrafting = true;
    public boolean aeBulkFetch = true;
    public boolean wirelessTerminalAdapt = true;
    public boolean workstationFastConfirm = true;
    public boolean legacyQedFallback = false;
    public String controlMode = "AI", cooperativeResume = "AUTO";
    public String name = "小勤",
        owner = "",
        endpoint = "https://api.deepseek.com",
        model = "deepseek-flash",
        apiKey = "";
    public String goal = "优先熟悉基地、记住仓库位置，学习可行的后勤补给工作。不要主动去危险地点。";
    public String permission = "ASK", approvalPreset = "", theme = "霓虹", trusted = "";
    public String teamReport = "BRIEF";
    public boolean playerAutonomy = false, nearbySupplyPickup = false;
    public boolean compactToolMenu = true;
    public boolean compactObservation = true;
    public int contextChars = 80000;
    public String planningEffort = "MEDIUM";
    public String providerProfile = "AUTO";
    public String thinkingMode = "DEFAULT";
    public String thinkingEffort = "";
    public boolean nativeReasoning = false, adaptiveVerification = true;
    public String executionStyle = "FLUENT";
    public String libraryFolder = "";
    public java.util.List<String> disabledPackages = new java.util.ArrayList<>();
    public boolean allowContainers = true,
        allowGui = true,
        allowDrop = false,
        allowEntityUse = true;
    public String visionMode = "";
    public String allowedKeys = "";
    public boolean fullGameControl = false;
    public boolean allowChatTyping = false, allowChatSubmit = false;
    public boolean agentPointerVisible = true;
    public boolean allowInput = false,
        backgroundInput = true,
        localDialogue = true,
        harnessImages = false;
    public String driver = "API", avatar = "DEEPSEEK", avatarStyle = "MOE";
    public String mcpToken = UUID.randomUUID().toString();
    public boolean vision = true,
        web = true,
        publicReply = false,
        allowGuestChat = false,
        allowMine = false,
        allowHunt = false,
        allowPlace = false,
        mcp = false,
        interruptImmediately = true;
    public boolean hud = true,
        hudLeft = false,
        hudShare = true,
        hudCompact = false,
        hudMetrics = false;
    public boolean hudTask = true, hudAlerts = true, publicAlerts = false, publicReceipts = false;
    public boolean helpNotifications = true, testIgnoreLowHealth = false;
    public boolean conversationMemory = true;
    public String apiProtocol = "CHAT";
    public boolean harnessFinishLocal = true,
        debugScene = false,
        selfDefense = true,
        proactiveDefense = false,
        attackNamed = false,
        attackPlayers = false;
    public int defenseSeconds = 20;
    public int avatarX = -1, avatarY = -1, avatarSize = 68;
    public int hudWidth = 190, hudY = 42, hudOpacity = 85, hudMessages = 3, hudVersion = 0;
    public String hudAnchor = "";
    public int hudX = -1, hudScale = 100;
    public int perceptionRadius = 12;
    public int maxOutput = 2400, idleSeconds = 90, maxTurns = 24, mcpPort = 25579;
    public boolean soundSense = true, soundReflex = true, environmentWatch = true;
    public String damageResponse = "RETREAT";
    public java.util.List<String> customLeftTapPrefixes = new java.util.ArrayList<>();
    public java.util.List<String> customGeneratorBlocks = new java.util.ArrayList<>();
    public java.util.List<String> customSoundWarn = new java.util.ArrayList<>();
    public java.util.List<String> customSoundInfo = new java.util.ArrayList<>();
    public java.util.List<String> customSoundIgnore = new java.util.ArrayList<>();
    public java.util.List<String> customIgnoreKeyConflicts = new java.util.ArrayList<>();
    public boolean harnessWakeEnabled = false;
    public String harnessWakeEndpoint = "http://127.0.0.1:25580/wake";
    public String harnessWakeToken = "";
    public String harnessWakeMode = "POLL_ONLY";
    public int harnessWakeCooldownSec = 10;
    public int mentionTtlSeconds = 600;
    public String mentionJudgeMode = "MAIN_FIRST";
    public int mentionFollowupSeconds = 90;
    public boolean mentionBurstMerge = true;
    public String mentionAliases = "";
    public String activeMainProfileId = "";
    public String activeDecisionProfileId = "";
    public Map<String, ModelProfileStore.MainProfile> modelProfiles = new LinkedHashMap<>();
    public Map<String, ModelProfileStore.DecisionProfile> decisionProfiles = new LinkedHashMap<>();
    public Map<String, ModelProfileStore.CredentialEntry> localCredentials = new LinkedHashMap<>();
  }

  public static class Data {
    public CommandProfile commands = new CommandProfile();
    public Map<String, JsonObject> commandBindings = new LinkedHashMap<>();
    public Set<String> revokedMembers = new LinkedHashSet<>();
    public List<TaskTimeline.Entry> taskEvents = new ArrayList<>();
    public BagPolicy bag = new BagPolicy();
    public List<StockTarget> stockTargets = new ArrayList<>();
    public Map<String, LogisticsRecord> logisticsRecords = new LinkedHashMap<>();
    public Map<String, JsonObject> favoriteOrders = new LinkedHashMap<>();
    public List<CommunityBoard.Member> members = new ArrayList<>();
    public CommunityBoard community = new CommunityBoard();
    public CompanionJournal.Ledger workJournal = new CompanionJournal.Ledger();
    public Map<String, UsageStats.Total> usageStats = new LinkedHashMap<>();
    public Map<String, JsonObject> inventoryMemories = new LinkedHashMap<>();
    public String resourceDelivery = "", productionSource = "";
    public String followUuid = "", followName = "", followProfile = "follow";
    public boolean followEndPortal;
    public CompanionDuty duty = new CompanionDuty();
    public List<WorkLedger.Entry> workLedger = new ArrayList<>();
    public Map<String, Place> places = new LinkedHashMap<>();
    public List<Fact> facts = new ArrayList<>();
    public Map<String, Skill> skills = new LinkedHashMap<>();
    public Map<String, SkillCheck> skillChecks = new LinkedHashMap<>();
    public Map<String, JsonObject> checkpoints = new LinkedHashMap<>();
    public Map<String, VisualNote> visualNotes = new LinkedHashMap<>();
    public List<String> journal = new ArrayList<>();
    public long inputTokens, outputTokens, requests;
    public WorldMemory world = new WorldMemory();
    public Map<String, GoalBoard.State> goalBoards = new LinkedHashMap<>();
    public Map<String, RollbackJournal.Log> rollbackJournals = new LinkedHashMap<>();
    public Map<String, JsonObject> blueprintCheckpoints = new LinkedHashMap<>();
    public Map<String, JsonArray> scaffoldLedgers = new LinkedHashMap<>();
    public Map<String, JsonObject> materialPrepTasks = new LinkedHashMap<>();
    public Map<String, JsonObject> machineSkills = new LinkedHashMap<>();
    public List<JsonObject> temporaryFacilities = new ArrayList<>();
  }

  public static class Place {
    public String name, dimension, updated, block, inventory = "尚未核实";
    public int x, y, z;

    public BlockPos pos() {
      return new BlockPos(x, y, z);
    }
  }

  public static class Fact {
    public String text, source, at;

    public Fact(String t, String s) {
      text = t;
      source = s;
      at = Instant.now().toString();
    }
  }

  public static class Skill {
    public String description = "", status = "待验证", updated = "";
    public String originScope = "";
    public JsonArray steps = new JsonArray();
    public int successes, failures;
  }

  public static class SkillCheck {
    public String status = "当前世界待验证", definition = "";
    public int successes, failures;
    public long lastObserved;
    public String lastOutcome = "", lastDimension = "";
  }

  public static class VisualNote {
    public String text = "";
    public long observedAt;
  }

  private static String definition(String name) {
    var s = sharedSkills.get(name);
    return s == null ? "" : s.updated + ":" + s.steps.toString();
  }

  public static SkillCheck skillCheck(String name) {
    var check = data.skillChecks.get(name);
    return check != null && Objects.equals(check.definition, definition(name))
        ? check
        : new SkillCheck();
  }

  public static void recordSkill(String name, boolean success) {
    var check = skillCheck(name);
    check.definition = definition(name);
    data.skillChecks.put(name, check);
    if (success) check.successes++;
    else check.failures++;
    check.status = success ? "步骤执行完成，产物仍需核实" : "失败待修正";
    Learning.procedure(name, definition(name), success);
  }

  public static void recordCommandOutcome(String name, String result) {
    var check = skillCheck(name);
    check.definition = definition(name);
    check.lastObserved = System.currentTimeMillis();
    var level = Minecraft.getInstance().level;
    check.lastDimension = level == null ? "" : level.dimension().location().toString();
    check.lastOutcome = ActionOutcome.describe(result).get("outcome").getAsString();
    if (check.lastOutcome.equals("verified")) check.successes++;
    else if (check.lastOutcome.equals("failed")) check.failures++;
    check.status = Rules.clean(TaskTimeline.clean(result), 250);
    data.skillChecks.put(name, check);
  }

  public static void recordPreset(String name, String result) {
    String key = "preset:" + name;
    var check = data.skillChecks.computeIfAbsent(key, k -> new SkillCheck());
    if (!Objects.equals(check.definition, SkillCatalog.VERSION)) {
      check = new SkillCheck();
      data.skillChecks.put(key, check);
    }
    check.definition = SkillCatalog.VERSION;
    if (result.startsWith("成功：")) check.successes++;
    else check.failures++;
    check.status = Rules.clean(result, 250);
    save();
  }

  public static JsonObject skillsView() {
    JsonObject out = new JsonObject();
    for (var e : sharedSkills.entrySet()) {
      var v = GSON.toJsonTree(e.getValue()).getAsJsonObject();
      v.remove("status");
      v.remove("successes");
      v.remove("failures");
      v.addProperty("scope", "shared_procedure");
      v.add("current_world_evidence", GSON.toJsonTree(skillCheck(e.getKey())));
      out.add(e.getKey(), v);
    }
    return out;
  }

  private static void mergeSkills(Data d, String source) {
    validateSkills(d.skills);
    if (d.skills != null)
      for (var skill : d.skills.values())
        if (skill != null && (skill.originScope == null || skill.originScope.isBlank()))
          skill.originScope = source;
    SharedSkills.merge(
        sharedSkills,
        d.skills,
        source.substring(0, Math.min(8, source.length())),
        (a, b) -> Objects.equals(a.description, b.description) && Objects.equals(a.steps, b.steps));
    d.skills = sharedSkills;
  }

  private static void validateSkills(Map<String, Skill> skills) {
    if (skills == null) return;
    for (var e : skills.entrySet())
      if (e.getKey() == null
          || e.getValue() == null
          || e.getValue().steps == null
          || e.getValue().steps.size() > 32) throw new IllegalArgumentException("无效的技能记录");
  }

  public static void importData(Data d) {
    if (!worldKey.equals("disconnected") && Files.exists(dataFile())) {
      try {
        Files.copy(
            dataFile(),
            ROOT.resolve("pre-import-" + worldKey + "-" + System.currentTimeMillis() + ".json"));
      } catch (Exception e) {
        throw new IllegalStateException("导入前无法保留原世界记忆文件，已取消导入：" + e.getClass().getSimpleName());
      }
    }
    normalize(d);
    mergeSkills(d, worldKey);
    data = d;
    worldReadable = true;
    save();
  }

  public static Path backupSkills() throws Exception {
    Files.createDirectories(ROOT);
    Path p = ROOT.resolve("skills-backup-" + System.currentTimeMillis() + ".json");
    Files.writeString(
        p,
        GSON.toJson(MemoryLayout.library(GSON.toJsonTree(sharedSkills))),
        StandardCharsets.UTF_8);
    return p;
  }

  public static void importSkills(String text) throws Exception {
    if (!libraryReadable) throw new IllegalStateException("原 skills.json 无法读取，请先保留并修复该文件");
    JsonObject json = JsonParser.parseString(text).getAsJsonObject();
    if (!json.has("skills") || !json.get("skills").isJsonObject())
      throw new IllegalArgumentException("请复制技能库 JSON");
    Data d = GSON.fromJson(json, Data.class);
    if (d.skills == null) throw new IllegalArgumentException("技能库为空");
    for (var skill : d.skills.values())
      if (skill == null || skill.steps == null || skill.steps.size() > 32)
        throw new IllegalArgumentException("技能步骤格式无效");
    backupSkills();
    mergeSkills(d, "imported");
    save();
  }

  public static void saveSkill(String name, Skill skill) throws Exception {
    if (!libraryReadable) throw new IllegalStateException("全局技能库读取失败，本次禁止覆盖原文件");
    if (sharedSkills.containsKey(name)) backupSkills();
    sharedSkills.put(name, skill);
    save();
  }

  public static void init() {
    try {
      Files.createDirectories(ROOT);
      if (Files.exists(ROOT.resolve("settings.json")))
        config = GSON.fromJson(Files.readString(ROOT.resolve("settings.json")), Config.class);
    } catch (Exception e) {
      config = new Config();
    }
    if (config == null) config = new Config();
    lastSavedConfig = GSON.toJsonTree(config).getAsJsonObject();
    presetsWritten = false;
    lastSavedSkillsJson = null;
    config.visionMode = VisionPolicy.mode(config.visionMode, config.vision);
    config.providerProfile = ProviderCapabilities.normalizeProfile(config.providerProfile);
    config.thinkingMode = PlanningPolicy.thinkingMode(config.thinkingMode);
    config.thinkingEffort = PlanningPolicy.normalizeDeepSeekEffort(config.thinkingEffort);
    Learning.init();
    if (config.hudVersion < 1) {
      config.publicReply = false;
      config.hudVersion = 1;
    }
    try {
      Path library = ROOT.resolve("skills.json");
      if (Files.exists(library)) {
        JsonObject json = JsonParser.parseString(Files.readString(library)).getAsJsonObject();
        if (!json.has("skills") || !json.get("skills").isJsonObject())
          throw new IllegalArgumentException("Invalid library");
        Data loaded = GSON.fromJson(json, Data.class);
        if (loaded == null || loaded.skills == null)
          throw new IllegalArgumentException("Invalid skill library");
        mergeSkills(loaded, "legacy");
      }
    } catch (Exception e) {
      libraryReadable = false;
      Companion.log("全局技能库读取失败，原 skills.json 将保留，本次不覆盖；请备份并检查文件。");
    }
    data.skills = sharedSkills;
    if (config.disabledPackages == null) config.disabledPackages = new java.util.ArrayList<>();
    if (config.customLeftTapPrefixes == null) config.customLeftTapPrefixes = new java.util.ArrayList<>();
    if (config.customGeneratorBlocks == null) config.customGeneratorBlocks = new java.util.ArrayList<>();
    if (config.customSoundWarn == null) config.customSoundWarn = new java.util.ArrayList<>();
    if (config.customSoundInfo == null) config.customSoundInfo = new java.util.ArrayList<>();
    if (config.customSoundIgnore == null) config.customSoundIgnore = new java.util.ArrayList<>();
    if (config.customIgnoreKeyConflicts == null) config.customIgnoreKeyConflicts = new java.util.ArrayList<>();
    WhitelistPolicy.normalizeList(config.customLeftTapPrefixes, "left_tap");
    WhitelistPolicy.normalizeList(config.customGeneratorBlocks, "generator_blocks");
    WhitelistPolicy.normalizeList(config.customSoundWarn, "sound_warn");
    WhitelistPolicy.normalizeList(config.customSoundInfo, "sound_info");
    WhitelistPolicy.normalizeList(config.customSoundIgnore, "sound_ignore");
    WhitelistPolicy.normalizeList(config.customIgnoreKeyConflicts, "ignore_key_conflict");
    ModelProfileStore.ensureInitialized(config);
    SkillLibrary.refresh();
  }

  public static String scope() {
    return worldKey;
  }

  public static JsonObject reloadDecisionConfig() throws java.io.IOException {
    Config loaded;
    try {
      loaded = GSON.fromJson(Files.readString(ROOT.resolve("settings.json")), Config.class);
      if (loaded == null
          || !java.util.Set.of("OFF", "LOCAL", "CLOUD").contains(loaded.decisionMode))
        throw new IllegalArgumentException("invalid decision mode");
      if (!loaded.decisionMode.equals("OFF")) DecisionWire.profile(loaded);
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("[CONFIG_INVALID] 判断配置格式、模式或地址无效；保留当前配置");
    }
    var beforeReload = GSON.toJsonTree(config).getAsJsonObject();
    config.decisionMode = loaded.decisionMode;
    config.decisionCloudProvider = loaded.decisionCloudProvider;
    config.decisionCloudEndpoint = loaded.decisionCloudEndpoint;
    config.decisionCloudModel = loaded.decisionCloudModel;
    config.decisionCloudKey = loaded.decisionCloudKey;
    config.decisionLocalProtocol = loaded.decisionLocalProtocol;
    config.decisionLocalEndpoint = loaded.decisionLocalEndpoint;
    config.decisionLocalModel = loaded.decisionLocalModel;
    config.decisionLocalKey = loaded.decisionLocalKey;
    setDecisionAutoSubmit(loaded.decisionAutoSubmit);
    if (loaded.decisionProfiles != null && !loaded.decisionProfiles.isEmpty()) {
      config.decisionProfiles = loaded.decisionProfiles;
      if (loaded.activeDecisionProfileId != null)
        config.activeDecisionProfileId = loaded.activeDecisionProfileId;
    }
    if (loaded.localCredentials != null) {
      for (var entry : loaded.localCredentials.entrySet()) {
        if (entry.getKey() != null
            && entry.getValue() != null
            && "decision".equals(entry.getValue().scope)) {
          config.localCredentials.put(entry.getKey(), entry.getValue());
        }
      }
    }
    ModelProfileStore.ensureInitialized(config);
    DecisionService.invalidate();
    if (lastSavedConfig != null) {
      lastSavedConfig =
          SettingsChanges.merge(lastSavedConfig, beforeReload, GSON.toJsonTree(config).getAsJsonObject());
    }
    var out = new JsonObject();
    out.addProperty("status", "reloaded");
    out.addProperty("section", "decision");
    out.addProperty("mode", config.decisionMode);
    out.addProperty("applied", true);
    out.addProperty("auto_submit", config.decisionAutoSubmit);
    out.addProperty("provider", "LOCAL".equals(config.decisionMode)
        ? config.decisionLocalProtocol : config.decisionCloudProvider);
    return out;
  }

  static void setDecisionAutoSubmit(boolean enabled) {
    if (config.decisionAutoSubmit == enabled) return;
    config.decisionAutoSubmit = enabled;
    DecisionService.invalidate();
  }

  public static void connect() {
    Minecraft mc = Minecraft.getInstance();
    String server =
        mc.getCurrentServer() != null
            ? mc.getCurrentServer().ip
            : "singleplayer:"
                + (mc.getSingleplayerServer() != null
                    ? mc.getSingleplayerServer().getWorldData().getLevelName()
                    : "unknown");
    String next =
        mc.getSingleplayerServer() != null
            ? WorldScope.singleplayer(
                mc.getSingleplayerServer()
                    .getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT))
            : WorldScope.key(server);
    if (next.equals(worldKey)) return;
    Agent.clearPrivateSessionState();
    ToolResultLedger.shared().clearScope(worldKey);
    save();
    worldKey = next;
    data = new Data();
    worldReadable = true;
    try {
      if (Files.exists(dataFile())) {
        Data d = GSON.fromJson(Files.readString(dataFile()), Data.class);
        if (d == null) throw new IllegalArgumentException("Empty memory");
        validateSkills(d.skills);
        normalize(d);
        data = d;
      }
    } catch (Exception e) {
      worldReadable = false;
      Companion.log("记忆读取失败，原文件将保留且本次不会覆盖；已启用临时空白记忆。请先备份再导入有效记录。");
      try {
        Files.copy(dataFile(), ROOT.resolve("corrupt-" + System.currentTimeMillis() + ".json"));
      } catch (Exception ignored) {
      }
    }
    // Old singleplayer files used display names, which cannot safely identify a save folder.
    if (mc.getSingleplayerServer() != null
        && !Files.exists(dataFile())
        && Files.exists(ROOT.resolve("world-" + WorldScope.key(server) + ".json")))
      Companion.log("旧单人世界记忆按显示名保存，原文件已保留；新版本按存档路径隔离。请确认来源后通过面板导入旧备份。");
    migrateLegacySkills();
    mergeSkills(data, worldKey);
  }

  private static void migrateLegacySkills() {
    if (legacySkillsRead) return;
    legacySkillsRead = true;
    // Read only the small legacy skills section, never import another world's coordinates/facts.
    try (var files = Files.list(ROOT)) {
      for (Path path :
          files
              .filter(
                  p ->
                      p.getFileName().toString().startsWith("world-")
                          && p.toString().endsWith(".json"))
              .sorted()
              .toList()) {
        if (Files.size(path) > 16_000_000) continue;
        try {
          JsonObject json = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
          if (!json.has("skills")) continue;
          Data old = new Data();
          JsonObject only = new JsonObject();
          only.add("skills", json.get("skills"));
          old = GSON.fromJson(only, Data.class);
          String scope = path.getFileName().toString().substring(6).replace(".json", "");
          mergeSkills(old, scope);
        } catch (Exception e) {
          Companion.log("未迁移技能文件：" + path.getFileName() + "；原文件保留。");
        }
      }
    } catch (Exception e) {
      Companion.log("旧技能迁移未完成：" + e.getClass().getSimpleName());
    }
  }

  private static Path dataFile() {
    return ROOT.resolve("world-" + worldKey + ".json");
  }

  public static void normalize(Data d) {
    if (d.revokedMembers == null) d.revokedMembers = new LinkedHashSet<>();
    if (d.taskEvents == null) d.taskEvents = new ArrayList<>();
    if (d.bag == null) d.bag = new BagPolicy();
    if (d.bag.desired == null) d.bag.desired = new LinkedHashMap<>();
    if (d.bag.mandatory == null) d.bag.mandatory = new LinkedHashSet<>();
    if (d.bag.protectedItems == null) d.bag.protectedItems = new LinkedHashSet<>();
    if (d.stockTargets == null) d.stockTargets = new ArrayList<>();
    d.stockTargets.removeIf(x -> x == null || x.plan == null);
    if (d.logisticsRecords == null) d.logisticsRecords = new LinkedHashMap<>();
    if (d.favoriteOrders == null) d.favoriteOrders = new LinkedHashMap<>();
    if (d.members == null) d.members = new ArrayList<>();
    d.members.removeIf(m -> m == null || m.name == null || m.uuid == null || m.role == null);
    for (var m : d.members) {
      if (m.id == null || m.id.isBlank()) m.id = UUID.randomUUID().toString();
      if (m.delivery == null) m.delivery = "";
      if (m.report == null) m.report = "DEFAULT";
    }
    if (d.community == null) d.community = new CommunityBoard();
    if (d.community.tasks == null) d.community.tasks = new ArrayList<>();
    d.community.tasks.removeIf(
        t ->
            t == null
                || t.id == null
                || t.sender == null
                || t.name == null
                || t.text == null
                || t.dimension == null
                || t.state == null);
    for (var t : d.community.tasks) {
      if (t.orders == null) t.orders = new ArrayList<>();
      if (t.requires == null) t.requires = new LinkedHashMap<>();
      if (t.note == null) t.note = "";
      if (t.delivery == null) t.delivery = "";
      if (t.mentionId == null) t.mentionId = "";
      if (t.role == null || t.role.isBlank()) t.role = "MEMBER";
      if (t.runId == null) t.runId = "";
      if (t.worldScope == null) t.worldScope = "";
      int pipe = t.worldScope.indexOf('|');
      if (pipe >= 0) {
        String dimSuffix = t.worldScope.substring(pipe + 1).trim();
        t.worldScope = CompanionJournal.canonicalWorldScope(t.worldScope);
        if ((t.dimension == null || t.dimension.isBlank()) && !dimSuffix.isBlank()) {
          t.dimension = dimSuffix;
        }
      } else {
        t.worldScope = CompanionJournal.canonicalWorldScope(t.worldScope);
      }
      if (t.dateKey == null || t.dateKey.isBlank()) {
        t.dateKey = t.created > 0 ? CompanionJournal.dateKey(t.created) : "";
      }
      if (t.targetPlace == null) t.targetPlace = t.delivery;
      if (t.claimOwner == null) t.claimOwner = "";
      if (t.lastDriver == null) t.lastDriver = "";
      if (t.sourceEventId == null) t.sourceEventId = "";
      if (t.pendingRequestId == null) t.pendingRequestId = "";
      if (t.lastVerifiedSummary == null) t.lastVerifiedSummary = "";
      if (t.closedByOwner == null) t.closedByOwner = "";
      if (t.closedSummary == null) t.closedSummary = "";
      if (t.requestedOutcome == null) t.requestedOutcome = "";
      if (t.verifiedRef == null) t.verifiedRef = "";
      if (t.revision <= 0) t.revision = 1;
      if (t.activeDates == null) t.activeDates = new ArrayList<>();
      if (!t.dateKey.isBlank() && !t.activeDates.contains(t.dateKey)) t.activeDates.add(0, t.dateKey);
    }
    if (d.workJournal == null) d.workJournal = new CompanionJournal.Ledger();
    CompanionJournal.syncAll(d, worldKey);
    if (d.usageStats == null) d.usageStats = new LinkedHashMap<>();
    d.usageStats.entrySet().removeIf(e -> e.getValue() == null);
    for (var t : d.usageStats.values()) {
      if (t.requests < 0) t.requests = 0;
      if (t.failed < 0) t.failed = 0;
      if (t.usageReported < 0) t.usageReported = 0;
      if (t.cacheMiss < 0) t.cacheMiss = 0;
      if (t.cacheMissReported < 0) t.cacheMissReported = 0;
      if (t.pairedCacheHit < 0) t.pairedCacheHit = 0;
      if (t.pairedCacheMiss < 0) t.pairedCacheMiss = 0;
      if (t.pairedCacheSamples < 0) t.pairedCacheSamples = 0;
      if (t.cacheConflictSamples < 0) t.cacheConflictSamples = 0;
      if (t.cacheInvalidSamples < 0) t.cacheInvalidSamples = 0;
      if (t.logicalCalls < 0) t.logicalCalls = 0;
      if (t.httpSucceeded < 0) t.httpSucceeded = 0;
      if (t.interrupted < 0) t.interrupted = 0;
      if (t.protocolCompleted < 0) t.protocolCompleted = 0;
      if (t.actionsCompleted < 0) t.actionsCompleted = 0;
    }
    d.resourceDelivery = Rules.clean(d.resourceDelivery, 128);
    d.productionSource = Rules.clean(d.productionSource, 128);
    if (d.duty == null) d.duty = new CompanionDuty();
    d.duty.normalize();
    if (d.world == null) d.world = new WorldMemory();
    d.world.normalize();
    if (d.inventoryMemories == null) d.inventoryMemories = new LinkedHashMap<>();
    InventoryMemory.normalize(d.inventoryMemories);
    if (d.visualNotes == null) d.visualNotes = new LinkedHashMap<>();
    if (d.skillChecks == null) d.skillChecks = new LinkedHashMap<>();
    if (d.places == null) d.places = new LinkedHashMap<>();
    if (d.facts == null) d.facts = new ArrayList<>();
    if (d.journal == null) d.journal = new ArrayList<>();
    if (d.workLedger == null) d.workLedger = new ArrayList<>();
    d.workLedger.removeIf(e -> e == null || e.text == null || e.dimension == null);
    if (d.workLedger.size() > 120) d.workLedger.subList(0, d.workLedger.size() - 120).clear();
    if (d.goalBoards == null) d.goalBoards = new LinkedHashMap<>();
    d.goalBoards.entrySet().removeIf(e -> e.getKey() == null || e.getValue() == null);
    for (var s : d.goalBoards.values()) s.normalize();
    while (d.goalBoards.size() > 16) d.goalBoards.remove(d.goalBoards.keySet().iterator().next());
    if (d.rollbackJournals == null) d.rollbackJournals = new LinkedHashMap<>();
    d.rollbackJournals.entrySet().removeIf(e -> e.getKey() == null || e.getValue() == null);
    for (var l : d.rollbackJournals.values()) l.normalize();
    while (d.rollbackJournals.size() > 16)
      d.rollbackJournals.remove(d.rollbackJournals.keySet().iterator().next());
    if (d.blueprintCheckpoints == null) d.blueprintCheckpoints = new LinkedHashMap<>();
    d.blueprintCheckpoints.entrySet().removeIf(e -> e.getKey() == null || e.getValue() == null);
    while (d.blueprintCheckpoints.size() > 24)
      d.blueprintCheckpoints.remove(d.blueprintCheckpoints.keySet().iterator().next());
    if (d.scaffoldLedgers == null) d.scaffoldLedgers = new LinkedHashMap<>();
    d.scaffoldLedgers.entrySet().removeIf(e -> e.getKey() == null || e.getValue() == null);
    while (d.scaffoldLedgers.size() > 24)
      d.scaffoldLedgers.remove(d.scaffoldLedgers.keySet().iterator().next());
    if (d.materialPrepTasks == null) d.materialPrepTasks = new LinkedHashMap<>();
    d.materialPrepTasks.entrySet().removeIf(e -> e.getKey() == null || e.getValue() == null);
    // Only safely terminated history may be reclaimed. Paused, in-flight and unresolved
    // production tasks stay readable and resumable even when more than 32 records exist.
    ProductionCheckpoint.pruneHistorical(d.materialPrepTasks, ProductionCheckpoint.MAX_TASKS);
    normalizeCheckpoints(d);
  }

  static void normalizeCheckpoints(Data d) {
    if (d.checkpoints == null) d.checkpoints = new LinkedHashMap<>();
    RecoveryReview.normalizeCheckpoints(d.checkpoints);
  }

  public static String worldDimKey() {
    var lvl = Minecraft.getInstance().level;
    return worldKey + "|" + (lvl == null ? "" : lvl.dimension().location().toString());
  }

  public static GoalBoard.State goalBoard() {
    if (data.goalBoards == null) data.goalBoards = new LinkedHashMap<>();
    var s = data.goalBoards.computeIfAbsent(worldDimKey(), k -> new GoalBoard.State());
    s.normalize();
    return s;
  }

  public static RollbackJournal.Log rollbackLog() {
    if (data.rollbackJournals == null) data.rollbackJournals = new LinkedHashMap<>();
    var log = data.rollbackJournals.computeIfAbsent(worldDimKey(), k -> new RollbackJournal.Log());
    log.normalize();
    return log;
  }

  public static JsonArray scaffoldLedger() {
    if (data == null) return new JsonArray();
    if (data.scaffoldLedgers == null) data.scaffoldLedgers = new LinkedHashMap<>();
    return data.scaffoldLedgers.computeIfAbsent(worldDimKey(), k -> new JsonArray());
  }

  public static void disconnect() {
    Agent.clearPrivateSessionState();
    ToolResultLedger.shared().clearScope(worldKey);
    save();
    worldKey = "disconnected";
    data = new Data();
    data.skills = sharedSkills;
  }

  /** Persist only settings.json (skipping world data normalization/serialization) for snappy UI toggles. */
  public static void saveSettingsOnly() {
    if (controlLock == null || !controlLock.isValid()) {
      if (!Panel.managing(Minecraft.getInstance().screen) && !Agent.enabled) return;
      if (!claimControl()) return;
    }
    try {
      Files.createDirectories(ROOT);
      saveSettings();
    } catch (Exception e) {
      Companion.log("设置保存失败，保留磁盘上的文件：" + e.getClass().getSimpleName());
    }
  }

  /** Persist settings.json atomically and rethrow errors so callers can roll back in-memory state. */
  public static void saveSettingsAtomicChecked() throws Exception {
    ModelProfileStore.ensureInitialized(config);
    saveSettings();
  }

  public static void mutateSettingsChecked(Runnable mutation) throws Exception {
    ModelProfileStore.runWithRollback(config, mutation, Store::saveSettingsAtomicChecked);
  }

  public static void applyMainProfile(String id) throws Exception {
    mutateSettingsChecked(() -> ModelProfileStore.applyMain(config, id));
    Agent.onModelProfileApplied();
  }

  public static void applyDecisionProfile(String id) throws Exception {
    mutateSettingsChecked(() -> ModelProfileStore.applyDecision(config, id));
    DecisionService.invalidate();
  }

  /** Marks memory dirty; Companion.tick merges pending writes into one save about every 5 seconds. */
  public static void saveSoon() {
    dirty = true;
  }

  /** Writes once when saveSoon() requests are pending (periodic tick, disconnect or logout). */
  public static void flushPending() {
    if (dirty) save();
  }

  public static void save() {
    dirty = false;
    // Two launchers may share one game directory. The window selected in the
    // panel owns persistence until it exits; the passive window never overwrites it.
    if (controlLock == null || !controlLock.isValid()) {
      if (!Panel.managing(Minecraft.getInstance().screen) && !Agent.enabled) return;
      if (!claimControl()) return;
    }
    try {
      normalize(data);
      Files.createDirectories(ROOT);
      try {
        saveSettings();
      } catch (Exception e) {
        Companion.log("设置保存失败，保留磁盘上的文件：" + e.getClass().getSimpleName());
      }
      Learning.save();
      Path presetsPath = ROOT.resolve("presets.json");
      if (!presetsWritten || !Files.exists(presetsPath)) {
        atomic(presetsPath, GSON.toJson(SkillCatalog.catalog()));
        presetsWritten = true;
      }
      if (libraryReadable) {
        Path skillsPath = ROOT.resolve("skills.json");
        String skillsJson = GSON.toJson(MemoryLayout.library(GSON.toJsonTree(sharedSkills)));
        if (!skillsJson.equals(lastSavedSkillsJson) || !Files.exists(skillsPath)) {
          atomic(skillsPath, skillsJson);
          lastSavedSkillsJson = skillsJson;
        }
      }
      if (worldReadable && !worldKey.equals("disconnected")) writeWorld();
    } catch (Exception e) {
      Companion.log("保存失败：" + e.getClass().getSimpleName());
    }
  }

  private static void saveSettings() throws Exception {
    var path = ROOT.resolve("settings.json");
    var current = GSON.toJsonTree(config).getAsJsonObject();
    if (!Files.exists(path)) {
      atomic(path, GSON.toJson(current));
    } else {
      if (current.equals(lastSavedConfig)) return;
      var disk = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
      var merged = lastSavedConfig == null ? current : SettingsChanges.merge(disk, lastSavedConfig, current);
      if (!merged.equals(disk)) atomic(path, GSON.toJson(merged));
    }
    lastSavedConfig = current;
  }

  /** Persist an accepted task ID before the first potentially irreversible action. */
  static boolean saveWorld() {
    if (!worldReadable || worldKey.equals("disconnected") || !hasControl()) return false;
    try {
      normalize(data);
      Files.createDirectories(ROOT);
      writeWorld();
      return true;
    } catch (Exception e) {
      Companion.log("世界任务记录保存失败：" + e.getClass().getSimpleName());
      return false;
    }
  }

  private static void writeWorld() throws Exception {
    atomic(
        dataFile(),
        GSON.toJson(MemoryLayout.world(GSON.toJsonTree(data).getAsJsonObject(), worldKey)));
  }

  private static void atomic(Path p, String text) throws Exception {
    Path tmp = p.resolveSibling(p.getFileName() + ".tmp");
    Files.writeString(tmp, text, StandardCharsets.UTF_8);
    try {
      Files.move(tmp, p, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  public static void fact(String text, String source) {
    data.facts.add(new Fact(Rules.clean(text, 2000), source));
    save();
  }

  public static void journal(String text) {
    data.journal.add(Instant.now() + " " + Rules.clean(text, 1000));
    if (data.journal.size() > 5000) data.journal.subList(0, 1000).clear();
  }

  public static Path backup() throws Exception {
    if (!worldReadable) {
      // The in-memory data is a temporary blank memory; never let it become the "latest backup".
      if (worldKey.equals("disconnected") || !Files.exists(dataFile()))
        throw new IllegalStateException("当前为临时空白记忆，且没有可备份的原世界文件");
      Files.createDirectories(ROOT);
      Path original =
          ROOT.resolve("unreadable-original-" + worldKey + "-" + System.currentTimeMillis() + ".json");
      Files.copy(dataFile(), original);
      return original;
    }
    save();
    Path p = ROOT.resolve("backup-" + worldKey + "-" + System.currentTimeMillis() + ".json");
    Files.writeString(p, GSON.toJson(data));
    return p;
  }

  private static boolean blankMemory(Data d) {
    return d.places.isEmpty()
        && d.facts.isEmpty()
        && (d.checkpoints == null || d.checkpoints.isEmpty())
        && d.inventoryMemories.isEmpty()
        && d.workLedger.isEmpty()
        && d.stockTargets.isEmpty()
        && d.logisticsRecords.isEmpty()
        && (d.goalBoards == null || d.goalBoards.isEmpty())
        && (d.rollbackJournals == null || d.rollbackJournals.isEmpty())
        && (d.blueprintCheckpoints == null || d.blueprintCheckpoints.isEmpty())
        && (d.workJournal == null || d.workJournal.entries == null || d.workJournal.entries.isEmpty())
        && (d.scaffoldLedgers == null || d.scaffoldLedgers.isEmpty());
  }

  public static void restoreLatest() throws Exception {
    if (worldKey.equals("disconnected")) throw new IllegalStateException("请先进入世界");
    List<Path> candidates;
    try (var stream = Files.list(ROOT)) {
      candidates =
          stream
              .filter(f -> f.getFileName().toString().startsWith("backup-" + worldKey + "-"))
              .sorted(Comparator.comparing((Path f) -> f.getFileName().toString()).reversed())
              .toList();
    }
    if (candidates.isEmpty()) throw new IllegalStateException("没有此服务器的备份");
    Data d = null;
    for (Path p : candidates) {
      Data candidate;
      try {
        candidate = GSON.fromJson(Files.readString(p), Data.class);
      } catch (Exception e) {
        continue;
      }
      if (candidate == null
          || candidate.places == null
          || candidate.facts == null
          || candidate.skills == null) continue;
      normalize(candidate);
      // A blank backup taken while the world file was unreadable would replace the real file.
      if (!worldReadable && blankMemory(candidate)) continue;
      d = candidate;
      break;
    }
    if (d == null) throw new IllegalStateException("备份格式不正确或只有临时空白记忆的备份");
    if (worldReadable || Files.exists(dataFile())) backup();
    importData(d);
  }
}
