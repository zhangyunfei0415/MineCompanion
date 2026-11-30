package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * A job that decides "the target is visible" with one reach rule must use the same rule when it
 * actually right-clicks. Mixing the centre-only rule with the any-face rule opens a window where
 * the stance search reports success and the click then refuses the target.
 *
 * <p>{@code Reach.hit} stays correct for anything aimed at a block centre - mining, placing,
 * farming a crop - so this guard covers only the files that open a menu.
 */
class InteractionReachConsistencyTest {
  private static final Path SOURCES = Path.of("src/main/java/dev/mibao/companion");

  private static String read(String name) {
    try {
      return Files.readString(SOURCES.resolve(name), StandardCharsets.UTF_8);
    } catch (Exception e) {
      throw new AssertionError("无法读取源码 " + SOURCES.resolve(name).toAbsolutePath(), e);
    }
  }

  private static List<String> centreOnlyLines(String source) {
    return Arrays.stream(source.split("\n"))
        .map(String::strip)
        .filter(l -> l.contains("Reach.hit(") && !l.startsWith("*") && !l.startsWith("//"))
        .toList();
  }

  @Test
  void theOpeningJobUsesTheSameRuleAsItsStanceSearch() {
    String actions = read("Actions.java");
    assertTrue(
        actions.contains("BlockHitResult hit = Reach.interact(b);"),
        "Actions.open 必须用 Reach.interact，否则 Navigator 认为已到位、点击却拒绝");
    assertEquals(
        List.of(),
        centreOnlyLines(actions),
        "Actions 里的右键开界面必须用 Reach.interact；只能瞄准中心的场景留在各自的作业类里");
  }

  @Test
  void theUseHoldLoopMatchesTheStanceSearch() {
    assertEquals(
        List.of(),
        centreOnlyLines(read("AutoActionJob.java")).stream()
            .filter(l -> l.contains("Reach.hit("))
            .toList(),
        "USE_HOLD/USE_CLICK 走 useItemOn，可见判定必须与 Navigator 的 Reach.mineFrom 一致");
  }

  @Test
  void theInteractRuleCoversEveryVisibleFace() {
    String source = read("Reach.java");
    int method = source.indexOf("public static BlockHitResult interact(BlockPos pos)");
    assertTrue(method > 0, "Reach.interact 必须保留；它是右键交互的可达判定");
    int end = source.indexOf("\n  }", method);
    assertTrue(end > method, "无法定位 Reach.interact 的方法体");
    String body = source.substring(method, end);
    assertTrue(
        body.contains("mineFrom"),
        "Reach.interact 必须复用 mineFrom，不能另写一套采样；否则又会和导航的可见判定分叉");
  }

  @Test
  void theCentreOnlyRuleStaysAvailableForAiming() {
    String source = read("Reach.java");
    assertTrue(
        source.contains("public static BlockHitResult hit(BlockPos pos)"),
        "Reach.hit 仍是挖方块与放置的准心规则，不要删掉");
  }

  @Test
  void theBlockIndexAdvertisesInteractabilityWithTheClickRule() {
    String sense = read("WorldSense.java");
    assertTrue(
        sense.contains("\"can_interact_now\", Reach.interact(pos) != null"),
        "can_interact_now 必须与真正点击时的判据一致，否则索引说可以交互、点击却说不可见");
    assertTrue(
        sense.contains("\"can_hit_centre\", Reach.hit(pos) != null"),
        "只打中心的命中结果仍要单独给出，不要和右键可达混为一谈");
  }
}
