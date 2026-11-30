package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import org.junit.jupiter.api.Test;

/** A terminal failure must point at the adapter tool that already exists, not at a generic retry. */
class AdapterHintTest {
  @Test
  void recognisesAe2AndRefinedStorageFromMenuAndSlotClassNames() {
    assertEquals(AdapterHint.AE2, AdapterHint.familyFor("appeng.menu.me.common.MEStorageMenu"));
    assertEquals(
        AdapterHint.AE2, AdapterHint.familyFor("appeng.client.gui.me.common.RepoSlot"));
    assertEquals(
        AdapterHint.REFINED_STORAGE,
        AdapterHint.familyFor("com.refinedmods.refinedstorage.container.GridContainerMenu"));
    assertEquals(
        AdapterHint.REFINED_STORAGE,
        AdapterHint.familyFor("com.refinedmods.refinedstorage.screen.grid.GridScreen"));
    assertEquals("", AdapterHint.familyFor("net.minecraft.world.inventory.ChestMenu"));
    assertEquals("", AdapterHint.familyFor(""));
    assertEquals("", AdapterHint.familyFor(null));
  }

  @Test
  void onlyGenericStorageMovementToolsAreRedirected() {
    assertTrue(AdapterHint.redirects(AdapterHint.AE2, "fetch"));
    assertTrue(AdapterHint.redirects(AdapterHint.AE2, "deposit"));
    assertTrue(AdapterHint.redirects(AdapterHint.AE2, "gui_slot"));
    assertTrue(AdapterHint.redirects(AdapterHint.REFINED_STORAGE, "fetch"));
    assertFalse(AdapterHint.redirects(AdapterHint.AE2, "mine_expedition"));
    assertFalse(AdapterHint.redirects(AdapterHint.AE2, "ae_fetch"));
    assertFalse(AdapterHint.redirects("", "fetch"));
  }

  @Test
  void enrichAddsAeToolsWithoutDuplicatingExistingAlternatives() {
    JsonObject reason = ReasonCodes.describe("失败：界面已观察并记忆，但该方块/菜单尚未适配自动取放");
    assertFalse(reason.has("adapter_family"));
    AdapterHint.enrich(reason, AdapterHint.AE2, "fetch");
    assertEquals(AdapterHint.AE2, reason.get("adapter_family").getAsString());
    assertEquals(
        "ae_fetch/ae_deposit/ae_inventory/ae_request_craft",
        reason.get("adapter_tools").getAsString());
    var alternatives = reason.getAsJsonArray("suggested_alternatives");
    assertEquals(4, alternatives.size());
    assertTrue(reason.get("reason_detail").getAsString().contains("ae_fetch"));
    // Enriching twice must not duplicate the entries.
    AdapterHint.enrich(reason, AdapterHint.AE2, "deposit");
    assertEquals(4, reason.getAsJsonArray("suggested_alternatives").size());
  }

  @Test
  void describeOnlyEnrichesWhenTheFamilyAndToolMatch() {
    String text = "失败：界面已观察并记忆，但该方块/菜单尚未适配自动取放";
    assertTrue(ReasonCodes.describe(text, AdapterHint.AE2, "fetch").has("adapter_family"));
    assertFalse(ReasonCodes.describe(text, "", "fetch").has("adapter_family"));
    assertFalse(ReasonCodes.describe(text, AdapterHint.AE2, "mine_expedition").has("adapter_family"));
    // Unrelated menus keep the plain reason object, so nothing changes for vanilla storage.
    assertEquals(
        ReasonCodes.describe(text).toString(), ReasonCodes.describe(text, "", "").toString());
  }

  @Test
  void refinedStorageRedirectsToRsTools() {
    JsonObject reason = ReasonCodes.describe("失败：快捷转移未生效", AdapterHint.REFINED_STORAGE, "gui_slot");
    assertEquals("rs_fetch/rs_deposit/rs_inventory", reason.get("adapter_tools").getAsString());
    assertEquals(
        "该界面是 Refined Storage 网络终端，请改用 rs_fetch/rs_deposit/rs_inventory（先 inventory 读真实网络数量）；",
        AdapterHint.sentence(AdapterHint.REFINED_STORAGE));
    assertEquals("", AdapterHint.sentence(""));
  }

  @Test
  void anOpenTerminalRedirectsInsteadOfAskingTheModelToCloseIt() {
    // Reported from the running game: fetch on an open MEStorageMenu refused with SCREEN_BLOCKING and
    // told the model to close the screen, which cannot make fetch work on a terminal.
    String redirect = AdapterHint.terminalRedirect(AdapterHint.AE2, "fetch");
    assertTrue(redirect.startsWith("[ADAPTER_REQUIRED]"), redirect);
    assertTrue(redirect.contains("ae_fetch/ae_deposit"), redirect);
    assertTrue(redirect.contains("不需要先关界面"), redirect);
    assertFalse(redirect.contains("close_screen"), redirect);

    assertEquals(
        AdapterHint.REFINED_STORAGE,
        AdapterHint.familyFor("com.refinedmods.refinedstorage.container.grid.GridContainerMenu"));
    assertTrue(AdapterHint.terminalRedirect(AdapterHint.REFINED_STORAGE, "deposit").contains("rs_fetch"));
    // Only the generic movers get the redirect; a world tool on a vanilla screen keeps its own text.
    assertEquals("", AdapterHint.terminalRedirect(AdapterHint.AE2, "mine_expedition"));
    assertEquals("", AdapterHint.terminalRedirect("", "fetch"));
    assertEquals("", AdapterHint.terminalRedirect(null, "fetch"));
  }
}
