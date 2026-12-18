package dev.mibao.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.*;

/**
 * Resolves declarative {@link GenericMachineSpec} profiles against live menu geometry, coordinates,
 * and controls rather than relying on fragile raw menu-slot indices. Zero MC dependencies.
 */
final class GenericMachineLayoutResolver {
  record LiveMenuSlot(
      int menuSlot,
      int containerSlot,
      int x,
      int y,
      boolean playerInventory,
      int playerSlotIndex,
      String itemId,
      String fingerprint,
      int count,
      int maxStack,
      Set<String> tags,
      boolean mayPickup,
      boolean mayPlace,
      boolean ghostOrLocked,
      boolean draggable) {
    boolean isEmpty() {
      return count <= 0 || fingerprint == null || fingerprint.isEmpty();
    }
  }

  record LiveControl(
      String id,
      String text,
      String widgetClass,
      int x,
      int y,
      int width,
      int height,
      boolean active,
      boolean visible) {}

  record LiveMenuObservation(
      String dimension,
      String blockId,
      String menuClass,
      String portableSignature,
      String layoutSignature,
      int containerId,
      long stateId,
      long revision,
      Map<Integer, Integer> containerData,
      List<LiveMenuSlot> slots,
      List<LiveControl> controls,
      int bagEmptySlots,
      String cursorItemId,
      String cursorFingerprint,
      int cursorCount) {}

  record BoundSlot(GenericMachineSpec.SlotSpec spec, LiveMenuSlot live) {}

  record ResolvedLayout(
      boolean valid,
      String reasonCode,
      String detail,
      Map<String, BoundSlot> byRoleId,
      Map<GenericMachineSpec.RoleKind, List<BoundSlot>> byRoleKind,
      List<BoundSlot> gridSlots,
      LiveControl triggerControl,
      List<LiveMenuSlot> playerBagSlots) {
    BoundSlot role(String roleId) {
      return byRoleId.get(roleId);
    }

    List<BoundSlot> ofKind(GenericMachineSpec.RoleKind kind) {
      return byRoleKind.getOrDefault(kind, List.of());
    }
  }

  private GenericMachineLayoutResolver() {}

  static ResolvedLayout resolve(
      GenericMachineSpec.MachineProfile profile, LiveMenuObservation obs) {
    if (profile == null || obs == null) {
      return invalid("LAYOUT_UNVERIFIED", "机器规格或菜单观测为空");
    }
    if (!matchesTarget(profile.match(), obs)) {
      return invalid(
          "LAYOUT_UNVERIFIED",
          "当前菜单类型或方块标识与机器规格不一致: menu=" + obs.menuClass() + " block=" + obs.blockId());
    }

    List<LiveMenuSlot> containerPool = new ArrayList<>();
    List<LiveMenuSlot> bagSlots = new ArrayList<>();
    for (LiveMenuSlot s : obs.slots()) {
      if (s.playerInventory()) {
        if (s.playerSlotIndex() >= 0 && s.playerSlotIndex() < 36) {
          bagSlots.add(s);
        }
      } else if (!s.ghostOrLocked()) {
        containerPool.add(s);
      }
    }

    Set<Integer> usedMenuSlots = new HashSet<>();
    Map<String, BoundSlot> byRoleId = new LinkedHashMap<>();
    Map<GenericMachineSpec.RoleKind, List<BoundSlot>> byKind = new EnumMap<>(GenericMachineSpec.RoleKind.class);
    List<BoundSlot> gridSlots = new ArrayList<>();

    for (GenericMachineSpec.SlotSpec spec : profile.slots()) {
      if (spec.kind() == GenericMachineSpec.RoleKind.GHOST_OR_LOCKED) continue;
      LiveMenuSlot matched = findBestMatch(spec, containerPool, usedMenuSlots);
      if (matched == null) {
        if (spec.required()) {
          return invalid(
              "LAYOUT_UNVERIFIED",
              "必需槽位角色未能通过坐标或容器槽绑定: role=" + spec.roleId());
        }
        continue;
      }
      usedMenuSlots.add(matched.menuSlot());
      BoundSlot bound = new BoundSlot(spec, matched);
      byRoleId.put(spec.roleId(), bound);
      byKind.computeIfAbsent(spec.kind(), k -> new ArrayList<>()).add(bound);
      if (spec.kind() == GenericMachineSpec.RoleKind.INPUT_GRID) {
        gridSlots.add(bound);
      }
    }

    Comparator<BoundSlot> gridCmp =
        profile.gridOrder() == GenericMachineSpec.GridOrder.COLUMN_MAJOR
            ? Comparator.comparingInt((BoundSlot b) -> b.spec().col())
                .thenComparingInt(b -> b.spec().row())
            : Comparator.comparingInt((BoundSlot b) -> b.spec().row())
                .thenComparingInt(b -> b.spec().col());
    if (profile.gridOrder() != GenericMachineSpec.GridOrder.EXPLICIT) {
      gridSlots.sort(gridCmp);
    }

    LiveControl triggerControl = null;
    if (profile.trigger().kind() == GenericMachineSpec.TriggerKind.BUTTON_CLICK) {
      triggerControl = resolveControl(profile, obs.controls());
      if (triggerControl == null || !triggerControl.visible()) {
        return invalid(
            "LAYOUT_UNVERIFIED",
            "触发控件未在当前界面出现或不可见: control=" + profile.trigger().controlId());
      }
    }

    Map<GenericMachineSpec.RoleKind, List<BoundSlot>> frozenByKind =
        new EnumMap<>(GenericMachineSpec.RoleKind.class);
    byKind.forEach((k, v) -> frozenByKind.put(k, List.copyOf(v)));
    return new ResolvedLayout(
        true,
        "",
        "",
        Map.copyOf(byRoleId),
        Collections.unmodifiableMap(frozenByKind),
        List.copyOf(gridSlots),
        triggerControl,
        List.copyOf(bagSlots));
  }

  private static boolean matchesTarget(
      GenericMachineSpec.MatchSpec match, LiveMenuObservation obs) {
    if (match == null) return true;
    boolean hasAnyConstraint =
        !match.menuClasses().isEmpty()
            || !match.blockIds().isEmpty()
            || !match.portableSignatures().isEmpty()
            || !match.layoutSignatures().isEmpty();
    if (!hasAnyConstraint) return true;
    if (!obs.portableSignature().isBlank()
        && match.portableSignatures().contains(obs.portableSignature())) return true;
    if (!obs.layoutSignature().isBlank()
        && match.layoutSignatures().contains(obs.layoutSignature())) return true;
    boolean menuOk =
        match.menuClasses().isEmpty() || match.menuClasses().contains(obs.menuClass());
    boolean blockOk =
        match.blockIds().isEmpty()
            || obs.blockId().isBlank()
            || match.blockIds().contains(obs.blockId());
    return menuOk && blockOk;
  }

  private static LiveMenuSlot findBestMatch(
      GenericMachineSpec.SlotSpec spec, List<LiveMenuSlot> pool, Set<Integer> used) {
    if (spec.hasCoords()) {
      for (LiveMenuSlot s : pool) {
        if (!used.contains(s.menuSlot()) && s.x() == spec.x() && s.y() == spec.y()) {
          return s;
        }
      }
      LiveMenuSlot nearest = null;
      int bestDist = 3;
      for (LiveMenuSlot s : pool) {
        if (used.contains(s.menuSlot())) continue;
        int d = Math.abs(s.x() - spec.x()) + Math.abs(s.y() - spec.y());
        if (d < bestDist) {
          bestDist = d;
          nearest = s;
        }
      }
      if (nearest != null) return nearest;
    }
    if (spec.containerSlot() >= 0) {
      List<LiveMenuSlot> matches = new ArrayList<>();
      for (LiveMenuSlot s : pool) {
        if (!used.contains(s.menuSlot()) && s.containerSlot() == spec.containerSlot()) {
          matches.add(s);
        }
      }
      if (matches.size() == 1) return matches.get(0);
    }
    if (!spec.hasCoords() && spec.containerSlot() < 0 && spec.menuSlotHint() >= 0) {
      for (LiveMenuSlot s : pool) {
        if (!used.contains(s.menuSlot()) && s.menuSlot() == spec.menuSlotHint()) {
          return s;
        }
      }
    }
    return null;
  }

  private static LiveControl resolveControl(
      GenericMachineSpec.MachineProfile profile, List<LiveControl> liveControls) {
    String targetId = profile.trigger().controlId();
    GenericMachineSpec.ControlSpec targetSpec = null;
    for (var c : profile.controls()) {
      if (c.id().equals(targetId)) {
        targetSpec = c;
        break;
      }
    }
    if (liveControls == null || liveControls.isEmpty()) return null;
    for (LiveControl lc : liveControls) {
      if (targetId.equals(lc.id())) return lc;
    }
    if (targetSpec != null) {
      if (!targetSpec.text().isEmpty()) {
        for (LiveControl lc : liveControls) {
          if (targetSpec.text().equals(lc.text())) return lc;
        }
      }
      if (targetSpec.x() >= 0 && targetSpec.y() >= 0) {
        LiveControl best = null;
        int bestDist = 5;
        for (LiveControl lc : liveControls) {
          int d = Math.abs(lc.x() - targetSpec.x()) + Math.abs(lc.y() - targetSpec.y());
          if (d < bestDist) {
            bestDist = d;
            best = lc;
          }
        }
        if (best != null) return best;
      }
    }
    return null;
  }

  static JsonObject summarizeObservation(LiveMenuObservation obs) {
    var out = new JsonObject();
    if (obs == null) return out;
    out.addProperty("menu_class", obs.menuClass());
    if (!obs.blockId().isEmpty()) out.addProperty("block_id", obs.blockId());
    if (!obs.portableSignature().isEmpty()) {
      out.addProperty("portable_signature", obs.portableSignature());
    }
    var slotsArr = new JsonArray();
    int ghostCount = 0;
    for (LiveMenuSlot s : obs.slots()) {
      if (s.playerInventory()) continue;
      if (s.ghostOrLocked()) ghostCount++;
      if (slotsArr.size() >= 48) continue;
      var so = new JsonObject();
      so.addProperty("menu_slot", s.menuSlot());
      so.addProperty("container_slot", s.containerSlot());
      so.addProperty("x", s.x());
      so.addProperty("y", s.y());
      so.addProperty("may_place", s.mayPlace());
      so.addProperty("may_pickup", s.mayPickup());
      if (s.ghostOrLocked()) so.addProperty("ghost_or_locked", true);
      if (!s.isEmpty()) {
        so.addProperty("item", s.itemId());
        so.addProperty("count", s.count());
      }
      slotsArr.add(so);
    }
    out.add("non_player_slots", slotsArr);
    out.addProperty("ghost_slot_count", ghostCount);
    var dataObj = new JsonObject();
    obs.containerData().forEach((k, v) -> dataObj.addProperty(Integer.toString(k), v));
    out.add("container_data", dataObj);
    var ctrlArr = new JsonArray();
    for (LiveControl c : obs.controls()) {
      var co = new JsonObject();
      co.addProperty("id", c.id());
      if (!c.text().isEmpty()) co.addProperty("text", c.text());
      co.addProperty("x", c.x());
      co.addProperty("y", c.y());
      co.addProperty("active", c.active());
      ctrlArr.add(co);
    }
    out.add("controls", ctrlArr);
    return out;
  }

  private static ResolvedLayout invalid(String code, String detail) {
    return new ResolvedLayout(
        false, code, detail, Map.of(), Map.of(), List.of(), null, List.of());
  }
}
