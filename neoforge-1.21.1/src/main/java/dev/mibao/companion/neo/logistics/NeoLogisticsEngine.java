package dev.mibao.companion.neo.logistics;

import com.google.gson.JsonObject;
import dev.mibao.companion.neo.contract.NeoToolRegistry;
import dev.mibao.companion.neo.contract.WorkJournalPort.WorkOrder;
import dev.mibao.companion.neo.input.InputControl;
import dev.mibao.companion.neo.receipt.ChestEvidence;
import dev.mibao.companion.neo.receipt.ContainerTransfer;
import dev.mibao.companion.neo.receipt.ContainerTransfer.*;
import dev.mibao.companion.neo.store.NeoWorldStore;
import dev.mibao.companion.neo.store.NeoWorldStore.LogisticsRecord;
import dev.mibao.companion.neo.store.NeoWorldStore.PacketProof;
import java.util.function.Supplier;

/** Install once per client. The host supplies current world and authenticated driver on the client thread. */
public final class NeoLogisticsEngine {
    public interface Menu {
        boolean armed();
        long epoch();
        JsonObject snapshot();
        Ticket dispatch(Direction direction, int slot, int count, String item);
    }
    private final Menu menu;
    private final NeoWorkJournalService journal;
    private final Supplier<String> world, driver;
    private Ticket pending;
    private WorkOrder claim;
    private JsonObject last;

    public NeoLogisticsEngine(NeoWorkJournalService journal, Supplier<String> world, Supplier<String> driver) {
        this(journal, world, driver, new Menu() {
            public boolean armed() { return InputControl.isArmed(); }
            public long epoch() { return InputControl.epoch(); }
            public JsonObject snapshot() { return ChestEvidence.snapshot(); }
            public Ticket dispatch(Direction direction, int slot, int count, String item) {
                return ContainerTransfer.dispatch(direction, slot, count, item);
            }
        });
    }
    public NeoLogisticsEngine(NeoWorkJournalService journal, Supplier<String> world, Supplier<String> driver, Menu menu) {
        this.menu = menu;
        this.journal = journal;
        this.world = world;
        this.driver = driver;
    }
    public static void registerTools(NeoToolRegistry registry, NeoLogisticsEngine engine) {
        registry.registerReadOnly("storage_observe", "Read server-synchronized vanilla storage slots",
            args -> engine.menu.snapshot());
        registry.registerAction("storage_take", "Take count from source_slot in the current storage menu",
            args -> engine.begin(Direction.TAKE, args));
        registry.registerAction("storage_deposit", "Deposit count from source_slot, optionally linked to work_id and claim_generation",
            args -> engine.begin(Direction.DEPOSIT, args));
        registry.registerAction("storage_verify", "Resolve transfer_id from server packets and journal a verified deposit",
            engine::verify);
    }
    private JsonObject begin(Direction direction, JsonObject args) {
        if (!menu.armed()) return result("refused", "NO_LOCAL_AUTHORITY");
        var view = menu.snapshot();
        if (pending != null && pending.epoch() == menu.epoch() && view.has("view")
                && pending.before().get("view").equals(view.get("view")))
            return result("refused", "TRANSFER_PENDING");
        WorkOrder order = null;
        if (args.has("work_id")) {
            order = journal.currentClaim(world.get(), args.get("work_id").getAsString(), driver.get(),
                args.get("claim_generation").getAsLong());
        }
        try {
            var ticket = menu.dispatch(direction, args.get("source_slot").getAsInt(),
                args.get("count").getAsInt(), order == null ? null : order.targetItem());
            claim = order;
            pending = ticket;
            var out = result("pending", "AWAITING_SERVER_CONTENT");
            out.addProperty("transfer_id", ticket.id());
            return out;
        } catch (IllegalStateException refused) {
            return result("refused", refused.getMessage());
        }
    }
    private JsonObject verify(JsonObject args) {
        String id = args.get("transfer_id").getAsString();
        if (!menu.armed()) return result("refused", "NO_LOCAL_AUTHORITY");
        if (pending == null || !pending.id().equals(id)) {
            if (last != null && last.get("transfer_id").getAsString().equals(id)) return last.deepCopy();
            return result("refused", "UNKNOWN_TRANSFER");
        }
        if (pending.epoch() != menu.epoch() || claim != null
                && !claim.worldScope().equals(NeoWorldStore.canonicalWorldScope(world.get())))
            return result("unverified", "SESSION_CHANGED");
        var after = menu.snapshot();
        if (!ContainerTransfer.confirms(pending, after))
            return result("unverified", "NO_MATCHING_SERVER_DELTA");
        if (claim != null && pending.direction() == Direction.DEPOSIT) {
            journal.currentClaim(world.get(), claim.workId(), driver.get(), claim.claimGeneration());
            var before = pending.before();
            var proof = new PacketProof(pending.fingerprint(), after.get("view").getAsLong(),
                after.get("menu_id").getAsInt(), before.get("server_state").getAsInt(),
                after.get("server_state").getAsInt(), before.get("sync_revision").getAsLong(),
                after.get("sync_revision").getAsLong(), pending.changes());
            journal.recordReceipt(new LogisticsRecord(id, claim.workId(), pending.item(), pending.count(),
                false, claim.driver(), claim.claimGeneration(), proof));
        }
        last = result("verified", "SERVER_SLOT_DELTA");
        last.addProperty("transfer_id", id);
        last.addProperty("fingerprint", pending.fingerprint());
        last.addProperty("count", pending.count());
        last.addProperty("sync_revision", after.get("sync_revision").getAsLong());
        pending = null;
        claim = null;
        return last.deepCopy();
    }
    private static JsonObject result(String status, String reason) {
        var result = new JsonObject();
        result.addProperty("status", status);
        result.addProperty("reason", reason);
        return result;
    }
}
