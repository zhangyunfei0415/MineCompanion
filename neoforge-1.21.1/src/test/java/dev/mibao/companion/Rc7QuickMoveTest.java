package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class Rc7QuickMoveTest {

  private static MenuClickVerdict.SlotSnap slot(int i, boolean player, boolean result, String key, int count) {
    return new MenuClickVerdict.SlotSnap(i, player, result, key, count, 64);
  }

  private static MenuClickVerdict.SlotSnap empty(int i, boolean player) {
    return slot(i, player, false, "", 0);
  }

  @Test
  void menuSyncEvidenceTracksContentRevisionBindGenerationAndSlotRevisions() {
    var ev = new MenuSyncEvidence<String>(Objects::equals);
    Object menuA = new Object();
    Object menuB = new Object();
    ev.bind(menuA, 7);
    long gen1 = ev.bindGeneration();
    assertEquals(0, ev.contentRevision());
    ev.content(menuA, 7, 1, List.of("a", "b"), "", 100);
    assertEquals(1, ev.contentRevision());
    long revAfterFull = ev.revision();
    long slot1Rev = ev.slotRevision(1);

    // Single slot packet increments revision & slotRevision(0) but NOT contentRevision!
    ev.slot(menuA, 7, 2, 0, "c", 105);
    assertEquals(1, ev.contentRevision());
    assertTrue(ev.revision() > revAfterFull);
    assertTrue(ev.slotRevision(0) > slot1Rev);
    assertEquals(slot1Rev, ev.slotRevision(1));

    // Rebinding a DIFFERENT menu instance with the SAME containerId bumps bindGeneration!
    ev.bind(menuB, 7);
    assertTrue(ev.bindGeneration() > gen1);
    assertEquals(0, ev.size());
  }

  @Test
  void fullDoubleChestQuickMoveReturnsDestinationFullNeverSuccess() {
    List<MenuClickVerdict.SlotSnap> prior = new ArrayList<>();
    for (int i = 0; i < 54; i++) prior.add(slot(i, false, false, "minecraft:stone", 64));
    prior.add(slot(54, true, false, "minecraft:flint", 5));
    List<MenuClickVerdict.SlotSnap> after = new ArrayList<>(prior);
    var cursor = empty(-1, false);

    var res =
        MenuClickVerdict.classifyQuickMove(
            MenuClickVerdict.MenuKind.TWO_PARTITION_STORAGE,
            54,
            prior,
            after,
            cursor,
            cursor,
            true,
            false);
    assertEquals(MenuClickVerdict.Status.DESTINATION_FULL, res.status());
    assertEquals(0, res.actualMoved());
    assertFalse(res.summary().startsWith("成功"));
    assertTrue(res.reasonCode().contains("DESTINATION_FULL"));
  }

  @Test
  void fullChestWithMergeableSpaceAndPartialTransferVerifyExactCounts() {
    List<MenuClickVerdict.SlotSnap> prior = List.of(
        slot(0, false, false, "minecraft:flint", 60),
        slot(1, true, false, "minecraft:flint", 10));
    List<MenuClickVerdict.SlotSnap> after = List.of(
        slot(0, false, false, "minecraft:flint", 64),
        slot(1, true, false, "minecraft:flint", 6));
    var cursor = empty(-1, false);

    var res =
        MenuClickVerdict.classifyQuickMove(
            MenuClickVerdict.MenuKind.TWO_PARTITION_STORAGE,
            1,
            prior,
            after,
            cursor,
            cursor,
            true,
            true);
    assertEquals(MenuClickVerdict.Status.VERIFIED, res.status());
    assertEquals(4, res.actualMoved());
    assertEquals(6, res.remaining());
  }

  @Test
  void noFullSnapshotWithNoChangeStaysUnverifiedNotZero() {
    List<MenuClickVerdict.SlotSnap> prior = List.of(empty(0, false), slot(1, true, false, "minecraft:flint", 5));
    var cursor = empty(-1, false);
    var res =
        MenuClickVerdict.classifyQuickMove(
            MenuClickVerdict.MenuKind.TWO_PARTITION_STORAGE,
            1,
            prior,
            prior,
            cursor,
            cursor,
            false,
            true);
    assertEquals(MenuClickVerdict.Status.UNVERIFIED, res.status());
    assertEquals(-1, res.actualMoved());
  }

  @Test
  void fastBenchResultRefillStillVerifiesWhenGridConsumedAndPlayerGainsProduct() {
    List<MenuClickVerdict.SlotSnap> prior = List.of(
        slot(0, false, true, "allthecompressed:cobblestone_1x", 1),
        slot(1, false, false, "minecraft:cobblestone", 7),
        empty(2, true));
    // FastBench immediately refills slot 0 with another cobblestone_1x!
    List<MenuClickVerdict.SlotSnap> after = List.of(
        slot(0, false, true, "allthecompressed:cobblestone_1x", 1),
        slot(1, false, false, "minecraft:cobblestone", 6),
        slot(2, true, false, "allthecompressed:cobblestone_1x", 1));
    var cursor = empty(-1, false);

    var res =
        MenuClickVerdict.classifyQuickMove(
            MenuClickVerdict.MenuKind.CRAFTING_RESULT,
            0,
            prior,
            after,
            cursor,
            cursor,
            true,
            true);
    assertEquals(MenuClickVerdict.Status.VERIFIED, res.status());
    assertEquals(1, res.actualMoved());
  }

  @Test
  void unknownMenuAndPickupSwapIgnoreUnrelatedSlotNoise() {
    var cursor = empty(-1, false);
    var prior = List.of(slot(0, false, false, "minecraft:iron_ingot", 10), slot(1, true, false, "minecraft:dirt", 1));
    var resUnknown =
        MenuClickVerdict.classifyQuickMove(
            MenuClickVerdict.MenuKind.UNKNOWN_MENU, 0, prior, prior, cursor, cursor, true, true);
    assertEquals(MenuClickVerdict.Status.UNVERIFIED, resUnknown.status());

    // PICKUP with target & cursor unchanged must be NO_EFFECT (no global anyPriorChanged fallback).
    var pRes =
        MenuClickVerdict.classifyPickup(
            0, prior.get(0), prior.get(0), cursor, cursor, true);
    assertEquals(MenuClickVerdict.Status.NO_EFFECT, pRes.status());

    // SWAP with target & hotbar unchanged must be NO_EFFECT.
    var sRes =
        MenuClickVerdict.classifySwap(
            0, prior.get(0), prior.get(0), prior.get(1), prior.get(1), cursor, cursor, true);
    assertEquals(MenuClickVerdict.Status.NO_EFFECT, sRes.status());
  }
}
