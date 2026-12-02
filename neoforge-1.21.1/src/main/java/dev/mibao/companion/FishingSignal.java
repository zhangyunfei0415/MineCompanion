package dev.mibao.companion;

import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.world.entity.projectile.FishingHook;

/** Reads the client's synchronized bite flag. No server fishing timers or loot tables are read. */
final class FishingSignal {
  private static final EntityDataAccessor<Boolean> BITING = accessor();

  @SuppressWarnings("unchecked")
  private static EntityDataAccessor<Boolean> accessor() {
    try {
      var field = FishingHook.class.getDeclaredField("DATA_BITING");
      field.setAccessible(true);
      return (EntityDataAccessor<Boolean>) field.get(null);
    } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
      return null;
    }
  }

  static Boolean biting(FishingHook hook) {
    return BITING == null ? null : hook.getEntityData().get(BITING);
  }

  private FishingSignal() {}
}
