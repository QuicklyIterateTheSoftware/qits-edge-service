package eu.wohlben.qits.edge;

import io.vertx.core.Handler;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.net.HostAndPort;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.jboss.logging.Logger;

/**
 * What happens to a connection after it carried a {@code 421 Misdirected Request}, and the one log
 * line every 421 gets (qits-2794, qits-2795).
 *
 * <p><b>Why HTTP/2 needs this.</b> A 421 says "this server is not the one for that authority,
 * another connection may succeed" (RFC 9110 §15.5.20). On HTTP/1.x {@link EdgeRouter}'s own 421
 * closes the connection behind it. On HTTP/2 it used to send the status alone, so a client with a
 * pooled connection — the JDK {@code HttpClient} in qits-maintenance and qits-projects, which polls
 * every few seconds and never goes idle — sent every later request down the same socket to the same
 * wrong edge, never resolved the name again, and got 421 for two hours after githost went private
 * (qits-2743). Here a 421 on HTTP/2 shuts the connection down <b>gracefully</b>: {@link
 * HttpConnection#shutdown(long, TimeUnit)} has Netty send {@code GOAWAY(NO_ERROR)} naming the last
 * stream the client opened, refuse new streams, let every open one finish, and close the socket
 * when the last one ends — or at {@link #DRAIN_MINUTES}. A browser that coalesced several {@code
 * *.qits} names onto one connection under the wildcard certificate keeps its other streams; its
 * next request on any of them opens a new connection.
 *
 * <p><b>Every 421, whoever wrote it, on every edge.</b> The edge's own (a private deployment's name
 * on the public edge) and one relayed from an upstream alike, on the public, private and overlay
 * edges alike: the rule does not depend on the case. HTTP/1.x is left exactly as it was.
 *
 * <p><b>One INFO line per 421</b>, naming whatever identity the request already carries: the peer
 * and the {@code X-Forwarded-For} header, labelled by {@link ClientAddress} (on the public edge the
 * peer is the swarm ingress, and the header is only the client's claim, qits-2797), the {@code
 * User-Agent}, the trace id, the HTTP version, what happens to the connection, and on the edge's
 * own 421 the principal {@link EdgeRouter} resolved. A later 421 on a connection already shutting
 * down is only a DEBUG line.
 */
@ApplicationScoped
public class MisdirectedConnections {

  private static final Logger LOG = Logger.getLogger(MisdirectedConnections.class);

  /** The status this is about. */
  static final int MISDIRECTED = 421;

  /** How long the other streams on a shut-down connection get, about the deployed drain. */
  static final long DRAIN_MINUTES = 10;

  /**
   * Routing-context key under which {@link EdgeRouter} leaves the principal of its own 421, which
   * also marks the 421 as the edge's own rather than relayed.
   */
  static final String PRINCIPAL = "qits.edge.misdirected.principal";

  private static final int MAX_VALUE = 200;

  void init(@Observes Router router) {
    router.route().order(EdgeListener.ROUTE_ORDER).handler(handler(LOG::info));
  }

  /**
   * The route's handler, with its log passed in so a plain Vert.x server can be given the same one
   * in a test.
   */
  static Handler<RoutingContext> handler(Consumer<String> info) {
    // Connections already shutting down. Weak, so a closed connection is not held by this set.
    Set<HttpConnection> shuttingDown = Collections.newSetFromMap(new WeakHashMap<>());
    return rc -> {
      rc.addEndHandler(ended -> answered(rc, shuttingDown, info));
      rc.next();
    };
  }

  private static void answered(
      RoutingContext rc, Set<HttpConnection> shuttingDown, Consumer<String> info) {
    try {
      if (rc.response().getStatusCode() != MISDIRECTED) {
        return;
      }
      HttpServerRequest request = rc.request();
      HttpConnection connection = request.connection();
      String fate;
      if (request.version() == HttpVersion.HTTP_2) {
        boolean first;
        synchronized (shuttingDown) {
          first = connection != null && shuttingDown.add(connection);
        }
        if (!first) {
          LOG.debugf(
              "answered 421 on an HTTP/2 connection already shutting down: %s %s on %s",
              request.method(), clean(request.path()), clean(authority(request)));
          return;
        }
        connection.shutdown(DRAIN_MINUTES, TimeUnit.MINUTES);
        fate = "GOAWAY sent, closing after its open streams";
      } else {
        fate =
            HttpHeaders.CLOSE.toString().equalsIgnoreCase(rc.response().headers().get("connection"))
                ? "closed"
                : "kept";
      }
      info.accept(line(rc, fate));
    } catch (RuntimeException failure) {
      // Bookkeeping after the answer is out: it must never fail an exchange.
      LOG.warnf(failure, "could not handle a 421's connection");
    }
  }

  /** The 421's log line. Every value from the request is laundered by {@link #clean}. */
  static String line(RoutingContext rc, String fate) {
    HttpServerRequest request = rc.request();
    Object principal = rc.get(PRINCIPAL);
    SocketAddress peer = request.remoteAddress();
    String forwarded = request.getHeader(EdgeHeaders.FOR);
    String traceId = UpstreamLease.traceId(request);
    return String.format(
        "answered 421 (%s): %s %s on %s via %s, connection %s; peer %s%s; user-agent %s; trace %s;"
            + " principal %s",
        principal == null ? "relayed from the upstream" : "misdirected to this edge",
        request.method(),
        clean(request.path()),
        clean(authority(request)),
        version(request.version()),
        fate,
        peer == null || peer.host() == null ? "-" : ClientAddress.peer(clean(peer.host())),
        forwarded == null ? "" : ", x-forwarded-for " + ClientAddress.forwarded(clean(forwarded)),
        quoted(request.getHeader(HttpHeaders.USER_AGENT)),
        traceId == null ? "-" : traceId,
        principal == null ? "-" : clean(principal.toString()));
  }

  static String version(HttpVersion version) {
    if (version == null) {
      return "-";
    }
    return switch (version) {
      case HTTP_1_0 -> "HTTP/1.0";
      case HTTP_1_1 -> "HTTP/1.1";
      case HTTP_2 -> "HTTP/2";
    };
  }

  /**
   * The principal of a request whose credential the gate accepted: {@code sub} and {@code azp} of
   * the JWT {@link EdgeAuth#checkCredential} left in its {@code Authorization} header.
   */
  static String principal(String authorization) {
    if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
      return "verified";
    }
    try {
      Map<String, Object> claims =
          SignedJwt.parse(authorization.substring(7).trim()).claims().getMap();
      return "sub=" + claim(claims, "sub") + " azp=" + claim(claims, "azp");
    } catch (RuntimeException unreadable) {
      return "verified";
    }
  }

  private static String claim(Map<String, Object> claims, String name) {
    Object value = claims.get(name);
    return value == null ? "-" : clean(value.toString());
  }

  /** Printable ASCII only, quotes and backslashes replaced, at most {@link #MAX_VALUE} long. */
  static String clean(String value) {
    if (value == null) {
      return "-";
    }
    StringBuilder out = new StringBuilder(Math.min(value.length(), MAX_VALUE));
    for (int i = 0; i < value.length() && out.length() < MAX_VALUE; i++) {
      char c = value.charAt(i);
      out.append(c < 0x20 || c > 0x7e || c == '"' || c == '\\' ? '?' : c);
    }
    return value.length() > MAX_VALUE ? out + "…" : out.toString();
  }

  private static String quoted(String value) {
    return value == null ? "-" : "\"" + clean(value) + "\"";
  }

  private static String authority(HttpServerRequest request) {
    HostAndPort authority = request.authority();
    return authority != null ? authority.host() : request.getHeader("Host");
  }
}
