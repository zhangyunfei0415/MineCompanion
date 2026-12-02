package dev.mibao.companion;

import net.minecraft.world.item.ItemStack;

/**
 * Turns live client-side cursor state into the plain fingerprints {@link CursorAuthority} compares.
 *
 * <p>Kept separate from the reconciliation rules so those stay testable without a running client:
 * this class is the only place that reads {@code getCarried()} and the server receipt.
 */
public final class CursorEvidence {
  /**
   * Fingerprint of a stack for comparison.
   *
   * @param stack the stack, possibly {@code ItemStack.EMPTY}
   * @return an empty string for an empty stack, otherwise {@link WorldSense#fingerprint(ItemStack)}
   */
  public static String fingerprint(ItemStack stack) {
    return stack == null || stack.isEmpty() ? "" : WorldSense.fingerprint(stack);
  }

  /**
   * Fingerprint of what the server last said the cursor holds.
   *
   * @return an empty string when no receipt arrived or the receipt says empty
   */
  public static String serverFingerprint() {
    return fingerprint(InventoryEvidence.cursor);
  }

  /**
   * Age of the server cursor receipt.
   *
   * @return milliseconds since the receipt, or -1 when no receipt has arrived
   */
  public static long serverAge() {
    return InventoryEvidence.receivedAt == 0
        ? -1L
        : Math.max(0L, System.currentTimeMillis() - InventoryEvidence.receivedAt);
  }

  /**
   * Reconciles the live cursor against the server receipt.
   *
   * @param clientStack what {@code containerMenu.getCarried()} currently shows
   * @return the verdict for the caller to gate world work on
   */
  public static CursorAuthority.Verdict current(ItemStack clientStack) {
    return CursorAuthority.compare(fingerprint(clientStack), serverFingerprint(), serverAge());
  }

  /**
   * Model-facing refusal for the current cursor state.
   *
   * @param clientStack what {@code containerMenu.getCarried()} currently shows
   * @return an empty string when world work may proceed
   */
  public static String refusal(ItemStack clientStack) {
    return CursorAuthority.refusal(current(clientStack));
  }

  private CursorEvidence() {}
}
