package dev.mibao.companion.neo.receiptmixins;

import java.util.List;
import java.util.Set;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * Gates optional mod-compat mixins on bytecode resource presence without triggering premature
 * classloading.
 */
public final class CompatMixinPlugin implements IMixinConfigPlugin {
  private static final String SOPHISTICATED_STACKS_CLASS =
      "net/p3pp3rf1y/sophisticatedcore/network/SyncContainerStacksPayload.class";
  private static final String SOPHISTICATED_SLOT_CLASS =
      "net/p3pp3rf1y/sophisticatedcore/network/SyncSlotStackPayload.class";
  private static final String SOPHISTICATED_STACKS_TARGET =
      "net.p3pp3rf1y.sophisticatedcore.network.SyncContainerStacksPayload";
  private static final String SOPHISTICATED_SLOT_TARGET =
      "net.p3pp3rf1y.sophisticatedcore.network.SyncSlotStackPayload";
  private static final String FASTBENCH_PROVIDER_CLASS =
      "dev/shadowsoffire/fastbench/net/RecipePayload$Provider.class";
  private static final String FASTBENCH_PROVIDER_TARGET =
      "dev.shadowsoffire.fastbench.net.RecipePayload$Provider";
  private static volatile boolean sophisticatedStacksApplied;
  private static volatile boolean sophisticatedSlotApplied;
  private static volatile boolean fastBenchApplied;

  public static boolean fastBenchApplied() {
    return fastBenchApplied;
  }

  public static boolean sophisticatedApplied() {
    return sophisticatedStacksApplied && sophisticatedSlotApplied;
  }

  public static boolean sophisticatedStacksApplied() {
    return sophisticatedStacksApplied;
  }

  public static boolean sophisticatedSlotApplied() {
    return sophisticatedSlotApplied;
  }

  public static void resetSophisticatedAppliedForTest() {
    sophisticatedStacksApplied = false;
    sophisticatedSlotApplied = false;
  }

  public static void recordSophisticatedApply(String targetClassName) {
    if (targetClassName == null) return;
    String normalized = targetClassName.replace('/', '.');
    if (SOPHISTICATED_STACKS_TARGET.equals(normalized)) {
      sophisticatedStacksApplied = true;
    } else if (SOPHISTICATED_SLOT_TARGET.equals(normalized)) {
      sophisticatedSlotApplied = true;
    }
  }

  @Override
  public void onLoad(String mixinPackage) {}

  @Override
  public String getRefMapperConfig() {
    return null;
  }

  @Override
  public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
    ClassLoader loader = CompatMixinPlugin.class.getClassLoader();
    if (loader == null) return false;
    if (mixinClassName.endsWith(".SophisticatedContainerMixin")) {
      return loader.getResource(SOPHISTICATED_STACKS_CLASS) != null
          && loader.getResource(SOPHISTICATED_SLOT_CLASS) != null;
    }
    if (mixinClassName.endsWith(".FastBenchRecipeMixin")) {
      return loader.getResource(FASTBENCH_PROVIDER_CLASS) != null;
    }
    return loader.getResource(targetClassName.replace('.', '/') + ".class") != null;
  }

  @Override
  public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}

  @Override
  public List<String> getMixins() {
    return null;
  }

  @Override
  public void preApply(
      String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}

  @Override
  public void postApply(
      String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    if (mixinClassName != null && mixinClassName.endsWith(".SophisticatedContainerMixin")) {
      recordSophisticatedApply(targetClassName);
    } else if (mixinClassName != null
        && mixinClassName.endsWith(".FastBenchRecipeMixin")
        && targetClassName != null
        && FASTBENCH_PROVIDER_TARGET.equals(targetClassName.replace('/', '.'))) {
      fastBenchApplied = true;
    }
  }
}
