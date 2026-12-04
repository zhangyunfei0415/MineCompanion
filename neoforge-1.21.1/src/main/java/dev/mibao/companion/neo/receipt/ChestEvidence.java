package dev.mibao.companion.neo.receipt;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mibao.companion.neo.identity.ItemIdentity;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.ItemStack;

/** Read-only snapshot of the storage half of a vanilla chest-style menu (chest or barrel).
 * Only accepted incoming packets mutate counts. Client click prediction is never a receipt. */
public final class ChestEvidence {
    private static ClientLevel level;
    private static ChestMenu menu;
    private static ItemStack[] received;
    private static int serverState;
    private static long revision;
    private static long view;
    private ChestEvidence() {}

    private static ChestMenu current() {
        var mc = Minecraft.getInstance();
        if (!mc.isSameThread() || mc.player == null || mc.level == null) return null;
        var active = mc.player.containerMenu;
        return active.getClass() == ChestMenu.class ? (ChestMenu) active : null;
    }

    public static void invalidate() {
        menu = null;
        level = null;
        received = null;
    }

    private static ChestMenu accepted(ClientPacketListener source, int id, int state) {
        var mc = Minecraft.getInstance();
        var active = current();
        if (active == null || source != mc.getConnection() || active.containerId != id
                || active.getStateId() != state) return null;
        return active;
    }

    public static void full(ClientPacketListener source, ClientboundContainerSetContentPacket packet) {
        var active = accepted(source, packet.getContainerId(), packet.getStateId());
        if (active == null) return;
        int size = active.getRowCount() * 9;
        if (packet.getItems().size() != active.slots.size()) { invalidate(); return; }
        var copies = new ItemStack[size];
        for (int i = 0; i < size; i++) copies[i] = packet.getItems().get(i).copy();
        if (menu != active || level != Minecraft.getInstance().level) view++;
        menu = active;
        level = Minecraft.getInstance().level;
        received = copies;
        serverState = packet.getStateId();
        revision++;
    }

    public static void slot(ClientPacketListener source, ClientboundContainerSetSlotPacket packet) {
        var active = accepted(source, packet.getContainerId(), packet.getStateId());
        if (active == null || active != menu || level != Minecraft.getInstance().level || received == null) return;
        int slot = packet.getSlot();
        if (slot < 0 || slot >= received.length) return;
        received[slot] = packet.getItem().copy();
        serverState = packet.getStateId();
        revision++;
    }

    public static JsonObject snapshot() {
        var mc = Minecraft.getInstance();
        var active = current();
        var out = new JsonObject();
        if (active == null || active != menu || mc.level != level || received == null) {
            out.addProperty("status", "unverified");
            out.addProperty("block_position_verified", false);
            out.addProperty("reason", active == null ? "VANILLA_STORAGE_MENU_REQUIRED" : "AWAITING_SERVER_CONTENT");
            return out;
        }
        var items = new JsonArray();
        boolean matches = true;
        for (int i = 0; i < received.length; i++) {
            ItemStack stack = received[i];
            matches &= ItemStack.matches(stack, active.getSlot(i).getItem());
            if (stack.isEmpty()) continue;
            var item = new JsonObject();
            item.addProperty("slot", i);
            item.addProperty("count", stack.getCount());
            var key = ItemIdentity.strict(stack, level.registryAccess());
            var id = ItemIdentity.itemId(stack);
            if (id != null) item.addProperty("item", id.toString());
            item.addProperty("identity_verified", key.isPresent());
            key.ifPresent(k -> item.addProperty("fingerprint", k.fingerprint()));
            items.add(item);
        }
        out.addProperty("status", matches ? "observed" : "unverified");
        out.addProperty("source", "server_menu_packet");
        out.addProperty("menu_kind", "vanilla_generic_9xn");
        out.addProperty("block_position_verified", false);
        out.addProperty("matches_current_slots", matches);
        out.addProperty("reason", matches ? "SERVER_SNAPSHOT" : "CLIENT_PREDICTION_OR_PENDING_SYNC");
        out.addProperty("menu_id", active.containerId);
        out.addProperty("view", view);
        out.addProperty("server_state", serverState);
        out.addProperty("sync_revision", revision);
        out.addProperty("slot_count", received.length);
        out.add("items", items);
        return out;
    }
}
