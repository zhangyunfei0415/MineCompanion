package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.minecraft.client.Minecraft;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;

/** Dispatch one AE native client action. Never retries an encode or an order submission. */
final class AeWorkflowJob extends Actions.Job {
  record BoundIntent(
      String scope,
      String dimension,
      String taskId,
      int amountMenuId,
      int confirmMenuId,
      JsonObject requestedItem,
      long requestedCount,
      long capturedAtMs) {}

  record ConfirmOutcome(
      boolean dispatched,
      boolean sentOnce,
      String status,
      String reasonCode,
      String detail,
      String blockedBy,
      String nextAction,
      JsonObject requested,
      JsonObject orderRecord,
      AeOrderGuard.Decision decision) {}

  private static final Map<AbstractContainerMenu, BoundIntent> requestedByMenu = new WeakHashMap<>();
  private final JsonObject input;
  private final String operation;
  private JsonObject before;
  private AbstractContainerMenu menu;
  private boolean sent;
  private ItemStack blankBefore, encodedBefore;
  private JsonObject requestedProduct, pendingOrder;
  private int amountMenuId = -1;
  private long requestedCount;
  private boolean errorCleared;
  private ConfirmOutcome confirmOutcome;

  AeWorkflowJob(String operation, JsonObject input, Consumer<String> done) {
    super(done);
    this.operation = operation;
    this.input = input.deepCopy();
  }

  static void clearIntents() {
    requestedByMenu.clear();
  }

  static ConfirmOutcome executeConfirm(
      AeOrderGuard.RequestedTarget target,
      JsonObject before,
      Map<String, JsonObject> ledger,
      String operationId,
      Predicate<JsonObject> persistBeforeWrite,
      Runnable startJobAction) {
    if (before != null
        && before.has("submit_error")
        && before.get("submit_error").isJsonPrimitive()
        && !before.get("submit_error").getAsString().isBlank()) {
      String prevErr = before.get("submit_error").getAsString();
      var req = requestedSummary(target);
      return new ConfirmOutcome(
          false,
          false,
          "pending",
          "AE_PREVIOUS_SUBMIT_ERROR",
          "确认页留有上次 AE 提交错误（" + prevErr + "），已拦截重复下单；请关闭并重新从数量页发起计划",
          "",
          "关闭当前确认页并从数量页重新发起合成计划",
          req,
          null,
          null);
    }

    var decision = AeOrderGuard.evaluate(target, before, ledger);
    var reqSummary = requestedSummary(target);
    if (!decision.allowed()) {
      String detail =
          decision.conflictShortId().isBlank()
              ? decision.nextAction()
              : "已有待核实或无法证明独立的 AE 订单（原单 "
                  + decision.conflictShortId()
                  + "），未提交新订单；"
                  + decision.nextAction();
      return new ConfirmOutcome(
          false,
          false,
          "pending",
          decision.reasonCode(),
          detail,
          decision.conflictShortId(),
          decision.nextAction(),
          reqSummary,
          decision.conflictRecord() == null ? null : decision.conflictRecord().deepCopy(),
          decision);
    }

    var order = new JsonObject();
    order.addProperty("operation", operationId);
    var products = new JsonArray();
    products.add(decision.targetFingerprint());
    order.add("products", products);
    var intermediates = new JsonArray();
    for (String c : decision.knownCandidates()) {
      if (!c.equals(decision.targetFingerprint())) intermediates.add(c);
    }
    if (!intermediates.isEmpty()) order.add("plan_intermediates", intermediates);
    if (!decision.unknownNonItemKinds().isEmpty()) {
      order.add("non_item_steps", toJsonArray(decision.unknownNonItemKinds()));
    }
    if (!decision.sharedIntermediates().isEmpty()) {
      order.add("shared_intermediates", toJsonArray(decision.sharedIntermediates()));
    }
    order.addProperty("target_source", decision.targetSource());
    order.addProperty("bound_to_confirm_menu", decision.boundToConfirmMenu());
    if (reqSummary != null) order.add("requested_item", reqSummary.deepCopy());

    boolean persisted;
    try {
      persisted = persistBeforeWrite.test(order);
    } catch (RuntimeException failure) {
      persisted = false;
    }
    if (!persisted) {
      return new ConfirmOutcome(
          false,
          false,
          "failed",
          "PERSISTENCE_FAILED",
          "原操作记录无法持久保存，未派发本次 AE 下单（startJob 未调用）",
          "",
          "检查本实例控制锁与世界文件写入权限后再重新确认",
          reqSummary,
          null,
          decision);
    }

    startJobAction.run();
    return new ConfirmOutcome(
        true,
        true,
        "dispatched",
        "",
        "AE · confirm 已发送一次，等待结果",
        "",
        "",
        reqSummary,
        order,
        decision);
  }

  private static JsonObject requestedSummary(AeOrderGuard.RequestedTarget target) {
    if (target == null || target.fingerprint().isBlank()) return null;
    var req = new JsonObject();
    req.addProperty("fingerprint", target.fingerprint());
    if (target.requestedCount() > 0) req.addProperty("requested", target.requestedCount());
    return req;
  }

  private static JsonArray toJsonArray(List<String> list) {
    var arr = new JsonArray();
    for (String s : list) arr.add(s);
    return arr;
  }

  @Override
  void tick() {
    var mc = Minecraft.getInstance();
    if (!sent) {
      before = AeWorkflowBridge.require(Agent.number(input, "ae_view", -1));
      menu = mc.player.containerMenu;
      String kind = before.get("kind").getAsString();
      try {
        switch (operation) {
          case "mode" -> {
            requireKind(kind, "PatternEncodingTermMenu");
            String value = SkillCatalog.required(input, "mode");
            Class<?> type = Class.forName("appeng.parts.encoding.EncodingMode");
            Object mode = null;
            for (Object candidate : type.getEnumConstants())
              if (((Enum<?>) candidate).name().equals(value)) mode = candidate;
            if (mode == null)
              throw new IllegalArgumentException(
                  "[INVALID_ARGUMENT]"
                      + " mode使用AE当前枚举名CRAFTING/PROCESSING/STONECUTTING/SMITHING_TABLE");
            menu.getClass().getMethod("setMode", type).invoke(menu, mode);
          }
          case "clear" -> {
            requireKind(kind, "PatternEncodingTermMenu");
            AeWorkflowBridge.call(menu, "clear");
          }
          case "encode" -> {
            requireKind(kind, "PatternEncodingTermMenu");
            blankBefore = AeWorkflowBridge.roleStack(before, "BLANK_PATTERN");
            encodedBefore = AeWorkflowBridge.roleStack(before, "ENCODED_PATTERN");
            if (!encodedBefore.isEmpty()
                && !(input.has("replace_existing") && input.get("replace_existing").getAsBoolean()))
              throw new IllegalArgumentException(
                  "[OUTPUT_OCCUPIED] 编码输出已有物品；先取走，或明确replace_existing=true改写该样板，避免重复编码");
            if (encodedBefore.isEmpty() && blankBefore.isEmpty())
              throw new IllegalArgumentException("[NO_BLANK_PATTERN] 需在BLANK_PATTERN槽提供空白样板");
            int blank = AeWorkflowBridge.roleSlot(before, "BLANK_PATTERN");
            int output = AeWorkflowBridge.roleSlot(before, "ENCODED_PATTERN");
            if (!MenuContext.targetConfirmed(blank) || !MenuContext.targetConfirmed(output))
              throw new IllegalArgumentException("[MENU_UNCONFIRMED] 空白样板/编码输出尚无服务器一致数据；未编码");
            AeWorkflowBridge.call(menu, "encode");
          }
          case "plan" -> {
            requireKind(kind, "CraftAmountMenu");
            int count = SkillCatalog.bounded(input, "count", 1, 1, 65536);
            amountMenuId = menu.containerId;
            requestedCount = count;
            requestedProduct = before.getAsJsonObject("requested_item").deepCopy();
            requestedProduct.addProperty("requested", count);
            menu.getClass()
                .getMethod("confirm", int.class, boolean.class, boolean.class)
                .invoke(menu, count, false, false);
          }
          case "confirm" -> {
            requireKind(kind, "CraftConfirmMenu");
            if (before.get("calculating").getAsBoolean())
              throw new IllegalArgumentException("[AE_CALCULATING] 等待计算后重新观察，不提交");
            if (before.get("simulation").getAsBoolean())
              throw new IllegalArgumentException("[AE_MISSING_MATERIALS] 当前计划为缺料模拟，未提交");
            if (before.get("no_cpu").getAsBoolean())
              throw new IllegalArgumentException("[AE_NO_CPU] 没有可用合成CPU，未提交");
            var start = menu.getClass().getMethod("startJob");
            BoundIntent intent = requestedByMenu.get(menu);
            boolean bound =
                intent != null
                    && intent.scope().equals(Store.scope())
                    && intent.dimension().equals(dimension)
                    && Objects.equals(intent.taskId(), Agent.task)
                    && intent.confirmMenuId() == menu.containerId;
            AeOrderGuard.RequestedTarget target =
                AeOrderGuard.boundTarget(
                    intent == null ? null : intent.requestedItem(),
                    "craft_amount_menu",
                    Store.scope(),
                    dimension,
                    Agent.task,
                    intent == null ? -1 : intent.amountMenuId(),
                    menu.containerId,
                    bound);
            confirmOutcome =
                executeConfirm(
                    target,
                    before,
                    Store.data.checkpoints,
                    UUID.randomUUID().toString(),
                    order -> {
                      pendingOrder = order;
                      try {
                        RecoveryLedger.putBeforeWrite(
                            orderKey(), "submitted_unconfirmed", order, dimension);
                        return true;
                      } catch (IllegalStateException saveFail) {
                        pendingOrder = null;
                        return false;
                      }
                    },
                    () -> {
                      sent = true;
                      try {
                        start.invoke(menu);
                      } catch (java.lang.reflect.InvocationTargetException ite) {
                        throw new WrappedInvokeException(ite);
                      } catch (ReflectiveOperationException | LinkageError roe) {
                        throw new WrappedReflectException(roe);
                      }
                    });
            pendingOrder = confirmOutcome.orderRecord();
            if (!confirmOutcome.dispatched()) {
              finish(receipt(confirmOutcome.status(), confirmOutcome.detail(), before).toString());
              return;
            }
            if (mc.player.containerMenu == menu) {
              try {
                var immediate = AeWorkflowBridge.current();
                errorCleared =
                    immediate.has("submit_error")
                        && immediate.get("submit_error").getAsString().isBlank();
              } catch (RuntimeException ignored) {
                // Keep sent = true and rely on ticks/observations without re-dispatching.
              }
            }
          }
          default -> throw new IllegalArgumentException("[INVALID_ARGUMENT] 未知AE操作");
        }
      } catch (WrappedInvokeException e) {
        sent = true;
        AeWorkflowBridge.consume();
        GuiContext.invalidate();
        finish(
            receipt(
                    "unverified",
                    "AE原生动作抛出异常，派发结果未知；先观察，不重发："
                        + e.cause.getTargetException().getClass().getSimpleName(),
                    null)
                .toString());
        return;
      } catch (WrappedReflectException e) {
        if (!sent) {
          throw new IllegalArgumentException(
              "[AE_API_UNSUPPORTED] AE客户端动作不可用：" + e.cause.getClass().getSimpleName());
        }
        AeWorkflowBridge.consume();
        GuiContext.invalidate();
        finish(
            receipt("unverified", "已发送一次后读取接口异常，结果未知；先观察，不重发", null).toString());
        return;
      } catch (java.lang.reflect.InvocationTargetException e) {
        sent = true;
        AeWorkflowBridge.consume();
        GuiContext.invalidate();
        finish(
            receipt(
                    "unverified",
                    "AE原生动作抛出异常，派发结果未知；先观察，不重发："
                        + e.getTargetException().getClass().getSimpleName(),
                    null)
                .toString());
        return;
      } catch (ReflectiveOperationException | LinkageError e) {
        throw new IllegalArgumentException(
            "[AE_API_UNSUPPORTED] AE客户端动作不可用：" + e.getClass().getSimpleName());
      }
      sent = true;
      AeWorkflowBridge.consume();
      GuiContext.invalidate();
      Actions.status = "AE · " + operation + " 已发送一次，等待结果";
      return;
    }
    ticks++;
    if (mc.player.containerMenu != menu) {
      if (operation.equals("plan")
          && AeWorkflowBridge.kind(mc.player.containerMenu).equals("CraftConfirmMenu")) {
        if (requestedProduct != null) {
          requestedByMenu.putIfAbsent(
              mc.player.containerMenu,
              new BoundIntent(
                  Store.scope(),
                  dimension,
                  Agent.task,
                  amountMenuId,
                  mc.player.containerMenu.containerId,
                  requestedProduct.deepCopy(),
                  requestedCount,
                  System.currentTimeMillis()));
        }
        var snap = AeWorkflowBridge.current();
        boolean calculating = snap.has("calculating") && snap.get("calculating").getAsBoolean();
        if (calculating && ticks < 200) return;
        var observedConfirm = AeWorkflowBridge.observe();
        if (!calculating) {
          finish(
              receipt(
                      "verified",
                      "已打开合成确认页并完成计算，已附带最新 ae_view；核对 plan_summary 后可直接调用 ae_craft_confirm 提交（尚未提交订单）",
                      observedConfirm)
                  .toString());
        } else {
          finish(
              receipt(
                      "unverified",
                      "已打开合成确认页但服务器仍在计算，暂未就绪；请稍后重新 ae_workflow_state",
                      observedConfirm)
                  .toString());
        }
      } else
        finish(
            receipt(
                    "unverified",
                    operation.equals("confirm")
                        ? "提交后菜单已切换；订单受理与完成仍需查原生合成状态/网络库存，不重复下单"
                        : "菜单已改变，需重新观察；不重发",
                    null)
                .toString());
      return;
    }
    var after = AeWorkflowBridge.current();
    if (operation.equals("encode")) {
      ItemStack encoded = AeWorkflowBridge.roleStack(after, "ENCODED_PATTERN");
      ItemStack blank = AeWorkflowBridge.roleStack(after, "BLANK_PATTERN");
      boolean consumed =
          encodedBefore.isEmpty()
              ? blankBefore.getCount() - blank.getCount() == 1
              : blankBefore.getCount() == blank.getCount();
      String mode = before.get("mode").getAsString().toLowerCase(java.util.Locale.ROOT);
      String id =
          net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(encoded.getItem()).toString();
      boolean type = id.equals("ae2:" + mode + "_pattern");
      boolean server =
          MenuContext.targetConfirmed(AeWorkflowBridge.roleSlot(after, "BLANK_PATTERN"))
              && MenuContext.targetConfirmed(AeWorkflowBridge.roleSlot(after, "ENCODED_PATTERN"));
      if (consumed
          && type
          && NeoItemCompat.hasTag(encoded)
          && server
          && after.has("decoded_pattern")
          && AePatternProof.matches(before, after.getAsJsonObject("decoded_pattern"))) {
        finish(
            receipt("verified", "服务器槽位确认样板类型、空白消耗及解码输入输出数量/NBT指纹与草稿一致；产物仍在编码输出槽", after)
                .toString());
        return;
      }
    } else if (operation.equals("mode")
        && after.has("mode")
        && after.get("mode").getAsString().equals(SkillCatalog.required(input, "mode"))) {
      finish(receipt("verified", "客户端同步编码模式已匹配", after).toString());
      return;
    } else if (operation.equals("clear") && ghostEmpty(after)) {
      finish(receipt("verified", "客户端虚拟输入/输出草稿已清空；未取出或删除真实样板", after).toString());
      return;
    } else if (operation.equals("confirm") && after.has("submit_error")) {
      String error = after.get("submit_error").getAsString();
      if (error.isBlank()) {
        errorCleared = true;
      } else if (errorCleared && pendingOrder != null) {
        pendingOrder.addProperty("rejection", error);
        Store.data.checkpoints.remove(dimension + "|" + orderKey());
        RecoveryLedger.put("ae_order_last_rejection", "rejected", false, pendingOrder, dimension);
        finish(receipt("rejected", "AE拒绝提交：" + error, after).toString());
        return;
      }
    }
    if (ticks >= (operation.equals("plan") ? 200 : 60))
      finish(receipt("unverified", "已发送一次，尚无足够结果证据；查当前AE状态，不自动重放", after).toString());
  }

  private String orderKey() {
    return AeOrderGuard.KEY + pendingOrder.get("operation").getAsString();
  }

  private static boolean ghostEmpty(JsonObject state) {
    if (!state.has("slots")) return false;
    for (var e : state.getAsJsonArray("slots")) {
      var row = e.getAsJsonObject();
      if (Set.of(
                  "CRAFTING_GRID",
                  "PROCESSING_INPUTS",
                  "PROCESSING_OUTPUTS",
                  "STONECUTTING_INPUT",
                  "SMITHING_TABLE_TEMPLATE",
                  "SMITHING_TABLE_BASE",
                  "SMITHING_TABLE_ADDITION")
              .contains(row.get("role").getAsString())
          && row.getAsJsonObject("item").get("count").getAsInt() > 0) return false;
    }
    return true;
  }

  private static void requireKind(String actual, String expected) {
    if (!actual.equals(expected))
      throw new IllegalArgumentException("[AE_WRONG_MENU] 需要" + expected + "，当前" + actual);
  }

  private JsonObject receipt(String state, String detail, JsonObject after) {
    var out = new JsonObject();
    out.addProperty("operation", operation);
    out.addProperty("status", state);
    out.addProperty("business_success", state.equals("verified"));
    out.addProperty("sent_once", sent);
    if (confirmOutcome != null) {
      if (!confirmOutcome.reasonCode().isBlank())
        out.addProperty("reason_code", confirmOutcome.reasonCode());
      if (confirmOutcome.requested() != null)
        out.add("requested", confirmOutcome.requested().deepCopy());
      if (!confirmOutcome.blockedBy().isBlank())
        out.addProperty("blocked_by", confirmOutcome.blockedBy());
      if (!confirmOutcome.nextAction().isBlank())
        out.addProperty("next_action", confirmOutcome.nextAction());
      if (confirmOutcome.decision() != null) {
        if (!confirmOutcome.decision().sharedIntermediates().isEmpty())
          out.add(
              "shared_intermediates",
              toJsonArray(confirmOutcome.decision().sharedIntermediates()));
        if (!confirmOutcome.decision().unknownNonItemKinds().isEmpty())
          out.add(
              "non_item_steps",
              toJsonArray(confirmOutcome.decision().unknownNonItemKinds()));
        out.add("guard", confirmOutcome.decision().toJson());
      }
    }
    if (after != null && after.has("ae_view")) out.add("ae_view", after.get("ae_view").deepCopy());
    if (after != null && after.has("plan_summary"))
      out.add("plan_summary", after.get("plan_summary").deepCopy());
    out.addProperty("detail", detail);
    out.addProperty("production_complete", false);
    if (pendingOrder != null) out.add("order", pendingOrder.deepCopy());
    if (after != null) {
      var trimmed = after.deepCopy();
      if (trimmed.has("plan")
          && trimmed.get("plan").isJsonArray()
          && trimmed.getAsJsonArray("plan").size() > 8) {
        trimmed.addProperty("plan_entries_omitted", trimmed.getAsJsonArray("plan").size());
        trimmed.remove("plan");
      }
      out.add("after", trimmed);
    }
    return out;
  }

  @Override
  String interrupted() {
    return receipt("interrupted_unknown_result", "AE动作已停止；已发出的编码/订单不能自动重发", null).toString();
  }

  private static final class WrappedInvokeException extends RuntimeException {
    final java.lang.reflect.InvocationTargetException cause;

    WrappedInvokeException(java.lang.reflect.InvocationTargetException cause) {
      this.cause = cause;
    }
  }

  private static final class WrappedReflectException extends RuntimeException {
    final Throwable cause;

    WrappedReflectException(Throwable cause) {
      this.cause = cause;
    }
  }
}
