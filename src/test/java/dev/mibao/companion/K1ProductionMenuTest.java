package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class K1ProductionMenuTest {
  @Test
  void productionNotesFollowTheAnnouncedCapabilities() {
    var vanilla = tools("制作机器零件", Set.of());
    String vanillaNotes = StablePromptLayout.profileNotes("production", vanilla);
    assertTrue(vanillaNotes.contains("lookup_client_recipes"));
    assertTrue(vanillaNotes.contains("craft_batch"));
    assertTrue(vanillaNotes.contains("open_container"));
    assertFalse(vanillaNotes.contains("JEI"));
    assertFalse(vanillaNotes.contains("AE2"));
    assertFalse(vanillaNotes.contains("rs_inventory"));

    var rs = tools("制作机器零件", Set.of("refinedstorage"));
    String rsNotes = StablePromptLayout.profileNotes("production", rs);
    assertTrue(rsNotes.contains("rs_inventory"));
    assertFalse(rsNotes.contains("ae_craft_plan"));

    var aeJei = tools("制作机器零件", Set.of("ae2", "jei"));
    String aeJeiNotes = StablePromptLayout.profileNotes("production", aeJei);
    assertTrue(aeJeiNotes.contains("ae_craft_plan/ae_craft_confirm"));
    assertTrue(aeJeiNotes.contains("lookup_recipes"));
    assertFalse(aeJeiNotes.contains("rs_inventory"));
  }

  @Test
  void constructionNotesNameBothNativeEngineeringEntryPoints() {
    var construction = tools("制作一份现场蓝图", Set.of());
    assertTrue(construction.containsAll(Set.of("blueprint_capture", "blueprint_prepare")));
    String notes = StablePromptLayout.profileNotes("construction", construction);
    assertTrue(notes.contains("preview_id"));
    assertTrue(notes.contains("reconcile"));
  }

  private static Set<String> tools(String request, Set<String> installed) {
    var selected = ToolMenu.select(ToolSchemas.all(), request, installed);
    var names = new HashSet<String>();
    for (var entry : selected)
      names.add(entry.getAsJsonObject().getAsJsonObject("function").get("name").getAsString());
    return names;
  }
}
