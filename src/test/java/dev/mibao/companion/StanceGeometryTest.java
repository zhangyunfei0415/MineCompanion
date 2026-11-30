package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

/** A tall machine must be reachable from the floor, and a blocked one must say why. */
class StanceGeometryTest {
  @Test
  void tallerTargetsWidenTheInteractionCeilingUpToTheCap() {
    assertEquals(2, StanceGeometry.upOffset(1.0), "a full block still needs two blocks of headroom");
    assertEquals(3, StanceGeometry.upOffset(2.0), "two blocks tall must reach one past the top face");
    assertEquals(4, StanceGeometry.upOffset(3.0));
    assertEquals(StanceGeometry.MAX_UP, StanceGeometry.upOffset(5.0));
    assertEquals(StanceGeometry.MAX_UP, StanceGeometry.upOffset(12.0));
    // A degenerate shape height must not collapse the window.
    assertEquals(2, StanceGeometry.upOffset(0));
    assertEquals(2, StanceGeometry.upOffset(Double.NaN));
  }

  @Test
  void theReportedAlloySmelterCaseIsInsideTheWindow() {
    // immersiveengineering:alloy_smelter at y=25 seen from the floor at y=21 is a dy of -4.
    int[] range = StanceGeometry.verticalRange(-4, 3, 2.0);
    assertEquals(-4, range[0]);
    assertEquals(3, range[1], "an explicit ceiling above the height floor is preserved");
    assertTrue(StanceGeometry.withinWindow(-4, 2.0));
    assertTrue(StanceGeometry.withinWindow(3, 2.0));
    assertFalse(StanceGeometry.withinWindow(7, 2.0));
  }

  @Test
  void callersCannotWidenPastTheSupportedWindow() {
    int[] clamped = StanceGeometry.verticalRange(-99, 99, 1.0);
    assertEquals(-StanceGeometry.MAX_DOWN, clamped[0]);
    assertEquals(StanceGeometry.MAX_UP, clamped[1]);
    // The window never gets narrower than the target height demands, so a negative caller ceiling
    // still yields the minimum headroom above the target's own base.
    assertEquals(2, StanceGeometry.verticalRange(5, -5, 1.0)[1]);
  }

  @Test
  void distanceCountsHeightSoACellAboveIsNotTheNearest() {
    double flat = StanceGeometry.distance(0.5, 21, 0.5, 0.5, 21, 0.5);
    double above = StanceGeometry.distance(0.5, 25, 0.5, 0.5, 21, 0.5);
    assertEquals(0.0, flat, 1e-9);
    assertEquals(4.0, above, 1e-9);
  }

  @Test
  void failureHintsNameTheActualObstacle() {
    assertTrue(StanceGeometry.failureHint(0, 0, 0, 3).contains("区块"));
    assertTrue(StanceGeometry.failureHint(392, 0, 0, 3).contains("没有可站立格"));
    assertTrue(StanceGeometry.failureHint(392, 28, 0, 3).contains("被遮挡"));
    assertEquals("", StanceGeometry.failureHint(392, 28, 4, 3));
  }

  @Test
  void sideHitProbesEveryFace() {
    assertEquals(List.of("north", "south", "east", "west", "up", "down"), StanceGeometry.sideHitOrder());
  }

  @Test
  void scaffoldHintNamesTheTopFaceAndTheStanceToBuild() {
    String low = StanceGeometry.scaffoldHint(25, 2.0, 18);
    assertTrue(low.contains("y=27"), low);
    assertTrue(low.contains("垫"), low);
    assertTrue(low.contains("y=24"), low);

    String aligned = StanceGeometry.scaffoldHint(25, 1.0, 24);
    // The hint is only reached after no stance had line of sight, so it must not claim the machine
    // is already reachable from where the player stands.
    assertTrue(aligned.contains("视线被挡"), aligned);
    assertFalse(aligned.contains("同高可交互"), aligned);
    assertTrue(StanceGeometry.scaffoldHint(25, 1.0, 19).contains("视线被挡"));

    String high = StanceGeometry.scaffoldHint(25, 1.0, 40);
    assertTrue(high.contains("太高"), high);
  }

  @Test
  void aTargetDirectlyAboveTheHeadKeepsTheStanceCellInTheWindow() {
    // Stone at y=68 broken from a player standing at y=64 is a stance offset of -4: the player's own
    // cell must stay a candidate, otherwise the search reports "no stance" while they stand in one.
    assertTrue(StanceGeometry.withinWindow(-4, 1.0));
    assertEquals(-4, StanceGeometry.verticalRange(-4, 3, 1.0)[0]);
    assertFalse(StanceGeometry.withinWindow(-7, 1.0), "the floor offset stays capped");
  }
}
