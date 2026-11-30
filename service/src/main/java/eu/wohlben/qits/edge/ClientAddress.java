package eu.wohlben.qits.edge;

import io.vertx.core.net.SocketAddress;
import java.net.InetAddress;

/**
 * How a diagnostic line names where a request came from (qits-2797), so that it never claims more
 * than the edge knows.
 *
 * <p><b>The public edge does not know the client's address.</b> It publishes in swarm's ingress
 * mode ({@code .config/qits/deployments.yml}), and the routing mesh SNATs every connection onto the
 * ingress network's gateway, so the socket's peer is that gateway ({@code 10.0.0.2}) for every
 * client on the internet. A peer inside {@link #SWARM_INGRESS} is therefore printed with {@value
 * #INGRESS_LABEL}. Making the real address visible needs a layer-4 front that writes PROXY
 * protocol, which is left to the long-lived L4 holder of epic qits-2826 and is revisited when
 * qits-2749 (onboarding) needs per-address audit or limits. The decision is recorded on qits-2797.
 *
 * <p><b>{@code X-Forwarded-For} is what the client chose to send.</b> The edge sets it only when it
 * is absent ({@link EdgeHeaders}), so a direct client writes its own. Wherever a line prints it, it
 * is marked {@value #CLIENT_SUPPLIED}.
 *
 * <p>The private edge's tunnel peers are real and named ({@link PeerLog}), and qits-edge-private
 * logs each peer's internet endpoint when it changes ({@code PeerEndpoints}).
 */
final class ClientAddress {

  /**
   * Docker's default ingress network, the one the swarm routing mesh SNATs onto. A private or
   * overlay edge never sees a peer here (its peers are on {@code qits-private} and the tunnel), and
   * a direct client on loopback is not in it either.
   */
  static final Cidr SWARM_INGRESS = Cidr.parse("10.0.0.0/24");

  static final String INGRESS_LABEL = "(swarm ingress, not the client)";

  static final String CLIENT_SUPPLIED = "(client-supplied)";

  private ClientAddress() {}

  /** The socket's peer host, labelled when it is the ingress mesh; null when there is none. */
  static String peer(SocketAddress peer) {
    if (peer == null || peer.host() == null) {
      return null;
    }
    return peer(peer.host());
  }

  /** {@code host}, labelled when it is the ingress mesh. */
  static String peer(String host) {
    return ingress(host) ? host + " " + INGRESS_LABEL : host;
  }

  /** Whether {@code host} is an address of the swarm ingress network. */
  static boolean ingress(String host) {
    InetAddress address = host == null ? null : Cidr.literal(host);
    return address != null && SWARM_INGRESS.contains(address);
  }

  /** A forwarded value, marked as the client's own claim. */
  static String forwarded(String value) {
    return value + " " + CLIENT_SUPPLIED;
  }
}
