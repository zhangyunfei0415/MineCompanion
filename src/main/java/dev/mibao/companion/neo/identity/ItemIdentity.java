package dev.mibao.companion.neo.identity;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.TreeSet;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;

public final class ItemIdentity {
  public record Key(Identifier itemId, String fingerprint) {}

  private ItemIdentity() {}

  /** Returns null for empty or unregistered stacks. This is a display ID, independent of identity verification. */
  public static Identifier itemId(ItemStack stack) {
    if (stack == null || stack.isEmpty()) return null;
    return BuiltInRegistries.ITEM.getResourceKey(stack.getItem())
        .map(key -> key.identifier()).orElse(null);
  }

  public static Optional<Key> strict(ItemStack stack, HolderLookup.Provider registries) {
    return fingerprint(stack, registries, false);
  }

  public static Optional<Key> inventory(ItemStack stack, HolderLookup.Provider registries) {
    return fingerprint(stack, registries, true);
  }

  private static Optional<Key> fingerprint(
      ItemStack stack, HolderLookup.Provider registries, boolean ignoreDamage) {
    return encodedPatch(stack, registries, ignoreDamage).flatMap(patch -> {
      Identifier id = itemId(stack);
      try {
        return Optional.of(new Key(id, id + "#components-v1:sha256:" + hash(patch)));
      } catch (IOException exception) {
        return Optional.empty();
      }
    });
  }

  public static Optional<CompoundTag> encodedPatch(
      ItemStack stack, HolderLookup.Provider registries, boolean ignoreDamage) {
    if (registries == null || itemId(stack) == null) return Optional.empty();
    try {
      // Patch CODEC omits transient components, including removals of those components.
      for (var component : stack.getComponents()) {
        if (component.type().isTransient()) return Optional.empty();
      }
      DataComponentPatch patch = stack.getComponentsPatch();
      if (ignoreDamage) patch = patch.forget(type -> type == DataComponents.DAMAGE);
      for (var change : patch.entrySet()) {
        if (change.getKey().isTransient()) return Optional.empty();
      }
      var ops = registries.createSerializationContext(NbtOps.INSTANCE);
      var encoded = DataComponentPatch.CODEC.encodeStart(ops, patch).result();
      if (encoded.isEmpty() || !(encoded.get() instanceof CompoundTag compound)) {
        return Optional.empty();
      }
      // Nested ItemStack codecs can silently omit data. Verify the complete patch round trip.
      return DataComponentPatch.CODEC.parse(ops, compound).result()
          .filter(patch::equals).map(decoded -> compound);
    } catch (RuntimeException exception) {
      return Optional.empty();
    }
  }

  private static String hash(Tag tag) throws IOException {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      try (var out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
        writeCanonical(out, tag);
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("Cannot hash encoded item components", exception);
    }
  }

  private static void writeCanonical(DataOutputStream out, Tag tag) throws IOException {
    out.writeByte(tag.getId());
    if (tag instanceof CompoundTag compound) {
      out.writeInt(compound.size());
      for (String key : new TreeSet<>(compound.keySet())) {
        out.writeUTF(key);
        writeCanonical(out, compound.get(key));
      }
    } else if (tag instanceof ListTag list) {
      out.writeInt(list.size());
      out.writeByte((byte) (list.isEmpty() ? 0 : list.get(0).getId()));
      for (Tag child : list) writeCanonical(out, child);
    } else {
      tag.write(out);
    }
  }
}
