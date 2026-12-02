package dev.mibao.companion.neo.logistics;

import dev.mibao.companion.neo.contract.WorkJournalPort;
import dev.mibao.companion.neo.store.NeoWorldStore;
import dev.mibao.companion.neo.store.NeoWorldStore.*;
import java.util.*;
import java.util.function.Supplier;

public final class NeoWorkJournalService implements WorkJournalPort {
    private final Supplier<NeoWorldStore> storeSupplier;
    public NeoWorkJournalService(NeoWorldStore store) {
        this(() -> Objects.requireNonNull(store));
    }
    public NeoWorkJournalService(Supplier<NeoWorldStore> storeSupplier) {
        this.storeSupplier = Objects.requireNonNull(storeSupplier);
    }
    private NeoWorldStore store() { return Objects.requireNonNull(storeSupplier.get(), "World store unavailable"); }
    private void scope(String world) {
        if (!store().scope().equals(NeoWorldStore.canonicalWorldScope(world)))
            throw new IllegalArgumentException("[WORLD_SCOPE_MISMATCH]");
    }
    private static Role member(State s, UUID id) {
        Role role = s.members.get(id);
        if (s.revoked.contains(id) || role == null || role == Role.GUEST)
            throw new SecurityException("[PERMISSION_DENIED]");
        return role;
    }
    private static void checkOwnerMember(State s, String owner) {
        UUID id;
        try { id = UUID.fromString(owner); }
        catch (IllegalArgumentException driverIdentity) { return; }
        member(s, id);
    }
    private static WorkOrder order(State s, String id) {
        var o = s.orders.get(id);
        if (o == null) throw new IllegalArgumentException("[UNKNOWN_WORK_ORDER]");
        member(s, UUID.fromString(o.senderUuid()));
        return o;
    }
    private static boolean terminal(WorkOrder o) {
        return WorkJournalPort.isTerminal(o.state()) || "PARTIAL".equals(o.state());
    }
    private static void writable(WorkOrder o) {
        if (terminal(o)) throw new IllegalStateException("[WORK_ALREADY_CLOSED]");
    }
    private static void claimed(boolean valid) {
        if (!valid) throw new IllegalStateException("[WORK_CLAIM_SUPERSEDED]");
    }
    private static WorkOrder save(State s, WorkOrder o, String state, String owner, long generation,
                                  String driver, String note, String requested, List<String> links) {
        var result = new WorkOrder(o.workId(), o.worldScope(), o.senderUuid(), o.senderName(), o.role(),
            o.text(), o.targetItem(), o.targetCount(), progress(s, o, links).verifiedDelivered(), state,
            owner, generation, driver, note, System.currentTimeMillis(), requested, List.copyOf(links));
        s.orders.put(o.workId(), result);
        return result;
    }
    public WorkOrder createOrder(String world, String sender, String name, String role, String text,
                                 String item, int target, String driver) {
        scope(world);
        if (target < 0 || item == null || item.isBlank()) throw new IllegalArgumentException("Invalid target");
        NeoWorldStore current = store();
        return current.update(s -> {
            UUID id = UUID.fromString(sender);
            Role actual = member(s, id);
            var result = new WorkOrder(UUID.randomUUID().toString(), current.scope(), id.toString(), name,
                actual.name(), text, item, target, 0, "OPEN", "", 0, driver, "", System.currentTimeMillis(),
                "", List.of());
            s.orders.put(result.workId(), result);
            return result;
        });
    }
    public WorkOrder claim(String id, String world, String owner, String driver) {
        scope(world);
        if (owner == null || owner.isBlank() || driver == null || driver.isBlank())
            throw new IllegalArgumentException("Claim identity required");
        return store().update(s -> {
            var o = order(s, id);
            checkOwnerMember(s, owner);
            writable(o);
            if (owner.equals(o.claimOwner()) && driver.equals(o.driver())) return o;
            return save(s, o, "ACTIVE", owner, Math.incrementExact(o.claimGeneration()), driver,
                "", "", o.linkedOrderIds());
        });
    }
    WorkOrder currentClaim(String world, String id, String driver, long generation) {
        scope(world);
        return store().read(s -> {
            var o = order(s, id);
            checkOwnerMember(s, o.claimOwner());
            claimed(generation > 0 && o.claimGeneration() == generation && o.driver().equals(driver));
            writable(o);
            return o;
        });
    }
    /** evidenceId refers to an immutable server receipt already archived in this world's store. */
    public WorkOrder recordVerifiedDelivery(String id, String world, String driver, int delta, String evidenceId) {
        scope(world);
        return store().update(s -> attach(s, order(s, id), driver, delta, s.records.get(evidenceId)));
    }
    /** Commit the packet receipt and journal update together, using the claim captured before input. */
    WorkOrder recordReceipt(LogisticsRecord receipt) {
        return store().update(s -> {
            var o = order(s, receipt.workId());
            var existing = s.records.putIfAbsent(receipt.id(), receipt);
            if (existing != null && !existing.equals(receipt)) throw new IllegalArgumentException("Receipt collision");
            return attach(s, o, receipt.driver(), receipt.verifiedDelta(), receipt);
        });
    }
    private static WorkOrder attach(State s, WorkOrder o, String driver, int delta, LogisticsRecord r) {
        claimed(o.claimGeneration() > 0 && o.driver().equals(driver));
        checkOwnerMember(s, o.claimOwner());
        if (r == null || !o.workId().equals(r.workId()) || !o.targetItem().equals(r.item())
                || r.verifiedDelta() != delta || delta < 0 || delta == 0 && !r.stockCompleted())
            throw new IllegalArgumentException("[VERIFIED_RECEIPT_REQUIRED]");
        claimed(r.generation() == o.claimGeneration() && driver.equals(r.driver()));
        if (o.linkedOrderIds().contains(r.id())) return o;
        writable(o);
        var links = new ArrayList<>(o.linkedOrderIds());
        links.add(r.id());
        return save(s, o, o.state(), o.claimOwner(), o.claimGeneration(), driver, r.id(), "", links);
    }
    public WorkOrder complete(String id, String owner, long generation, String outcome, String summary) {
        String request = outcome.strip().toUpperCase(Locale.ROOT);
        if (!Set.of("COMPLETED", "PARTIAL", "FAILED").contains(request))
            throw new IllegalArgumentException("Invalid outcome");
        return store().update(s -> {
            var o = order(s, id);
            checkOwnerMember(s, owner);
            claimed(generation > 0 && o.claimGeneration() == generation && o.claimOwner().equals(owner));
            if (terminal(o) && request.equals(o.requestedOutcome())) return o;
            writable(o);
            var p = progress(s, o, o.linkedOrderIds());
            String state = request;
            if (request.equals("COMPLETED") && (p.missingOrderCount() > 0 ||
                    !p.allStockCompleted() && (p.verifiedDelivered() != p.target() || p.verifiedDelivered() == 0))) {
                state = p.verifiedDelivered() > 0 ? "PARTIAL" : "FAILED";
            }
            return save(s, o, state, owner, generation, o.driver(), summary, request, o.linkedOrderIds());
        });
    }
    public WorkOrder cancel(String id, String actor, boolean admin, String reason) {
        return store().update(s -> {
            Role role = member(s, UUID.fromString(actor));
            var o = Objects.requireNonNull(s.orders.get(id), "Unknown order");
            if (!actor.equalsIgnoreCase(o.senderUuid()) && !(admin && (role == Role.ADMIN || role == Role.OWNER)))
                throw new SecurityException("[PERMISSION_DENIED]");
            if ("CANCELLED".equals(o.state())) return o;
            writable(o);
            return save(s, o, "CANCELLED", o.claimOwner(), o.claimGeneration(), o.driver(), reason,
                "CANCELLED", o.linkedOrderIds());
        });
    }
    public List<WorkOrder> list(String world, String player, String status, int offset, int limit) {
        scope(world);
        return store().read(s -> s.orders.values().stream()
            .filter(o -> player == null || player.isBlank() || player.equalsIgnoreCase(o.senderUuid())
                || player.equalsIgnoreCase(o.senderName()))
            .filter(o -> status == null || status.isBlank() || status.equalsIgnoreCase(o.state()))
            .sorted(Comparator.comparingLong(WorkOrder::updatedAt).reversed())
            .skip(Math.max(0, offset)).limit(Math.max(0, limit)).toList());
    }
    public WorkOrder byId(String id) { return store().read(s -> s.orders.get(id)); }
    public WorkOrder active(String world) {
        return list(world, null, "ACTIVE", 0, 1).stream().findFirst().orElse(null);
    }
    public Progress progressOf(WorkOrder o) {
        scope(o.worldScope());
        return store().read(s -> {
            var current = Objects.requireNonNull(s.orders.get(o.workId()), "Unknown order");
            return progress(s, current, current.linkedOrderIds());
        });
    }
    private static Progress progress(State s, WorkOrder o, List<String> links) {
        int delivered = 0, missing = 0;
        boolean stock = !links.isEmpty();
        for (String id : new LinkedHashSet<>(links)) {
            var r = s.records.get(id);
            if (r == null || !o.workId().equals(r.workId()) || !o.targetItem().equals(r.item())) {
                missing++;
            } else {
                delivered = Math.addExact(delivered, r.verifiedDelta());
                stock &= r.stockCompleted();
            }
        }
        return new Progress(o.targetCount(), delivered, Math.max(0, o.targetCount() - delivered),
            missing > 0, missing, stock && missing == 0);
    }
}
