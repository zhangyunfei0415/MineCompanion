package dev.mibao.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Observed QED menu contract. A layout match alone never authorizes writes.
 */
public final class QedStationContract {
  public static final String KNOWN_MENU_CLASS =
      "dev.aaronhowser.mods.excessive_utilities.menu.qed.QedMenu";

  public record SlotInfo(int menuIndex, int containerSlot) {}

  public record InputMapping(int menuIndex, int containerSlot, int row, int column) {}

  public record Report(boolean recognized, boolean layoutValid, int outputSlot, List<InputMapping> inputs, String error) {
    public JsonObject toJson() {
      var o = new JsonObject();
      o.addProperty("contract", "qed_layout_v1");
      o.addProperty("recognized_menu", recognized);
      o.addProperty("layout_valid", layoutValid);
      if (recognized) o.addProperty("output_menu_slot", outputSlot);
      var arr = new JsonArray();
      for (var in : inputs) {
        var row = new JsonObject();
        row.addProperty("menu_slot", in.menuIndex());
        row.addProperty("container_slot", in.containerSlot());
        row.addProperty("row", in.row());
        row.addProperty("column", in.column());
        arr.add(row);
      }
      o.add("inputs", arr);
      if (!error.isBlank()) o.addProperty("error", error);
      return o;
    }
  }

  private QedStationContract() {}

  static final String TORCH = "excessive_utilities:magnum_torch";
  static final String LAMP = "excessive_utilities:chandelier";

  static List<String> grid(String regenerationKey, String healingKey, String log1, String log2) {
    if (regenerationKey.equals(healingKey) || !regenerationKey.startsWith("minecraft:potion#sha256:")
        || !healingKey.startsWith("minecraft:potion#sha256:") || log1.isBlank() || log2.isBlank())
      throw new IllegalArgumentException("[IDENTITY_UNAVAILABLE] QED 需要两种不同强效药剂及原木");
    return List.of(regenerationKey, LAMP, healingKey, LAMP, log1, LAMP, LAMP, log2, LAMP);
  }

  static boolean verified(int loaded, int inputsRemaining, int outputRemaining, int bagDelta,
      boolean emptyCursor, boolean authoritative) {
    return authoritative && emptyCursor && loaded == 9 && inputsRemaining == 0
        && outputRemaining == 0 && bagDelta == 1;
  }

  public static boolean isKnownMenu(String menuClassName) {
    return KNOWN_MENU_CLASS.equals(menuClassName);
  }

  /** Descriptive role for a QED menu slot; never an instruction to click a numbered slot. */
  public static String roleForMenuSlot(int menuSlot) {
    if (menuSlot == 36) return "machine_output";
    if (menuSlot >= 37 && menuSlot <= 45) return "machine_input";
    return "unknown";
  }

  public static Report inspect(List<SlotInfo> nonPlayerSlots) {
    var list = new ArrayList<SlotInfo>();
    if (nonPlayerSlots != null) {
      for (var s : nonPlayerSlots) if (s != null) list.add(s);
    }
    list.sort(Comparator.comparingInt(SlotInfo::menuIndex));
    if (list.size() != 10) {
      return new Report(true, false, -1, List.of(), "期望 10 个机器槽（9 输入+1 输出），实际 " + list.size());
    }
    if (list.get(0).menuIndex() != 36
        || list.get(0).containerSlot() != 9
        || list.stream().noneMatch(s -> s.menuIndex() == 36 && s.containerSlot() == 9)) {
      return new Report(true, false, -1, List.of(), "输出槽必须为 menu_slot=36/container_slot=9；布局可能重排");
    }
    for (int i = 0; i < 9; i++) {
      int expectedMenu = 37 + i;
      // Recompute exact menu/container relationship from observed registration order.
      var slot = list.stream().filter(s -> s.menuIndex() == expectedMenu).findFirst().orElse(null);
      if (slot == null) {
        return new Report(true, false, 36, List.of(), "缺少输入菜单槽 " + expectedMenu);
      }
      if (slot.containerSlot() != expectedContainer(i)) {
        return new Report(
            true,
            false,
            36,
            List.of(),
            "输入槽错位：menu_slot="
                + expectedMenu
                + " 期望 container_slot="
                + expectedContainer(i)
                + "，实际 "
                + slot.containerSlot());
      }
    }
    var inputs = new ArrayList<InputMapping>();
    for (int row = 0; row < 3; row++) {
      for (int column = 0; column < 3; column++) {
        int containerSlot = row * 3 + column;
        // Outer loop is column x, inner loop row y: container=y*3+x, menu=37+x*3+y.
        int menuIndex = 37 + column * 3 + row;
        inputs.add(new InputMapping(menuIndex, containerSlot, row, column));
      }
    }
    return new Report(true, true, 36, List.copyOf(inputs), "");
  }

  private static int expectedContainer(int offset) {
    // Menu slots 37..45 are appended outer column x then inner row y.
    int column = offset / 3;
    int row = offset % 3;
    return row * 3 + column;
  }
}
