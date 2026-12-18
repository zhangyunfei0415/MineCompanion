package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;

/** Single controller, bounded receipts, renewable timed or explicitly manual lease. */
public final class HarnessSession {
  public static final long TTL = 60_000;

  /** Replay-dedup window. Long tasks must never lock themselves out of their own client process. */
  public static final int SEEN_LIMIT = 4096;

  /**
   * Ids that aged out of the replay window. Keeping them (bounded) means a very late replay is
   * refused by name instead of silently executing a second time.
   */
  public static final int ARCHIVE_LIMIT = 32_768;

  /** Soft watermark reported through receipts; it never blocks. */
  public static final long ACTIONS_WARN = 8192;

  /** Receipts kept for read-back. Finished ones are dropped first; running ones never are. */
  public static final int RECEIPT_LIMIT = 256;

  /**
   * Observation tools that cannot change the world. They are deduplicated per request id like every
   * other action but do not consume the action budget, so a long read-heavy session cannot exhaust
   * its own allowance by looking around.
   */
  public static final Set<String> READ_ONLY_TOOLS =
      Set.of(
          "inspect_block",
          "observe_compact",
          "observe",
          "inspect_gui",
          "inspect_client",
          "inspect_landing",
          "ae_inventory",
          "rs_inventory",
          "query_world",
          "column_probe",
          "capability_catalog",
          "capability_probe",
          "machine_adapters",
          "permission_status",
          "task_status",
          "task_result",
          "logistics_status",
          "recovery_status",
          "inventory_memory",
          "mining_status",
          "build_status",
          "work_session_status",
          "follow_status",
          "follow_targets",
          "duty_status",
          "decision_status",
          "integration_status",
          "vehicle_state",
          "light_survey",
          "find_blocks",
          "explore_query",
          "command_status",
          "blueprint_list",
          "blueprint_inspect",
          "terraform_preview",
          "task_timeline",
          "plan_mining",
          "preview_mining_route");

  private long ttl = TTL;

  public void durationSeconds(int seconds) {
    ttl = HarnessLeasePolicy.normalize(seconds) * 1000L;
  }

  public void reconfigure(int seconds, long now) {
    boolean live = active(now);
    durationSeconds(seconds);
    if (live) expires = ttl == 0 ? Long.MAX_VALUE : now + ttl;
  }

  public long ttlSeconds() {
    return ttl / 1000;
  }

  private String lease = "", scope = "";
  private String inflightRequestId = "";
  private long inflightEpoch = -1L;
  private long expires;
  private final Map<String, JsonObject> receipts = new LinkedHashMap<>();
  private final Set<String> seen = new LinkedHashSet<>();
  private final Set<String> archived = new LinkedHashSet<>();
  private long actionsTotal;
  private long archivedRequests;

  public String connect(String scope, long now) {
    if (!lease.isEmpty() && now < expires)
      throw new IllegalArgumentException("已有Harness持有控制租约，请先释放或等待到期");
    this.scope = scope;
    lease = UUID.randomUUID().toString();
    expires = ttl == 0 ? Long.MAX_VALUE : now + ttl;
    // A reconnect starts a fresh controller session: old request ids are no longer replay keys, so
    // releasing them is what lets one client process serve many long tasks.
    seen.clear();
    return lease;
  }

  /** Actions that counted against the soft budget so far; observation tools are excluded. */
  public long actionsTotal() {
    return actionsTotal;
  }

  /** Request ids dropped by the replay window. */
  public long archivedRequests() {
    return archivedRequests;
  }

  /** Receipt fragment describing the replay-window budget; never blocks anything. */
  public JsonObject budgetNote() {
    var o = new JsonObject();
    o.addProperty("actions_total", actionsTotal);
    o.addProperty("replay_window", SEEN_LIMIT);
    o.addProperty("replay_window_used", seen.size());
    o.addProperty("actions_warn_at", ACTIONS_WARN);
    if (actionsTotal >= ACTIONS_WARN) o.addProperty("warning", "[ACTIONS_THRESHOLD]");
    return o;
  }

  public boolean active(long now) {
    return !lease.isEmpty() && now < expires;
  }

  public boolean expired(long now) {
    return !lease.isEmpty() && now >= expires;
  }

  public long remaining(long now) {
    return active(now) ? ttl == 0 ? -1 : expires - now : 0;
  }

  /** Detach the controller while an explicitly submitted bounded local job finishes. */
  public void revokeLease() {
    lease = "";
    expires = 0;
    inflightRequestId = "";
    inflightEpoch = -1L;
  }

  public void markInflight(String id, long epoch) {
    inflightRequestId = id == null ? "" : id;
    inflightEpoch = epoch;
  }

  public void clearInflight(String id) {
    if (inflightRequestId.equals(id)) {
      inflightRequestId = "";
      inflightEpoch = -1L;
    }
  }

  public boolean isInflight(String id, String currentScope, long currentEpoch) {
    if (id == null || id.isBlank() || !id.equals(inflightRequestId)) return false;
    var r = receipts.get(id);
    return r != null
        && "running".equals(r.get("state").getAsString())
        && inflightEpoch == currentEpoch
        && currentScope.equals(scope)
        && currentScope.equals(r.get("scope").getAsString())
        && r.get("epoch").getAsLong() == currentEpoch;
  }

  public boolean cancelRunning(String id, String currentScope, long currentEpoch, String reason) {
    if (!isInflight(id, currentScope, currentEpoch)) return false;
    var r = receipts.get(id);
    r.addProperty("state", "cancelled");
    r.addProperty("result", reason);
    r.add("outcome", ActionOutcome.describe(reason));
    clearInflight(id);
    return true;
  }

  public boolean cancelCurrentInflight(String currentScope, long currentEpoch, String reason) {
    return !inflightRequestId.isBlank()
        && cancelRunning(inflightRequestId, currentScope, currentEpoch, reason);
  }

  /** Deferred approvals must still belong to this request. Do not renew the lease here. */
  void requirePending(String expectedLease, String currentScope, long currentEpoch,
      String id, JsonObject originalReceipt, long now) {
    if (!active(now) || !lease.equals(expectedLease))
      throw new IllegalArgumentException("[LEASE_EXPIRED] 原控制租约已失效，未派发");
    if (!scope.equals(currentScope) || receipts.get(id) != originalReceipt
        || !"running".equals(originalReceipt.get("state").getAsString())
        || !currentScope.equals(originalReceipt.get("scope").getAsString())
        || currentEpoch != originalReceipt.get("epoch").getAsLong())
      throw new IllegalArgumentException("[STALE_EPOCH] 原请求已取消或上下文变化，未派发");
  }

  public void check(String lease, String scope, long now) {
    if (!this.scope.equals(scope))
      throw new IllegalArgumentException("[WORLD_CHANGED] Harness世界/维度已变，请重新观察，不重放旧动作");
    if (!active(now))
      throw new IllegalArgumentException("[LEASE_EXPIRED] Harness租约已到期或释放，请查status");
    if (!this.lease.equals(lease)) throw new IllegalArgumentException("[LEASE_INVALID] 当前控制器租约不匹配");
    expires = ttl == 0 ? Long.MAX_VALUE : now + ttl;
  }

  public JsonObject existing(String id, String signature) {
    var r = receipts.get(id);
    if (r == null && archived.contains(id))
      throw new IllegalArgumentException(
          "[REQUEST_ID_ARCHIVED] 此request_id已超出防重放窗口，无法确认是否执行过；请换一个新的request_id并先重新观察");
    if (r == null && seen.contains(id))
      throw new IllegalArgumentException("此request_id的回执已归档/属于其他世界，不可重放；先重新观察");
    if (r != null && !r.get("signature").getAsString().equals(signature))
      throw new IllegalArgumentException("相同request_id不能用于不同动作");
    return r;
  }

  public JsonObject begin(String id, String signature, long epoch, String tool) {
    return begin(id, signature, epoch, tool, null);
  }

  JsonObject begin(String id, String signature, long epoch, String tool, JsonObject args) {
    if (id.isBlank() || id.length() > 100 || seen.contains(id) || receipts.containsKey(id))
      throw new IllegalArgumentException("request_id须为1..100字符且不能重复");
    if (archived.contains(id))
      throw new IllegalArgumentException(
          "[REQUEST_ID_ARCHIVED] 此request_id已超出防重放窗口，请换一个新的request_id");
    if (receipts.size() >= RECEIPT_LIMIT) {
      String old =
          receipts.entrySet().stream()
              .filter(e -> !e.getValue().get("state").getAsString().equals("running"))
              .map(Map.Entry::getKey)
              .findFirst()
              .orElseThrow(() -> new IllegalArgumentException("过多动作仍在运行"));
      receipts.remove(old);
    }
    var r = new JsonObject();
    r.addProperty("request_id", id);
    r.addProperty("signature", signature);
    r.addProperty("scope", scope);
    r.addProperty("epoch", epoch);
    r.addProperty("tool", tool);
    r.addProperty("state", "running");
    receipts.put(id, r);
    boolean read = READ_ONLY_TOOLS.contains(tool)
        || (args != null && "material_prep".equals(tool) && MaterialPrepArgs.isReadOnly(args))
        || (args != null && tool.startsWith("blueprint_") && !BlueprintOperations.recordsChange(tool, args));
    remember(id, read);
    return r;
  }

  /**
   * Keeps the replay window bounded while still refusing ids that provably existed: the id enters
   * {@code seen}, and when it ages out it moves to {@code archived} rather than vanishing, so a late
   * replay gets a clear error instead of a silent second execution. Receipts survive several times
   * longer than the replay window so callers can still read back what they ran.
   */
  private void remember(String id, boolean read) {
    seen.add(id);
    if (!read) actionsTotal++;
    while (seen.size() > SEEN_LIMIT) {
      var it = seen.iterator();
      String oldest = it.next();
      it.remove();
      archived.add(oldest);
    }
    while (receipts.size() > RECEIPT_LIMIT) {
      var it = receipts.entrySet().iterator();
      boolean dropped = false;
      while (it.hasNext()) {
        var e = it.next();
        if (!e.getValue().get("state").getAsString().equals("running")) {
          it.remove();
          dropped = true;
          break;
        }
      }
      if (!dropped) break;
    }
    while (archived.size() > ARCHIVE_LIMIT) {
      var it = archived.iterator();
      it.next();
      it.remove();
      archivedRequests++;
    }
  }

  public JsonObject receipt(String id) {
    var r = receipts.get(id);
    if (r == null) throw new IllegalArgumentException("没有此动作回执");
    return r;
  }

  JsonObject blocked(String id, String signature, long epoch, String tool, String result) {
    var receipt = begin(id, signature, epoch, tool);
    receipt.addProperty("state", "blocked");
    receipt.addProperty("dispatched", false);
    receipt.addProperty("result", result);
    receipt.add("outcome", ActionOutcome.describe(result));
    return receipt;
  }

  public JsonObject receipt(String id, String currentScope) {
    var r = receipt(id).deepCopy();
    r.addProperty("historical_context", !r.get("scope").getAsString().equals(currentScope));
    r.addProperty("replay_allowed", false);
    return r;
  }

  public void interrupt(String reason) {
    for (var r : receipts.values())
      if (r.get("state").getAsString().equals("running")) {
        r.addProperty("state", "interrupted");
        r.addProperty("result", reason);
      }
    lease = "";
    expires = 0;
    inflightRequestId = "";
    inflightEpoch = -1L;
  }

  public void invalidateEpoch(long epoch) {
    for (var r : receipts.values())
      if (r.get("state").getAsString().equals("running") && r.get("epoch").getAsLong() != epoch) {
        r.addProperty("state", "interrupted");
        r.addProperty("result", "任务代次已变，旧动作不得重放");
      }
    if (inflightEpoch != epoch) {
      inflightRequestId = "";
      inflightEpoch = -1L;
    }
  }

  /** Same-server dimension transition only; controller validates that boundary before calling. */
  public void rebindDimension(String nextScope, long epoch) {
    invalidateEpoch(epoch);
    scope = nextScope;
  }
}
