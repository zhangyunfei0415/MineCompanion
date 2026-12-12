package dev.mibao.companion;

/** Compatibility name used by input gates. All editable pages live in the single desk. */
public final class Panel {
  /** Shared marker implemented by companion management / notice screens. */
  public interface ManagedScreen {}

  public static boolean managing(Object screen) {
    return screen instanceof ManagedScreen
        || screen instanceof WorkbenchScreen
        || screen instanceof TaskTimelineScreen
        || screen instanceof FollowTargetScreen
        || screen instanceof ExplorationMapScreen
        || screen instanceof HudLayoutEditor
        || screen instanceof NoticeScreen
        || screen instanceof RecipeBrowserScreen
        || screen instanceof CompanionHistoryScreen;
  }

  private Panel() {}
}
