package eu.wohlben.qits.edge.wireguard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import eu.wohlben.qits.edge.WireguardPeers;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link PeerEndpoints} and {@link Uapi#endpoints}: one line per endpoint change (qits-2797). */
class PeerEndpointsTest {

  private static final String KEY_A = "95pJhHSoEe/esnOiCdHvLmFIMzADJiaoQSZ6WcMJvwM=";

  private static final String KEY_B = Base64.getEncoder().encodeToString(new byte[32]);

  private static final String PRIVATE_HEX = "11".repeat(32);

  private static String hex(String base64) {
    return HexFormat.of().formatHex(Base64.getDecoder().decode(base64));
  }

  /** A {@code get=1} answer as wireguard-go writes it, the private key first. */
  private static String answer(String endpointA, String endpointB) {
    StringBuilder out = new StringBuilder();
    out.append("private_key=").append(PRIVATE_HEX).append('\n');
    out.append("listen_port=47812\n");
    out.append("public_key=").append(hex(KEY_A)).append('\n');
    if (endpointA != null) {
      out.append("endpoint=").append(endpointA).append('\n');
    }
    out.append("last_handshake_time_sec=1796053000\n");
    out.append("allowed_ip=100.96.0.10/32\n");
    out.append("public_key=").append(hex(KEY_B)).append('\n');
    if (endpointB != null) {
      out.append("endpoint=").append(endpointB).append('\n');
    }
    out.append("allowed_ip=100.96.0.11/32\n");
    return out.append("errno=0\n\n").toString();
  }

  private static List<WireguardPeers.Peer> peers() throws Exception {
    return List.of(
        new WireguardPeers.Peer("ws-proof", KEY_A, InetAddress.getByName("100.96.0.10")),
        new WireguardPeers.Peer("workstation", KEY_B, InetAddress.getByName("100.96.0.11")));
  }

  @Test
  void theAnswerYieldsEachPeersEndpointByItsBase64KeyAndNeverThePrivateKey() {
    Map<String, String> endpoints = Uapi.endpoints(answer("203.0.113.7:51820", null));
    assertEquals(Map.of(KEY_A, "203.0.113.7:51820"), endpoints, "no endpoint, no entry");
    assertFalse(endpoints.toString().contains(PRIVATE_HEX));
    assertEquals(
        Map.of(KEY_B, "[2001:db8::1]:40000"), Uapi.endpoints(answer(null, "[2001:db8::1]:40000")));
  }

  @Test
  void eachChangeIsOneLineAndAnUnchangedEndpointNone(@TempDir Path dir) throws Exception {
    Path socket = dir.resolve("wg0.sock");
    AtomicReference<String> reply = new AtomicReference<>(answer("203.0.113.7:51820", null));
    List<WireguardPeers.Peer> peers = peers();
    try (WireguardDeviceTest.FakeUapi uapi =
        new WireguardDeviceTest.FakeUapi(socket, request -> reply.get())) {
      PeerEndpoints endpoints = new PeerEndpoints(socket, () -> peers);

      assertEquals(
          List.of("wireguard peer endpoint: ws-proof 100.96.0.10 at 203.0.113.7:51820 (was none)"),
          endpoints.poll(),
          "the first answer names every peer that has an endpoint");
      assertEquals(List.of(), endpoints.poll(), "the same endpoint again: nothing");
      assertEquals(Uapi.GET, uapi.requests.get(0), "a get, never a set");

      reply.set(answer("198.51.100.4:51820", "192.0.2.9:3333"));
      assertEquals(
          List.of(
              "wireguard peer endpoint: ws-proof 100.96.0.10 at 198.51.100.4:51820"
                  + " (was 203.0.113.7:51820)",
              "wireguard peer endpoint: workstation 100.96.0.11 at 192.0.2.9:3333 (was none)"),
          endpoints.poll(),
          "a roam and a first handshake, one line each");
      assertEquals(List.of(), endpoints.poll());

      reply.set(answer(null, "192.0.2.9:3333"));
      assertEquals(List.of(), endpoints.poll(), "a peer gone from the device: no line");
      reply.set(answer("198.51.100.4:51820", "192.0.2.9:3333"));
      assertEquals(1, endpoints.poll().size(), "and named again when it comes back");
    }
  }

  @Test
  void theEndpointsAreSavedWhenTheyChangeAndKeptForAQuietPeer(@TempDir Path dir) throws Exception {
    Path socket = dir.resolve("wg0.sock");
    Path file = dir.resolve("endpoints.json");
    AtomicReference<String> reply = new AtomicReference<>(answer("203.0.113.7:51820", null));
    AtomicReference<List<WireguardPeers.Peer>> served = new AtomicReference<>(List.of());
    try (WireguardDeviceTest.FakeUapi uapi =
        new WireguardDeviceTest.FakeUapi(socket, request -> reply.get())) {
      PeerEndpoints endpoints = new PeerEndpoints(socket, served::get, file);
      endpoints.clock =
          java.time.Clock.fixed(java.time.Instant.parse("2026-12-06T10:00:00Z"), ZoneOffset.UTC);
      endpoints.poll();
      JsonObject first = new JsonObject(Files.readString(file));
      assertEquals(
          new JsonObject()
              .put(
                  "peers",
                  new JsonArray()
                      .add(
                          new JsonObject()
                              .put("publicKey", KEY_A)
                              .put("endpoint", "203.0.113.7:51820")))
              .put("savedAt", "2026-12-06T10:00:00Z"),
          first);

      endpoints.clock =
          java.time.Clock.fixed(java.time.Instant.parse("2026-12-06T10:00:10Z"), ZoneOffset.UTC);
      endpoints.poll();
      assertEquals(first, new JsonObject(Files.readString(file)), "unchanged: not written again");

      reply.set(answer(null, "[2001:db8::1]:40000"));
      endpoints.poll();
      JsonObject both = new JsonObject(Files.readString(file));
      assertEquals(
          List.of(KEY_B, KEY_A).stream().sorted().toList(),
          both.getJsonArray("peers").stream()
              .map(entry -> ((JsonObject) entry).getString("publicKey"))
              .toList(),
          "a quiet peer keeps its endpoint; sorted by key");
      assertEquals("2026-12-06T10:00:10Z", both.getString("savedAt"));
      assertFalse(Files.exists(dir.resolve("endpoints.json.tmp")), "moved, not left behind");

      PeerEndpoints restarted = new PeerEndpoints(socket, served::get, file);
      reply.set(answer(null, null));
      restarted.poll();
      assertEquals(both, new JsonObject(Files.readString(file)), "the next task starts from it");

      served.set(List.of(peers().get(1)));
      restarted.poll();
      JsonObject pruned = new JsonObject(Files.readString(file));
      assertEquals(1, pruned.getJsonArray("peers").size(), "a peer no longer served is dropped");
      assertEquals(KEY_B, pruned.getJsonArray("peers").getJsonObject(0).getString("publicKey"));
      assertEquals(
          "[2001:db8::1]:40000",
          pruned.getJsonArray("peers").getJsonObject(0).getString("endpoint"));
    }
  }

  @Test
  void aFailedAskIsNoLineAndTheNextOneTriesAgain(@TempDir Path dir) throws Exception {
    Path socket = dir.resolve("wg0.sock");
    List<WireguardPeers.Peer> peers = peers();
    PeerEndpoints endpoints = new PeerEndpoints(socket, () -> peers);
    assertEquals(List.of(), endpoints.poll(), "no socket yet");
    try (WireguardDeviceTest.FakeUapi uapi =
        new WireguardDeviceTest.FakeUapi(socket, request -> "errno=1\n\n")) {
      assertEquals(List.of(), endpoints.poll(), "a refused get");
      uapi.reply = request -> answer("203.0.113.7:51820", null);
      assertTrue(endpoints.poll().get(0).endsWith("(was none)"));
    }
  }

  @Test
  void shutdownCancelsThePollerAndNothingDialsTheDeviceAfterIt(@TempDir Path dir) throws Exception {
    Path socket = dir.resolve("wg0.sock");
    List<WireguardPeers.Peer> peers = peers();
    try (WireguardDeviceTest.FakeUapi uapi =
        new WireguardDeviceTest.FakeUapi(socket, request -> answer("203.0.113.7:51820", null))) {
      PeerEndpoints endpoints = new PeerEndpoints(socket, () -> peers);
      endpoints.schedule(Duration.ofMillis(20));
      assertTrue(endpoints.polling());
      long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
      while (uapi.requests.size() < 2) {
        if (System.nanoTime() > deadline) {
          fail("the poller never asked the device");
        }
        Thread.sleep(10);
      }

      long before = System.nanoTime();
      endpoints.stopping(null);
      assertTrue(
          System.nanoTime() - before < Duration.ofMillis(500).toNanos(),
          "the first shutdown pass never waits on the poller");
      assertFalse(endpoints.polling(), "cancelled at the first shutdown pass");

      Thread.sleep(100);
      int asked = uapi.requests.size();
      Thread.sleep(200);
      assertEquals(asked, uapi.requests.size(), "no ask after the cancel");
      assertEquals(List.of(), endpoints.poll(), "an ask after the cancel does not dial");
      assertEquals(asked, uapi.requests.size());

      endpoints.stopped(null);
      endpoints.schedule(Duration.ofMillis(20));
      assertFalse(endpoints.polling(), "a stopped poller is never started again");
    }
  }
}
