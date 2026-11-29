package eu.wohlben.qits.edge.wireguard;

import eu.wohlben.qits.edge.WireguardPeers;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jboss.logging.Logger;

/**
 * Where each peer was last seen, kept on the private volume beside the key (qits-2818), so that a
 * redeployed private edge can start the handshakes itself.
 *
 * <p>wg0 is per process, so the stop-first successor holds no session. Left to themselves, peers
 * notice only through WireGuard's no-reply timer (10 s keepalive plus 5 s rekey), which is up to 15
 * s more of a dark tunnel after the successor is up. That was 19 s on qits-edge-service-rr-213. The
 * successor gives each peer its saved endpoint in the boot set and dials it there.
 *
 * <p>One line per peer, {@code <base64 public key> <ip:port>}, written whole to a sibling and moved
 * over the file, mode 0600. An unreadable file or line is no endpoint: the peer then dials in on
 * its own, as before.
 */
final class SavedEndpoints {

  private static final Logger LOG = Logger.getLogger(SavedEndpoints.class);

  private SavedEndpoints() {}

  /** The saved endpoints by base64 public key; empty when there is no file or it cannot be read. */
  static Map<String, String> load(Path file) {
    Map<String, String> endpoints = new LinkedHashMap<>();
    if (file == null) {
      return endpoints;
    }
    String text;
    try {
      text = Files.readString(file, StandardCharsets.US_ASCII);
    } catch (NoSuchFileException absent) {
      return endpoints;
    } catch (IOException | RuntimeException unreadable) {
      LOG.warnf("saved wireguard endpoints at %s could not be read: %s", file, unreadable);
      return endpoints;
    }
    for (String line : text.split("\n")) {
      String[] parts = line.strip().split(" ");
      if (parts.length == 2 && WireguardPeers.isKey(parts[0]) && Uapi.isEndpoint(parts[1])) {
        endpoints.put(parts[0], parts[1]);
      }
    }
    return endpoints;
  }

  /** Replace the file with {@code endpoints}; a failure is a WARN and the old file stays. */
  static void save(Path file, Map<String, String> endpoints) {
    if (file == null) {
      return;
    }
    StringBuilder text = new StringBuilder();
    endpoints.forEach(
        (key, endpoint) -> text.append(key).append(' ').append(endpoint).append('\n'));
    Path temp = file.resolveSibling(file.getFileName() + ".tmp");
    try {
      Files.writeString(temp, text, StandardCharsets.US_ASCII);
      try {
        Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------"));
      } catch (UnsupportedOperationException notPosix) {
        // Not a POSIX file system: the volume's own permissions stand.
      }
      try {
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException notAtomic) {
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
      }
    } catch (IOException | RuntimeException failed) {
      LOG.warnf("wireguard endpoints could not be saved to %s: %s", file, failed);
    }
  }
}
