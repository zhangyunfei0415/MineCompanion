package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/** W7 rc4 reusable skill checks are isolated by mod environment, definition and recipe reload. */
class Rc4KnowledgeScopeTest {
  @Test
  void recipeReloadGenerationInvalidatesPreviousSkillCheckKey() {
    String before = KnowledgeScopePolicy.libraryKey("build-hut", "envA", "defA", 7L);
    String after = KnowledgeScopePolicy.libraryKey("build-hut", "envA", "defA", 8L);
    assertNotEquals(before, after);
    assertTrue(KnowledgeScopePolicy.isCurrent(before, before));
    assertFalse(KnowledgeScopePolicy.isCurrent(before, after));
  }

  @Test
  void environmentDefinitionAndWorldScopeChangesDoNotReuseVerification() {
    String base = KnowledgeScopePolicy.libraryKey("farm", "envA", "defA", 1L);
    assertNotEquals(base, KnowledgeScopePolicy.libraryKey("farm", "envB", "defA", 1L));
    assertNotEquals(base, KnowledgeScopePolicy.libraryKey("farm", "envA", "defB", 1L));
    assertFalse(KnowledgeScopePolicy.isCurrent(base, ""));
    assertFalse(KnowledgeScopePolicy.isCurrent(null, base));
  }
}
