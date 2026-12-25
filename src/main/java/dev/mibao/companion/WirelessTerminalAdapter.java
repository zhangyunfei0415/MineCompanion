package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/**
 * Client-side structural probe and non-positional context binding for AE2 Wireless / WCT menus.
 * Never consumes the portable terminal itself and never reuses prior wired terminal BlockPos.
 */
final class WirelessTerminalAdapter {
  record Binding(
      boolean valid,
      boolean isWirelessMenu,
      String menuClass,
      String itemFingerprint,
      String openContext,
      int menuId,
      String dimension,
      String networkHint,
      String invalidReason) {}

  private WirelessTerminalAdapter() {}

  static boolean isWirelessMenuClass(String menuClassName) {
    if (menuClassName == null || menuClassName.isBlank()) return false;
    String lower = menuClassName.toLowerCase(Locale.ROOT);
    return lower.contains("wireless") || lower.contains("ae2wtlib") || lower.contains("wct");
  }

  static Binding currentBinding() {
    var mc = Minecraft.getInstance();
    if (mc.player == null || mc.level == null) {
      return new Binding(false, false, "", "", "", -1, "", "unknown", "游戏未连接");
    }
    var menu = mc.player.containerMenu;
    String menuClass = menu.getClass().getName();
    boolean wireless = isWirelessMenuClass(menuClass);
    String dim = mc.level.dimension().identifier().toString();
    if (!wireless) {
      return new Binding(false, false, menuClass, "", "wired_or_other", menu.containerId, dim, "unknown", "");
    }
    // Locate the wireless terminal item held or in hotbar/player inventory without guessing wired coordinates.
    ItemStack found = ItemStack.EMPTY;
    String handCtx = "";
    if (isWirelessTerminalStack(mc.player.getMainHandItem())) {
      found = mc.player.getMainHandItem();
      handCtx = "mainhand";
    } else if (isWirelessTerminalStack(mc.player.getOffhandItem())) {
      found = mc.player.getOffhandItem();
      handCtx = "offhand";
    } else {
      for (int i = 0; i < 36; i++) {
        var s = mc.player.getInventory().getItem(i);
        if (isWirelessTerminalStack(s)) {
          found = s;
          handCtx = "inventory_slot:" + i;
          break;
        }
      }
    }
    if (found.isEmpty()) {
      try {
        Object host = menu.getClass().getMethod("getHost").invoke(menu);
        if (host != null) {
          Object rawStack = host.getClass().getMethod("getItemStack").invoke(host);
          if (rawStack instanceof ItemStack hostStack && !hostStack.isEmpty()) {
            found = hostStack;
            handCtx = "menu_host";
          }
        }
      } catch (Throwable ignored) {
      }
    }
    if (found.isEmpty()) {
      return new Binding(
          false,
          true,
          menuClass,
          "",
          "missing_terminal",
          menu.containerId,
          dim,
          "unknown",
          "随身及穿戴栏均找不到已绑定的无线终端（可能换手/收纳/丢弃），失效且不读旧网络");
    }
    String fp = WorldSense.fingerprint(found);
    boolean hasLinkTag = NeoItemCompat.hasTag(found);
    if (!hasLinkTag) {
      return new Binding(
          false,
          true,
          menuClass,
          fp,
          handCtx,
          menu.containerId,
          dim,
          "unknown",
          "无线终端缺少绑定或充能元数据，不可验证网络身份");
    }
    if (isTerminalOutOfPower(menu, found)) {
      return new Binding(
          false,
          true,
          menuClass,
          fp,
          handCtx,
          menu.containerId,
          dim,
          "unknown",
          "无线终端电量为 0，请充能或切回固定终端");
    }
    return new Binding(true, true, menuClass, fp, handCtx, menu.containerId, dim, "unknown", "");
  }

  private static boolean isTerminalOutOfPower(Object menu, ItemStack found) {
    try {
      var m = found.getItem().getClass().getMethod("getAECurrentPower", ItemStack.class);
      if (m.invoke(found.getItem(), found) instanceof Number num && num.doubleValue() <= 0.0) {
        return true;
      }
    } catch (Throwable ignored) {
    }
    try {
      Object host = menu.getClass().getMethod("getHost").invoke(menu);
      if (host != null) {
        var m = host.getClass().getMethod("isPowered");
        if (m.invoke(host) instanceof Boolean b && !b) {
          return true;
        }
      }
    } catch (Throwable ignored) {
    }
    return false;
  }

  static boolean isWirelessTerminalStack(ItemStack stack) {
    if (stack == null || stack.isEmpty()) return false;
    String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().toLowerCase(Locale.ROOT);
    return id.contains("wireless") && (id.contains("terminal") || id.contains("ae2"));
  }

  static ContainerCapabilityProbe.MenuCapabilities inspectOpenMenu() {
    var mc = Minecraft.getInstance();
    var menu = mc.player.containerMenu;
    Binding binding = currentBinding();
    List<ContainerCapabilityProbe.SlotDescriptor> list = new ArrayList<>(menu.slots.size());
    for (int i = 0; i < menu.slots.size(); i++) {
      Slot slot = menu.slots.get(i);
      String semanticId = "";
      try {
        Object sem = menu.getClass().getMethod("getSlotSemantic", Slot.class).invoke(menu, slot);
        if (sem != null) {
          semanticId = String.valueOf(sem.getClass().getMethod("id").invoke(sem));
        }
      } catch (Throwable ignored) {
      }
      var stack = slot.getItem();
      list.add(
          new ContainerCapabilityProbe.SlotDescriptor(
              i,
              slot.getClass().getName(),
              semanticId,
              PlayerSlots.isPlayer(slot, mc.player.getInventory()),
              slot.getContainerSlot(),
              slot.mayPickup(mc.player),
              slot.mayPlace(stack),
              stack.getCount(),
              Math.max(1, stack.getMaxStackSize())));
    }
    return ContainerCapabilityProbe.probe(
        menu.getClass().getName(),
        AeTerminalBridge.available() || RsTerminalBridge.available(),
        binding.isWirelessMenu(),
        binding.valid(),
        list);
  }

  static JsonObject summaryJson() {
    Binding b = currentBinding();
    ContainerCapabilityProbe.MenuCapabilities caps = inspectOpenMenu();
    var out = new JsonObject();
    out.addProperty("wireless_menu", b.isWirelessMenu());
    out.addProperty("binding_valid", b.valid());
    out.addProperty("open_context", b.openContext());
    out.addProperty("network_hint", b.networkHint());
    if (!b.invalidReason().isBlank()) out.addProperty("invalid_reason", b.invalidReason());
    out.add("capabilities", caps.toJson());
    return out;
  }
}
