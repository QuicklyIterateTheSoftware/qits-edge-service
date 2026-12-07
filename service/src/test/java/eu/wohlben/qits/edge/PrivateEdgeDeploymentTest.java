package eu.wohlben.qits.edge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * qits-edge-private as the deployer reads it since edge release 2 (qits-3259 T4.2): behind
 * qits-gateway, it declares no part of the tunnel and updates start-first.
 */
class PrivateEdgeDeploymentTest {

  private static final Path FILE = Path.of("../.config/qits/deployments.private.yml");

  private static final Path ENTRYPOINT = Path.of("../docker/entrypoint.sh");

  /** The file's top-level {@code key: value} lines; comments and blank lines skipped. */
  static Map<String, String> keys(Path file) throws Exception {
    Map<String, String> keys = new LinkedHashMap<>();
    for (String line : Files.readAllLines(file)) {
      if (line.isBlank() || line.startsWith("#") || Character.isWhitespace(line.charAt(0))) {
        continue;
      }
      int colon = line.indexOf(':');
      keys.put(line.substring(0, colon).strip(), line.substring(colon + 1).strip());
    }
    return keys;
  }

  @Test
  void itDeclaresNoPartOfTheTunnel() throws Exception {
    Map<String, String> keys = keys(FILE);
    for (String key : List.of("publishes", "publish_mode", "cap_add", "sysctls")) {
      assertFalse(keys.containsKey(key), key + ": qits-gateway holds the tunnel");
    }
    assertFalse(
        keys.containsKey("update_order"), "the default, start-first: no host port, one binder");
  }

  @Test
  void theDrainFitsTheGracePeriodAsOnTheOverlayEdge() throws Exception {
    // application.properties' 9m30s drain and the 10s linger stand for the private edge now.
    assertEquals("10m", keys(FILE).get("stop_grace_period"));
    assertEquals(
        keys(Path.of("../.config/qits/deployments.overlay.yml")).get("stop_grace_period"),
        keys(FILE).get("stop_grace_period"));
  }

  @Test
  void theKeyVolumeStaysForTheWayBack() throws Exception {
    assertTrue(
        keys(FILE).get("volumes").contains("private:wireguard:/work/.wireguard"),
        "the release before this one brings wg0 up again with the same key");
  }

  @Test
  void theEntrypointBringsUpNoWireguardDevice() throws Exception {
    for (String line : Files.readAllLines(ENTRYPOINT)) {
      if (!line.stripLeading().startsWith("#")) {
        assertFalse(line.contains("--wireguard"), line);
      }
    }
  }
}
