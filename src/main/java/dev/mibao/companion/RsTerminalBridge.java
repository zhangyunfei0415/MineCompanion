package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.world.item.ItemStack;

/**
 * Refined Storage 2.0.9+ client grid bridge (with soft fallback when RS2 APIs differ). Never
 * accesses a server controller or storage cache.
 */
public final class RsTerminalBridge {
  public record Entry(String id, ItemStack stack, long stored) {}

  private static final String RS2_MENU =
      "com.refinedmods.refinedstorage.common.grid.AbstractGridContainerMenu";
  private static final String RS2_SCREEN =
      "com.refinedmods.refinedstorage.common.grid.screen.AbstractGridScreen";
  private static final String RS2_ITEM_RESOURCE_ENTRY =
      "com.refinedmods.refinedstorage.common.grid.view.ItemGridResource";
  private static final String RS2_RESOURCE_KEY =
      "com.refinedmods.refinedstorage.api.resource.ResourceKey";
  private static final String RS2_PLATFORM_KEY =
      "com.refinedmods.refinedstorage.common.api.support.resource.PlatformResourceKey";
  private static final String RS2_RESOURCE_REPO =
      "com.refinedmods.refinedstorage.api.resource.repository.ResourceRepository";
  private static final String RS2_EXTRACT_MODE =
      "com.refinedmods.refinedstorage.api.network.node.grid.GridExtractMode";

  private static Object call(Object o, String method) throws ReflectiveOperationException {
    return o.getClass().getMethod(method).invoke(o);
  }

  private static boolean isInstanceOf(Object target, String className) {
    if (target == null) return false;
    try {
      return Class.forName(className, false, RsTerminalBridge.class.getClassLoader())
          .isInstance(target);
    } catch (ClassNotFoundException | LinkageError ignored) {
      return false;
    }
  }

  public static boolean available() {
    var mc = Minecraft.getInstance();
    if (mc.player == null || mc.gui.screen() == null) return false;
    return isInstanceOf(mc.player.containerMenu, RS2_MENU)
        || isInstanceOf(mc.gui.screen(), RS2_SCREEN);
  }

  public static List<Entry> entries() {
    if (!available()) throw new IllegalArgumentException("请先打开RS物品终端");
    var mc = Minecraft.getInstance();
    try {
      if (!isInstanceOf(mc.player.containerMenu, RS2_MENU))
        throw new IllegalArgumentException("RS2客户端菜单类型不兼容：" + mc.player.containerMenu.getClass().getName());
      Object repo = call(mc.player.containerMenu, "getRepository");
      if (repo == null) throw new IllegalArgumentException("RS客户端库存尚未同步");
      Object rowsObj = call(repo, "getViewList");
      if (!(rowsObj instanceof List<?> rows))
        throw new IllegalArgumentException("RS2客户端视图接口不兼容");
      if (rows.size() > 4096) throw new IllegalArgumentException("RS条目超过4096预算");
      ClassLoader loader = RsTerminalBridge.class.getClassLoader();
      Class<?> repoType = Class.forName(RS2_RESOURCE_REPO, false, loader);
      Class<?> keyType = Class.forName(RS2_RESOURCE_KEY, false, loader);
      var out = new ArrayList<Entry>();
      for (Object row : rows) {
        if (!isInstanceOf(row, RS2_ITEM_RESOURCE_ENTRY)) continue;
        Object resource = call(row, "getItemResource");
        if (!keyType.isInstance(resource)) continue;
        ItemStack stack = ((ItemStack) call(row, "getItemStack")).copy();
        long stored = ((Number) row.getClass().getMethod("getAmount", repoType).invoke(row, repo)).longValue();
        out.add(new Entry(WorldSense.fingerprint(stack), stack, stored));
      }
      return out;
    } catch (ReflectiveOperationException | LinkageError e) {
      throw new IllegalArgumentException("RS2客户端接口不兼容：" + e.getClass().getSimpleName());
    }
  }

  public static Entry find(String item) {
    var rows =
        entries().stream().filter(e -> e.stored > 0 && Actions.match(e.stack, item)).toList();
    if (rows.size() != 1)
      throw new IllegalArgumentException("RS目标缺失或NBT变体不唯一；请清除搜索/过滤后rs_inventory并使用fingerprint");
    return rows.get(0);
  }

  public static long amount(String item) {
    return entries().stream()
        .filter(e -> Actions.match(e.stack, item))
        .mapToLong(e -> Math.max(0, e.stored))
        .sum();
  }

  /** Aggregate positive stored entries; returning 0 on vanished last stack lets proof match delta. */
  static long proofAmount(String item) {
    return entries().stream()
        .filter(e -> Actions.match(e.stack, item))
        .mapToLong(e -> Math.max(0L, e.stored))
        .sum();
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  public static void interaction(String id, String action) {
    if (!action.equals("PICKUP_SINGLE")) throw new IllegalArgumentException("RS仅支持逐个提取");
    var mc = Minecraft.getInstance();
    if (!available()) throw new IllegalArgumentException("请先打开RS物品终端");
    try {
      var menu = mc.player.containerMenu;
      if (!isInstanceOf(menu, RS2_MENU))
        throw new IllegalArgumentException("RS2客户端菜单不支持提取操作");
      Object repo = call(menu, "getRepository");
      if (repo == null) throw new IllegalArgumentException("RS客户端库存尚未同步");
      Object rowsObj = call(repo, "getViewList");
      if (!(rowsObj instanceof List<?> rows))
        throw new IllegalArgumentException("RS2客户端视图接口不兼容");
      ClassLoader loader = RsTerminalBridge.class.getClassLoader();
      Class<?> platformKeyType = Class.forName(RS2_PLATFORM_KEY, false, loader);
      Class<? extends Enum> extractModeType =
          (Class<? extends Enum>) Class.forName(RS2_EXTRACT_MODE, false, loader);
      Object targetKey = null;
      for (Object row : rows) {
        if (!isInstanceOf(row, RS2_ITEM_RESOURCE_ENTRY)) continue;
        ItemStack stack = (ItemStack) call(row, "getItemStack");
        if (WorldSense.fingerprint(stack).equals(id)) {
          targetKey = call(row, "getItemResource");
          break;
        }
      }
      if (targetKey == null || !platformKeyType.isInstance(targetKey))
        throw new IllegalArgumentException("RS目标条目已变化，请重新rs_inventory");
      Object mode = Enum.valueOf(extractModeType, "SINGLE_RESOURCE");
      Object dispatched =
          menu.getClass()
              .getMethod("onExtract", platformKeyType, extractModeType, boolean.class)
              .invoke(menu, targetKey, mode, true);
      if (Boolean.FALSE.equals(dispatched))
        throw new IllegalArgumentException("RS2网格当前未激活或拒绝提取请求");
    } catch (ReflectiveOperationException | LinkageError e) {
      throw new IllegalArgumentException("RS2客户端动作不可用：" + e.getClass().getSimpleName());
    }
  }

  public static JsonObject observe(String query, int offset, int limit) {
    var all = entries();
    var rows = all.stream().filter(e -> query.isBlank() || Actions.match(e.stack, query)).toList();
    var out = new JsonObject();
    var list = new JsonArray();
    offset = Math.max(0, offset);
    limit = Math.max(1, Math.min(40, limit));
    for (int i = offset; i < Math.min(rows.size(), offset + limit); i++) {
      var e = rows.get(i);
      var item = Actions.item(e.stack);
      item.addProperty("stored", e.stored);
      item.addProperty("entry_id", e.id);
      list.add(item);
    }
    out.add("items", list);
    out.addProperty("source", "RS2 client grid view; current search/filter scope only");
    out.addProperty("matching_entries", rows.size());
    out.addProperty("has_more", offset + limit < rows.size());
    out.addProperty("rule", "stored来自真实客户端库存条目数量；当前过滤外仍未知，craftable展示不证明有货");
    return out;
  }
}
