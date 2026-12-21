package dev.mibao.companion;

import java.util.function.LongConsumer;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;
import net.minecraft.client.Minecraft;

/** A bounded wait for vanilla to sample an owned sneak overlay before dispatching an interaction. */
final class SneakHold {
  private static final int WARMUP_TICKS = 8;
  private final LongConsumer release;
  private long token;
  private int waited;
  private boolean failed;

  SneakHold() {
    this(PlayerControls::releaseSneak);
  }

  SneakHold(LongConsumer release) {
    this.release = release;
  }

  boolean holdReady(String owner) {
    var mc = Minecraft.getInstance();
    var player = mc.player;
    boolean permitted = Agent.enabled && !Agent.paused && !LocalDialogue.editing
        && Companion.inputFocusPermitted() && mc.gui.screen() == null && player != null
        && player.isAlive() && !player.isPassenger() && mc.level != null
        && mc.level.hasChunkAt(player.blockPosition()) && mc.getConnection() != null
        && player.containerMenu == player.inventoryMenu;
    return holdReady(permitted, () -> PlayerControls.requestSneak(owner), PlayerControls::sneakTickApplied);
  }

  boolean holdReady(boolean permitted, LongSupplier acquire, LongPredicate applied) {
    if (failed) return false;
    if (!permitted || (token == 0 && (token = acquire.getAsLong()) == 0)) return deny();
    if (applied.test(token)) {
      waited = 0;
      return true;
    }
    return ++waited < WARMUP_TICKS ? false : deny();
  }

  private boolean deny() {
    release();
    failed = true;
    return false;
  }

  boolean failed() {
    return failed;
  }

  void release() {
    if (token != 0) release.accept(token);
    token = 0;
    waited = 0;
    failed = false;
  }
}
