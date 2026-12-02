package dev.mibao.companion.neo.contract;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/** Shared configuration, identity/persona document, and dialogue history port for NeoForge UI & drivers. */
public interface NeoSettingsPort {
  record SettingsSnapshot(
      String name,
      String owner,
      String goal,
      String mentionAliases,
      String driver,
      String theme,
      String avatar,
      String avatarStyle,
      boolean conversationMemory,
      String mentionJudgeMode,
      int mentionFollowupSeconds,
      boolean mentionBurstMerge,
      boolean publicReply,
      boolean allowGuestChat,
      boolean harnessWakeEnabled,
      String harnessWakeUrl,
      String activeMainProfileId,
      String activeDecisionProfileId) {}

  final class MutableSettings {
    public String name;
    public String owner;
    public String goal;
    public String mentionAliases;
    public String driver;
    public String theme;
    public String avatar;
    public String avatarStyle;
    public boolean conversationMemory;
    public String mentionJudgeMode;
    public int mentionFollowupSeconds;
    public boolean mentionBurstMerge;
    public boolean publicReply;
    public boolean allowGuestChat;
    public boolean harnessWakeEnabled;
    public String harnessWakeUrl;
    public String activeMainProfileId;
    public String activeDecisionProfileId;

    public MutableSettings(SettingsSnapshot src) {
      this.name = src.name();
      this.owner = src.owner();
      this.goal = src.goal();
      this.mentionAliases = src.mentionAliases();
      this.driver = src.driver();
      this.theme = src.theme();
      this.avatar = src.avatar();
      this.avatarStyle = src.avatarStyle();
      this.conversationMemory = src.conversationMemory();
      this.mentionJudgeMode = src.mentionJudgeMode();
      this.mentionFollowupSeconds = src.mentionFollowupSeconds();
      this.mentionBurstMerge = src.mentionBurstMerge();
      this.publicReply = src.publicReply();
      this.allowGuestChat = src.allowGuestChat();
      this.harnessWakeEnabled = src.harnessWakeEnabled();
      this.harnessWakeUrl = src.harnessWakeUrl();
      this.activeMainProfileId = src.activeMainProfileId();
      this.activeDecisionProfileId = src.activeDecisionProfileId();
    }

    public SettingsSnapshot toSnapshot() {
      return new SettingsSnapshot(
          name,
          owner,
          goal,
          mentionAliases,
          driver,
          theme,
          avatar,
          avatarStyle,
          conversationMemory,
          mentionJudgeMode,
          mentionFollowupSeconds,
          mentionBurstMerge,
          publicReply,
          allowGuestChat,
          harnessWakeEnabled,
          harnessWakeUrl,
          activeMainProfileId,
          activeDecisionProfileId);
    }
  }

  record DialogueLine(long at, String dimension, String kind, String text) {}

  record HistoryView(List<DialogueLine> lines, int skippedMalformed, String error) {}

  SettingsSnapshot snapshot();

  SettingsSnapshot update(Consumer<MutableSettings> mutator);

  String personaText();

  void savePersona(String text) throws Exception;

  String preferencesText();

  void savePreferences(String text) throws Exception;

  HistoryView recentDialogue(int limit);

  Set<UUID> authorizedPlayers();

  boolean authorizePlayer(UUID id);

  boolean revokePlayer(UUID id);

  boolean harnessEnabled();

  void toggleHarness();

  void emergencyStop();
}
