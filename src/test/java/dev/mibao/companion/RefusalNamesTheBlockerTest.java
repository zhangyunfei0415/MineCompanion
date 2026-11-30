package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A refusal that says "not visible" makes the operator guess. The wall is on the ray, so name it.
 */
class RefusalNamesTheBlockerTest {

  private static String source(String file) throws IOException {
    return Files.readString(Path.of("src/main/java/dev/mibao/companion", file));
  }

  private static List<String> lines(String file) throws IOException {
    return List.of(source(file).split("\n"));
  }

  @Test
  void everyLineOfSightRefusalQuotesTheBlockingBlock() throws IOException {
    List<String> actions = lines("Actions.java");
    int quote = -1;
    for (int i = 0; i < actions.size(); i++)
      if (actions.get(i).contains("准备空手后目标已不可见")) quote = i;
    assertTrue(quote >= 0, "Actions 里应保留这条拒绝文案");
    assertTrue(
        actions.get(quote).contains("Reach.blockedBy("),
        "拒绝文案必须带上挡路方块：实际 " + actions.get(quote).trim());

    List<String> navigator = lines("Navigator.java");
    boolean seesBlocker = false;
    for (String line : navigator) if (line.contains("why += Reach.blockedBy(goal)")) seesBlocker = true;
    assertTrue(seesBlocker, "交互站位搜索失败时也必须点名挡路方块");
  }

  @Test
  void theBlockerReaderHitsTheColliderAndSkipsTheTarget() throws IOException {
    String reach = source("Reach.java");
    int start = reach.indexOf("public static BlockPos blocker(");
    assertTrue(start >= 0, "Reach.blocker 应存在");
    String body = reach.substring(start, reach.indexOf("public static String blockedBy(", start));
    assertTrue(body.contains("ClipContext.Block.COLLIDER"), "挡路判定要按碰撞体采样");
    assertTrue(
        body.contains("hit.getBlockPos().equals(pos)"),
        "射线命中目标自身时不算被挡，否则会把目标报成挡路方块");
  }

  @Test
  void theSentenceStaysEmptyWhenTheRayIsClear() throws IOException {
    String reach = source("Reach.java");
    int start = reach.indexOf("public static String blockedBy(");
    assertTrue(start >= 0, "Reach.blockedBy 应存在");
    String tail = reach.substring(start);
    assertTrue(
        tail.contains("if (pos2 == null) return \"\""),
        "视线通畅时必须返回空串，避免在成功路径上冒出半句话");
    assertTrue(tail.contains("视线被 "), "文案要说明被谁挡住");
  }
}
