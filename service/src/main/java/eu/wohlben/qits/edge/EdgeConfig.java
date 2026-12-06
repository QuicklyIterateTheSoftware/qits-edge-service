package eu.wohlben.qits.edge;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import io.smallrye.config.WithName;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The edge's whole configuration surface: which environments exist and which one is the fallback.
 * The platform's own app vhosts are not configuration; they are {@link PlatformApps}.
 *
 * <p>There is no route table and no path knowledge here, deliberately. The edge demultiplexes by
 * <b>host name</b> only — an environment name, and since the ingress campaign an optional
 * application name in front of it. Deployment events own environment-vhost paths; {@link
 * PlatformApps} maps a whole platform NAME to a whole service, never a path to one.
 *
 * <p>Every upstream is derived from configuration and code ONLY. No part of a request selects a
 * host or a port: the Host name picks an environment out of a fixed list, and a name that is not in
 * the list picks the default. That is the SSRF guard, and it is why {@link #environments()} is a
 * list rather than a pattern the request could satisfy.
 *
 * <p>Since config sources include environment variables, a deployment declares all of it without a
 * file:
 *
 * <pre>
 * QITS_DOMAIN=wohlben.eu
 * QITS_EDGE_ENVIRONMENTS=prod,dev
 * QITS_EDGE_DEFAULT_ENVIRONMENT=prod
 * </pre>
 */
@ConfigMapping(prefix = "qits.edge")
public interface EdgeConfig {

  /**
   * <b>The one domain this platform states about itself</b>, and the primitive every composed name
   * here is built from: {@code wohlben.eu}, {@code localhost}.
   *
   * <p>It is a DEPLOYMENT fact of the estate rather than of this service, so it is injected under
   * the platform's own spelling — {@code QITS_DOMAIN}, beside {@code QITS_ENVIRONMENT}, written by
   * qits-deployments into every container — and {@code application.properties} maps that name onto
   * this key. One fact, stated once: the certificate's domain, the grammar every Host is read
   * against, the browser return authorities and the canonical origin are all THIS value, and none
   * of them is configured beside it. {@code QITS_EDGE_ACME_DOMAIN} and {@code
   * QITS_EDGE_SESSIONS_CANONICAL_ORIGIN} were the same fact under two more names and are gone.
   *
   * <p>It cannot be derived from a host name — {@code example.co.uk} is two labels of domain and
   * {@code localhost} is one — which is why it is stated at all.
   *
   * <p>The default is the local one, so a clone with no environment at all serves {@code
   * *.localhost:8080} exactly as it did.
   */
  @WithDefault("localhost")
  String domain();

  /**
   * The environments this edge can reach, by name. A Host name resolves to one of these or to
   * {@link #defaultEnvironment()}; nothing else is routable.
   *
   * <p>A name becomes a DNS label in an upstream host, so it is checked at startup against the
   * label charset — a name that could not be resolved is a configuration error worth failing on
   * rather than a 502 per request.
   */
  @WithDefault("prod")
  List<String> environments();

  /**
   * Where the apex domain and every unmatched Host name go. It must be one of {@link
   * #environments()}; a default naming an environment the edge cannot reach fails startup, because
   * the alternative is an edge that answers most of its traffic with a connection error.
   */
  @WithDefault("prod")
  String defaultEnvironment();

  /**
   * Which deployments this edge serves, {@code QITS_EDGE_EXPOSURE} — see {@link ExposureClass}.
   * {@code public} is the edge every installation had before epic qits-1976; {@code private} is the
   * second deployment of the same image, behind the WireGuard tunnel.
   */
  @WithDefault("public")
  ExposureClass exposure();

  /** Which connections the listener accepts at all — see {@link ListenerAllowList}. */
  Listen listen();

  /** What the public edge still serves, {@code qits.edge.public.*} (qits-3262). */
  @WithName("public")
  PublicEdge publicEdge();

  interface PublicEdge {

    /**
     * Whether a {@code public} edge serves at all, {@code QITS_EDGE_PUBLIC_ENABLED} (qits-3262):
     * the {@link PlatformApps} labels from code, and a route table pushed by qits-deployments. True
     * by default, but {@code false} under {@code %prod}: the deployed {@code qits-edge} is
     * stripped, because nothing public goes through it any more and qits-public takes the public
     * host. The bootstrap's seed edge gets {@code true} from {@link
     * PrivateVariantConfigSource#SEED}, because it still serves {@code registry} and {@code idp}
     * publicly on a cold boot. A private edge never reads it.
     */
    @WithDefault("true")
    boolean enabled();
  }

  interface Listen {

    /**
     * The local addresses a connection may arrive on, as CIDR blocks. Absent or empty accepts every
     * connection; set, a connection outside them is closed before routing, and the loopback is
     * always added. The private edge states {@code 100.96.0.0/24,10.231.0.0/20}.
     */
    Optional<List<String>> allowedLocalCidrs();
  }

  /** The public zone's own facts, {@code qits.edge.dns.*} — see {@link PublicDns}. */
  PublicDns dns();

  /**
   * What the public edge needs to write every public name into its DNS zone (qits-2292) — see
   * {@link HostRecords}. It shares the {@code qits.edge.dns} prefix with the private edge's tunnel
   * responder ({@code TunnelDnsConfig}), and the two never read each other's keys.
   */
  interface PublicDns {

    /**
     * The node's public address, {@code QITS_EDGE_DNS_NODE_ADDRESS}: a comma-separated list of IPv4
     * and IPv6 literals, {@code 46.224.171.33} on the estate. The edge writes it as the {@code A}
     * (and {@code AAAA}) records of {@code node.<domain>} and of the apex, and every public host
     * becomes a {@code CNAME} to {@code node.<domain>.}.
     *
     * <p>It is the bootstrap's input ({@code qits-bootstrap-cli --public-ip}, which sets it through
     * the deployment settings beside the Hetzner token, qits-2293), never looked up or derived.
     * Absent or empty, the edge writes and deletes no public record and says so once at INFO; the
     * private records keep working without it.
     */
    Optional<List<String>> nodeAddress();

    /** {@code qits.edge.dns.records.*}: whether this edge may write host records at all. */
    Records records();

    interface Records {

      /**
       * Off, this edge never writes host records, whoever can reach qits-egress (qits-2784): the
       * overlay edge, which is never a writer, and an operator's kill switch on the public edge
       * ({@code QITS_EDGE_DNS_RECORDS_ENABLED=false}). On, the default, {@link
       * HetznerAccess#writer()} decides.
       */
      @WithDefault("true")
      boolean enabled();
    }
  }

  /** The private edge's per-request line — see {@link eu.wohlben.qits.edge.PeerLog}. */
  PeerLogConfig peerLog();

  interface PeerLogConfig {

    /**
     * The private overlay, {@code qits-private}: a remote inside it is logged as {@code
     * peer=overlay}. It is the same block the private edge's allow-list admits.
     */
    @WithDefault("10.231.0.0/20")
    String overlayCidr();
  }

  /**
   * Address overrides for the platform's own app vhosts, keyed by the {@code $app} label. Which
   * labels exist, and where each one goes, is NOT here: it is {@link PlatformApps}, in code,
   * because every platform application answers at {@code <env>-<application>} and that is not
   * something a deployment decides.
   *
   * <p>What is left is {@link App#hosts()}: a fixed {@code host:port} for one label in one
   * environment, for a developer's local process and for this repository's own suites, whose
   * stand-ins listen on {@code 127.0.0.1}. A live deployment sets none. A key naming a label that
   * is not a platform app fails startup — an override cannot add a vhost.
   */
  Map<String, App> apps();

  /**
   * The route table qits-deployments pushes (epic qits-2174) — see {@link RouteTableRoute} and
   * {@link RouteTables}.
   */
  Routes routes();

  interface Routes {

    /**
     * The one idp client allowed to push a table: the {@code azp} a {@code PUT /edge-route-table}
     * bearer must carry. The deployer's own client id, which is its wire alias in this edge's
     * environment.
     */
    @WithDefault("${QITS_ENVIRONMENT:dev}-qits-deployments")
    String publisher();

    /**
     * Where the private edge fetches its table at start, {@code http://<env>-qits-deployments:8080}
     * — set by {@link PrivateVariantConfigSource} and nowhere else. Absent on the public edge,
     * which never fetches: it is not on the deployer's network.
     */
    Optional<String> url();
  }

  /** The public edge's telemetry, held for the private edge to pull (qits-2774). */
  Telemetry telemetry();

  interface Telemetry {

    /** The public edge's buffer cap: the oldest batches are dropped beyond it. */
    @WithDefault("16777216")
    long bufferBytes();

    /**
     * Where an edge pulls the public edge's batches from. No variant sets it since qits-3262: the
     * public edge is stripped, so the private edge no longer pulls from {@code node.<domain>}.
     * Absent, nothing pulls.
     */
    Optional<String> pullUrl();

    /**
     * The one idp client allowed to pull: the {@code sub} a {@code GET /edge-telemetry} bearer must
     * carry, the private edge's own client. A pull deletes what it acknowledges, so no other
     * service may make one.
     */
    @WithDefault("${QITS_ENVIRONMENT:dev}-qits-edge-private")
    String puller();

    /** How long the puller waits between pulls that found the buffer drained. */
    @WithDefault("PT5S")
    Duration pullInterval();

    /** The bytes one pull asks for at most. */
    @WithDefault("4194304")
    long pullBytes();
  }

  /**
   * The startup catch-ups that read the project and WireGuard-peer projections to qits-events' head
   * ({@link ProjectSansBootstrap}, {@code wireguard.LivePeers}).
   */
  Catchup catchup();

  interface Catchup {

    /** False only in deliberately offline test/dev setups. */
    @WithDefault("true")
    boolean required();

    /** Delay between unsuccessful reads of qits-events while a projection is behind. */
    @WithDefault("PT1S")
    Duration retry();
  }

  /** What the process does once the HTTP drain is over (qits-1170). */
  Shutdown shutdown();

  interface Shutdown {

    /**
     * How long {@link ShutdownLinger} keeps the process alive after the drain, so the kernel can
     * send what the last responses queued. Zero exits at once.
     */
    @WithDefault("PT10S")
    Duration linger();
  }

  /** One platform app label's overrides. */
  interface App {

    /**
     * Per-environment address overrides, {@code qits.edge.apps.<app>.hosts.<env> = host} or {@code
     * host:port}. It exists for a developer's local process and for this repository's test suites;
     * a stale override sends a whole tier's traffic to the wrong process, which is why a live
     * deployment carries none.
     */
    Map<String, String> hosts();
  }
}
