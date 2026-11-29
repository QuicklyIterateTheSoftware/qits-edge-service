package eu.wohlben.qits.edge.wireguard;

import eu.wohlben.qits.edge.WireguardPeers;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * WireGuard's cross-platform UAPI, the text protocol wireguard-go serves on {@code
 * /var/run/wireguard/<iface>.sock}: {@code key=value} lines, an operation ({@code set=1}, {@code
 * get=1}) first and a blank line last, answered by {@code errno=<n>} and a blank line. Keys go over
 * it in hex. One connection per operation; nothing here is reflective.
 */
final class Uapi {

  /** How long one operation may take before the socket is given up on. */
  static final Duration TIMEOUT = Duration.ofSeconds(3);

  static final String GET = "get=1\n\n";

  private static final HexFormat HEX = HexFormat.of();

  private Uapi() {}

  /**
   * The whole configuration, replacing whatever the device held: key, port and exactly these peers,
   * each allowed its one tunnel address.
   */
  static String setRequest(byte[] privateKey, int listenPort, List<WireguardPeers.Peer> peers) {
    StringBuilder request = new StringBuilder("set=1\n");
    request.append("private_key=").append(HEX.formatHex(privateKey)).append('\n');
    request.append("listen_port=").append(listenPort).append('\n');
    request.append("replace_peers=true\n");
    for (WireguardPeers.Peer peer : peers) {
      request.append("public_key=").append(hex(peer.publicKey())).append('\n');
      request.append("replace_allowed_ips=true\n");
      request.append("allowed_ip=").append(allowedIp(peer)).append('\n');
    }
    return request.append('\n').toString();
  }

  /**
   * One peer added or restated live: its key and its one tunnel address, the address replacing
   * whatever it was allowed before. No {@code replace_peers}, so every other peer stays.
   */
  static String addPeerRequest(WireguardPeers.Peer peer) {
    return "set=1\n"
        + "public_key="
        + hex(peer.publicKey())
        + "\n"
        + "replace_allowed_ips=true\n"
        + "allowed_ip="
        + allowedIp(peer)
        + "\n\n";
  }

  /**
   * The BOOT set (qits-2818): {@link #setRequest} with each peer that has a saved endpoint given
   * that {@code endpoint=} and a {@code persistent_keepalive_interval}. Turning the keepalive on
   * makes wireguard-go send one at once (device/uapi.go, {@code pkaOn}), so this device starts the
   * handshake to the peer itself instead of waiting for the peer's 15 s no-reply timer to notice
   * the predecessor is gone.
   *
   * @param endpoints saved endpoints by base64 public key; a peer without one is configured as in
   *     {@link #setRequest}
   */
  static String bootRequest(
      byte[] privateKey,
      int listenPort,
      List<WireguardPeers.Peer> peers,
      Map<String, String> endpoints,
      int keepaliveSeconds) {
    StringBuilder request = new StringBuilder("set=1\n");
    request.append("private_key=").append(HEX.formatHex(privateKey)).append('\n');
    request.append("listen_port=").append(listenPort).append('\n');
    request.append("replace_peers=true\n");
    for (WireguardPeers.Peer peer : peers) {
      request.append("public_key=").append(hex(peer.publicKey())).append('\n');
      String endpoint = endpoints.get(peer.publicKey());
      if (endpoint != null) {
        request.append("endpoint=").append(endpoint).append('\n');
        request.append("persistent_keepalive_interval=").append(keepaliveSeconds).append('\n');
      }
      request.append("replace_allowed_ips=true\n");
      request.append("allowed_ip=").append(allowedIp(peer)).append('\n');
    }
    return request.append('\n').toString();
  }

  /**
   * The caught-up set over a boot set the device already holds (qits-2818): no {@code
   * replace_peers} and no key or port, which would drop every session the boot set's handshakes
   * just made. Each peer of {@code gone} is removed, each of {@code peers} restated with its
   * address and its keepalive turned off again.
   */
  static String reconcileRequest(List<WireguardPeers.Peer> peers, List<WireguardPeers.Peer> gone) {
    StringBuilder request = new StringBuilder("set=1\n");
    for (WireguardPeers.Peer peer : gone) {
      request.append("public_key=").append(hex(peer.publicKey())).append('\n');
      request.append("remove=true\n");
    }
    for (WireguardPeers.Peer peer : peers) {
      request.append("public_key=").append(hex(peer.publicKey())).append('\n');
      request.append("persistent_keepalive_interval=0\n");
      request.append("replace_allowed_ips=true\n");
      request.append("allowed_ip=").append(allowedIp(peer)).append('\n');
    }
    return request.append('\n').toString();
  }

  /**
   * Each peer's current endpoint in a {@code get=1} answer, by base64 public key; a peer that has
   * none (it never sent a packet) is absent. The answer's private key is skipped, never kept.
   */
  static Map<String, String> endpoints(String answer) {
    Map<String, String> endpoints = new LinkedHashMap<>();
    String key = null;
    for (String line : answer.split("\n")) {
      if (line.startsWith("public_key=")) {
        try {
          key = Base64.getEncoder().encodeToString(HEX.parseHex(line.substring(11).strip()));
        } catch (IllegalArgumentException unreadable) {
          key = null;
        }
      } else if (line.startsWith("endpoint=") && key != null) {
        String endpoint = line.substring(9).strip();
        if (isEndpoint(endpoint)) {
          endpoints.put(key, endpoint);
        }
      }
    }
    return endpoints;
  }

  private static final Pattern ENDPOINT =
      Pattern.compile("(\\d{1,3}(\\.\\d{1,3}){3}|\\[[0-9A-Fa-f:.]+(%[0-9A-Za-z]+)?\\]):\\d{1,5}");

  /** An {@code ip:port} or {@code [ipv6]:port} literal, nothing that could carry another line. */
  static boolean isEndpoint(String value) {
    return value != null && ENDPOINT.matcher(value).matches();
  }

  /** One peer removed live, by its key; every other peer stays. */
  static String removePeerRequest(WireguardPeers.Peer peer) {
    return "set=1\npublic_key=" + hex(peer.publicKey()) + "\nremove=true\n\n";
  }

  private static String hex(String base64Key) {
    return HEX.formatHex(Base64.getDecoder().decode(base64Key));
  }

  private static String allowedIp(WireguardPeers.Peer peer) {
    return peer.tunnelIp().getHostAddress()
        + (peer.tunnelIp() instanceof Inet4Address ? "/32" : "/128");
  }

  /** Send {@code request} and return the answer, through its terminating blank line. */
  static String exchange(Path socket, String request) throws IOException {
    try (SocketChannel channel = SocketChannel.open(UnixDomainSocketAddress.of(socket));
        Selector selector = Selector.open()) {
      ByteBuffer out = ByteBuffer.wrap(request.getBytes(StandardCharsets.US_ASCII));
      while (out.hasRemaining()) {
        channel.write(out);
      }
      channel.configureBlocking(false);
      channel.register(selector, SelectionKey.OP_READ);
      ByteArrayOutputStream answer = new ByteArrayOutputStream();
      ByteBuffer in = ByteBuffer.allocate(4096);
      long deadline = System.nanoTime() + TIMEOUT.toNanos();
      while (true) {
        long left = (deadline - System.nanoTime()) / 1_000_000;
        if (left <= 0) {
          throw new IOException(socket + " did not answer within " + TIMEOUT.toSeconds() + "s");
        }
        selector.select(left);
        selector.selectedKeys().clear();
        int read = channel.read(in);
        if (read < 0) {
          break;
        }
        if (read > 0) {
          answer.write(in.array(), 0, in.position());
          in.clear();
          if (answer.toString(StandardCharsets.US_ASCII).endsWith("\n\n")) {
            break;
          }
        }
      }
      return answer.toString(StandardCharsets.US_ASCII);
    }
  }

  /** The value of the last {@code key=} line of {@code answer}, or null. */
  static String value(String answer, String key) {
    String found = null;
    for (String line : answer.split("\n")) {
      if (line.startsWith(key + "=")) {
        found = line.substring(key.length() + 1);
      }
    }
    return found;
  }

  /** The answer's {@code errno}; an answer without one reads as -1, a failure. */
  static int errno(String answer) {
    String errno = value(answer, "errno");
    try {
      return errno == null ? -1 : Integer.parseInt(errno.strip());
    } catch (NumberFormatException unreadable) {
      return -1;
    }
  }
}
