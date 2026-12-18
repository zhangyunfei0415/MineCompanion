package dev.mibao.companion;

import java.io.IOException;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.BooleanSupplier;

/** Sanitized structure NBT encoder with an atomic, no-replace publication step. */
final class BlueprintCaptureFiles {
  @FunctionalInterface
  interface Publisher {
    void publish(Path destination, Path temp) throws IOException;
  }

  private BlueprintCaptureFiles() {}

  static byte[] encode(BlueprintFormat.BlueprintSpec spec, int dataVersion) throws IOException {
    var palette = new ArrayList<Map<String, Object>>();
    var indices = new HashMap<Map<String, Object>, Integer>();
    var blocks = new ArrayList<Map<String, Object>>();
    for (var v : spec.voxels) {
      var state = new LinkedHashMap<String, Object>();
      state.put("Name", v.blockId());
      if (!v.properties().isEmpty()) state.put("Properties", new TreeMap<>(v.properties()));
      int index = indices.computeIfAbsent(state, key -> {
        palette.add(key);
        return palette.size() - 1;
      });
      var block = new LinkedHashMap<String, Object>();
      block.put("pos", List.of(v.x(), v.y(), v.z()));
      block.put("state", index);
      blocks.add(block);
    }
    if (palette.isEmpty()) palette.add(Map.of("Name", "minecraft:air"));
    var root = new LinkedHashMap<String, Object>();
    root.put("DataVersion", dataVersion);
    root.put("size", List.of(spec.sizeX, spec.sizeY, spec.sizeZ));
    root.put("palette", palette);
    root.put("blocks", blocks);
    root.put("entities", List.of());
    return BlueprintFormat.writeGzipNbt("", root);
  }

  static String write(
      Path gameDirectory, Path root, List<Path> library, String name,
      BlueprintFormat.BlueprintSpec spec, int dataVersion, BooleanSupplier authorize,
      Publisher publisher) throws IOException {
    String safeName = BlueprintCaptureArgs.fileName(name);
    byte[] encoded = encode(spec, dataVersion);
    if (!authorize.getAsBoolean()) throw new IOException("采集保存授权已失效");
    Path relative = gameDirectory.toAbsolutePath().normalize().relativize(root.toAbsolutePath().normalize());
    Path destinationDir = gameDirectory.toRealPath();
    if (relative.getNameCount() == 0 || relative.startsWith(".."))
      throw new IOException("蓝图库路径超出当前实例");
    for (Path component : relative) {
      destinationDir = destinationDir.resolve(component);
      try {
        Files.createDirectory(destinationDir);
      } catch (FileAlreadyExistsException existing) {
        // Check its real location before continuing.
      }
      if (Files.isSymbolicLink(destinationDir) || !Files.isDirectory(destinationDir, LinkOption.NOFOLLOW_LINKS)
          || !destinationDir.toRealPath().equals(destinationDir))
        throw new IOException("蓝图库目录包含跳转链接");
    }
    Path destination = destinationDir.resolve(safeName);
    Path temp = Files.createTempFile(destinationDir, ".capture-", ".tmp");
    try {
      Files.write(temp, encoded);
      byte[] checked = Files.readAllBytes(temp);
      verify(spec, BlueprintFormat.parse(safeName, checked));
      String hash = sha256(checked);
      // Discovery also matches bare basenames from other directories. Prevent shadowing.
      String otherExtension = safeName.substring(0, safeName.length() - 4) + ".litematic";
      for (Path dir : library) {
        if (!Files.isDirectory(dir)) continue;
        try (var entries = Files.walk(dir, 3)) {
          if (entries.anyMatch(p -> p.getFileName().toString().equalsIgnoreCase(safeName)
              || p.getFileName().toString().equalsIgnoreCase(otherExtension)))
            throw new FileAlreadyExistsException(safeName);
        }
      }
      if (!destinationDir.toRealPath().equals(destinationDir))
        throw new IOException("蓝图库目录已改变");
      publisher.publish(destination, temp);
      verify(spec, BlueprintFormat.load(destination));
      return hash;
    } finally {
      Files.deleteIfExists(temp);
    }
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().withUpperCase().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static void verify(BlueprintFormat.BlueprintSpec original, BlueprintFormat.BlueprintSpec actual)
      throws IOException {
    if (actual.sizeX != original.sizeX || actual.sizeY != original.sizeY || actual.sizeZ != original.sizeZ
        || !actual.voxels.equals(original.voxels) || !actual.blockCounts.equals(original.blockCounts))
      throw new IOException("蓝图回读与预览内容不一致");
  }
}
