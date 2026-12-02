package dev.mibao.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.List;
import java.util.Locale;

/**
 * Parses one {@code /give} command for the local player and grades the inventory/dropped evidence
 * of the next ~20 ticks. Pure helper: no Minecraft types, so offline tests cover the wording.
 */
final class GiveOutcome {
  private GiveOutcome() {}

  /** The item, optional 1.21.1 component spec, and count a verifiable self-targeted /give expects. */
  record Expected(String itemId, int count, String rawComponents, boolean hasComponents) {
    Expected(String itemId, int count) {
      this(itemId, count, "", false);
    }
  }

  /**
   * @return the expectation, or null when the command is not a verifiable 1.21.1 self-targeted
   *     /give this client can check (other targets, legacy brace NBT, malformed counts, etc.).
   */
  static Expected parse(String command, String playerName) {
    if (command == null) return null;
    String s = command.strip();
    if (s.startsWith("/")) s = s.substring(1).stripLeading();
    List<CommandWords.Word> words;
    try {
      words = CommandWords.parse(s);
    } catch (IllegalArgumentException invalidBrackets) {
      return null;
    }
    if (words.size() < 3 || words.size() > 4) return null;
    String root = words.get(0).text();
    if (!"give".equals(root) && !"minecraft:give".equals(root)) return null;
    if (!targetsSelf(words.get(1).text(), playerName)) return null;

    String itemSpec = words.get(2).text();
    if (itemSpec.isBlank()) return null;
    int brace = itemSpec.indexOf('{');
    int bracket = itemSpec.indexOf('[');
    if (brace >= 0 && (bracket < 0 || brace < bracket)) {
      // 1.21.1 /give does not accept legacy {..} NBT syntax outside [..].
      return null;
    }

    String baseItem;
    String rawComponents = "";
    boolean hasComponents = false;
    if (bracket >= 0) {
      if (!itemSpec.endsWith("]")) return null;
      baseItem = itemSpec.substring(0, bracket);
      rawComponents = itemSpec.substring(bracket);
      hasComponents = true;
    } else {
      baseItem = itemSpec;
    }
    if (!baseItem.matches("[A-Za-z0-9_.:/-]+")) return null;

    int count = 1;
    if (words.size() == 4) {
      try {
        count = Integer.parseInt(words.get(3).text());
      } catch (NumberFormatException e) {
        return null;
      }
      if (count < 1 || count > 64) return null;
    }
    return new Expected(normalize(baseItem), count, rawComponents, hasComponents);
  }

  /** Grade token plus reason, e.g. {@code GIVE_OK(+8) 已确认：...}. */
  static String receipt(Expected expected, JsonObject evidence, int freeSlotsBefore) {
    return receipt(expected, evidence, freeSlotsBefore, 0L, 0L, false);
  }

  static String receipt(
      Expected expected,
      JsonObject evidence,
      int freeSlotsBefore,
      long exactVariantGain,
      long exactVariantDropped,
      boolean variantCheckActive) {
    if (expected == null) return "";
    long baseGained = inventoryGain(evidence, expected.itemId());
    long baseDropped = droppedCount(evidence, expected.itemId());
    if (expected.hasComponents()) {
      if (!variantCheckActive) {
        return "GIVE_UNVERIFIED_VARIANT 未确认：/give 含 1.21.1 组件，但当前客户端缺少实物组件核对条件；不宣告指定变体到手";
      }
      if (exactVariantGain >= expected.count()) {
        return "GIVE_OK(+"
            + exactVariantGain
            + ") 已确认：/give 生效，背包 +"
            + exactVariantGain
            + " "
            + expected.itemId()
            + expected.rawComponents()
            + "（客户端实物组件指纹已核对）";
      }
      if (exactVariantDropped >= expected.count()) {
        return "GIVE_DROPPED_ON_GROUND 已确认：掉落指定组件变体 "
            + expected.itemId()
            + expected.rawComponents()
            + "×"
            + exactVariantDropped
            + " 在地上（不算作已入包；不自动重发）";
      }
      if (exactVariantGain > 0) {
        return "GIVE_OK(+"
            + exactVariantGain
            + ") 已确认：/give 指定组件变体部分生效，背包 +"
            + exactVariantGain
            + "/"
            + expected.count()
            + " "
            + expected.itemId()
            + expected.rawComponents()
            + "；差额可能落地或被拒绝，先观察不重发";
      }
      if (baseGained > 0 || baseDropped > 0) {
        return "GIVE_VARIANT_MISMATCH 未确认指定变体：收到基础物品 "
            + expected.itemId()
            + "（+"
            + baseGained
            + " 入包 / "
            + baseDropped
            + " 掉落），但组件指纹与要求 "
            + expected.rawComponents()
            + " 不符";
      }
      if (freeSlotsBefore <= 0) {
        return "GIVE_FAILED_NO_SPACE 未确认：发送前主背包无空位，20tick内未见指定变体入包或落地；可能被服务器拒绝，不自动重发";
      }
      return "GIVE_UNCONFIRMED 未观察到指定组件变体的背包增量或落地掉落；不自动重发";
    }
    if (baseGained >= expected.count())
      return "GIVE_OK(+"
          + baseGained
          + ") 已确认：/give 生效，背包 +"
          + baseGained
          + " "
          + expected.itemId()
          + "（客户端背包差量核对，服务器已下发；不证明物品来源）";
    if (baseDropped >= expected.count())
      return "GIVE_DROPPED_ON_GROUND 已确认：掉落 "
          + expected.itemId()
          + "×"
          + baseDropped
          + " 在地上（背包满或未入包；不算作已入包，落地10tick后才可拾取；不自动重发）";
    if (baseGained > 0)
      return "GIVE_OK(+"
          + baseGained
          + ") 已确认：/give 部分生效，背包 +"
          + baseGained
          + "/"
          + expected.count()
          + " "
          + expected.itemId()
          + "；差额可能落地或被服务器拒绝，先观察不重发";
    if (freeSlotsBefore <= 0)
      return "GIVE_FAILED_NO_SPACE 未确认：发送前主背包无空位，20tick内未见入包或落地；可能被服务器拒绝，不自动重发";
    return "GIVE_UNCONFIRMED 未观察到背包增量或落地掉落；不自动重发";
  }

  static long inventoryGain(JsonObject evidence, String itemId) {
    long total = 0;
    for (JsonElement element : array(evidence, "inventory")) {
      JsonObject row = object(element);
      if (!normalize(text(row, "id")).equals(itemId)) continue;
      long delta = number(row, "delta");
      if (delta > 0) total += delta;
    }
    return total;
  }

  static long droppedCount(JsonObject evidence, String itemId) {
    long total = 0;
    for (JsonElement element : array(evidence, "dropped")) {
      JsonObject row = object(element);
      if (!normalize(text(row, "id")).equals(itemId)) continue;
      total += Math.max(0, number(row, "count"));
    }
    return total;
  }

  private static boolean targetsSelf(String target, String playerName) {
    if (target.equals("@s") || target.equals("@p")) return true;
    return playerName != null && !playerName.isBlank() && target.equals(playerName);
  }

  private static String normalize(String id) {
    String s = id == null ? "" : id.strip().toLowerCase(Locale.ROOT);
    if (s.isEmpty()) return s;
    return s.indexOf(':') < 0 ? "minecraft:" + s : s;
  }

  private static JsonArray array(JsonObject o, String key) {
    if (o == null) return new JsonArray();
    JsonElement e = o.get(key);
    return e != null && e.isJsonArray() ? e.getAsJsonArray() : new JsonArray();
  }

  private static JsonObject object(JsonElement e) {
    return e != null && e.isJsonObject() ? e.getAsJsonObject() : new JsonObject();
  }

  private static long number(JsonObject o, String key) {
    if (o == null) return 0;
    JsonElement e = o.get(key);
    if (e == null || !e.isJsonPrimitive()) return 0;
    try {
      return e.getAsLong();
    } catch (RuntimeException ex) {
      return 0;
    }
  }

  private static String text(JsonObject o, String key) {
    if (o == null) return "";
    JsonElement e = o.get(key);
    return e == null || !e.isJsonPrimitive() ? "" : e.getAsString();
  }
}
