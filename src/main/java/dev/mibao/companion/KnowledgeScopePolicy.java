package dev.mibao.companion;

/**
 * Composite verification key for reusable skill experience. A different mod set/version or a
 * recipe reload generation must not reuse an old verification result. Store.data itself is
 * per-world/per-server, so no coordinate or inventory key enters this portable scope.
 */
final class KnowledgeScopePolicy {
  private KnowledgeScopePolicy() {}

  static String libraryKey(
      String skillId, String environmentKey, String definitionKey, long reloadGeneration) {
    return "library:"
        + (skillId == null ? "" : skillId)
        + ":"
        + (environmentKey == null ? "" : environmentKey)
        + ":"
        + (definitionKey == null ? "" : definitionKey)
        + ":g"
        + Math.max(0L, reloadGeneration);
  }

  /** A stale key means the check must be displayed as pending verification, never as success. */
  static boolean isCurrent(String storedKey, String currentKey) {
    return storedKey != null && storedKey.equals(currentKey) && !storedKey.isEmpty();
  }
}
