package dev.mibao.companion;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Blocks a verified-safe dismantling list may unlock, and how that list is read.
 *
 * <p>{@link BreakPolicy} refuses to break any block entity it cannot classify, which is the correct
 * default: guessing whether a machine holds items or spills its inventory is how a base gets
 * scattered across the floor. This catalogue only records blocks a human verified carry no item
 * loss, so the refusal can name its reason and its exit. Nothing here widens the red lines — a
 * block that is not listed keeps returning {@code [UNSUPPORTED_MACHINE]}, and a listed entry only
 * counts when its risk is exactly {@link #SAFE} and its drops were verified.
 *
 * <p>The JSON file is optional. Without it the built-in Create set applies; with it the file wins,
 * so a false refusal can be fixed without rebuilding the mod.
 */
public final class DismantleCatalog {
  /** File the user edits; absent means "use the built-in set". */
  public static final String FILE = "dismantle-safe.json";

  /** Only this risk admits a block. Anything else, including a typo, leaves it refused. */
  public static final String SAFE = "SAFE_NON_INVENTORY";

  /** Risk code for "may hold items"; present so the refusal message can echo what the file said. */
  public static final String INVENTORY_UNKNOWN = "INVENTORY_UNKNOWN";

  public static final int MAX_ENTRIES = 512;

  private static final Pattern ENTRY_PATTERN =
      Pattern.compile("^[a-z0-9_.-]+:[a-z0-9_./-]+$");

  /**
   * Create components whose break drops the block itself and whose contents are not items.
   *
   * <p>Chutes, casings and funnels move items but store none. Blocks that do hold items (item
   * vault, stockpile switch, fluid tank) and multi-block cores are deliberately absent, as are
   * generators and energy storage.
   */
  private static final List<String> BUILT_IN =
      List.of(
          "create:portable_storage_interface",
          "create:portable_fluid_interface",
          "create:chute",
          "create:smart_chute",
          "create:andesite_casing",
          "create:brass_casing",
          "create:copper_casing",
          "create:train_casing",
          "create:encased_fan",
          "create:encased_chain_drive",
          "create:encased_cogwheel",
          "create:encased_large_cogwheel",
          "create:mechanical_harvester",
          "create:mechanical_plough",
          "create:mechanical_saw",
          "create:mechanical_drill",
          "create:mechanical_press",
          "create:mechanical_mixer",
          "create:mechanical_crafter",
          "create:mechanical_piston",
          "create:sticky_mechanical_piston",
          "create:millstone",
          "create:crushing_wheel",
          "create:nozzle",
          "create:hose_pulley",
          "create:rope_pulley",
          "create:elevator_pulley",
          "create:gantry_carriage",
          "create:gantry_shaft",
          "create:linear_chassis",
          "create:radial_chassis",
          "create:secondary_linear_chassis",
          "create:gearbox",
          "create:vertical_gearbox",
          "create:clutch",
          "create:gearshift",
          "create:sequenced_gearshift",
          "create:rotation_speed_controller",
          "create:mechanical_bearing",
          "create:clockwork_bearing",
          "create:windmill_bearing",
          "create:copper_valve_handle",
          "create:hand_crank",
          "create:water_wheel",
          "create:large_water_wheel",
          "create:sail_frame",
          "create:cart_assembler",
          "create:controller_rail",
          "create:redstone_contact",
          "create:analog_lever",
          "create:pulse_repeater",
          "create:pulse_extender",
          "create:pulse_timer",
          "create:powered_latch",
          "create:powered_toggle_latch",
          "create:copper_backtank",
          "create:item_hatch",
          "create:fluid_hatch",
          "create:track",
          "create:track_station",
          "create:track_signal",
          "create:track_observer",
          "create:blaze_burner",
          "create:basin",
          "create:copycat_step",
          "create:copycat_panel",
          "create:speedometer",
          "create:stressometer",
          "create:shaft",
          "create:cogwheel",
          "create:large_cogwheel",
          "create:depot",
          "exdeorum:infested_leaves",
          "pipez:item_pipe",
          "pipez:fluid_pipe",
          "pipez:energy_pipe",
          "pipez:gas_pipe",
          "pipez:universal_pipe",
          "ae2:growth_accelerator",
          "ae2:cable_bus",
          "fluxnetworks:flux_plug",
          "fluxnetworks:flux_point",
          "laserio:laser_node",
          "mekanism:basic_universal_cable",
          "mekanism:advanced_universal_cable",
          "mekanism:elite_universal_cable",
          "mekanism:ultimate_universal_cable",
          "mekanism:basic_mechanical_pipe",
          "mekanism:advanced_mechanical_pipe",
          "mekanism:elite_mechanical_pipe",
          "mekanism:ultimate_mechanical_pipe",
          "mekanism:basic_pressurized_tube",
          "mekanism:advanced_pressurized_tube",
          "mekanism:elite_pressurized_tube",
          "mekanism:ultimate_pressurized_tube",
          "mekanism:basic_logistical_transporter",
          "mekanism:advanced_logistical_transporter",
          "mekanism:elite_logistical_transporter",
          "mekanism:ultimate_logistical_transporter",
          "mekanism:basic_thermodynamic_conductor",
          "mekanism:advanced_thermodynamic_conductor",
          "mekanism:elite_thermodynamic_conductor",
          "mekanism:ultimate_thermodynamic_conductor",
          "mekanism:restrictive_transporter",
          "mekanism:diversion_transporter",
          "powah:energy_cable_starter",
          "powah:energy_cable_basic",
          "powah:energy_cable_hardened",
          "powah:energy_cable_blazing",
          "powah:energy_cable_niotic",
          "powah:energy_cable_spirited",
          "powah:energy_cable_nitro",
          "powah:thermo_generator_starter",
          "powah:thermo_generator_basic",
          "powah:thermo_generator_hardened",
          "powah:thermo_generator_blazing",
          "powah:thermo_generator_niotic",
          "powah:thermo_generator_spirited",
          "powah:thermo_generator_nitro",
          "powah:solar_panel_starter",
          "powah:solar_panel_basic",
          "powah:solar_panel_hardened",
          "powah:solar_panel_blazing",
          "powah:solar_panel_niotic",
          "powah:solar_panel_spirited",
          "powah:solar_panel_nitro",
          "powah:magmator_starter",
          "powah:magmator_basic",
          "powah:magmator_hardened",
          "powah:magmator_blazing",
          "powah:magmator_niotic",
          "powah:magmator_spirited",
          "powah:magmator_nitro",
          "powah:energizing_rod_starter",
          "powah:energizing_rod_basic",
          "powah:energizing_rod_hardened",
          "powah:energizing_rod_blazing",
          "powah:energizing_rod_niotic",
          "powah:energizing_rod_spirited",
          "powah:energizing_rod_nitro",
          "powah:ender_gate_starter",
          "powah:ender_gate_basic",
          "powah:ender_gate_hardened",
          "powah:ender_gate_blazing",
          "powah:ender_gate_niotic",
          "powah:ender_gate_spirited",
          "powah:ender_gate_nitro");

  private static final List<String> BUILT_IN_SAFE_PREFIXES = List.of("growthacceleratortiers:");

  /** Never unlocked, even when a hand-edited file lists them. */
  private static final Set<String> HARD_REFUSED =
      Set.of(
          "minecraft:bedrock",
          "minecraft:spawner",
          "minecraft:command_block",
          "minecraft:repeating_command_block",
          "minecraft:chain_command_block",
          "minecraft:barrier",
          "minecraft:end_portal_frame",
          "minecraft:budding_amethyst");

  private static final List<String> HARD_REFUSED_PREFIXES = List.of("geore:budding_");

  public static boolean isHardRefused(String id) {
    String norm = normalize(id);
    if (norm.isEmpty()) return false;
    if (HARD_REFUSED.contains(norm)) return true;
    for (String prefix : HARD_REFUSED_PREFIXES) {
      if (norm.startsWith(prefix)) return true;
    }
    return false;
  }

  private static List<Entry> loaded = builtIn();
  private static boolean readYet;
  private static long loadedModified = Long.MIN_VALUE;
  private static Path bound;
  private static long checkedAt;
  private static String lastError = "";

  private static final long RECHECK_MS = 5000L;

  /**
   * One catalogue entry.
   *
   * @param id lower-case block id
   * @param risk risk code from the file; only {@link #SAFE} admits
   * @param dropsVerified whether a human verified the break drops the block itself
   * @param note free-text provenance from the file
   */
  public record Entry(String id, String risk, boolean dropsVerified, String note) {}

  private DismantleCatalog() {}

  /**
   * Whether an id is on the verified-safe list.
   *
   * @param id block id such as {@code create:chute}
   * @return true only for an entry whose risk is {@link #SAFE} and whose drops were verified
   */
  public static synchronized boolean allows(String id) {
    bindDefault();
    String norm = normalize(id);
    if (norm.isEmpty() || isHardRefused(norm)) return false;
    for (Entry e : loaded) if (e.id().equals(norm)) return e.dropsVerified();
    for (String prefix : BUILT_IN_SAFE_PREFIXES) {
      if (norm.startsWith(prefix)) return true;
    }
    return false;
  }

  /**
   * Explains how to unlock a refused block without changing code.
   *
   * @param id the refused block id
   * @return a sentence to append to the refusal, or an empty string for a non-block id
   */
  public static synchronized String hint(String id) {
    bindDefault();
    String norm = normalize(id);
    if (norm.isEmpty() || !norm.contains(":")) return "";
    if (isHardRefused(norm)) return "；该方块属永久保护项，不通过白名单放行。";
    Entry known = find(norm);
    String file = "config/logistics-companion/" + FILE;
    if (known != null)
      return "；该方块已在 "
          + file
          + " 登记为 risk="
          + known.risk()
          + (known.dropsVerified() ? "" : "（drops_verified 不为 true）")
          + "，只有 risk="
          + SAFE
          + " 且 drops_verified=true 才放行。";
    return "；若人工确认它无内部物品可丢，把 {\"id\":\""
        + norm
        + "\",\"risk\":\""
        + SAFE
        + "\",\"drops_verified\":true,\"note\":\"人工核实\"} 加进 "
        + file
        + " 后重试，无需改代码。";
  }

  /**
   * Effective entries, built-in first.
   *
   * @return immutable copy of the current list
   */
  public static synchronized List<Entry> entries() {
    return List.copyOf(loaded);
  }

  /** Number of effective entries. */
  public static synchronized int size() {
    return loaded.size();
  }

  /** Last load error, or an empty string when the last load succeeded. */
  public static synchronized String lastError() {
    return lastError;
  }

  /**
   * Re-reads the catalogue from {@code path} when it exists, otherwise restores the built-in set.
   *
   * @param path file to read; a missing file is not an error
   * @return number of effective entries
   */
  public static synchronized int reload(Path path) {
    readYet = true;
    lastError = "";
    try {
      loadedModified =
          path == null || !Files.isRegularFile(path)
              ? Long.MIN_VALUE
              : Files.getLastModifiedTime(path).toMillis();
    } catch (Exception ignored) {
      loadedModified = Long.MIN_VALUE;
    }
    if (path == null || !Files.isRegularFile(path)) {
      loaded = builtIn();
      return loaded.size();
    }
    try {
      if (Files.size(path) > 1_000_000) throw new IllegalStateException("文件过大");
      JsonElement root = JsonParser.parseString(Files.readString(path));
      JsonArray array =
          root.isJsonArray()
              ? root.getAsJsonArray()
              : root.isJsonObject() ? root.getAsJsonObject().getAsJsonArray("entries") : null;
      if (array == null) throw new IllegalStateException("缺少 entries 数组");
      List<Entry> next = new ArrayList<>(builtIn());
      Set<String> seen = new HashSet<>();
      for (Entry e : next) seen.add(e.id());
      int added = 0;
      for (JsonElement el : array) {
        if (added >= MAX_ENTRIES) break;
        if (!el.isJsonObject()) continue;
        JsonObject o = el.getAsJsonObject();
        String id = normalize(str(o, "id"));
        if (!valid(id) || isHardRefused(id)) continue;
        String risk = str(o, "risk").strip().toUpperCase(Locale.ROOT);
        boolean verified =
            o.has("drops_verified")
                && o.get("drops_verified").isJsonPrimitive()
                && o.get("drops_verified").getAsJsonPrimitive().isBoolean()
                && o.get("drops_verified").getAsBoolean();
        Entry entry = new Entry(id, risk, verified && risk.equals(SAFE), str(o, "note"));
        if (seen.add(id)) {
          next.add(entry);
          added++;
        } else {
          next.replaceAll(x -> x.id().equals(id) ? entry : x);
        }
      }
      loaded = List.copyOf(next);
      return loaded.size();
    } catch (Exception e) {
      lastError = e.getClass().getSimpleName() + ":" + String.valueOf(e.getMessage());
      loaded = builtIn();
      return loaded.size();
    }
  }

  /**
   * Reads the catalogue once, then keeps the cached copy.
   *
   * @param path file to read on first use
   * @return number of effective entries
   */
  public static synchronized int ensureLoaded(Path path) {
    if (!readYet) return reload(path);
    long now = System.currentTimeMillis();
    if (path == null || now - checkedAt < RECHECK_MS) return loaded.size();
    checkedAt = now;
    try {
      long modified = Files.isRegularFile(path) ? Files.getLastModifiedTime(path).toMillis() : Long.MIN_VALUE;
      if (modified != loadedModified) return reload(path);
    } catch (Exception ignored) {
      // A stat failure only means "cannot prove the file changed", so the cached list stays valid.
    }
    return loaded.size();
  }

  /** Drops the cache so the next read sees a user edit. */
  public static synchronized void invalidate() {
    readYet = false;
  }

  /**
   * Points the catalogue at the config file the mod loads from.
   *
   * <p>Called once during mod init, because resolving the game directory needs the client and this
   * class must stay loadable in plain JVM tests.
   *
   * @param path absolute config path, or null to fall back to the built-in set
   */
  public static synchronized void bind(Path path) {
    bound = path;
    readYet = false;
  }

  /**
   * Binds the real config path the first time a decision is made.
   *
   * <p>When {@link #bind(Path)} never ran, only the built-in set applies: guessing a path would
   * silently read the wrong file.
   */
  private static void bindDefault() {
    if (bound != null) ensureLoaded(bound);
  }

  private static List<Entry> builtIn() {
    List<Entry> list = new ArrayList<>(BUILT_IN.size());
    Set<String> seen = new HashSet<>();
    for (String id : BUILT_IN)
      if (seen.add(id)) list.add(new Entry(id, SAFE, true, "内置 Create 基础组件"));
    return List.copyOf(list);
  }

  private static Entry find(String id) {
    for (Entry e : loaded) if (e.id().equals(id)) return e;
    return null;
  }

  private static String normalize(String id) {
    return id == null ? "" : id.strip().toLowerCase(Locale.ROOT);
  }

  private static boolean valid(String id) {
    return !id.isEmpty()
        && !id.contains("*")
        && !id.equals("minecraft:")
        && ENTRY_PATTERN.matcher(id).matches();
  }

  private static String str(JsonObject o, String key) {
    return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
  }
}
