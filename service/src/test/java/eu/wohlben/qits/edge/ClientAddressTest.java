package eu.wohlben.qits.edge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.net.SocketAddress;
import org.junit.jupiter.api.Test;

/** {@link ClientAddress}: what a diagnostic line may claim about where a request came from. */
class ClientAddressTest {

  @Test
  void theSwarmIngressIsNamedAsSuchNeverAsTheClient() {
    assertEquals(
        "10.0.0.2 (swarm ingress, not the client)",
        ClientAddress.peer(SocketAddress.inetSocketAddress(41234, "10.0.0.2")),
        "the public edge's peer for every internet client (qits-2797)");
    assertEquals(
        "::ffff:10.0.0.2 (swarm ingress, not the client)",
        ClientAddress.peer("::ffff:10.0.0.2"),
        "the same address as a dual-stack socket spells it");
  }

  @Test
  void anyOtherPeerIsPrintedAsItIs() {
    assertEquals("100.96.0.10", ClientAddress.peer("100.96.0.10"), "a tunnel peer is real");
    assertEquals("10.231.0.26", ClientAddress.peer("10.231.0.26"), "qits-private is not ingress");
    assertEquals("127.0.0.1", ClientAddress.peer("127.0.0.1"));
    assertEquals("10.0.1.2", ClientAddress.peer("10.0.1.2"), "outside 10.0.0.0/24");
    assertFalse(ClientAddress.ingress("not-an-address"));
    assertFalse(ClientAddress.ingress(null));
    assertNull(ClientAddress.peer((SocketAddress) null));
  }

  @Test
  void aForwardedValueIsMarkedAsTheClientsClaim() {
    assertEquals("203.0.113.7 (client-supplied)", ClientAddress.forwarded("203.0.113.7"));
    assertTrue(ClientAddress.forwarded("x").endsWith(ClientAddress.CLIENT_SUPPLIED));
  }
}
