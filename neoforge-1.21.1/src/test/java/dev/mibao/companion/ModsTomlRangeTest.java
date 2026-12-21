package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ModsTomlRangeTest {

  @Test
  void neoforgeDependencyAllowsOlder211Releases() throws Exception {
    String toml;
    try (InputStream in = ModsTomlRangeTest.class.getResourceAsStream("/META-INF/neoforge.mods.toml")) {
      assertNotNull(in, "Missing /META-INF/neoforge.mods.toml on test classpath");
      toml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }

    assertFalse(
        toml.contains("[21.1.266"),
        "neoforge.mods.toml must not pin bleeding-edge NeoForge 21.1.266:\n" + toml);
    assertTrue(
        toml.contains("modId=\"neoforge\"\ntype=\"required\"\nversionRange=\"[21.1.0,21.2)\"")
            || toml.replace("\r\n", "\n")
                .contains("modId=\"neoforge\"\ntype=\"required\"\nversionRange=\"[21.1.0,21.2)\""),
        "Expected neoforge versionRange=[21.1.0,21.2):\n" + toml);
    assertTrue(
        toml.replace("\r\n", "\n")
            .contains("modId=\"minecraft\"\ntype=\"required\"\nversionRange=\"[1.21.1,1.21.2)\""),
        "Expected minecraft versionRange=[1.21.1,1.21.2):\n" + toml);
  }
}
