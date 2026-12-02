package dev.mibao.companion.neo.identity;

import java.util.Set;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NumericTag;
import net.minecraft.nbt.Tag;

/** Exact component and field allowlists for comparing synchronized snapshots. */
final class VolatileComponentPolicy {
  private static final Set<String> CUSTOM_DATA_TIMERS =
      Set.of("Progress", "BurnTime", "CookTime", "TickCount", "LastTick", "LastUpdate", "Cooldown");
  private static final Set<String> CUSTOM_DATA_ENERGY =
      Set.of("Energy", "EnergyStored", "StoredEnergy");

  private VolatileComponentPolicy() {}

  static CompoundTag normalize(CompoundTag patch) {
    CompoundTag result = patch.copy();
    normalizeEnergy(result.get("mekanism:energy"));
    normalizeTankAmounts(result.get("mekanism:fluids"), "fluid_tanks");
    normalizeTankAmounts(result.get("mekanism:chemicals"), "chemical_tanks");
    if (result.get("minecraft:custom_data") instanceof CompoundTag customData) {
      boolean changed = stripNumeric(customData, CUSTOM_DATA_TIMERS);
      changed |= stripNumeric(customData, CUSTOM_DATA_ENERGY);
      if (customData.get("BlockEntityTag") instanceof CompoundTag blockEntity) {
        boolean blockChanged = stripNumeric(blockEntity, CUSTOM_DATA_TIMERS);
        blockChanged |= stripNumeric(blockEntity, CUSTOM_DATA_ENERGY);
        if (blockChanged && blockEntity.isEmpty()) customData.remove("BlockEntityTag");
        changed |= blockChanged;
      }
      if (customData.get("mekData") instanceof CompoundTag mekanism) {
        if (mekanism.get("energyStored") instanceof NumericTag) {
          mekanism.remove("energyStored");
          if (mekanism.isEmpty()) customData.remove("mekData");
          changed = true;
        }
      }
      if (changed && customData.isEmpty()) result.remove("minecraft:custom_data");
    }
    return result;
  }

  private static void normalizeEnergy(Tag encodedEnergy) {
    if (!(encodedEnergy instanceof CompoundTag energy)) return;
    Tag containers = energy.get("energy_containers");
    if (containers instanceof LongArrayTag array) {
      energy.putLongArray("energy_containers", new long[array.size()]);
    } else if (containers instanceof ListTag list
        && list.stream().allMatch(NumericTag.class::isInstance)) {
      energy.putLongArray("energy_containers", new long[list.size()]);
    }
  }

  private static void normalizeTankAmounts(Tag encodedTanks, String key) {
    if (!(encodedTanks instanceof CompoundTag tanks) || !(tanks.get(key) instanceof ListTag list)) {
      return;
    }
    for (Tag entry : list) {
      if (entry instanceof CompoundTag tank
          && tank.contains("id", Tag.TAG_STRING) && tank.get("amount") instanceof NumericTag) {
        tank.remove("amount");
      }
    }
  }

  private static boolean stripNumeric(CompoundTag tag, Set<String> keys) {
    boolean changed = false;
    for (String key : keys) {
      if (tag.get(key) instanceof NumericTag) {
        tag.remove(key);
        changed = true;
      }
    }
    return changed;
  }
}
