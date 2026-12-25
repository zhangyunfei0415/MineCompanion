package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ModsTomlRangeTest {

  @Test
  void neoforgeDependencyMatches262ReleaseLine() throws Exception {
    String toml;
    try (InputStream in = ModsTomlRangeTest.class.getResourceAsStream("/META-INF/neoforge.mods.toml")) {
      assertNotNull(in, "Missing /META-INF/neoforge.mods.toml on test classpath");
      toml = new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    assertFalse(
        toml.contains("[26.2.0.95"),
        "neoforge.mods.toml must not pin bleeding-edge NeoForge 26.2.0.95:\n" + toml);
    assertTrue(
        toml.contains("modId=\"neoforge\"\ntype=\"required\"\nversionRange=\"[26.2,)\""),
        "Expected neoforge versionRange=[26.2,):\n" + toml);
    assertTrue(
        toml.contains("modId=\"minecraft\"\ntype=\"required\"\nversionRange=\"[26.2,26.3)\""),
        "Expected minecraft versionRange=[26.2,26.3):\n" + toml);
  }
}
