package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PersonaPresetsAndMemoryViewTest {

  @Test
  void presetsCoverAllAvatarsAndKeepTruthConstraints() {
    var all = PersonaPresets.all();
    assertEquals(4, all.size());
    for (var preset : all) {
      assertFalse(preset.id().isBlank());
      assertFalse(preset.label().isBlank());
      assertFalse(preset.content().isBlank());
      assertTrue(
          preset.content().contains("不虚构")
              || preset.content().contains("绝不硬编")
              || preset.content().contains("真实回执")
              || preset.content().contains("事实"),
          preset.id());
    }
    assertEquals("DEEPSEEK", PersonaPresets.forAvatar("DEEPSEEK").id());
    assertEquals("CHATGPT", PersonaPresets.forAvatar("CHATGPT").id());
    assertEquals("GEMINI", PersonaPresets.forAvatar("GEMINI").id());
    assertEquals("DEFAULT", PersonaPresets.forAvatar("UNKNOWN").id());
  }

  @Test
  void activeMentionTriggersDeduplicateCaseInsensitivelyInPriorityOrder() {
    var triggers = PersonaPresets.activeMentionTriggers("Jull", "BotPlayer", "小勤, jull, 勤宝, botplayer");
    assertEquals(List.of("Jull", "BotPlayer", "小勤", "勤宝"), triggers);

    var emptyAlias = PersonaPresets.activeMentionTriggers("小勤", "", "  ");
    assertEquals(List.of("小勤"), emptyAlias);

    assertTrue(SettingsCatalog.search("鲸娘").stream().anyMatch(e -> e.page() == 2 && e.section() == -1));
    assertTrue(SettingsCatalog.search("龙娘").stream().anyMatch(e -> e.page() == 2));
    assertTrue(SettingsCatalog.search("别名").stream().anyMatch(e -> e.page() == 2));
  }

  @Test
  void tolerantBookSkipsMalformedLinesAndRedactsSecrets(@TempDir Path folder) throws Exception {
    var book = new ConversationBook(folder);
    String scope = "a".repeat(64);
    book.append(scope, "minecraft:overworld", "user", "普通消息");
    book.append(scope, "minecraft:overworld", "user", "Bearer sk-secret123456");
    Files.writeString(
        folder.resolve("world-" + scope + ".jsonl"),
        Files.readString(folder.resolve("world-" + scope + ".jsonl")) + "{broken_line\n");
    assertThrows(Exception.class, () -> book.read(scope, 10));
    var tolerant = book.readTolerant(scope, 10);
    assertEquals(1, tolerant.skippedMalformed());
    assertEquals(2, tolerant.events().size());
    assertEquals("普通消息", tolerant.events().get(0).text());
    assertEquals("内容已隐藏：可能包含凭据", tolerant.events().get(1).text());
  }
}
