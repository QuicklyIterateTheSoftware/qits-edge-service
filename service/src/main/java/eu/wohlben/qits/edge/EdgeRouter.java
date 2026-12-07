package eu.wohlben.qits.edge;

import io.opentelemetry.api.trace.Span;
import io.quarkus.runtime.ShutdownDelayInitiatedEvent;
import io.quarkus.vertx.http.runtime.RouteConstants;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.HostAndPort;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.httpproxy.HttpProxy;
import io.vertx.httpproxy.OriginRequestProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The edge itself: one catch-all Vert.x route that reads the Host name, picks an environment, and
 * streams each admitted exchange to a deployment-published endpoint or a platform application.
 *
 * <p><b>What this does not do</b> is still most of what makes it worth having. It holds no route
 * table beyond the deployment projection and the platform's app labels, rewrites no path, reads no
 * body, and serves nothing of its own but {@code /q}, {@code /main-navigation}, {@code
 * /upstream-pools} and an admitted origin's CORS preflight — see {@link EdgeCors}, which owns CORS
 * on every service host.
 *
 * <p><b>A name reaches a service two ways now.</b> {@link PlatformApps} is the first, and it is
 * code — the platform's own app labels ({@code registry.qits.<domain>} and the rest), and the auth
 * attributes that go with them. The projection is the other: a deployment publishes the public name
 * its service answers to, and {@code <app>.<env>.<domain>} then serves that service's SPA at {@code
 * /} and every wire route it owns. They are the same kind of vhost, so a request to either is gated
 * per request rather than per plane: a machine credential, then a browser session, then the reads
 * the deployment opened. Either way the hostname alone picks the application: a path on a service's
 * name is resolved among that service's own routes only, and a call to another application is a
 * cross-origin call to that application's own name, whose CORS the edge answers — see {@link
 * #upstreamOf} and {@link EdgeCors}.
 *
 * <p><b>A door serves nothing, and there are three of them.</b> The apex, a project's own name
 * {@code <project>.<domain>}, and an environment's name inside a project {@code
 * <env>.<project>.<domain>} each answer {@code GET /} with a redirect to the projects host and 404
 * every other path — see {@link #door}. They route nothing, gate nothing and proxy nothing, so a
 * service is reachable on its own name alone.
 *
 * <p><b>The grammar is read right to left and the project label is mandatory.</b> {@code
 * <app>[.<env>].<project>.<domain>} — see {@link HostEnvironments}, which holds the whole of it.
 * What is joined on here is what a deployment published, which is the one thing that class cannot
 * know, and the apex is no longer rescued here at all: the domain is stated, so the reading finds
 * it positionally like every other name.
 *
 * <p><b>Streaming is the reason for the shape.</b> {@code vertx-http-proxy} never buffers a request
 * or response body, so the platform's SSE channels, its {@code git clone}s and its OCI layer pushes
 * all pass through unchanged; a WebSocket upgrade — every interactive terminal — is spliced by
 * {@link EdgeWebSocketUpgrade}, the edge's own path, for the reasons written there. A JAX-RS layer
 * would buffer and re-encode all four.
 *
 * <p><b>Security posture.</b> The upstream host and port come from configuration or from the
 * deployment projection only. A Host name selects an <i>index into a fixed list</i> and never
 * contributes a character to an address, so there is no name a client can send that reaches a host
 * neither the deployment nor a deployed service named. An unmatched name is not an error — it is
 * the default environment.
 */
@ApplicationScoped
public class EdgeRouter {

  /**
   * After everything this application registers normally, which for the edge means after {@code
   * /q}. Nothing is layered behind it: the edge has no static content and no SPA, so this route is
   * genuinely last and a request that reaches it is proxied.
   *
   * <p>{@code /q} reaches this route on the edge's own names only by falling through Quarkus — a
   * management path nothing registered — and {@link #handle} passes it to {@code next()} explicitly
   * rather than relying on this number, so it keeps Quarkus' own answer. On every other name {@code
   * /q} never gets this far: {@link #NON_APPLICATION_ROUTE_ORDER} has already routed it.
   */
  public static final int ROUTE_ORDER = RouteConstants.ROUTE_ORDER_AFTER_DEFAULT;

  /**
   * Ahead of Quarkus' own {@code /q} routes — which sit at order 0 or above, Vert.x's running
   * sequence for a route registered without one — and behind every bookkeeping handler it orders at
   * {@code Integer.MIN_VALUE} and its neighbours, {@link EdgeListener}'s among them (qits-2222).
   *
   * <p>Quarkus answers {@code /q/*} long before {@link #ROUTE_ORDER}, so a skip inside {@link
   * #handle} alone decides nothing: whatever the Host said, its health handler had already answered
   * — measured, an app vhost's {@code /q/health/ready} still read the edge's UP with only that skip
   * narrowed ({@code EdgeRoutingTest#anApplicationsNameNeverReportsTheEdgesHealth}). This route is
   * what reads the name first, hands {@code /q/*} on to Quarkus only on the edge's own names
   * ({@link #answeredByTheEdge}), and routes it like every other path everywhere else.
   */
  static final int NON_APPLICATION_ROUTE_ORDER = RouteConstants.ROUTE_ORDER_COMPRESSION - 1;

  private static final Logger LOG = Logger.getLogger(EdgeRouter.class);

  /**
   * The span attribute the calling application is recorded under — the edge's own server span
   * carries the same {@code qits.caller} every receiving service records off {@link
   * EdgeHeaders#CALLER}.
   */
  static final String CALLER_ATTRIBUTE = "qits.caller";

  @Inject Vertx vertx;

  @Inject EdgeConfig config;

  @ConfigProperty(name = "quarkus.http.non-application-root-path", defaultValue = "/q")
  String nonApplicationRootPath;

  @Inject EdgeAuth auth;

  @Inject EdgeSessions sessions;

  @Inject EdgeRoutes routes;

  /** CORS on every service host, installed before the gate so a preflight never meets it. */
  @Inject EdgeCors cors;

  /**
   * The live project projection, which is a routing input as well as a certificate one: every
   * served name carries a project slug, and only this knows which slugs exist and which of them
   * have a tier of environments under them.
   */
  @Inject EdgeProjects projects;

  /**
   * Whether the project set above is complete. An unknown project label is the one reading a later
   * frame can still change, so while this is false such a name is a retryable 503 rather than a
   * 404.
   */
  @Inject ProjectSansBootstrap projectSans;

  /** Read off the event loop too, by the tunnel DNS responder — see {@link #reach}. */
  private volatile HostEnvironments hostEnvironments;

  /** One reusable pair of proxies per platform application vhost, per environment. */
  private final Map<String, Proxies> appProxies = new java.util.LinkedHashMap<>();

  /**
   * Direct deployment endpoints arrive after boot, so their proxies are created lazily and reused.
   */
  private final Map<Upstream, Proxies> endpointProxies =
      new java.util.concurrent.ConcurrentHashMap<>();

  /** The client ordinary requests are proxied through, and what it holds open per origin. */
  private Pool ordinary;

  /**
   * The client long-lived streams are proxied through — see {@link #isStream} — and what it holds
   * open per origin.
   */
  private Pool stream;

  /**
   * One proxy client and its {@link UpstreamPools}. There are two, and the split is the fix for a
   * real outage: every SSE GET and every WebSocket holds a pooled HTTP/1.1 connection for its whole
   * life, and when they shared one pool with everything else, dozens of agents' MCP event streams
   * to qits-projects held every slot of it and each ordinary request to qits-projects queued for
   * its thirty seconds and failed. A stream now competes only with other streams, and an exhausted
   * stream pool refuses the next stream rather than the next page load.
   *
   * @param fresh the same options with keep-alive off, counted into the same {@code pools}: where
   *     {@link UpstreamRetry}'s second attempt dials, because a connection from {@code client}
   *     could be the next stale one to the same drained task (qits-1170)
   */
  private record Pool(HttpClient client, HttpClient fresh, UpstreamPools pools) {}

  /**
   * The two proxies for one upstream, one per {@link Pool}. Built together so a request can be
   * moved between them per exchange without creating anything on the request path.
   */
  private record Proxies(HttpProxy ordinary, HttpProxy stream) {

    HttpProxy pick(boolean isStream) {
      return isStream ? stream : ordinary;
    }
  }

  /**
   * Where one Host name goes, once the projection has had its say.
   *
   * <p>Router-local on purpose: {@link HostEnvironments} answers from configuration alone and stays
   * static and framework-free, so what a deployment published is joined on here rather than there.
   *
   * @param route the configured answer. For a name only the projection knows, its {@code app} is
   *     that label — which is what gives the request an app vhost's gate and audience.
   * @param host the published service behind the name, or null for a configured-only vhost and for
   *     a door — the environment's own name, or a project's
   */
  private record Target(HostEnvironments.Route route, EdgeRoutes.ServiceHost host) {

    /** Whether this name reaches a service. False is a door, which serves nothing. */
    boolean service() {
      return route.toApp() || host != null;
    }

    String environment() {
      return route.environment();
    }

    /**
     * The application this name reaches — its deployed identity, the name {@code deployments.yml}
     * deploys it as — or null for a door and for a configured label nothing fronts. A published
     * service names itself; a platform vhost that published nothing is the application {@link
     * PlatformApps} says its label fronts.
     */
    String application() {
      if (host != null) {
        return host.application();
      }
      return route.toApp() && PlatformApps.contains(route.app())
          ? PlatformApps.application(route.app())
          : null;
    }
  }

  /**
   * How long a request may wait for a pool slot to an origin before it fails instead. Distinct from
   * the TCP connect timeout: that one bounds reaching a live upstream, this one bounds queueing
   * behind a full pool — {@code RequestOptions.setConnectTimeout} covers the whole acquisition,
   * wait included. Generous, because a queued request behind a real burst (a {@code docker push}
   * holding many slots for minutes) used to wait indefinitely and win; but bounded, because an
   * indefinitely hanging vhost with nothing logged is how a leak stayed invisible for a day. See
   * {@code EdgeWebSocketUpgrade} for the leak this backstops.
   */
  static final int ACQUIRE_TIMEOUT_MS = 30_000;

  /**
   * The proxy client's options, built here rather than inline so the values below can be asserted
   * without booting the application — see {@code EdgeProxyClientOptionsTest}.
   *
   * <p>The two timeouts point in opposite directions on purpose, and both are load-bearing.
   */
  static HttpClientOptions proxyClientOptions(int connectTimeoutMs) {
    return new HttpClientOptions()
        .setKeepAlive(true)
        // Vert.x pools per origin and defaults to FIVE connections behind an unbounded wait
        // queue. Every request for an environment shares one origin here, so the default
        // would make a single `docker push` — up to five concurrent layer uploads, each
        // holding its connection for minutes — starve that whole environment with nothing
        // logged to say why. It was 64, qits-gateway's number, until a fleet of agents each
        // holding an MCP event stream to qits-projects filled 64 by itself; streams have a pool
        // of their own now (EdgeRouter.Pool), and both pools are 256 so that neither a busy
        // estate's ordinary traffic nor its streams meet the ceiling in normal operation. A slot
        // is one socket and a few KB of buffers here and on the upstream — cheap next to an
        // outage — and the per-pool WARN still says when one gets close.
        .setMaxPoolSize(256)
        // The wait queue is bounded too, where Vert.x defaults to unbounded. An exhausted pool
        // used to queue every further request forever — the whole vhost hung, nothing logged.
        // Beyond this depth callers get an immediate failure, which the proxy answers as a 502;
        // the acquisition timeout on each origin request bounds the wait of those still queued.
        // Kept at 256 when the pool grew to the same number: the queue only matters once the pool
        // is exhausted, and a full pool with a queue as deep again is already an incident that
        // fast 502s describe better than a minute of hanging requests.
        .setMaxWaitQueueSize(256)
        // Stated rather than inherited. Zero, no client-side idle timeout, is already the
        // default and has to stay: quarkus.http.idle-timeout keeps the inbound half of a
        // long exchange alive, and a timeout here would sever exactly what that exists for
        // — a terminal socket, an SSE channel, a slow layer push.
        .setIdleTimeout(0)
        // SO_KEEPALIVE, so the kernel probes a silent upstream socket at all. The three timers
        // that make it probe within a minute rather than two hours are NOT set here: the
        // tcpKeepAlive* options exist on these options, but no Vert.x 4.5 transport applies them to
        // a client socket, so they are set per channel in the connect handler instead — see
        // UpstreamKeepAlive. Together they are what closes a stream whose upstream task swarm
        // redeployed away, which no FIN, no RST and — with the idle timeout at zero — no timeout
        // ever would.
        .setTcpKeepAlive(true)
        .setConnectTimeout(connectTimeoutMs);
  }

  /**
   * The proxy client itself, from {@link #proxyClientOptions} and a connect handler. Static so the
   * socket test builds the same client the edge does.
   *
   * <p><b>The pool options are passed explicitly, and that is load-bearing.</b> {@code
   * createHttpClient(options)} hands the builder {@code options.getPoolOptions()}; the builder
   * itself does not, and given only the client options it pools with {@code new PoolOptions()} —
   * five connections per origin behind an unbounded queue, silently undoing both bounds above.
   */
  static HttpClient proxyClient(
      Vertx vertx, HttpClientOptions options, Handler<HttpConnection> onConnect) {
    return vertx
        .httpClientBuilder()
        .with(options)
        .with(options.getPoolOptions())
        .withConnectHandler(onConnect)
        .build();
  }

  /**
   * One origin request, as both transports acquire it: the fixed address — never a character of a
   * client's — and the acquisition bound. Static for the same reason as {@link
   * #proxyClientOptions}: {@code EdgeProxyClientOptionsTest} asserts it without a boot.
   */
  static RequestOptions originRequestOptions(Upstream upstream) {
    return new RequestOptions()
        .setServer(SocketAddress.inetSocketAddress(upstream.port(), upstream.host()))
        .setConnectTimeout(ACQUIRE_TIMEOUT_MS);
  }

  private EdgeWebSocketUpgrade webSocketUpgrade;

  void init(@Observes Router router) {
    requirePlatformLabels(config.apps());
    hostEnvironments =
        HostEnvironments.of(
            config.environments(),
            config.defaultEnvironment(),
            platformLabels(config.exposure(), !RouteTables.stripped(config)),
            domain(config.domain()));
    ordinary = pool(UpstreamPools.ORDINARY);
    stream = pool(UpstreamPools.STREAM);
    // A pool under pressure is said out loud, once a minute, by the edge itself — not first by
    // the thirty-second timeout of the request that queued behind it.
    vertx.setPeriodic(
        UpstreamPools.CHECK_INTERVAL_MS,
        ignored -> {
          ordinary.pools().check();
          stream.pools().check();
        });
    // A WebSocket is a stream for its whole life, so its handshake is acquired from the stream
    // pool — see isStream.
    webSocketUpgrade = new EdgeWebSocketUpgrade(stream.client(), stream.pools());

    for (String environment : hostEnvironments.environments()) {
      // Every platform application, in every environment. The label set is one axis and the
      // environment list is the other, so the whole grid exists at boot and no address is built
      // per request — the same SSRF guard as the gateways: a Host name selects an index, never a
      // character of an address.
      for (String app : hostEnvironments.apps()) {
        registerApp(app + "." + environment, appUpstream(app, environment, config.apps()));
      }
    }
    router.route().order(NON_APPLICATION_ROUTE_ORDER).handler(this::nonApplication);
    router.route().order(ROUTE_ORDER).handler(this::handle);
  }

  /**
   * One proxy client of its own, from the same options as the other: a separate Vert.x pool per
   * origin, its own connect handler, its own counts.
   */
  private Pool pool(String name) {
    HttpClientOptions options = proxyClientOptions(5_000);
    UpstreamPools pools =
        new UpstreamPools(
            name, options.getMaxPoolSize(), upstream -> owner(upstream).describe(upstream));
    return new Pool(
        proxyClient(vertx, options, pools::connected),
        proxyClient(vertx, proxyClientOptions(5_000).setKeepAlive(false), pools::connected),
        pools);
  }

  private void registerApp(String key, Upstream upstream) {
    appProxies.put(key, proxies(upstream));
  }

  private Proxies proxies(Upstream upstream) {
    return new Proxies(reverseProxy(upstream, ordinary), reverseProxy(upstream, stream));
  }

  private HttpProxy reverseProxy(Upstream upstream, Pool pool) {
    return reverseProxy(
        pool.client(),
        upstream,
        origin(upstream, pool, pool.client()),
        origin(upstream, pool, pool.fresh()));
  }

  /**
   * One upstream's proxy and its interceptor chain, given where its connections come from: {@code
   * origin} for every request, {@code fresh} for {@link UpstreamRetry}'s second attempt. Static so
   * a test proxies through exactly the chain the edge does.
   */
  static HttpProxy reverseProxy(
      HttpClient client,
      Upstream upstream,
      OriginRequestProvider origin,
      OriginRequestProvider fresh) {
    return HttpProxy.reverseProxy(client)
        .origin(origin)
        // First, so its response hook sits directly on the send it watches — see DrainCount.
        .addInterceptor(new DrainCount())
        .addInterceptor(new EdgeHeaders())
        .addInterceptor(new EdgeCacheControl())
        .addInterceptor(new EdgeHopByHop())
        .addInterceptor(new EdgeRequestFraming())
        // Last, so the request it may send a second time carries everything the others wrote.
        .addInterceptor(new UpstreamRetry(upstream, fresh));
  }

  /**
   * {@code .origin(port, host)} with what the built-in provider lacks: the acquisition bound of
   * {@link #originRequestOptions}, a log line, and the pool's bookkeeping. An exhausted pool used
   * to fail with nothing anywhere naming the origin that was full — the proxy answers the caller a
   * 502 either way, but the operator reads this.
   *
   * <p>The lease is read off the inbound request HERE, before the connection is asked for, and the
   * acquisition is timed from here to the grant or the failure — see {@link UpstreamPools}. The
   * grant listener is registered before the future is handed back, so it runs before the proxy's
   * own and the lease exists before a byte is sent.
   */
  private OriginRequestProvider origin(Upstream upstream, Pool pool, HttpClient client) {
    return context -> {
      UpstreamLease lease = UpstreamLease.of(context.request().proxiedRequest());
      long since = pool.pools().acquiring();
      return client
          .request(originRequestOptions(upstream))
          .onSuccess(
              request -> {
                pool.pools().granted(upstream, since, request, lease, false);
                UpstreamCloses.watch(request, context.request().proxiedRequest(), upstream);
              })
          .onFailure(
              failure -> {
                pool.pools().failed(upstream, since);
                LOG.warnf(
                    "no upstream connection to %s from the %s pool: %s",
                    upstream, pool.pools().pool(), failure);
              });
    };
  }

  /** Both proxy clients' per-origin counts and leases, for {@code /upstream-pools}. */
  List<UpstreamPools> pools() {
    return List.of(ordinary.pools(), stream.pools());
  }

  /** How often a draining edge closes the streams that opened since it last looked. */
  static final long DRAIN_SWEEP_MS = 1_000;

  /**
   * <b>Graceful shutdown has begun: end every long-lived stream now</b>, so the drain waits only
   * for the ordinary transfers it exists for (qits-1170).
   *
   * <p>On SIGTERM Quarkus stops admitting work and waits up to {@code quarkus.shutdown.timeout} for
   * every in-flight request to end. An SSE channel or a terminal socket never ends by itself, and
   * the edge always holds dozens, so before this every drain ran to its timeout and cut whatever
   * was still moving with it — a 201 MB jar, a docker layer. Closing the {@link
   * UpstreamPools#STREAM stream} pool's connections ends each of them at once (see {@link
   * UpstreamPools#closeAll}); the clients reconnect, and swarm, which took this task out of the
   * ingress balancer at the SIGTERM, sends them to the new one. The edge serves no stream of its
   * own: every one it holds is proxied, and every proxied one — an SSE GET and a WebSocket alike,
   * see {@link #isStream} — is in that pool.
   *
   * <p><b>Why this event and not {@code ShutdownEvent}.</b> Quarkus runs its shutdown listeners in
   * two passes: every {@code preShutdown} first — the HTTP layer's stops admitting, and ArC's fires
   * {@link ShutdownDelayInitiatedEvent} — then every {@code shutdown}, which is where the HTTP
   * drain waits. {@code ShutdownEvent} comes after both, which is to say after the drain this
   * exists to shorten. ArC registers its listener only with {@code
   * quarkus.shutdown.delay-enabled=true}, a build-time key set in application.properties for that
   * reason; no {@code quarkus.shutdown.delay} is configured, so nothing actually waits.
   *
   * <p>A stream can still open after this — a client that had a keep-alive connection to this task
   * — so the sweep repeats every {@link #DRAIN_SWEEP_MS} until the process is gone.
   *
   * <p>Closing a stream ends it for its client, but on its own it does not end it for the drain: a
   * reset proxied response and a spliced socket both finish without the handler Quarkus counts by.
   * {@link DrainCount} is what takes them off the count.
   */
  void draining(@Observes ShutdownDelayInitiatedEvent event) {
    if (stream == null) {
      return;
    }
    LOG.infof(
        "shutting down: closed %d stream connection(s) so the drain waits only for ordinary"
            + " transfers",
        stream.pools().closeAll());
    vertx.setPeriodic(
        DRAIN_SWEEP_MS,
        ignored -> {
          int closed = stream.pools().closeAll();
          if (closed > 0) {
            LOG.infof("shutting down: closed %d stream connection(s) opened since", closed);
          }
        });
  }

  /**
   * Whose an upstream origin is, for {@code /upstream-pools} and the full-pool WARN: the
   * application a deployment published it for, then the platform app grid — the same two sources,
   * in the same order, that {@link #upstreamOf} dials from — and the wire alias read as {@code
   * <env>-<application>} when neither names it any more.
   */
  UpstreamPools.Owner owner(Upstream upstream) {
    EdgeEndpoint published = routes.owner(upstream);
    if (published != null) {
      return new UpstreamPools.Owner(published.application(), published.environment());
    }
    for (String environment : hostEnvironments.environments()) {
      for (String app : hostEnvironments.apps()) {
        if (appUpstream(app, environment, config.apps()).equals(upstream)) {
          return new UpstreamPools.Owner(PlatformApps.application(app), environment);
        }
      }
    }
    return UpstreamPools.Owner.guess(upstream, hostEnvironments.environments());
  }

  /**
   * The app labels this edge answers from code: {@link PlatformApps}' on a public edge, none on a
   * private one (epic qits-1976). With none, {@code registry.qits.<domain>} reads as an unknown app
   * like any other name, reaches only what the projection holds for it, and {@link
   * #servedBeforeCatchUp} — which asks the reading — never holds: the private edge dials
   * qits-events and idp on their internal aliases and has no catch-up that waits for itself.
   */
  static Set<String> platformLabels(ExposureClass exposure) {
    return platformLabels(exposure, true);
  }

  /**
   * As {@link #platformLabels(ExposureClass)}, and none at all on the stripped public edge
   * (qits-3262, {@code serving} false): there every name is the unknown name it is on the private
   * edge, and with no table either, nothing is routed.
   */
  static Set<String> platformLabels(ExposureClass exposure, boolean serving) {
    return serving && exposure.servesPlatformApps() ? PlatformApps.labels() : Set.of();
  }

  /** Where an unmatched Host name goes. */
  public String defaultEnvironment() {
    return hostEnvironments.defaultEnvironment();
  }

  /**
   * One platform application's upstream in one environment: {@code <env>-<application>:8080},
   * derived in {@link PlatformApps}, unless a local or test override names a fixed address.
   * Package-private and static because {@link RouteTables} asks the same question of the same
   * label: a published host that is also a platform vhost is the same service exactly when these
   * two agree.
   */
  static Upstream appUpstream(
      String app, String environment, Map<String, EdgeConfig.App> overrides) {
    EdgeConfig.App override = overrides.get(app);
    String address = override == null ? null : override.hosts().get(environment);
    return address != null && !address.isBlank()
        ? Upstream.parse(address, PlatformApps.PORT)
        : PlatformApps.upstream(app, environment);
  }

  /**
   * An override may only re-address a platform label. It cannot ADD a vhost: which names the edge
   * serves on its own is code, and a key naming anything else is a typo or a second route table,
   * both worth failing the startup on.
   */
  static void requirePlatformLabels(Map<String, EdgeConfig.App> overrides) {
    for (String label : overrides.keySet()) {
      if (!PlatformApps.contains(label)) {
        throw new IllegalArgumentException(
            "qits.edge.apps."
                + label
                + " overrides an app vhost that does not exist. The platform's app vhosts are "
                + new TreeSet<>(PlatformApps.labels())
                + ", in code; any other name is served only by the deployment that publishes it.");
      }
    }
  }

  /**
   * The {@link #NON_APPLICATION_ROUTE_ORDER} route: {@code /q/*} on a name that is not the edge's
   * own goes down the ordinary path here, before Quarkus' management routes can answer it. Every
   * other request — any other path, or {@code /q/*} on the edge's own name — moves on untouched.
   *
   * <p>The test reads {@code rc.normalizedPath()}, not the raw {@code request.path()} (qits-2229):
   * Quarkus' {@code /q} routes are matched by Vert.x on the normalised path, which decodes {@code
   * %71}, removes dot segments and collapses {@code //}. Reading the raw one, {@code /%71/health},
   * {@code //q/health} or {@code /x/../q/health} on any app's name stepped past this route and was
   * answered by the edge's own health with a 200. This guard has to see the path the routes it
   * guards will see; what goes upstream is still the raw path, untouched — see {@link EdgePaths}.
   */
  private void nonApplication(RoutingContext rc) {
    String path = rc.normalizedPath();
    if (!path.equals(nonApplicationRootPath) && !path.startsWith(nonApplicationRootPath + "/")) {
      rc.next();
      return;
    }
    handle(rc);
  }

  private void handle(RoutingContext rc) {
    HttpServerRequest request = rc.request();
    // Read first: route() is a pure function of the name and two projection snapshots — no I/O, no
    // await, no state written — so asking it before the bypass below costs nothing and changes
    // nothing for the requests that do not take it.
    HostEnvironments.Route named =
        hostEnvironments.route(
            authority(request), projects.projects(), routes.landingEnvironments());
    // The normalised path, as nonApplication() reads it: on the edge's own name rc.next() hands the
    // request to whichever Quarkus route matches, and Vert.x matches on this spelling, not the raw
    // one (qits-2229). Everything below still reads, and forwards, the raw request.path().
    if (answeredByTheEdge(named, rc.normalizedPath(), nonApplicationRootPath)) {
      // The edge's own management surface — health above all — is answered by this process, but
      // only on a name that means the edge itself (answeredByTheEdge): the loopback, an address,
      // the wire alias, the bare domain. On an app's name /q/* is that app's path like any other,
      // so it is routed, gated and proxied or refused below exactly as /anything would be.
      // Answering it regardless of the Host is what made a stopped app read healthy: its vhost's
      // /q/health/ready reported the edge's health while every other path on it 404ed (qits-2222).
      // Ahead of the catch-up barrier on purpose: while catching up, the edge's own readiness says
      // so in its health JSON, not in the router's admission 503. Reached from both routes: from
      // nonApplication() this hands the request on to Quarkus' /q routes; from the catch-all it is
      // a management path nothing registered, and Quarkus' own 404 answers it.
      rc.next();
      return;
    }

    if (isWebSocketUpgrade(request)) {
      // Paused on arrival, before the first await below, and this is load-bearing: Quarkus hands
      // over a ResumingRequestWrapper that resumes the underlying request as soon as anything
      // registers a handler without pausing first — after which a handshake's GET, having no
      // body, is read to its end. An upgrade must reach EdgeWebSocketUpgrade unread; a consumed
      // request is what used to throw mid-upgrade in the proxy and leak the upstream connection.
      // Every non-upgrade answer below ends a paused, bodyless request, which is harmless.
      request.pause();
    }

    boolean ready = routes.ready();
    if (!ready && !servedBeforeCatchUp(named)) {
      // No route table loaded yet — the private edge before its fetch at start answers, the only
      // edge that waits for one (EdgeRoutes#ready()). It would only answer 404s, so callers get an
      // explicit, retryable admission refusal instead: every caller but a platform label's, which
      // needs no table at all (servedBeforeCatchUp).
      routingCatchingUp(request);
      return;
    }
    if (named.reading() == HostEnvironments.Reading.UNKNOWN_PROJECT) {
      // The one reading a later frame can still change, and the only one the catch-up barrier
      // holds back: every other label is read by position, so nothing the projection learns moves
      // it. While the barrier is up this name gets a retryable 503 rather than a 404 about a
      // project that may well exist.
      if (!projectSans.authoritative()) {
        projectsCatchingUp(request);
      } else {
        unknownProject(request, named);
      }
      return;
    }
    if (named.reading() == HostEnvironments.Reading.UNREADABLE
        || named.reading() == HostEnvironments.Reading.RESERVED_LABEL
        || named.reading() == HostEnvironments.Reading.OUTSIDE_DOMAIN) {
      // A name outside the stated domain belongs here and not in the projection join below: there
      // is no machine-name reading any more (qits-1433), so nothing — configured or published —
      // is reached by one.
      unreadable(request, named);
      return;
    }
    if (ready
        && platformLabelWithdrawnToPrivateEdge(named, config.exposure(), routes::withdrawnHosts)) {
      // A platform label the deployer has moved to the private edge (qits-2747, qits-2829): the
      // code label stops at the table's word, so the name is misdirected like any private app's.
      misdirected(rc, named);
      return;
    }
    // Before a table is loaded a platform label is answered from code alone, as if nothing had
    // been published (qits-1403). Every other name is joined on the served table.
    Target target = ready ? target(named) : new Target(named, null);
    if (target == null) {
      // NOT a fall-through to the gateway. The name is app-shaped, so it was aimed at a service —
      // and no configuration and no deployment claims it. Answering here is the whole point: a
      // mistyped registry vhost must fail, not quietly reach an unauthenticated route.
      if (withdrawnToPrivateEdge(named, config.exposure(), routes::withdrawnHosts)) {
        // ...unless the name is a private deployment's, which this edge stores as a withdrawal: the
        // caller's resolver sent it to the wrong edge, and the name does exist (qits-2223).
        misdirected(rc, named);
        return;
      }
      unknownApp(request, named);
      return;
    }

    if (target.service() && cors.handle(rc)) {
      // An admitted origin's preflight, answered 204 before every gate below: a browser sends no
      // credential on one, so a gated host would refuse it and the real request would never come.
      return;
    }

    if (target.service() && EdgeAuth.isTokenRequest(request)) {
      // The docker Bearer flow's own endpoint, advertised in the challenge below. It carries the
      // credential that BUYS a token, so it is the one path on an app vhost that cannot require
      // one. Every service host, not only a platform label (qits-2744): the challenge names
      // `https://<this host>/token` on every gated service host, a code label or a published one,
      // in every variant. Answered for code labels alone, a published host's realm fell through to
      // its service — qits-mirror's SPA answered it with index.html once `mirror` left
      // PlatformApps, and every docker pull through it failed at "invalid character '<'"
      // (2026.1127.222912). `target` is the joined route, so a published name reads as an app here.
      auth.token(request);
      return;
    }

    if (!target.service()) {
      door(request, target.route());
      return;
    }

    if (isWebSocketUpgrade(request) && EdgeWebSocketBearer.offersBearer(request.headers())) {
      // A loopback page's socket, or a platform page's own, carrying its bearer in the subprotocol
      // offer because a browser WebSocket cannot send Authorization. See EdgeWebSocketBearer for
      // the contract.
      if (!bearerSubprotocol(request)) {
        return;
      }
    }

    if (passesThroughToIdp(target.route(), request.path(), request.headers())) {
      // idp checks its own credentials. Spending a client secret here and forwarding the minted
      // JWT instead is what would break every client_credentials grant made on idp's public name.
      proxy(request, target, null);
      return;
    }

    serviceGate(request, target);
  }

  /** The retryable refusal of a name asked before this edge has a route table to answer it from. */
  private static void routingCatchingUp(HttpServerRequest request) {
    request
        .response()
        .setStatusCode(503)
        .putHeader(HttpHeaders.RETRY_AFTER, "1")
        .putHeader(HttpHeaders.CONTENT_TYPE, "text/plain; charset=utf-8")
        .end("edge deployment routing is catching up; retry shortly\\n");
  }

  /**
   * Whether this request goes to idp exactly as it was sent: a request on the {@link
   * PlatformApps#IDP} label, under idp's own route ({@link PlatformApps#owns}), carrying an {@code
   * Authorization} header of any scheme (qits-1403).
   *
   * <p><b>idp is the one service that judges credentials itself</b> — {@code /idp/token} spends a
   * client id and secret, {@code /idp/api/tokens/introspect} and {@code /api/sessions/introspect}
   * take the caller's own Basic, every read accepts its own Bearer — so the edge's machine gate,
   * which spends a Basic pair at idp and forwards the minted JWT in its place, would hand idp a
   * credential it never asked for. Here nothing is checked, spent, minted or rewritten, and nothing
   * is refused: idp answers 401 itself when it should.
   *
   * <p><b>Only with an {@code Authorization} header.</b> A request without one keeps the ordinary
   * path: the anonymous prefix, or the browser session, introspected as before. idp reads the
   * {@code qits-session} cookie itself and relies on no {@code X-Qits-*} header the edge writes, so
   * nothing on idp depends on the edge gating a credentialed request — but the cookie path is left
   * exactly as it was rather than reasoned about.
   *
   * <p>What still happens is {@link #proxy}'s unconditional hygiene: the {@code X-Qits-*} namespace
   * is stripped, identity and attribution alike — no service-bearer exception here, because that
   * would need the credential checked — the page's caller is asserted, and the unused session
   * cookie is removed. Whether the name came from the projection or from {@link PlatformApps}, and
   * before the catch-up or after, the label is the same, so the answer is too. Static so it is
   * asserted without a boot.
   */
  static boolean passesThroughToIdp(
      HostEnvironments.Route route, String path, io.vertx.core.MultiMap headers) {
    return route.toApp()
        && PlatformApps.IDP.equals(route.app())
        && PlatformApps.owns(PlatformApps.IDP, path)
        && headers.contains(HttpHeaders.AUTHORIZATION);
  }

  /**
   * Whether this request is the edge's own to answer in-process — Quarkus' non-application root
   * ({@code /q}, health above all) asked on a name that means this edge rather than something
   * behind it: the {@link HostEnvironments.Reading#APEX} reading, which is a missing Host, an
   * address literal, a single label such as {@code localhost} or the wire alias, or the bare domain
   * (qits-2222).
   *
   * <p>On every other reading {@code /q/*} is an ordinary path: an app vhost proxies it to the app
   * behind the gate, a name nothing routes answers 404, an unreadable name its own refusal. An
   * app's name must never report the edge's health — answered here whatever the Host said, a
   * stopped app read healthy while every other path on its name 404ed. Static so it is asserted
   * without a boot — see {@code EdgeRouterNamesTest}.
   *
   * @param path the NORMALISED path — {@code RoutingContext.normalizedPath()} — because that is
   *     what Quarkus' routes are matched on; a raw spelling such as {@code /%71/health} would read
   *     as an ordinary path here and still reach the {@code /q/health} route (qits-2229)
   */
  static boolean answeredByTheEdge(
      HostEnvironments.Route named, String path, String nonApplicationRoot) {
    return named.reading() == HostEnvironments.Reading.APEX
        && (path.equals(nonApplicationRoot) || path.startsWith(nonApplicationRoot + "/"));
  }

  /**
   * Whether this name is answered before a route table is served: a {@link PlatformApps} label, and
   * nothing else (qits-1403).
   *
   * <p>Such a name needs no table to be routed — its upstream is derived in code — and one of them
   * cannot wait for it: the edge's own project and peer catch-ups dial qits-events, which fetches
   * its signing keys from {@code idp.qits.<domain>} through this process. Every other name waits
   * for a table ({@link EdgeRoutes#ready()}). Static so it is asserted without a boot — see {@code
   * EdgeRouterNamesTest}.
   */
  static boolean servedBeforeCatchUp(HostEnvironments.Route named) {
    return named.toApp() && PlatformApps.contains(named.app());
  }

  /**
   * Admit a handshake that offers {@link EdgeWebSocketBearer#MARKER}, or refuse it: {@code 403}
   * unless its page is on the loopback or an origin the platform itself admits — {@link
   * EdgeSessions#admitsOrigin}, the same anchor {@link EdgeCors} and the login return are held to:
   * under the stated domain, at any depth, or the apex itself — {@code 401} when no token follows
   * the marker. Admitted, the token has moved into {@code Authorization} and the ordinary gate
   * judges it.
   *
   * <p>A page under the platform domain normally has the session cookie and uses it; this door
   * exists for the one caller that cannot — the loopback under {@code ng serve} — but a platform
   * page that offers the marker anyway (its own terminal or chat socket, where a browser {@code
   * WebSocket} cannot set {@code Authorization} and has no occasion to read the cookie) is admitted
   * on the same anchor as everything else it does. A foreign origin is still refused.
   *
   * <p>Neither refusal names the token, and neither does any line this process logs: the offer is
   * never logged, and after this method it no longer holds the token at all.
   *
   * @return true when the handshake goes on to the gate, false when it has been answered
   */
  private boolean bearerSubprotocol(HttpServerRequest request) {
    String origin = request.getHeader(HttpHeaders.ORIGIN);
    if (!EdgeCors.isLoopback(origin) && !sessions.admitsOrigin(origin)) {
      LOG.infof(
          "refused a WebSocket bearer subprotocol from a page that is neither on the loopback nor"
              + " under the platform domain: %s on %s",
          request.path(), authority(request));
      request
          .response()
          .setStatusCode(403)
          .putHeader(HttpHeaders.CONTENT_TYPE, "text/plain; charset=utf-8")
          .end(
              "The "
                  + EdgeWebSocketBearer.MARKER
                  + " subprotocol is accepted from a loopback page or a page under the platform"
                  + " domain only.\n");
      return false;
    }
    if (!EdgeWebSocketBearer.moveToAuthorization(request.headers())) {
      auth.challenge(request, "no bearer token after " + EdgeWebSocketBearer.MARKER);
      return false;
    }
    return true;
  }

  private void projectsCatchingUp(HttpServerRequest request) {
    LOG.infof(
        "the project projection is behind, so %s is answered 503 rather than 404",
        authority(request));
    request
        .response()
        .setStatusCode(503)
        .putHeader(HttpHeaders.RETRY_AFTER, "1")
        .putHeader(HttpHeaders.CONTENT_TYPE, "text/plain; charset=utf-8")
        .end(
            "This name carries a project label and the edge is still reading the project log;"
                + " retry shortly.\n");
  }

  /**
   * Configuration and the projection, joined. A configured label keeps its entry — that is where
   * the audience, the anonymous reads and the token endpoint are written — and gains the published
   * service when its deployment has been flipped. A label only the projection knows is given the
   * same shape, so everything below treats the two alike.
   *
   * @return null when the name is app-shaped and nobody claims it, which is the 404
   */
  private Target target(HostEnvironments.Route named) {
    return target(named, routes::serviceHost);
  }

  /**
   * {@link #target(HostEnvironments.Route)} against any projection, so the caller attribution can
   * be asserted on the very join a request is routed by without a boot.
   *
   * @param published environment and label to the service publishing that name — {@link
   *     EdgeRoutes#serviceHost}
   */
  private static Target target(
      HostEnvironments.Route named, BiFunction<String, String, EdgeRoutes.ServiceHost> published) {
    if (named.toApp()) {
      return new Target(named, published.apply(named.environment(), named.app()));
    }
    if (named.unknownApp() != null) {
      EdgeRoutes.ServiceHost publishedHost =
          published.apply(named.environment(), named.unknownApp());
      return publishedHost == null
          ? null
          : new Target(
              new HostEnvironments.Route(
                  named.environment(),
                  named.unknownApp(),
                  null,
                  named.project(),
                  HostEnvironments.Reading.APP),
              publishedHost);
    }
    // A door, and a door is never joined on: the grammar gives a published service name an APP
    // position of its own, so nothing a deployment publishes can occupy a project's or an
    // environment's name. That join existed because a slug and a published name used to be the same
    // single label in front of an environment, which the project tier retired.
    return new Target(named, null);
  }

  /**
   * What the tunnel DNS responder ({@code eu.wohlben.qits.edge.dns.TunnelDns}) needs to know about
   * a name: whether a request to it would be routed to a snapshot this edge holds, or whether that
   * cannot be said yet.
   */
  public enum Reach {

    /**
     * No route table is served yet, or the name carries a project label the project log has not
     * been read through. The router answers each of these 503. Nothing may be concluded about the
     * name.
     */
    CATCHING_UP,

    /** A request to the name is routed to a published service this edge holds a snapshot of. */
    SNAPSHOT,

    /** Anything else: a door, an unknown label, a name nothing here publishes. */
    ELSEWHERE
  }

  /** Whether {@link #reach} can answer at all: the router is built and a route table served. */
  public boolean ready() {
    return hostEnvironments != null && routes.ready();
  }

  /**
   * {@link Reach} for one name, read exactly as a request with that Host would be: the same {@link
   * HostEnvironments#route} reading against the same project and landing sets, then {@link
   * #routesToSnapshot}.
   */
  public Reach reach(String host) {
    HostEnvironments names = hostEnvironments;
    if (names == null || !routes.ready()) {
      return Reach.CATCHING_UP;
    }
    HostEnvironments.Route named =
        names.route(host, projects.projects(), routes.landingEnvironments());
    if (named.reading() == HostEnvironments.Reading.UNKNOWN_PROJECT
        && !projectSans.authoritative()) {
      return Reach.CATCHING_UP;
    }
    if (routesToSnapshot(named, routes::serviceHost)) {
      return Reach.SNAPSHOT;
    }
    return Reach.ELSEWHERE;
  }

  /**
   * Whether this reading is routed to a service a deployment published — the join {@link
   * #target(HostEnvironments.Route)} makes for a request, and a published host behind it. A
   * platform label nothing published is a service the router reaches from code, not a snapshot, so
   * it is not one here. Static so it is asserted without a boot.
   *
   * @param published environment and label to the service publishing that name — {@link
   *     EdgeRoutes#serviceHost}
   */
  static boolean routesToSnapshot(
      HostEnvironments.Route named, BiFunction<String, String, EdgeRoutes.ServiceHost> published) {
    if (named.reading() != HostEnvironments.Reading.APP
        && named.reading() != HostEnvironments.Reading.UNKNOWN_APP) {
      return false;
    }
    Target target = target(named, published);
    return target != null && target.host() != null;
  }

  /**
   * The application whose page this request comes from, asserted as {@link EdgeHeaders#CALLER} — or
   * null, and nothing is asserted.
   *
   * <p><b>The page is the request's {@code Origin}, else its {@code Referer}'s origin</b> — see
   * {@link EdgeHeaders#callerOrigin}. It must be one the platform admits, {@link
   * EdgeSessions#admitsOrigin}, the anchor CORS and the login return are held to: a page under the
   * stated domain, on the scheme and port the canonical origin carries. A foreign page and a
   * loopback {@code ng serve} are nobody's.
   *
   * <p><b>Its name is then read exactly as a request to that name would be routed</b>: the same
   * {@link HostEnvironments#route} reading against the same project and landing sets, and the same
   * projection join, {@link #target}. That is what makes the answer the application that SERVED the
   * page: {@code ci.dev.acme.<domain>} is whoever published {@code ci} in dev, and an env-less
   * project's own name is whoever claimed its landing. A name that routes to no application — a
   * door, an unknown label, a project nobody knows — attributes the request to nobody rather than
   * guessing. The page's own service calling itself is attributed too: {@code qits-ci} calling
   * {@code qits-ci} is still the truth.
   */
  String caller(HttpServerRequest request) {
    return caller(
        EdgeHeaders.callerOrigin(
            request.getHeader(HttpHeaders.ORIGIN), request.getHeader(HttpHeaders.REFERER)),
        sessions::admitsOrigin,
        hostEnvironments,
        projects.projects(),
        routes.landingEnvironments(),
        routes::serviceHost);
  }

  /**
   * {@link #caller(HttpServerRequest)} with every input passed in, so it is asserted without a
   * boot.
   *
   * @param origin the page's origin, {@link EdgeHeaders#callerOrigin}; null attributes nothing
   * @param admitted whether that origin is the platform's own — {@link EdgeSessions#admitsOrigin}
   * @param published environment and label to the service publishing that name — {@link
   *     EdgeRoutes#serviceHost}
   */
  static String caller(
      String origin,
      Predicate<String> admitted,
      HostEnvironments names,
      Map<String, Boolean> projects,
      Set<String> landingEnvironments,
      BiFunction<String, String, EdgeRoutes.ServiceHost> published) {
    if (origin == null || !admitted.test(origin)) {
      return null;
    }
    String host;
    try {
      host = URI.create(origin).getHost();
    } catch (IllegalArgumentException unreadable) {
      return null;
    }
    if (host == null) {
      return null;
    }
    HostEnvironments.Route named = names.route(host, projects, landingEnvironments);
    if (named.reading() != HostEnvironments.Reading.APP
        && named.reading() != HostEnvironments.Reading.UNKNOWN_APP) {
      // Only an application position names an application. A name outside the domain is refused
      // here as it is by the router, before any join.
      return null;
    }
    Target target = target(named, published);
    return target == null ? null : target.application();
  }

  /**
   * The stated domain every served name is read from the right of, normalised.
   *
   * <p>It cannot be derived from a host name — {@code example.co.uk} is two labels of domain and
   * {@code localhost} is one — so it is STATED, once, as {@link EdgeConfig#domain()} ({@code
   * QITS_DOMAIN}). It used to be read off the certificate's own domain and, with ACME off, off the
   * canonical origin's authority; both of those were the same fact under another name, and the
   * second made the arrow point backwards — the origin was derived from the domain and the domain
   * from the origin. The dependency runs one way now: the stated domain is the primitive, the
   * canonical origin is derived from it, and nothing derives it back.
   *
   * <p>Normalised through {@link EnvironmentAuthority#name}, which is the same reading a request's
   * own Host gets: lower case, no surrounding space, no trailing root dot, no port. One spelling of
   * the normalisation is the point.
   *
   * <p>Static so it can be asserted without a boot; see {@code EdgeRouterNamesTest}.
   */
  public static String domain(String stated) {
    return EnvironmentAuthority.name(stated);
  }

  /**
   * A door, which is a name that serves nothing: the apex, a project's own name, and an
   * environment's name inside a project.
   *
   * <p><b>It serves no path.</b> Every service is reached on its own name, so a route, an API, a
   * wire protocol or a login page offered here would be a second address for something that already
   * has one — and a second address is a second origin, a second cookie scope and a second thing to
   * keep in step. There is no gate either, because there is nothing behind it to gate.
   *
   * <p>What is left is the one thing a door is for: {@code GET /} goes to qits-projects' host, so
   * an anonymous visitor typing the name lands on the login through the host that owns it. A
   * project's door sends them to the same place — the edge knows a slug is a label and nothing
   * else, so inventing a path for it here would be inventing qits-projects' routing table. The
   * edge's own {@code /q} and {@code /main-navigation} are answered before this.
   *
   * <p><b>A door inside no project has nowhere to send anybody.</b> qits-projects is reached at
   * {@code projects.<project>.<domain>} like every other application, so composing that name needs
   * a project label — and the apex, an address literal and a name outside the domain carry none.
   * When the canonical origin supplies none either, this answers the 404 with the grammar and no
   * {@code Start at} line, rather than redirecting to a name that would 404 one hop later.
   *
   * @param named the door's own reading — the apex, a project's name, or an environment's name
   *     inside a project. Which of the three decides only the sentence; all three serve nothing.
   */
  private void door(HttpServerRequest request, HostEnvironments.Route named) {
    String environment = named.environment();
    String startAt;
    if (named.reading() == HostEnvironments.Reading.PROJECT_LANDING_DOOR) {
      // This project's root IS a deployment, and it runs one per environment like every other
      // application — so the bare project name cannot be one of them and sends a browser to the
      // DEFAULT environment's. EnvironmentAuthority composes that name from this same reading: the
      // innermost door of an env-supporting project is its environment's.
      startAt = authorityOf(request).origin();
    } else {
      EdgeRoutes.ServiceHost projectsHost = routes.projectsHost(environment);
      // Null when this door is inside no project — the apex, an address, a name outside the domain
      // — and the canonical origin names none either. Every application address carries a project
      // label now, so there is simply no name to send anybody to; see EnvironmentAuthority.
      startAt = projectsHost == null ? null : authorityOf(request).hostOrigin(projectsHost.host());
    }
    boolean read = request.method() == HttpMethod.GET || request.method() == HttpMethod.HEAD;
    if (read && request.path().equals("/") && startAt != null) {
      redirect(request, startAt + "/");
      return;
    }
    // Once per request, at INFO: this is how anything still dialling a door is found. The door
    // answered the whole platform until the per-service hosts landed, so a caller that has not
    // moved is a bug somewhere else and needs a name in a log.
    LOG.infof(
        "the door serves nothing: %s %s on %s",
        request.method(), request.path(), authority(request));
    request
        .response()
        .setStatusCode(404)
        .putHeader(HttpHeaders.CONTENT_TYPE, "text/plain; charset=utf-8")
        .end(
            doorBody(named, hostEnvironments.domain())
                + (startAt == null ? "" : "Start at " + startAt + "\n"));
  }

  /**
   * What a door says, which is the grammar with this name's own labels filled in.
   *
   * <p>Built from the STATED domain and from labels the reading already resolved, never by splicing
   * the {@code Host} header: a project slug printed here is one this edge knows, and the apex
   * sentence names no caller input at all.
   *
   * <p>Static so the three sentences can be asserted without a boot — see {@code
   * EdgeRouterNamesTest}.
   */
  static String doorBody(HostEnvironments.Route named, String domain) {
    return switch (named.reading()) {
      case PROJECT_DOOR ->
          "This name is the `"
              + named.project()
              + "` project's door and serves nothing. Every application of it is on its own name, `"
              + "<app>."
              + named.project()
              + "."
              + domain
              + "`.\n";
      case PROJECT_LANDING_DOOR ->
          "This name is the `"
              + named.project()
              + "` project's door, and its front page is a deployment that runs once per"
              + " environment — so it is served at `"
              + named.environment()
              + "."
              + named.project()
              + "."
              + domain
              + "`, where `GET /` here sends a browser.\n";
      case ENVIRONMENT_DOOR ->
          "This name is the `"
              + named.environment()
              + "` environment of the `"
              + named.project()
              + "` project and serves nothing. Every application in it is on its own name, `<app>."
              + named.environment()
              + "."
              + named.project()
              + "."
              + domain
              + "`.\n";
      default ->
          "This name serves nothing. Every application is inside a project, on `<app>.<project>."
              + domain
              + "` or `<app>.<env>.<project>."
              + domain
              + "`.\n";
    };
  }

  /**
   * What a name whose project label names no project is answered.
   *
   * <p>There is no refusal of its own and no redirect: a missing or mistyped project label is a
   * name with a label wrong, which is an ordinary 404. It is answered only once {@link
   * ProjectSansBootstrap#authoritative()} — before that the same name is a 503, because the
   * projection may simply not have read that project yet.
   */
  private void unknownProject(HttpServerRequest request, HostEnvironments.Route named) {
    LOG.infof("no such project: %s %s on %s", request.method(), request.path(), authority(request));
    request
        .response()
        .setStatusCode(404)
        .putHeader(HttpHeaders.CONTENT_TYPE, "text/plain; charset=utf-8")
        .end(unknownProjectBody(named, hostEnvironments.domain()));
  }

  /**
   * What a name the grammar cannot describe at all is answered: too many labels, or an environment
   * label the named project does not have.
   */
  private void unreadable(HttpServerRequest request, HostEnvironments.Route named) {
    LOG.infof(
        "a name outside the grammar was dialled: %s %s on %s",
        request.method(), request.path(), authority(request));
    request
        .response()
        .setStatusCode(404)
        .putHeader(HttpHeaders.CONTENT_TYPE, "text/plain; charset=utf-8")
        .end(unreadableBody(named, hostEnvironments.domain()));
  }

  /**
   * <b>The project label came off the wire</b>, so it is echoed only when it IS a label — the same
   * laundering {@link #unknownAppBody} does, and for the same reason: this string is written back
   * to a caller who chose it. A {@code Host} of {@code ..example.com} would otherwise produce a
   * sentence about an empty name, and anything smuggled past the header parser would come back
   * verbatim.
   */
  static String unknownProjectBody(HostEnvironments.Route named, String domain) {
    return (named.project() == null ? "That label" : "`" + named.project() + "`")
        + " is not a project on this platform. Every name is read right to left — `<app>[.<env>]."
        + "<project>."
        + domain
        + "` — so the label in front of `"
        + domain
        + "` is a project, and this one is not one.\n";
  }

  /** Why a name with a readable project label is still not a name. */
  static String unreadableBody(HostEnvironments.Route named, String domain) {
    if (named.reading() == HostEnvironments.Reading.OUTSIDE_DOMAIN) {
      // Outside the domain there is no project tier to be missing, so the sentence about one would
      // be a lie. What this name got wrong is the domain itself, and nothing off the wire is
      // echoed.
      return "This name is outside `"
          + domain
          + "`, and this edge serves no name outside it: every name is `<app>[.<env>].<project>."
          + domain
          + "`. Machine names such as `registry.<env>.localhost` are retired — use the public"
          + " name.\n";
    }
    if (named.reading() == HostEnvironments.Reading.RESERVED_LABEL) {
      // `landing` means the project's root, which is `<project>.<domain>` — so the label is never a
      // name of its own, whether or not a deployment published it. One thing, one address.
      return "`"
          + HostEnvironments.LANDING
          + "` is not an application name: it is the label a deployment publishes to serve the `"
          + named.project()
          + "` project's own name, `"
          + named.project()
          + "."
          + domain
          + "`. That is where it is, and it is not also here.\n";
    }
    return named.project() == null
        ? "This name has more labels than the grammar has: a name is `<app>[.<env>].<project>."
            + domain
            + "` and nothing deeper.\n"
        : "The `"
            + named.project()
            + "` project does not have an environment by that name. Its applications are on"
            + " `<app>.<env>."
            + named.project()
            + "."
            + domain
            + "`.\n";
  }

  private static void redirect(HttpServerRequest request, String location) {
    request
        .response()
        .setStatusCode(302)
        .putHeader(HttpHeaders.LOCATION, location)
        // A cached redirect would outlive the projection it was derived from.
        .putHeader(HttpHeaders.CACHE_CONTROL, "no-store")
        .end();
  }

  /**
   * The environment origin this request's own name belongs to — see {@link EnvironmentAuthority}.
   * Package-visible for the navigation document, which has to write the same origins.
   */
  EnvironmentAuthority authorityOf(HttpServerRequest request) {
    return EnvironmentAuthority.of(
        authorityWithPort(request),
        request.getHeader(EdgeHeaders.PROTO),
        request.scheme(),
        hostEnvironments,
        projects.projects(),
        sessions.canonicalAuthority());
  }

  /**
   * A service vhost's gate, in the order the plan sets out: a browser session, then everything the
   * machine plane already did.
   *
   * <p><b>A cookie is only looked for when nothing else identifies the caller.</b> A machine
   * credential is a machine saying who it is and has no session, and a vhost whose reads the
   * deployment opened must keep serving a client that holds neither — which is what keeps {@code
   * docker pull} and {@code npm install} working on exactly the names they work on today.
   *
   * <p>A caller with no usable session then meets {@link #noSession}, which is where this name's
   * own anonymous prefixes are served.
   */
  private void serviceGate(HttpServerRequest request, Target target) {
    String cookie =
        sessions.enabled() && !EdgeAuth.carriesCredential(request)
            ? sessions.cookie(request)
            : null;
    if (cookie == null) {
      noSession(request, target);
      return;
    }
    Future<EdgeSessions.Session> introspected = sessions.introspect(cookie);
    if (!introspected.isComplete()) {
      // The answer comes from idp, over a socket. Hold the inbound body until there is somewhere to
      // send it.
      request.pause();
    }
    introspected
        .onSuccess(
            session -> {
              if (session == null) {
                noSession(request, target);
                return;
              }
              proxy(request, target, session);
            })
        .onFailure(
            failure -> {
              LOG.errorf(failure, "could not introspect a session for %s", authority(request));
              noSession(request, target);
            });
  }

  /**
   * What a service vhost answers a caller with no usable session: the anonymous prefixes on the
   * name that OWNS them, then the machine gate as it stood.
   *
   * <p><b>One host serves them, not every host.</b> {@code /idp/} is anonymous on {@code
   * idp.<env>.<domain>}, because that is where the login page is now — and a login page nobody can
   * reach without a session redirects to itself forever. Every other name still refuses the prefix,
   * so this opens one service rather than a path on the whole environment.
   *
   * <p>Ordered ahead of the refusal for the same reason as {@link #unauthenticated}: a browser
   * holding a session idp has since revoked must reach the login page too, not only one carrying no
   * cookie at all.
   *
   * <p><b>Only on a {@link EdgePaths#canonical} path</b> (qits-2229). The prefix is compared with
   * the raw path, and the raw path is what goes upstream — where the service's own router
   * normalises it. {@code /idp/../q/health} starts with {@code /idp/} and is {@code /q/health} to
   * idp, so without this a caller holding nothing read idp's management surface. A spelling a
   * normaliser could rewrite loses the carve-out and meets the machine gate like any other path.
   */
  private void noSession(HttpServerRequest request, Target target) {
    if (sessions.enabled()
        && !EdgeAuth.carriesCredential(request)
        && EdgePaths.canonical(request.path())
        && sessions.anonymous(request.path())
        && ownsAnonymousPath(target, request.path())) {
      // Nobody vouched for this caller, so no identity may arrive upstream — proxy() strips the
      // reserved namespace on every path now, so this needs no strip of its own.
      proxy(request, target, null);
      return;
    }
    machine(request, target);
  }

  /**
   * Whether the service behind this name owns {@code path}: for a published host, the endpoint the
   * projection resolves it to is that service's own; for a platform label nothing has published —
   * which is every one of them before the catch-up ends — the route {@link PlatformApps#owns}
   * states in code. The second is what serves idp's login page and {@code /jwks} on {@code idp.<…>}
   * while the projection is still reading, on the same rule the first applies once it has.
   */
  private boolean ownsAnonymousPath(Target target, String path) {
    if (target.host() != null) {
      return ownsAnonymousPath(routes, target.environment(), target.host().application(), path);
    }
    return target.route().toApp() && PlatformApps.owns(target.route().app(), path);
  }

  /**
   * Whether the published {@code application} may serve {@code path} without a session: only the
   * platform application that owns that path ({@link PlatformApps#ownerOf}, idp for {@code /idp/}),
   * and only through one of its own routes. Since two applications may publish one path
   * (qits-3133), publishing a path under an anonymous prefix must not open it on another service.
   * Static so it is asserted without a boot.
   */
  static boolean ownsAnonymousPath(
      EdgeRoutes routes, String environment, String application, String path) {
    String owner = PlatformApps.ownerOf(path);
    return owner != null
        && owner.equals(application)
        && routes.resolve(environment, application, path) != null;
  }

  /**
   * The published host of the application that owns the login path in one environment, or null: the
   * platform application {@link PlatformApps#ownerOf} names (idp), and only when it publishes that
   * path itself. Never resolved across the environment, where another application may publish the
   * same path (qits-3133). Static so it is asserted without a boot.
   */
  static EdgeRoutes.ServiceHost loginHost(EdgeRoutes routes, String environment, String loginPath) {
    String owner = PlatformApps.ownerOf(loginPath);
    if (owner == null || routes.resolve(environment, owner, loginPath) == null) {
      return null;
    }
    return routes.applicationHost(environment, owner);
  }

  /**
   * The machine half of a service vhost, which is the gate exactly as it stood: the deployment's
   * own exemptions first, then the credential, then the refusal. With the session gate off this is
   * the whole of a service vhost's decision, and it is unchanged.
   */
  private void machine(HttpServerRequest request, Target target) {
    // A credential carried in the WebSocket subprotocol is always checked, even where reads are
    // open: a page that offered one asked to be judged by it, and a junk token must not open a
    // socket merely because the name would have admitted no credential at all.
    boolean offeredBearer =
        isWebSocketUpgrade(request) && EdgeWebSocketBearer.offersBearer(request.headers());
    if (!offeredBearer && auth.open(target.route(), request)) {
      proxy(request, target, null);
      return;
    }
    if (!EdgeAuth.carriesCredential(request)) {
      refuseService(request, target);
      return;
    }
    // Read BEFORE the check, which rewrites an accepted Basic or opaque token into the Bearer JWT
    // it
    // stood for: only a JWT the caller itself presented can make it a service bearer.
    String presented = request.getHeader(HttpHeaders.AUTHORIZATION);
    Future<String> checked = auth.checkCredential(request);
    if (!checked.isComplete()) {
      request.pause();
    }
    checked
        .onSuccess(
            rejection ->
                dispatch(
                    request,
                    target,
                    rejection,
                    rejection == null && EdgeAuth.isServiceBearer(presented)))
        .onFailure(
            failure -> {
              if (failure instanceof EdgeAuth.IdpUnreachable) {
                // An opaque token idp could not be asked about. Not a verdict, so not a 401 — a
                // client told its credential is bad may throw it away, and git's helper does — and
                // never a pass: a check that cannot be made does not open the door. One WARN,
                // naming the door that did not answer.
                LOG.warnf("%s; answered 503 on %s", failure.getMessage(), authority(request));
                auth.unavailable(request);
                return;
              }
              LOG.errorf(failure, "could not check the credential on %s", authority(request));
              auth.challenge(request, "the credential could not be checked");
            });
  }

  /**
   * What a service vhost answers a caller it knows nothing about: the login page for a navigation,
   * a 401 naming the login page for any other request a BROWSER made, and the {@code
   * WWW-Authenticate} challenge for everything else — {@code docker} on {@code /v2/} above all,
   * which acts on the realm and would give up without it.
   *
   * <p>A browser is told apart by {@code Sec-Fetch-Mode}, which every current browser stamps and no
   * machine client sends. A logged-out tab's background fetch must not meet a {@code Basic}
   * challenge: the browser would answer it with its own credential dialog.
   */
  private void refuseService(HttpServerRequest request, Target target) {
    String fetchMode = request.getHeader(EdgeSessions.FETCH_MODE);
    if (sessions.enabled()
        && (fetchMode != null
            || EdgeSessions.isNavigation(
                request.method(), fetchMode, request.getHeader(HttpHeaders.ACCEPT)))) {
      sessions.refuse(request, loginOrigin(request, target.environment()));
      return;
    }
    auth.challenge(request, "no bearer token");
  }

  /**
   * Where the login page is for this request: the host of whichever deployment owns the login path,
   * written against this request's own environment origin.
   *
   * <p><b>The login moved off the door with every other service.</b> idp publishes {@code idp}, so
   * the page is at {@code https://idp.<env>.<project>.<domain>/idp/login}. The canonical origin
   * cannot follow it: it is also the origin a name that names no project falls back to — see {@link
   * EnvironmentAuthority} — so it stays the door and is only the fallback here.
   *
   * <p>It is null, and the canonical origin answers, when the name this request arrived on is
   * inside no project: there is then no application address to compose at all.
   *
   * <p>idp is a PLATFORM service, deployed once. So an environment that owns no route for the login
   * path asks the default environment before giving up.
   *
   * @return the origin, or null when no deployment owns the login path anywhere — the canonical
   *     origin then answers, exactly as it did before any host was published
   */
  private String loginOrigin(HttpServerRequest request, String environment) {
    String published = publishedLoginOrigin(request, environment);
    if (published != null) {
      return published;
    }
    String fallback = hostEnvironments.defaultEnvironment();
    String atDefault =
        fallback.equals(environment) ? null : publishedLoginOrigin(request, fallback);
    if (atDefault != null) {
      return atDefault;
    }
    // The private edge routes no public deployment, so idp's route is not in its table. idp is a
    // platform app at a fixed label, so its host is still known. Without this the private edge
    // sends the browser to the login page on its own door, which it also refuses: a loop.
    return config.exposure() == ExposureClass.PRIVATE
            && PlatformApps.owns(PlatformApps.IDP, sessions.loginPath())
        ? authorityOf(request).hostOrigin(PlatformApps.IDP)
        : null;
  }

  /** One environment's answer: who owns the login path there, and the name they publish. */
  private String publishedLoginOrigin(HttpServerRequest request, String environment) {
    EdgeRoutes.ServiceHost host = loginHost(routes, environment, sessions.loginPath());
    return host == null ? null : authorityOf(request).hostOrigin(host.host());
  }

  /**
   * Proxy, or answer the challenge. Split out of {@link #handle} because it is what runs after the
   * credential check, which may have crossed an event-loop boundary to refresh a signing key.
   */
  private void dispatch(
      HttpServerRequest request, Target target, String rejection, boolean serviceBearer) {
    if (rejection != null) {
      auth.challenge(request, rejection);
      return;
    }
    // No session, so no identity: a machine's own is in the token it carried.
    proxy(request, target, null, serviceBearer);
  }

  /**
   * <b>The one way out of this process</b>, for every route above and both transports. Which is
   * what makes the header work here rather than in three places: a request that reaches an upstream
   * has passed through this method, so what it does is done always.
   */
  private void proxy(HttpServerRequest request, Target target, EdgeSessions.Session session) {
    proxy(request, target, session, false);
  }

  /**
   * {@link #proxy(HttpServerRequest, Target, EdgeSessions.Session)}, saying whether the request
   * carried an accepted {@code qits:system} JWT of its own — whose attribution headers then pass as
   * sent; see {@link EdgeHeaders#applyIdentity}.
   */
  private void proxy(
      HttpServerRequest request,
      Target target,
      EdgeSessions.Session session,
      boolean serviceBearer) {
    // The reserved X-Qits-* namespace is stripped on EVERY path out of this process, and no
    // identity is written back into it — not for a session, not for a machine (qits-1373): a
    // service authenticates the bearer it is sent and reads nobody from a header. The strip stays
    // so that a client-supplied X-Qits-* never reaches an upstream, whatever a future app might
    // believe. On the ordinary path the proxy copies these headers upstream; on an upgrade it
    // forwards this same map, so one call covers a path the interceptor chain never sees.
    // The calling application is asserted in the same call, after the same strip — a client's own
    // X-Qits-Caller is gone either way, and only the edge's reading of the page replaces it.
    // A service bearer's own X-Qits-Causation-Id, -Caller and -Environment survive the strip; see
    // EdgeHeaders.applyIdentity. What the span records is whatever caller the request leaves with.
    EdgeHeaders.applyIdentity(request.headers(), caller(request), serviceBearer);
    String caller = request.getHeader(EdgeHeaders.CALLER);
    if (caller != null) {
      // On the edge's own SERVER span, read off the request's own context: at this point the
      // current one may be another request's — see RequestSpans.
      Span span = RequestSpans.of(request);
      if (span != null) {
        span.setAttribute(CALLER_ATTRIBUTE, caller);
      }
    }
    if (session == null) {
      // A parent-domain browser session reaches every sibling name by browser design. This request
      // is not using one — it is a machine's, or a read the deployment opened — so the cookie is
      // removed before the service sees it; unrelated application cookies remain intact.
      EdgeHeaders.stripCookie(request.headers(), sessions.cookieName());
    }
    if (isWebSocketUpgrade(request)) {
      // An upgrade never reaches the interceptor chain — it is the edge's own path, see
      // EdgeWebSocketUpgrade — so the forwarded headers are written onto the inbound request,
      // whose header map that path forwards. See EdgeHeaders.applyForwarded.
      EdgeHeaders.applyForwarded(request.headers(), request);
      Upstream upstream = upstreamOf(request, target);
      webSocketUpgrade.handle(request, upstream, originRequestOptions(upstream));
      return;
    }
    boolean streams = isStream(request);
    if (target.host() != null) {
      endpointProxies(upstreamOf(request, target)).pick(streams).handle(request);
      return;
    }
    // Only a service target reaches this method, and a service with no published host is a
    // PLATFORM vhost: the whole name is one service, exactly as it was before the projection
    // carried any.
    appProxies.get(target.route().app() + "." + target.environment()).pick(streams).handle(request);
  }

  /**
   * Whether this exchange is a long-lived stream, and so goes through the stream pool: a WebSocket
   * upgrade, or a GET or HEAD that asks for {@code text/event-stream}. See {@link
   * #streams(HttpMethod, List)} for the rule and {@link Pool} for why there are two pools.
   */
  static boolean isStream(HttpServerRequest request) {
    return isWebSocketUpgrade(request)
        || streams(request.method(), request.headers().getAll(HttpHeaders.ACCEPT));
  }

  /**
   * The SSE half of {@link #isStream}, pure so it is asserted without a request.
   *
   * <p><b>The method is half of the rule, and the half that matters most.</b> An MCP client POSTs
   * every JSON-RPC message with {@code Accept: application/json, text/event-stream} — the protocol
   * requires it, because the server MAY answer one with a short SSE stream — and an agent sends
   * many of those a minute. Read by its {@code Accept} alone, every one of them would be filed as a
   * stream, and the ordinary pool would be what the agents' traffic DIDN'T reach. A POST is an
   * ordinary exchange that may happen to stream its answer; the long-lived thing an MCP session
   * holds is its GET, which opens the server-to-client channel and keeps it for the session's life.
   * So: GET or HEAD, and {@code text/event-stream} anywhere in any {@code Accept} value, case
   * folded — a browser's {@code EventSource} sends it alone, a client library may list it among
   * others or repeat the header.
   */
  static boolean streams(HttpMethod method, List<String> accepts) {
    if (method != HttpMethod.GET && method != HttpMethod.HEAD) {
      return false;
    }
    for (String accept : accepts) {
      if (accept != null && accept.toLowerCase(Locale.ROOT).contains("text/event-stream")) {
        return true;
      }
    }
    return false;
  }

  /**
   * The upstream this request is for, one answer for both transports: the published host's own
   * route that matches, the published host's otherwise, and the platform app grid's for a vhost the
   * projection has not claimed.
   *
   * <p><b>The hostname alone picks the application</b> (epic qits-528). On a service's own name
   * only that service's routes are candidates, longest prefix first — {@code mirror.dev} resolves
   * among the mirror's {@code /mirror} and {@code /v2}, never anybody else's. Another application's
   * route, primary or not, means nothing here: it falls to the host's own service exactly like a
   * path nobody declared, so {@code ci.dev/projects/api/...} reaches ci, not qits-projects. An SPA
   * reads another application on that application's own name, cross-origin, and {@link EdgeCors}
   * answers the CORS for it. A bare {@code /} is the same rule: it is the catch-all of whichever
   * application declared it, so on this name it is only ever this service's.
   */
  private Upstream upstreamOf(HttpServerRequest request, Target target) {
    EdgeRoutes.ServiceHost host = target.host();
    if (host != null) {
      EdgeEndpoint endpoint =
          routes.resolve(target.environment(), host.application(), request.path());
      return endpoint == null ? host.upstream() : endpoint.upstream();
    }
    return appUpstream(target.route().app(), target.environment(), config.apps());
  }

  private Proxies endpointProxies(Upstream upstream) {
    return endpointProxies.computeIfAbsent(upstream, this::proxies);
  }

  /**
   * Package-visible for the local navigation route: it must use the same host resolution as
   * proxying.
   */
  String environment(HttpServerRequest request) {
    return hostEnvironments.route(authority(request), projects.projects()).environment();
  }

  /**
   * Whether a name nobody here routes is one a <b>private</b> deployment declared, which this edge
   * holds as a withdrawal ({@link EdgeRoutes#withdrawnHosts}) — so the request reached the public
   * edge when it belonged on the private one (qits-2223).
   *
   * <p><b>How a request gets here.</b> A workspace resolves with the private edge's tunnel DNS at
   * {@code 100.96.0.1} first and the host resolver second. While the private edge is down or still
   * catching up, a lookup of {@code mcp.qits.<domain>} falls through to the public resolver, which
   * answers the public edge's address — and the public edge, which never routes a withdrawn host,
   * used to answer {@link #unknownApp}'s 404: a wrong answer, because the name exists on the other
   * edge, and a terminal one, because a 404 tells a client there is nothing to retry. {@code 421
   * Misdirected Request} (RFC 9110 §15.5.20) says exactly what happened — this server is not the
   * one for that authority, another connection may succeed — see {@link #misdirected}. Since
   * qits-2273 the public zone answers such a name with the tunnel address too (qits-dns writes it
   * since qits-3256), so what still lands here is a resolver's cached or filtered answer.
   *
   * <p><b>Only on a {@link ExposureClass#PUBLIC} edge</b>, the one class whose withdrawals are
   * private deployments'; {@code NavigationRoute} reads them on that class alone for the same
   * reason. A private edge withdraws {@code public} deployments, and a public name that reaches it
   * is a resolver answering the tunnel address for a name the private edge does not route — not
   * this case — and its table withdraws nothing anyway. And only a withdrawal whose declared
   * exposure is {@code private}: a name nobody publishes or withdraws keeps its 404 exactly as
   * before. Static so it is asserted without a boot — see {@code EdgeRouterNamesTest}.
   *
   * @param withdrawn environment to its withdrawals by application — {@link
   *     EdgeRoutes#withdrawnHosts}
   */
  /**
   * Whether {@code named} is a {@link PlatformApps} label that the loaded table withdraws from this
   * public edge as {@code private} (qits-2747, qits-2829).
   *
   * <p><b>A code label follows the deployer's exposure.</b> {@code registry} and {@code idp} are
   * served from code so a public edge with no table yet still answers them: the bootstrap's seed
   * edge pushes and pulls every seed image through {@code registry.qits.<domain>} before the
   * deployer has published anything. Once a table says the application is private, though, the
   * public edge would dial an alias that no longer resolves on qits-net. So the table's withdrawal
   * wins, and the name is the {@code 421} every private app's name is. The public zone (qits-dns)
   * already gives a private withdrawal the tunnel address over the label's public CNAME.
   */
  static boolean platformLabelWithdrawnToPrivateEdge(
      HostEnvironments.Route named,
      ExposureClass exposure,
      Function<String, Map<String, EdgeRoutes.Withdrawn>> withdrawn) {
    if (exposure != ExposureClass.PUBLIC || !named.toApp() || !PlatformApps.contains(named.app())) {
      return false;
    }
    return privatelyWithdrawn(named.environment(), named.app(), withdrawn);
  }

  static boolean withdrawnToPrivateEdge(
      HostEnvironments.Route named,
      ExposureClass exposure,
      Function<String, Map<String, EdgeRoutes.Withdrawn>> withdrawn) {
    if (exposure != ExposureClass.PUBLIC || named.unknownApp() == null) {
      return false;
    }
    return privatelyWithdrawn(named.environment(), named.unknownApp(), withdrawn);
  }

  /** Whether {@code environment}'s withdrawals name {@code label} as a private host. */
  private static boolean privatelyWithdrawn(
      String environment,
      String label,
      Function<String, Map<String, EdgeRoutes.Withdrawn>> withdrawn) {
    Map<String, EdgeRoutes.Withdrawn> absent = withdrawn.apply(environment);
    if (absent == null) {
      return false;
    }
    for (EdgeRoutes.Withdrawn entry : absent.values()) {
      if (entry != null
          && entry.host() != null
          && entry.host().equalsIgnoreCase(label)
          && "private".equals(entry.exposure())) {
        return true;
      }
    }
    return false;
  }

  /**
   * The answer to {@link #withdrawnToPrivateEdge}: {@code 421}, no {@code Retry-After}, and on
   * HTTP/1.x the connection closed behind it (qits-2223).
   *
   * <p><b>Closed, because the connection is the mistake.</b> A keep-alive client would send its
   * next request down the same socket to the same wrong edge, however its resolver answers by then;
   * dropped, it has to dial again and so to resolve again, which is when the tunnel DNS can answer
   * the private address. Vert.x keeps an HTTP/1.1 connection open whatever header the response
   * carries — its keep-alive is decided from the request alone — so {@code Connection: close} only
   * tells the client, and the close after the write is what makes it true.
   *
   * <p><b>HTTP/2 gets the status, then a graceful shutdown.</b> A connection-specific header is
   * malformed there (RFC 9113 §8.2.2), and the connection carries the client's other streams,
   * possibly to names this edge does serve, so it is not torn down. {@link MisdirectedConnections}
   * sends it {@code GOAWAY} once the 421 is out and closes it when its open streams end, as it does
   * after every 421 (qits-2794): a pooled client never reconnected otherwise.
   *
   * <p><b>The principal first.</b> The 421 is logged with whoever the caller is (qits-2795), so a
   * credential is put to the gate's own check before the answer is written; the result goes to the
   * log line and nowhere else. A credential the check refuses, or cannot make, is {@code
   * unverified}, and no claim of it is read.
   */
  private void misdirected(RoutingContext rc, HostEnvironments.Route named) {
    HttpServerRequest request = rc.request();
    Future<String> principal;
    if (!EdgeAuth.carriesCredential(request)) {
      principal = Future.succeededFuture("none");
    } else {
      try {
        principal =
            auth.checkCredential(request)
                .map(
                    problem ->
                        problem == null
                            ? MisdirectedConnections.principal(
                                request.getHeader(HttpHeaders.AUTHORIZATION))
                            : "unverified");
      } catch (RuntimeException failure) {
        principal = Future.succeededFuture("unverified");
      }
    }
    principal.onComplete(
        resolved -> {
          rc.put(
              MisdirectedConnections.PRINCIPAL,
              resolved.succeeded() ? resolved.result() : "unverified");
          writeMisdirected(request, named);
        });
  }

  private void writeMisdirected(HttpServerRequest request, HostEnvironments.Route named) {
    boolean http1 =
        request.version() == HttpVersion.HTTP_1_1 || request.version() == HttpVersion.HTTP_1_0;
    var response =
        request
            .response()
            .setStatusCode(421)
            .putHeader(HttpHeaders.CONTENT_TYPE, "text/plain; charset=utf-8");
    if (http1) {
      response.putHeader(HttpHeaders.CONNECTION, HttpHeaders.CLOSE);
    }
    response
        .end(misdirectedBody(named))
        .onComplete(
            written -> {
              if (http1) {
                request.connection().close();
              }
            });
  }

  /**
   * What a private deployment's name is told on the public edge, with the label laundered exactly
   * as {@link #unknownAppBody} does — it is the first label of a {@code Host} header.
   */
  static String misdirectedBody(HostEnvironments.Route named) {
    String label = named.unknownApp() != null ? named.unknownApp() : named.app();
    return (label != null && HostEnvironments.isLabel(label)
            ? "`" + label + "`"
            : "That first label")
        + " is served only by the private edge, which is reached through the WireGuard tunnel"
        + " (network access). The public zone and the tunnel DNS at 100.96.0.1 both answer this"
        + " name with the tunnel address, so this request reached the public edge on an old or"
        + " filtered answer (a cache, or a router's DNS-rebind protection): retry once the"
        + " resolver answers the tunnel address.\n";
  }

  private void unknownApp(HttpServerRequest request, HostEnvironments.Route route) {
    request
        .response()
        .setStatusCode(404)
        .putHeader(HttpHeaders.CONTENT_TYPE, "text/plain; charset=utf-8")
        .end(unknownAppBody(route, hostEnvironments.apps()));
  }

  /**
   * What an app-shaped name nobody claims is told, with the label echoed only when it IS one.
   *
   * <p><b>The label came off the wire.</b> {@link HostEnvironments} carries it as far as here so
   * the answer can name it, and it is the first label of a {@code Host} header — attacker input,
   * whatever this process does with it. The routing readings do not care, because a label nothing
   * matches is unroutable either way; the ANSWER does, because it is written back to the caller.
   * {@code Host: .prod.example.com} used to produce a sentence about an empty name, and anything
   * else a client could smuggle through the header parser came back verbatim. So it is laundered
   * here on the same rule {@code shortForm}'s label already obeys — echoed when {@link
   * HostEnvironments#isLabel}, described generically otherwise — and the media type stays {@code
   * text/plain}, which is the other half of why this is safe to read in a browser.
   */
  static String unknownAppBody(HostEnvironments.Route route, java.util.Set<String> apps) {
    String label = route.unknownApp();
    return (label != null && HostEnvironments.isLabel(label)
            ? "`" + label + "`"
            : "That first label")
        + " is not an application this edge routes. Configured: "
        + apps
        + (route.project() == null
            ? " — the environment `"
                + route.environment()
                + "` was read from the name and is fine.\n"
            : " — the environment `"
                + route.environment()
                + "` and the project `"
                + route.project()
                + "` were read from the name and are fine.\n");
  }

  /**
   * The name the client asked for. {@code authority()} is the one accessor that answers for
   * HTTP/1.1 and HTTP/2 alike — the second has no Host header, only a {@code :authority}
   * pseudo-header — and it falls back to the raw header for a request that carried neither in a
   * form Vert.x parsed.
   */
  private static String authority(HttpServerRequest request) {
    HostAndPort authority = request.authority();
    return authority != null ? authority.host() : request.getHeader(HttpHeaders.HOST);
  }

  /**
   * The same name with its port, which is what an ORIGIN is built from: a developer's whole
   * platform is one port, so {@code http://ci.dev.localhost:8080} needs the number the request
   * carried.
   */
  private static String authorityWithPort(HttpServerRequest request) {
    HostAndPort authority = request.authority();
    if (authority == null) {
      return request.getHeader(HttpHeaders.HOST);
    }
    return authority.port() < 0 ? authority.host() : authority.host() + ":" + authority.port();
  }

  /**
   * RFC 6455's three conditions: a GET, {@code Upgrade: websocket}, and a {@code Connection} naming
   * the upgrade — a contains rather than an equals, because that header may carry other tokens.
   *
   * <p>Spelled out rather than reusing {@code io.vertx.core.http.impl.HttpUtils}, which is internal
   * API and has moved between Vert.x releases.
   */
  private static boolean isWebSocketUpgrade(HttpServerRequest request) {
    if (request.method() != HttpMethod.GET) {
      return false;
    }
    String upgrade = request.getHeader(HttpHeaders.UPGRADE);
    String connection = request.getHeader(HttpHeaders.CONNECTION);
    return upgrade != null
        && upgrade.equalsIgnoreCase("websocket")
        && connection != null
        && connection.toLowerCase(Locale.ROOT).contains("upgrade");
  }
}
