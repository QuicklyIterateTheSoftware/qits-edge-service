package eu.wohlben.qits.edge;

import io.vertx.core.Handler;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.List;
import org.jboss.logging.Logger;

/**
 * What every connection meets before anything else in this process: the listener allow-list.
 *
 * <p><b>Why a route, and why the first one.</b> Quarkus offers no connection handler on the server
 * it builds, so the earliest hook an application has is a route on the {@code @Observes Router}.
 * This one is ordered {@link #ROUTE_ORDER}, so it runs before every other route. A refused
 * connection is closed here, on its first request, with nothing written back.
 *
 * <p><b>Nothing is installed when there is nothing to do</b>: an edge with no allow-list routes
 * exactly as it did.
 */
@ApplicationScoped
public class EdgeListener {

  /** Ahead of every route this application or Quarkus registers that reads a request. */
  public static final int ROUTE_ORDER = Integer.MIN_VALUE;

  private static final Logger LOG = Logger.getLogger(EdgeListener.class);

  @Inject EdgeConfig config;

  void init(@Observes Router router) {
    ListenerAllowList allowed =
        ListenerAllowList.of(config.listen().allowedLocalCidrs().orElse(List.of()));
    LOG.infof("local addresses %s", allowed);
    if (allowed.any()) {
      return;
    }
    router.route().order(ROUTE_ORDER).handler(handler(allowed));
  }

  static Handler<RoutingContext> handler(ListenerAllowList allowed) {
    return rc -> {
      HttpConnection connection = rc.request().connection();
      String local = hostAddress(connection.localAddress());
      if (!allowed.admits(local)) {
        LOG.debugf(
            "closed a connection on local address %s from %s: outside"
                + " qits.edge.listen.allowed-local-cidrs %s",
            local, hostAddress(connection.remoteAddress()), allowed);
        connection.close();
        return;
      }
      rc.next();
    };
  }

  private static String hostAddress(SocketAddress address) {
    return address == null ? null : address.hostAddress();
  }
}
