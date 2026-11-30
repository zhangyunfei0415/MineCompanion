package dev.mibao.companion;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.*;
import java.util.function.Function;

/** Quantities are updated only by executor receipts. Model summaries cannot change these totals. */
public final class LogisticsRecord {
  public String continuedBy = "";
  public String id = UUID.randomUUID().toString(),
      dimension = "",
      title = "",
      state = "RUNNING",
      phase = "准备",
      note = "";
  public JsonObject plan = new JsonObject();
  public int target, prepared, produced, fetched, delivered, carrying, destinationCount = -1;
  public long started = System.currentTimeMillis(), ended;
  public boolean uncertain;
  public List<String> receipts = new ArrayList<>();
  public List<String> events = new ArrayList<>();
  public Map<String, Integer> received = new LinkedHashMap<>(), sent = new LinkedHashMap<>();

  public void transfer(String receipt, boolean deposit, int moved) {
    transfer(receipt, deposit, moved, plan.has("item") ? plan.get("item").getAsString() : "");
  }

  public void transfer(String receipt, boolean deposit, int moved, String item) {
    if (moved < 0 || receipt == null || receipt.isBlank())
      throw new IllegalArgumentException("无效转移证据");
    if (receipts.contains(receipt)) throw new IllegalArgumentException("重复证据，不累计数量");
    receipts.add(receipt);
    (deposit ? sent : received).merge(item, moved, Integer::sum);
    if (plan.has("item") && plan.get("item").getAsString().equals(item)) {
      if (deposit) delivered += moved;
      else fetched += moved;
    }
  }

  public void produced(String receipt, int quantity) {
    if (quantity < 1 || receipt == null || receipt.isBlank() || receipts.contains(receipt))
      throw new IllegalArgumentException("新增产物证据无效或重复");
    receipts.add(receipt);
    produced += quantity;
  }

  public void event(String s) {
    events.add(Rules.clean(s, 220));
    while (events.size() > 32) events.remove(0);
  }

  public String summary() {
    boolean stock = plan.has("kind") && plan.get("kind").getAsString().equals("stock");
    return title
        + " · "
        + state
        + (plan.has("item")
            ? (stock
                ? " · 本轮补入 " + delivered + " · 库存目标 " + target
                : " · 已交付 " + delivered + " / " + target)
            : " ")
        + (destinationCount >= 0 ? " · 箱内确认 " + destinationCount : "")
        + (note.isBlank() ? "" : " · " + note);
  }

  public String receiptLine(boolean success) {
    boolean stock = plan.has("kind") && "stock".equals(plan.get("kind").getAsString());
    int remaining = stock ? 0 : Math.max(0, target - delivered);
    return (success ? "成功：" : "部分完成：")
        + summary()
        + " · 订单ID="
        + id
        + (stock ? "" : " · 剩余=" + remaining);
  }

  public JsonObject receiptJson(boolean success) {
    boolean stock = plan.has("kind") && "stock".equals(plan.get("kind").getAsString());
    int remaining = stock ? 0 : Math.max(0, target - delivered);
    String status =
        success
            ? "verified"
            : uncertain
                ? "unverified"
                : (delivered > 0 || produced > 0 || fetched > 0 ? "partial" : "rejected");
    var o = new JsonObject();
    o.addProperty("source", "logistics_record");
    o.addProperty("status", status);
    o.addProperty("business_success", success);
    o.addProperty("state", state == null ? "" : state);
    o.addProperty("record_id", id == null ? "" : id);
    o.addProperty("job_id", id == null ? "" : id);
    if (plan.has("item") && plan.get("item").isJsonPrimitive()) {
      o.addProperty("item", plan.get("item").getAsString());
    }
    o.addProperty("actual", delivered);
    o.addProperty("delivered", delivered);
    o.addProperty("target", target);
    o.addProperty("missing", remaining);
    o.addProperty("uncertain", uncertain);
    o.addProperty("summary", receiptLine(success));
    return o;
  }

  public static boolean isReceiptSuccess(String receipt) {
    if (receipt == null || receipt.isBlank()) return false;
    if (receipt.startsWith("{")) {
      try {
        var o = JsonParser.parseString(receipt).getAsJsonObject();
        if (o.has("business_success") && o.get("business_success").isJsonPrimitive()) {
          return o.get("business_success").getAsBoolean();
        }
        if (o.has("status") && o.get("status").isJsonPrimitive()) {
          return "verified".equals(o.get("status").getAsString());
        }
      } catch (RuntimeException ignored) {
      }
    }
    return receipt.startsWith("成功：");
  }

  public static String displaySummary(String receipt) {
    if (receipt == null) return "";
    if (receipt.startsWith("{")) {
      try {
        var o = JsonParser.parseString(receipt).getAsJsonObject();
        if (o.has("summary") && o.get("summary").isJsonPrimitive()) {
          return o.get("summary").getAsString();
        }
      } catch (RuntimeException ignored) {
      }
    }
    return receipt;
  }

  public static LogisticsRecord resumeOrder(
      Map<String, LogisticsRecord> records,
      String id,
      String currentDimension,
      Function<JsonObject, LogisticsRecord> childStarter) {
    var r = records == null ? null : records.get(id);
    if (r == null) throw new IllegalArgumentException("记录不可续接或已创建续接任务");
    var args = r.prepareResumePlan(currentDimension);
    LogisticsRecord child = childStarter.apply(args);
    if (child != null && child.id != null && !child.id.isBlank()) {
      r.continuedBy = child.id;
      r.note = "续接至 " + r.continuedBy;
    }
    return child;
  }

  public JsonObject prepareResumePlan(String currentDimension) {
    if (!Objects.equals(dimension, currentDimension)
        || (continuedBy != null && !continuedBy.isBlank())
        || Set.of("RUNNING", "COMPLETE").contains(state))
      throw new IllegalArgumentException("记录不可续接或已创建续接任务");
    if (!plan.has("item") || "stock".equals(plan.get("kind").getAsString()))
      throw new IllegalArgumentException("首版仅续接普通物品委托");
    if (uncertain)
      throw new IllegalArgumentException("[REOBSERVE_REQUIRED] 存在未核实操作，先对照当前背包与目的箱结清证据，不自动续取");
    int remaining = target - delivered;
    if (remaining <= 0) throw new IllegalArgumentException("无剩余交付量");
    var args = plan.deepCopy();
    args.addProperty("count", remaining);
    return args;
  }
}
