package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** W6 rc4 QED menu layout contract; observation only, never an instruction to click blind slots. */
class Rc4QedStationContractTest {
  @Test
  void gridBindsTwoDistinctPotionsAndOnlyOneVerifiedTorch() {
    String r = "minecraft:potion#sha256:r", h = "minecraft:potion#sha256:h";
    var grid = QedStationContract.grid(r, h, "oak", "birch");
    assertEquals(List.of(r, QedStationContract.LAMP, h), grid.subList(0, 3));
    assertEquals(5, java.util.Collections.frequency(grid, QedStationContract.LAMP));
    assertEquals("oak", grid.get(4));
    assertEquals("birch", grid.get(7));
    assertThrows(IllegalArgumentException.class, () -> QedStationContract.grid(r, r, "oak", "oak"));
    assertTrue(QedStationContract.verified(9, 0, 0, 1, true, true));
    assertFalse(QedStationContract.verified(9, 0, 0, 1, true, false));
    assertFalse(QedStationContract.verified(9, 1, 0, 1, true, true));
    assertFalse(QedStationContract.verified(9, 0, 1, 1, true, true));
    assertFalse(QedStationContract.verified(9, 0, 0, 2, true, true));
  }

  private static List<QedStationContract.SlotInfo> validLayout() {
    var slots = new ArrayList<QedStationContract.SlotInfo>();
    slots.add(new QedStationContract.SlotInfo(36, 9));
    for (int row = 0; row < 3; row++) {
      for (int column = 0; column < 3; column++) {
        slots.add(new QedStationContract.SlotInfo(37 + column * 3 + row, row * 3 + column));
      }
    }
    return slots;
  }

  @Test
  void mapsObservedRegistrationToNineInputsAndOutput() {
    assertTrue(QedStationContract.isKnownMenu(QedStationContract.KNOWN_MENU_CLASS));
    assertFalse(QedStationContract.isKnownMenu("net.minecraft.world.inventory.ChestMenu"));
    assertEquals("machine_output", QedStationContract.roleForMenuSlot(36));
    assertEquals("machine_input", QedStationContract.roleForMenuSlot(37));
    assertEquals("machine_input", QedStationContract.roleForMenuSlot(45));
    assertEquals("unknown", QedStationContract.roleForMenuSlot(35));
    var report = QedStationContract.inspect(validLayout());
    assertTrue(report.recognized());
    assertTrue(report.layoutValid(), report.error());
    assertEquals(36, report.outputSlot());
    assertEquals(9, report.inputs().size());
    assertEquals(new QedStationContract.InputMapping(37, 0, 0, 0), report.inputs().get(0));
    assertEquals(new QedStationContract.InputMapping(40, 1, 0, 1), report.inputs().get(1));
    assertEquals(new QedStationContract.InputMapping(45, 8, 2, 2), report.inputs().get(8));
    var json = report.toJson();
    assertEquals("qed_layout_v1", json.get("contract").getAsString());
    assertTrue(json.get("layout_valid").getAsBoolean());
    assertEquals(9, json.getAsJsonArray("inputs").size());
  }

  @Test
  void swappedInputsOrWrongOutputAreRejectedNotGuessed() {
    var swapped = validLayout();
    swapped.set(1, new QedStationContract.SlotInfo(37, 3));
    swapped.set(2, new QedStationContract.SlotInfo(38, 0));
    var report = QedStationContract.inspect(swapped);
    assertFalse(report.layoutValid());
    assertTrue(report.error().contains("错位"), report.error());
    assertTrue(report.inputs().isEmpty());

    var wrongOutput = validLayout();
    wrongOutput.set(0, new QedStationContract.SlotInfo(36, 8));
    assertFalse(QedStationContract.inspect(wrongOutput).layoutValid());
  }

  @Test
  void extraOrMissingSlotsFailClosed() {
    var extra = validLayout();
    extra.add(new QedStationContract.SlotInfo(46, 10));
    var extraReport = QedStationContract.inspect(extra);
    assertFalse(extraReport.layoutValid());
    assertTrue(extraReport.error().contains("期望 10"), extraReport.error());
    assertFalse(QedStationContract.inspect(validLayout().subList(0, 9)).layoutValid());
    assertFalse(QedStationContract.inspect(List.of()).layoutValid());
  }
}
