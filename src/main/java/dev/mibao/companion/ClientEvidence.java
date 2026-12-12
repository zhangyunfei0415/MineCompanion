package dev.mibao.companion;

import io.netty.channel.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.*;

/** Passive receipt tap on Forge's existing connection. Does not send or change packets. */
public final class ClientEvidence {
  private static final String NAME = "logistics_companion_evidence";
  private static ClientPacketListener attached;
  private static boolean warned;
  static long experienceRevision;
  static int experienceLevel;

  public static void reset() {
    attached = null;
    warned = false;
    experienceRevision = 0;
    experienceLevel = -1;
    PlayerEvidence.reset();
    CombatEvidence.reset();
    InventoryEvidence.reset();
    EntitySpawnEvidence.reset();
    InventoryMemory.reset();
    MachineObservation.reset();
    GuiContext.invalidate();
  }

  public static boolean attached() {
    return attached != null && attached.getConnection().channel().pipeline().get(NAME) != null;
  }

  public static void tick() {
    var mc = Minecraft.getInstance();
    var listener = mc.getConnection();
    if (listener == null) return;
    if (attached == listener && attached()) return;
    try {
      var pipeline = listener.getConnection().channel().pipeline();
      if (pipeline.get(NAME) == null)
        pipeline.addBefore(
            "packet_handler",
            NAME,
            new ReceiptTap(
                msg -> {
                  // Copy packet stacks before vanilla can reuse them. No world or menu reads on
                  // Netty.
                  Runnable receipt = null;
                  if (msg instanceof ClientboundContainerSetContentPacket p) {
                    var stacks = p.getItems().stream().map(s -> s.copy()).toList();
                    var cursor = p.getCarriedItem().copy();
                    receipt =
                        () -> {
                          var player = mc.player;
                          var menu = p.getContainerId() == 0 ? player.inventoryMenu : player.containerMenu;
                          if (menu.containerId != p.getContainerId()
                              || menu.getStateId() != p.getStateId()
                              || menu.slots.size() != stacks.size()
                              || !ItemStack.matches(menu.getCarried(), cursor)) return;
                          for (int i = 0; i < stacks.size(); i++)
                            if (!ItemStack.matches(menu.getSlot(i).getItem(), stacks.get(i))) return;
                          MenuContext.content(p.getContainerId(), p.getStateId(), stacks, cursor);
                          PlayerEvidence.content(p.getContainerId(), stacks);
                          if (p.getContainerId()
                              == Minecraft.getInstance().player.containerMenu.containerId)
                            PlayerEvidence.cursor(cursor);
                          InventoryEvidence.content(p.getContainerId(), stacks, cursor);
                        };
                  } else if (msg instanceof ClientboundContainerSetSlotPacket p) {
                    var stack = p.getItem().copy();
                    receipt =
                        () -> {
                          if (!slotApplied(mc, p.getContainerId(), p.getSlot(), p.getStateId(), stack)) return;
                          MenuContext.slot(p.getContainerId(), p.getStateId(), p.getSlot(), stack);
                          PlayerEvidence.slot(p.getContainerId(), p.getSlot(), stack);
                          InventoryEvidence.slot(p.getContainerId(), p.getSlot(), stack);
                        };
                  } else if (msg instanceof ClientboundContainerSetDataPacket p) {
                    int cid = p.getContainerId(), id = p.getId(), val = p.getValue();
                    receipt = () -> {
                      if (mc.player.containerMenu.containerId == cid) MenuContext.data(cid, id, val);
                    };
                  } else if (msg instanceof ClientboundAddEntityPacket p) {
                    receipt =
                        () -> {
                          EntitySpawnEvidence.record(p);
                          MiningExpedition.observeItem(p.getId());
                        };
                  } else if (msg instanceof ClientboundSetEntityDataPacket p) {
                    receipt =
                        () -> {
                          if (Actions.job instanceof FishingJob fishing)
                            fishing.observeLoot(p.id());
                          if (Actions.job instanceof DropInventoryJob drop)
                            drop.observeLoot(p.id());
                          MiningExpedition.observeItem(p.id());
                        };
                  } else if (msg instanceof ClientboundTakeItemEntityPacket p) {
                    receipt =
                        () -> {
                          if (Actions.job instanceof FishingJob fishing)
                            fishing.pickup(p.getItemId(), p.getPlayerId(), p.getAmount());
                          if (Actions.job instanceof DropInventoryJob drop)
                            drop.pickup(p.getItemId(), p.getPlayerId(), p.getAmount());
                          MiningExpedition.pickup(p.getItemId(), p.getPlayerId(), p.getAmount());
                        };
                  } else if (msg instanceof ClientboundSetHealthPacket p) {
                    receipt = () -> InventoryEvidence.health(p.getFood());
                  } else if (msg instanceof ClientboundSetExperiencePacket p) {
                    receipt = () -> {
                      experienceLevel = p.getExperienceLevel();
                      experienceRevision++;
                    };
                  } else if (msg instanceof ClientboundDamageEventPacket p) {
                    receipt = () -> CombatEvidence.damage(p);
                  } else if (msg instanceof ClientboundEntityEventPacket p) {
                    receipt = () -> CombatEvidence.event(p);
                  } else if (msg instanceof ClientboundBlockEntityDataPacket p) {
                    var pos = p.getPos().immutable();
                    receipt = () -> MachineObservation.received(pos);
                  } else if (msg instanceof ClientboundBlockUpdatePacket p) {
                    receipt =
                        () -> {
                          WorldSense.blockChanged(p.getPos(), p.getBlockState());
                          PlayerEvidence.block(p.getPos(), p.getBlockState());
                          MiningExpedition.blockReceipt(p.getPos(), p.getBlockState());
                        };
                  } else if (msg instanceof ClientboundSectionBlocksUpdatePacket p) {
                    receipt =
                        () ->
                            p.runUpdates(
                                (pos, state) -> {
                                  WorldSense.blockChanged(pos, state);
                                  PlayerEvidence.block(pos, state);
                                  MiningExpedition.blockReceipt(pos, state);
                                });
                  }
                  if (receipt == null) return null;
                  Runnable task = receipt;
                  return () -> {
                    if (mc.getConnection() == listener && mc.player != null && mc.level != null)
                      task.run();
                  };
                },
                mc::execute));
      attached = listener;
    } catch (Exception e) {
      if (!warned) {
        warned = true;
        Companion.notifyUser("无法接入客户端同步证据；自动容器操作将等待同步后超时，请反馈日志。" + e.getClass().getSimpleName());
      }
    }
  }

  private static boolean slotApplied(Minecraft mc, int id, int slot, int state, ItemStack received) {
    var player = mc.player;
    var creative = mc.screen instanceof CreativeModeInventoryScreen screen ? screen : null;
    if (id == -1)
      return slot == -1 && creative == null && ItemStack.matches(player.containerMenu.getCarried(), received);
    if (slot < 0) return false;
    if (id == -2)
      return slot < player.getInventory().getContainerSize()
          && ItemStack.matches(player.getInventory().getItem(slot), received);
    if (!MenuSyncEvidence.acceptsMenuSlot(id, player.containerMenu.containerId, InventoryMenu.isHotbarSlot(slot),
        creative != null && !creative.isInventoryOpen())) return false;
    var menu = id == 0 ? player.inventoryMenu : player.containerMenu;
    return slot < menu.slots.size() && menu.getStateId() == state
        && ItemStack.matches(menu.getSlot(slot).getItem(), received);
  }

}
