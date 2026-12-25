package dev.mibao.companion;

import java.util.*;
import java.util.function.BiPredicate;

/** Server receipt evidence, separate from the menu's locally predicted contents. */
public final class MenuSyncEvidence<T> {
  static boolean acceptsMenuSlot(int packetMenu, int activeMenu, boolean hotbar, boolean creativeCatalog) {
    return packetMenu == 0 && hotbar || packetMenu == activeMenu && !(packetMenu == 0 && creativeCatalog);
  }
  private final BiPredicate<T, T> same;
  private Object owner;
  private int id, state;
  private long revision, contentRevision, bindGeneration, cursorRevision, received;
  private long[] slotRevisions = new long[0];
  private List<T> slots;
  private T cursor;

  public MenuSyncEvidence(BiPredicate<T, T> same) {
    this.same = same;
  }

  public void bind(Object owner, int id) {
    if (this.owner != owner || this.id != id) {
      clear();
      this.owner = owner;
      this.id = id;
      bindGeneration++;
    }
  }

  public void clear() {
    owner = null;
    slots = null;
    cursor = null;
    slotRevisions = new long[0];
    received = 0;
    revision++;
  }

  public void content(Object owner, int id, int state, List<T> slots, T cursor, long now) {
    if (this.owner != owner || this.id != id) return;
    this.slots = new ArrayList<>(slots);
    this.cursor = cursor;
    this.state = state;
    received = now;
    revision++;
    contentRevision++;
    cursorRevision = revision;
    if (slotRevisions.length != slots.size()) {
      slotRevisions = new long[slots.size()];
    }
    Arrays.fill(slotRevisions, revision);
  }

  public void slot(Object owner, int id, int state, int slot, T value, long now) {
    if (this.owner != owner || this.id != id || slots == null || slot < 0 || slot >= slots.size())
      return;
    slots.set(slot, value);
    this.state = state;
    received = now;
    revision++;
    if (slot < slotRevisions.length) slotRevisions[slot] = revision;
  }

  public void cursor(Object owner, T value, long now) {
    if (this.owner == owner && slots != null) {
      cursor = value;
      received = now;
      revision++;
      cursorRevision = revision;
    }
  }

  public boolean ready(
      Object owner, int id, List<T> current, T cursor, long now, long quietMillis) {
    if (this.owner != owner
        || this.id != id
        || slots == null
        || slots.size() != current.size()
        || now - received < quietMillis
        || !same.test(this.cursor, cursor)) return false;
    for (int i = 0; i < slots.size(); i++)
      if (!same.test(slots.get(i), current.get(i))) return false;
    return true;
  }

  public boolean received() {
    return slots != null;
  }

  /** Confirm just the affected slot and cursor; unrelated animated/virtual slots may change. */
  public boolean targetReady(Object owner, int id, int slot, T current, T cursor) {
    return this.owner == owner
        && this.id == id
        && slots != null
        && slot >= 0
        && slot < slots.size()
        && same.test(slots.get(slot), current)
        && same.test(this.cursor, cursor);
  }

  public int size() {
    return slots == null ? 0 : slots.size();
  }

  public long revision() {
    return revision;
  }

  public long contentRevision() {
    return contentRevision;
  }

  public long bindGeneration() {
    return bindGeneration;
  }

  public long cursorRevision() {
    return cursorRevision;
  }

  public long slotRevision(int slot) {
    return slot >= 0 && slot < slotRevisions.length ? slotRevisions[slot] : 0L;
  }

  public List<T> snapshotSlots() {
    return slots == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(slots));
  }

  public T snapshotCursor() {
    return cursor;
  }

  public int state() {
    return state;
  }

  public long receivedAt() {
    return received;
  }

  /** Concise mismatch diagnostic for unknown/modded menu troubleshooting. */
  public String diagnoseMismatch(Object owner, int id, List<T> current, T cursor) {
    return diagnoseMismatch(owner, id, current, cursor, null);
  }

  public String diagnoseMismatch(
      Object owner,
      int id,
      List<T> current,
      T cursor,
      java.util.function.BiFunction<T, T, String> describe) {
    if (this.owner != owner || this.id != id) return "owner_or_menu_id_changed";
    if (slots == null) return "no_server_content_packet_received";
    if (slots.size() != current.size())
      return "slot_count_mismatch(sync=" + slots.size() + ",client=" + current.size() + ")";
    List<String> diffs = new ArrayList<>();
    if (!same.test(this.cursor, cursor))
      diffs.add(describe == null ? "cursor" : "cursor(" + describe.apply(this.cursor, cursor) + ")");
    for (int i = 0; i < slots.size(); i++) {
      if (!same.test(slots.get(i), current.get(i))) {
        diffs.add(
            describe == null
                ? "slot:" + i
                : "slot:" + i + "(" + describe.apply(slots.get(i), current.get(i)) + ")");
        if (diffs.size() >= 6) break;
      }
    }
    return diffs.isEmpty() ? "matched" : String.join(",", diffs);
  }
}
