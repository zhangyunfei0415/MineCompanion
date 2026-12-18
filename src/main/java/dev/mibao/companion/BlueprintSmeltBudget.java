package dev.mibao.companion;

/** One explicitly fueled ordinary-furnace batch, using synchronized recipe yield and burn time. */
final class BlueprintSmeltBudget {
  record Batch(int input, int fuel, int output) {}

  static boolean usableFurnaceFuel(boolean originalMenu, boolean lit, int storedFuel,
      boolean sameFuel, int previouslyConfirmed) {
    return storedFuel == 0 && !lit
        || originalMenu && (storedFuel == 0 || sameFuel && storedFuel <= previouslyConfirmed);
  }

  static Batch batch(int missing, int availableInput, int fuelLimit, int cookingTicks, int fuelTicks,
      int outputPerInput, int outputStackSize) {
    if (missing < 1 || availableInput < 1 || fuelLimit < 1 || cookingTicks < 1 || fuelTicks < 1
        || outputPerInput < 1 || outputStackSize < outputPerInput) return new Batch(0, 0, 0);
    long wantedInput = ((long) missing + outputPerInput - 1) / outputPerInput;
    long limitByFuel = (long) fuelLimit * fuelTicks / cookingTicks;
    int count = (int) Math.min(Math.min(Math.min(wantedInput, availableInput), limitByFuel),
        Math.min(64, outputStackSize / outputPerInput));
    int fuel = (int) (((long) count * cookingTicks + fuelTicks - 1) / fuelTicks);
    return new Batch(count, fuel, count * outputPerInput);
  }
}
