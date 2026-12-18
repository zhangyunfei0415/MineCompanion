package dev.mibao.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.*;

/**
 * Dynamic structural capability & slot-role classifier for vanilla, wireless AE2, RS, and
 * over-stack modded containers. Never hardcodes slot indices and never mutates {@code can_pickup}.
 * Zero {@code net.minecraft.*} dependencies.
 */
public final class ContainerCapabilityProbe {
  public enum SlotRole {
    PLAYER_MAIN,
    PLAYER_HOTBAR,
    CRAFT_INPUT,
    CRAFT_RESULT,
    NETWORK_VIEW,
    STORAGE,
    EQUIPMENT,
    UPGRADE,
    FILTER_OR_GHOST,
    UNKNOWN
  }

  public record SlotDescriptor(
      int slot,
      String slotClassName,
      String semanticId,
      boolean playerInventory,
      int containerSlot,
      boolean mayPickup,
      boolean mayPlace,
      int count,
      int maxStack) {}

  public record MenuCapabilities(
      boolean canObserveNetwork,
      boolean canFetch,
      boolean canDeposit,
      boolean canCraftGrid,
      boolean canTakeResult,
      boolean overstackDetected,
      Map<Integer, SlotRole> roles,
      String fallbackAdvice) {
    public JsonObject toJson() {
      var o = new JsonObject();
      o.addProperty("can_observe_network", canObserveNetwork);
      o.addProperty("can_fetch", canFetch);
      o.addProperty("can_deposit", canDeposit);
      o.addProperty("can_craft_grid", canCraftGrid);
      o.addProperty("can_take_result", canTakeResult);
      o.addProperty("overstack_detected", overstackDetected);
      if (!fallbackAdvice.isBlank()) o.addProperty("fallback_advice", fallbackAdvice);
      var roleCounts = new JsonObject();
      Map<SlotRole, Integer> counts = new EnumMap<>(SlotRole.class);
      for (var r : roles.values()) counts.merge(r, 1, Integer::sum);
      for (var e : counts.entrySet()) roleCounts.addProperty(e.getKey().name().toLowerCase(Locale.ROOT), e.getValue());
      o.add("role_counts", roleCounts);
      return o;
    }

    public JsonArray slotRolesJson() {
      var arr = new JsonArray();
      for (var e : new TreeMap<>(roles).entrySet()) {
        var row = new JsonObject();
        row.addProperty("slot", e.getKey());
        row.addProperty("role", e.getValue().name().toLowerCase(Locale.ROOT));
        arr.add(row);
      }
      return arr;
    }
  }

  private ContainerCapabilityProbe() {}

  public static SlotRole classifySlot(SlotDescriptor d) {
    if (d == null) return SlotRole.UNKNOWN;
    String cls = d.slotClassName() == null ? "" : d.slotClassName().toLowerCase(Locale.ROOT);
    String sem = d.semanticId() == null ? "" : d.semanticId().toLowerCase(Locale.ROOT);

    if (d.playerInventory()) {
      if (d.containerSlot() >= 0 && d.containerSlot() < 9) return SlotRole.PLAYER_HOTBAR;
      if (d.containerSlot() >= 9 && d.containerSlot() < 36) return SlotRole.PLAYER_MAIN;
      return SlotRole.EQUIPMENT;
    }

    if (sem.contains("armor")
        || sem.contains("offhand")
        || sem.contains("curio")
        || cls.contains("armor")
        || cls.contains("offhand")
        || cls.contains("curio")
        || cls.contains("bauble")
        || cls.contains("equip")) {
      return SlotRole.EQUIPMENT;
    }
    if (sem.contains("upgrade")
        || cls.contains("upgrade")
        || cls.contains("magnet")
        || cls.contains("card")
        || sem.contains("view_cell")) {
      return SlotRole.UPGRADE;
    }
    if (sem.contains("encoded_pattern")
        || sem.contains("blank_pattern")
        || sem.contains("processing_")
        || cls.contains("fakeslot")
        || cls.contains("ghost")
        || cls.contains("filter")
        || cls.contains("display")
        || cls.contains("sample")) {
      return SlotRole.FILTER_OR_GHOST;
    }
    if (sem.contains("craft_result")
        || sem.contains("output")
        || cls.contains("resultslot")
        || cls.contains("outputslot")
        || cls.contains("craftingresult")) {
      return SlotRole.CRAFT_RESULT;
    }
    if (sem.contains("crafting_grid")
        || sem.contains("craft_input")
        || cls.contains("craftingmatrix")
        || cls.contains("craftgrid")
        || cls.contains("matrixslot")) {
      return SlotRole.CRAFT_INPUT;
    }
    // AE also labels virtual slots STORAGE. Require a physical storage class to override it.
    boolean physicalStorage = cls.endsWith(".storageslot") && cls.contains("sophisticated");
    if (cls.contains("reposlot") || cls.contains("networkslot")
        || (sem.equals("storage") && !physicalStorage)) {
      return SlotRole.NETWORK_VIEW;
    }
    if (!d.mayPickup() && !d.mayPlace()) {
      return SlotRole.UNKNOWN;
    }
    if (cls.contains("storage")
        || cls.contains("chest")
        || cls.contains("drawer")
        || cls.contains("barrel")
        || cls.contains("sophisticated")
        || cls.contains("itemhandler")) {
      return SlotRole.STORAGE;
    }
    return SlotRole.UNKNOWN;
  }

  public static MenuCapabilities probe(
      String menuClassName,
      boolean networkRepoAvailable,
      boolean isWirelessMenu,
      boolean wirelessBindingValid,
      List<SlotDescriptor> descriptors) {
    Map<Integer, SlotRole> roles = new LinkedHashMap<>();
    boolean hasCraftInput = false;
    boolean hasVerifiedResult = false;
    boolean hasStorageExtract = false;
    boolean hasStorageInsert = false;
    boolean overstack = false;
    StringBuilder advice = new StringBuilder();

    if (descriptors != null) {
      for (SlotDescriptor d : descriptors) {
        SlotRole role = classifySlot(d);
        roles.put(d.slot(), role);
        if (!d.playerInventory() && d.count() > 64) {
          overstack = true;
        }
        if (role == SlotRole.CRAFT_INPUT && (d.mayPlace() || d.mayPickup())) {
          hasCraftInput = true;
        } else if (role == SlotRole.CRAFT_RESULT && d.mayPickup()) {
          hasVerifiedResult = true;
        } else if (role == SlotRole.STORAGE) {
          if (d.mayPickup()) hasStorageExtract = true;
          if (d.mayPlace()) hasStorageInsert = true;
        }
      }
    }

    boolean canObs = networkRepoAvailable && (!isWirelessMenu || wirelessBindingValid);
    boolean canFetch = (canObs && !isWirelessMenu) || (canObs && wirelessBindingValid) || hasStorageExtract;
    boolean canDeposit = (networkRepoAvailable && !isWirelessMenu) || hasStorageInsert;
    boolean canCraft = hasCraftInput && !isWirelessMenu;
    boolean canTake = hasVerifiedResult && (!isWirelessMenu);

    if (isWirelessMenu) {
      if (!wirelessBindingValid) {
        canObs = false;
        canFetch = false;
        canDeposit = false;
        advice.append("无线终端当前无效（断电/超距/跨维/未绑定）；请切回固定有线终端或普通箱");
      } else if (!canTake) {
        advice.append("无线终端仅可查库存或安全取用，内置合成输出槽未获完整核验，建议回落固定终端或普通工作台");
      }
    }
    if (overstack) {
      if (!advice.isEmpty()) advice.append("；");
      advice.append("检测到超堆(>64)容器槽，请勿对该槽使用 QUICK_MOVE，改用定量 PICKUP");
    }

    return new MenuCapabilities(
        canObs,
        canFetch,
        canDeposit,
        canCraft,
        canTake,
        overstack,
        Map.copyOf(roles),
        advice.toString());
  }
}
