package dev.mibao.companion.neo.contract;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Thread-safe optional integration registry defaulting all M3 mods to honest unverified state. */
public final class NeoCapabilityRegistry {
  public record CapabilityStatus(
      String id,
      String displayName,
      boolean available,
      boolean verified,
      String version,
      String detail) {}

  private final Map<String, CapabilityStatus> entries = new ConcurrentHashMap<>();

  public NeoCapabilityRegistry() {
    seedDefaults();
  }

  private void seedDefaults() {
    for (CapabilityStatus def :
        List.of(
            unverified("baritone", "Baritone 寻路引擎", "待 M3 实机核验 1.21.1 NeoForge 兼容"),
            unverified("sophisticated_core", "Sophisticated Core/Backpacks", "待核验 1.21.1 *Payload 网络回执"),
            unverified("jei", "JEI (Just Enough Items)", "待 M3 接入 19.70.0.469 配方查询与转移"),
            unverified("ae2", "Applied Energistics 2", "待 M3 接入 19.2.19 终端与样板编码"),
            unverified("rs2", "Refined Storage 2", "2.0.9 已完全重写，默认不启用，待独立适配"),
            unverified("mekanism", "Mekanism", "待 M3 核验气体/能量 DataComponents 与机器界面"),
            unverified("ftb_quests", "FTB Quests", "待 M3 核验任务书客户端界面"))) {
      entries.put(def.id(), def);
    }
  }

  private static CapabilityStatus unverified(String id, String displayName, String detail) {
    return new CapabilityStatus(id, displayName, false, false, "", detail);
  }

  public void register(CapabilityStatus status) {
    if (status == null || status.id() == null || status.id().isBlank()) {
      throw new IllegalArgumentException("Capability id must not be blank");
    }
    entries.put(status.id(), status);
  }

  public CapabilityStatus get(String id) {
    return id == null ? null : entries.get(id);
  }

  public Collection<CapabilityStatus> all() {
    return List.copyOf(entries.values());
  }

  public JsonObject toJson() {
    var out = new JsonObject();
    var arr = new JsonArray();
    for (CapabilityStatus s : entries.values()) {
      var o = new JsonObject();
      o.addProperty("id", s.id());
      o.addProperty("display_name", s.displayName());
      o.addProperty("available", s.available());
      o.addProperty("verified", s.verified());
      o.addProperty("version", s.version());
      o.addProperty("detail", s.detail());
      arr.add(o);
    }
    out.add("integrations", arr);
    return out;
  }
}
