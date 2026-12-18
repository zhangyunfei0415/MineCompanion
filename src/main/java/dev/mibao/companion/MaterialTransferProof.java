package dev.mibao.companion;

import com.google.gson.JsonObject;

/** Quantity evidence for reconciling a single material operation after interruption. */
final class MaterialTransferProof {
  private MaterialTransferProof() {}

  static int heldGap(int target, int held) {
    return Math.max(0, target - held);
  }

  static int verifiedWithdrawal(
      int requested, int heldBefore, int heldAfter, long sourceBefore, long sourceAfter) {
    return verifiedTransfer(requested, heldBefore, heldAfter, sourceBefore, sourceAfter, false);
  }

  static int verifiedTransfer(int requested, int heldBefore, int heldAfter,
      long sourceBefore, long sourceAfter, boolean deposit) {
    if (sourceBefore < 0 || sourceAfter < 0) return 0;
    long sourceDelta = deposit ? sourceAfter - sourceBefore : sourceBefore - sourceAfter;
    int moved = deposit ? heldBefore - heldAfter : heldAfter - heldBefore;
    return moved > 0 && moved <= requested && moved == sourceDelta ? moved : 0;
  }

  static boolean sameSession(String reference, String scope, long epoch,
      String expectedReference, String actualScope, long actualEpoch) {
    return reference.equals(expectedReference) && scope.equals(actualScope) && epoch == actualEpoch;
  }

  static boolean originalSmeltTake(JsonObject evidence, int expected) {
    if (expected <= 0
        || evidence == null
        || !evidence.has("synchronized")
        || !evidence.get("synchronized").getAsBoolean()
        || !evidence.has("output_taken_confirmed")
        || evidence.get("output_taken_confirmed").getAsInt() != expected) return false;
    if (evidence.has("unaccounted_input")
        && evidence.get("unaccounted_input").isJsonPrimitive()
        && evidence.get("unaccounted_input").getAsInt() != 0) return false;
    if (evidence.has("business_success")
        && evidence.get("business_success").isJsonPrimitive()
        && !evidence.get("business_success").getAsBoolean()) return false;
    return true;
  }
}
