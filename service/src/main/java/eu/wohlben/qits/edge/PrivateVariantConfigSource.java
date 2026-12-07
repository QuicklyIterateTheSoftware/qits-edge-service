package eu.wohlben.qits.edge;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import org.eclipse.microprofile.config.spi.ConfigSource;

/**
 * Everything the private edge is, derived from one fact: {@code QITS_VARIANT=private}, which
 * qits-deployments injects into a variant's container (epic qits-1976). A main deployment has no
 * {@code QITS_VARIANT}, and then this source is empty and the edge is exactly the public one,
 * unless it is the seed edge (see below).
 *
 * <p><b>Why a source and not deployment settings.</b> The private edge's values are code, not
 * per-install configuration: its class, its tunnel, its listener, its ports and the certificate it
 * serves follow from being the private variant, and settings would be a second place to get them
 * wrong (owner ruling, 2026-11-09).
 *
 * <p><b>Ordinal 275</b>: above {@code application.properties} (250), so it beats a {@code %prod}
 * line there too — SmallRye prefers an unprofiled value from a higher-ordinal source over a
 * profiled one from a lower — and below environment variables (300), so an operator can still
 * override any single value.
 *
 * <p><b>The private edge may write</b> (qits-2784): it states no {@code qits.edge.acme.enabled}, so
 * {@code application.properties}' {@code %prod} true and production mode apply, and its host
 * records are on by default. Whether it actually writes DNS and orders certificates is the writer
 * gate's, {@link HetznerAccess#writer()}: only while qits-egress' alias resolves on qits-private,
 * which is after qits-2745. Its certificate lands on the shared {@code qits-edge-letsencrypt}
 * volume, which it mounts read-write, under the volume's ACME lease ({@link AcmeLease}). The
 * OVERLAY edge never writes: its map states {@code qits.edge.acme.enabled=false} and {@code
 * qits.edge.dns.records.enabled=false}, and it mounts the volume read-only.
 *
 * <p><b>Read at runtime, every time.</b> Registered through {@code
 * META-INF/services/org.eclipse.microprofile.config.spi.ConfigSource}, which Quarkus discovers at
 * build time and instantiates in the native image too; the variable is read in each call and never
 * cached, so whatever the image build saw (no {@code QITS_VARIANT}) cannot leak into the running
 * process. It is deliberately not {@code @StaticInitSafe}.
 *
 * <p><b>The drain is application.properties' 9m30s on both variants</b> since edge release 2
 * (qits-3259 T4.2). The private edge used to update stop-first, because of its host-mode WireGuard
 * port, and so bounded its drain at 30s. qits-gateway holds that port now, so the private edge
 * updates start-first like the overlay edge, and its successor serves while it drains.
 *
 * <p><b>No tunnel on either variant</b> (qits-3259 T4.2). {@code qits.edge.wireguard.enabled} is
 * false for both: qits-gateway terminates WireGuard. The private edge keeps the tunnel VIEW on
 * 5300, which answers a routed name with the configured {@code qits.edge.wireguard.address}
 * (100.96.0.1), because the gateway forwards a peer's DNS there while {@code <env>-qits-dns} does
 * not resolve.
 *
 * <p><b>The overlay variant, {@code QITS_VARIANT=overlay}</b> (qits-2304): qits-edge-overlay, the
 * edge that serves {@code qits-private} alone — DNS and HTTP for the containers on that overlay
 * ({@code .config/qits/deployments.overlay.yml}). Its values are the private ones ({@link
 * #OVERLAY}) but these: no tunnel view, and qits-observability by its public name. It adds {@code
 * qits.edge.acme.enabled=false} and {@code qits.edge.dns.records.enabled=false}, because it is
 * never a writer (qits-2784), and {@code qits.edge.dns.service-alias}, its own wire alias, which
 * {@code TunnelDns} resolves to the swarm VIP it answers routed names with, so a caller survives
 * the task it asked being replaced. Since qits-2816 it also dials qits-certificates' two doors by
 * wire alias, because it is the resolver edge and a private name resolves for it to the tunnel
 * address. The source is one class answering per variant rather than two, because the two maps
 * differ in a handful of lines and must not drift apart in the others.
 *
 * <p><b>Who reads qits-events</b> (qits-2773). {@code application.properties} turns the bus off for
 * the deployed public edge ({@code %prod.qits.eventstream.enabled=false}, catch-up not required):
 * it writes nothing and applies nothing, so it routes on its persisted projections. Both variant
 * maps turn it back on, because the overlay edge routes every private name on the project tiers and
 * the private edge writes DNS and the certificate from the projects and the tunnel address. The
 * third map, {@link #SEED}, is the bootstrap's seed edge: a main deployment with no {@code
 * QITS_VARIANT} but a Hetzner token ({@code QITS_EDGE_ACME_HETZNER_TOKEN_FILE} or {@code
 * QITS_DNS_HETZNER_TOKEN}), so a writer in direct mode, which needs {@code ProjectCreated(qits)}
 * for its first certificate. So reading events follows being a writer, not being the main
 * deployment, and there is no new setting. The same test keeps the seed edge SERVING (qits-3262):
 * {@code qits.edge.public.enabled=true} beats {@code application.properties}' {@code %prod} false,
 * which strips the deployed public edge. Both variables are read per call, like {@code
 * QITS_VARIANT}.
 */
public class PrivateVariantConfigSource implements ConfigSource {

  /** The variable qits-deployments sets on a variant's container. */
  static final String VARIANT = "QITS_VARIANT";

  /** The private edge's variant: the tunnel, and the overlay beside it. */
  static final String PRIVATE = "private";

  /** The overlay edge's variant: {@code qits-private} alone, no tunnel (qits-2304). */
  static final String OVERLAY_VARIANT = "overlay";

  /** The seed edge's token variables: either, non-blank and with no variant, is the seed edge. */
  static final String ACME_TOKEN_FILE = "QITS_EDGE_ACME_HETZNER_TOKEN_FILE";

  static final String DNS_TOKEN = "QITS_DNS_HETZNER_TOKEN";

  /**
   * DNS forward mode for the private edge (qits-3256): a setting of qits-edge that {@code
   * deployments.private.yml} inherits, such as {@code dev-qits-dns:5300}, the tunnel view. Blank,
   * unset or {@code off}: no forward mode.
   */
  static final String PRIVATE_FORWARD_TO = "QITS_EDGE_PRIVATE_DNS_FORWARD_TO";

  /**
   * DNS forward mode for the overlay edge (qits-3256): a setting of qits-edge that {@code
   * deployments.overlay.yml} inherits, such as {@code dev-qits-dns:53}, the overlay view. Blank,
   * unset or {@code off}: no forward mode.
   */
  static final String OVERLAY_FORWARD_TO = "QITS_EDGE_OVERLAY_DNS_FORWARD_TO";

  /** The stored value that means no forward mode: a setting cannot be stored empty. */
  static final String FORWARD_OFF = "off";

  /** The key both variables set, read by {@code TunnelDnsConfig#forwardTo()}. */
  static final String FORWARD_TO_KEY = "qits.edge.dns.forward-to";

  static final int ORDINAL = 275;

  /** The private edge's values, in the order they are documented in README.md. */
  static final Map<String, String> VALUES;

  /**
   * The overlay edge's values: the private edge's, but the tunnel, listener and drain (qits-2304).
   */
  static final Map<String, String> OVERLAY;

  /**
   * The seed edge's values: a main deployment that writes, so reads qits-events (qits-2773),
   * exports its telemetry directly (qits-2774), and still serves publicly, which the deployed
   * public edge no longer does (qits-3262).
   */
  static final Map<String, String> SEED;

  static {
    Map<String, String> values = new LinkedHashMap<>();
    values.put("qits.edge.exposure", "private");
    // Reads qits-events, which application.properties turns off for the public edge (qits-2773).
    values.put("qits.eventstream.enabled", "true");
    values.put("qits.edge.catchup.required", "true");
    // NO TUNNEL since edge release 2 (qits-3259 T4.2): qits-gateway holds UDP 47812 and the
    // WireGuard device. No wg0, no UAPI dial, no PrivateEdgeAnnounced (the announcer is gated on
    // this switch) and no forwarding guard. The key stays on the volume for the gateway to import
    // and for the way back (README, "The private edge behind the gateway").
    values.put("qits.edge.wireguard.enabled", "false");
    values.put("qits.edge.dns.enabled", "true");
    values.put("qits.edge.dns.overlay-cidr", "10.231.0.0/20");
    // The tunnel view (qits-3259): what the gateway forwards a peer's 100.96.0.1:53 to while
    // <env>-qits-dns does not resolve. Routed names answer the tunnel address, not the local one.
    values.put("qits.edge.dns.tunnel-view-port", "5300");
    // The overlay alone: with no wg0 there is no local address in 100.96.0.0/24, and the gateway
    // dials this edge from its own qits-private address (qits-3259 T4.2).
    values.put("qits.edge.listen.allowed-local-cidrs", "10.231.0.0/20");
    // A PUBLIC NAME, not the internal wire alias application.properties states for a main
    // deployment: this edge left qits-net (epic qits-2174, qits-2188), so dialling
    // qits-observability by its `<env>-qits-<app>:8080` alias would reach a network it is no
    // longer on. Each is a peer this edge calls over qits-private or the WireGuard tunnel like any
    // other client, through the apex the public edge routes. `${QITS_DOMAIN}` is expanded by
    // SmallRye at lookup time like any other source's value; an operator's explicit
    // QITS_EDGE_IDP_DIAL_URL/QITS_EVENTS_URL/QITS_OBSERVABILITY_URL (ordinal 300) still wins over
    // this source's 275.
    // Except idp, BY ITS WIRE ALIAS (qits-2829), which resolves on qits-private while idp is `both`
    // or private. Its public name would be the private edge itself once idp is private, which
    // serves idp only with a route table, and fetching that table needs an idp token: a cold start
    // of both private edges would wait for itself. idp answers discovery with a jwks_uri for the
    // name it was asked on, so the key set is read on the alias too.
    values.put("qits.edge.idp.dial-url", "http://${QITS_ENVIRONMENT:dev}-qits-idp:8080/idp");
    // qits-events BY ITS WIRE ALIAS too (qits-2739), which resolves on qits-private while events
    // is `both` or private. Its public name would be the private edge itself once events is
    // private: a catch-up through the edge it is holding back.
    values.put("qits.events.url", "http://${QITS_ENVIRONMENT:dev}-qits-events:8080");
    values.put("qits.observability.url", "https://observability.qits.${QITS_DOMAIN}");
    // The direct export with a bearer, which application.properties replaces under %prod for the
    // public edge with its loopback buffer (qits-2774).
    values.put("qits.telemetry.endpoint", "${qits.observability.url}/observability/api/otel");
    values.put("qits.telemetry.bearer.enabled", "true");
    // NO PULL from the public edge's host any more (qits-3262): the public edge is stripped and
    // serves nothing, so there is nothing of interest in its buffer. qits.edge.telemetry.pull-url
    // stays a key an operator may set.
    // The deployer's door the private edge fetches its route table from at start (epic qits-2174),
    // and the PUBLIC table from on every host-records pass (qits-2784): both are on qits-private,
    // so
    // the internal alias is the right address here. The public edge states no url and never
    // fetches.
    values.put("qits.edge.routes.url", "http://${QITS_ENVIRONMENT:dev}-qits-deployments:8080");
    // qits-trust-core's two pollers, ON for the edges on qits-private alone (qits-2816). The public
    // edge turns both off in application.properties: it sits on qits-net, where no private host is
    // reachable, and qits-certificates is private (qits-2746). Its one consumer, the Hetzner path
    // by certificate (HetznerAccess), is the writer's, and the writer is this edge.
    values.put("qits.trust.enabled", "true");
    values.put("qits.workload-certificate.enabled", "true");
    values.put("quarkus.http.port", "80");
    values.put("quarkus.http.ssl-port", "443");
    // The public edge's own TLS settings, QUARKUS_TLS_KEY_STORE_PEM_ACME_CERT/_KEY and
    // QUARKUS_TLS_RELOAD_PERIOD: the default TLS configuration's PEM pair named `acme`, which the
    // HTTP server uses because it names no tls-configuration-name. The files are on the shared
    // letsencrypt volume, renewed by whichever edge writes (qits-2784); the reload follows either.
    values.put(
        "quarkus.tls.key-store.pem.acme.cert", "/work/.letsencrypt/current/lets-encrypt.crt");
    values.put("quarkus.tls.key-store.pem.acme.key", "/work/.letsencrypt/current/lets-encrypt.key");
    values.put("quarkus.tls.reload-period", "1m");
    // NO quarkus.shutdown.timeout since edge release 2 (qits-3259 T4.2): without the host-mode
    // port this edge updates START-first, so its successor serves while it drains, and
    // application.properties' 9m30s stands, as on the overlay edge. deployments.private.yml's 10m
    // stop_grace_period covers it and the 10s linger.
    Map<String, String> shared = new LinkedHashMap<>(values);

    // THE PRIVATE EDGE ALONE from here on.
    // Its own wire alias (qits-3259 T4.2): start-first replaces the task that answered a caller,
    // so a routed name asked on an overlay socket answers the service VIP, as on the overlay edge.
    values.put(
        "qits.edge.dns.service-alias",
        "${QITS_ENVIRONMENT:dev}-${QITS_APPLICATION:qits-edge-private}");
    // qits-certificates and qits-observability BY WIRE ALIAS (qits-3259 T4.2). Their public
    // names resolve to 100.96.0.1, which was this edge's own wg0 and is now the gateway's: dialled
    // from here, it would leave through the host's tunnel and come back through the gateway to
    // this very edge.
    values.put("qits.observability.url", "http://${QITS_ENVIRONMENT:dev}-qits-observability:8080");
    values.put(
        "qits.trust.anchors-url",
        "http://${QITS_ENVIRONMENT:dev}-qits-certificates:8080/certificates/api/anchors");
    values.put(
        "qits.workload-certificate.url",
        "http://${QITS_ENVIRONMENT:dev}-qits-certificates:8080/certificates/api/workload-certificates");
    // It takes the public certificate from qits-certificates and installs it on the shared volume,
    // the one edge that mounts it read-write (qits-3257 C1, PublicCertificateFetch). Whether it
    // still ORDERS is qits.edge.acme.enabled, the inherited setting QITS_EDGE_ACME_ENABLED.
    values.put("qits.edge.certificates.fetch-enabled", "true");
    VALUES = Collections.unmodifiableMap(values);

    Map<String, String> overlay = shared;
    // No tunnel view: no peer's query is ever forwarded to this edge (qits-3259).
    overlay.remove("qits.edge.dns.tunnel-view-port");
    // Never a writer (qits-2784): it mounts the letsencrypt volume read-only and holds no grant.
    overlay.put("qits.edge.acme.enabled", "false");
    overlay.put("qits.edge.dns.records.enabled", "false");
    // Its own wire alias on qits-private, `<env>-<application>` as the deployer composes it:
    // resolved
    // through this container's resolver, it is the service's VIP, which outlives every task behind
    // it
    // (TunnelDns.ServiceAddress). QITS_APPLICATION is the deployer's; the fallback is the name
    // deployments.overlay.yml declares.
    overlay.put(
        "qits.edge.dns.service-alias",
        "${QITS_ENVIRONMENT:dev}-${QITS_APPLICATION:qits-edge-overlay}");
    // qits-certificates BY ITS WIRE ALIAS (qits-2816), as qits.edge.routes.url names the deployer.
    // This edge is the resolver every other container on qits-private asks, so the public name it
    // would dial resolves for it through its container's resolver, i.e. public DNS, to 100.96.0.1:
    // the tunnel address, which exists only in qits-edge-private's netns, and the connect times
    // out. The alias is the hop this edge's own router takes to that upstream for every other
    // caller, and qits-certificates validates the bearer itself. The private edge dials it by
    // alias too since its wg0 is gone (qits-3259 T4.2). Any other private host this edge ever dials
    // goes the same way; idp and qits-events go by alias on both variants (qits-2829, qits-2739),
    // and qits-observability stays on its public name here.
    overlay.put(
        "qits.trust.anchors-url",
        "http://${QITS_ENVIRONMENT:dev}-qits-certificates:8080/certificates/api/anchors");
    overlay.put(
        "qits.workload-certificate.url",
        "http://${QITS_ENVIRONMENT:dev}-qits-certificates:8080/certificates/api/workload-certificates");
    OVERLAY = Collections.unmodifiableMap(overlay);

    Map<String, String> seed = new LinkedHashMap<>();
    // The seed edge still serves publicly (qits-3262): registry and idp from code, and a route
    // table, on a cold boot. application.properties' %prod strips the deployed public edge.
    seed.put("qits.edge.public.enabled", "true");
    seed.put("qits.eventstream.enabled", "true");
    seed.put("qits.edge.catchup.required", "true");
    // The seed edge exports directly, as before qits-2774: at bootstrap there is no private edge
    // to pull a buffer, and qits-observability is on qits-net beside it.
    seed.put("qits.telemetry.endpoint", "${qits.observability.url}/observability/api/otel");
    seed.put("qits.telemetry.bearer.enabled", "true");
    SEED = Collections.unmodifiableMap(seed);
  }

  private final Function<String, String> env;

  /** The source Quarkus instantiates: it reads the process environment. */
  public PrivateVariantConfigSource() {
    this((Function<String, String>) System::getenv);
  }

  /** Reads every variable through {@code env}, per call. */
  PrivateVariantConfigSource(Function<String, String> env) {
    this.env = env;
  }

  /** A source with this variant and no token, for a test. */
  PrivateVariantConfigSource(Supplier<String> variant) {
    this(name -> VARIANT.equals(name) ? variant.get() : null);
  }

  /** The values for the variant this process is now, or none: read afresh on every call. */
  private Map<String, String> values() {
    String value = env.apply(VARIANT);
    if (value == null) {
      return seed() ? SEED : Map.of();
    }
    return switch (value.strip()) {
      case PRIVATE -> withForwardTo(VALUES, PRIVATE_FORWARD_TO);
      case OVERLAY_VARIANT -> withForwardTo(OVERLAY, OVERLAY_FORWARD_TO);
      default -> Map.of();
    };
  }

  /**
   * {@code values} plus {@code qits.edge.dns.forward-to} from the variant's own variable
   * (qits-3256), when that is not blank. A variant has no settings of its own, and the two variants
   * need different targets (5300 and 53), so each reads a name of its own that it inherits from
   * qits-edge. Blank or the word {@code off}: {@code values} unchanged, so the edge answers itself.
   * The word exists because qits-deployments stores no empty setting, and refuses a variant whose
   * inherited key has no row.
   */
  private Map<String, String> withForwardTo(Map<String, String> values, String variable) {
    String target = env.apply(variable);
    if (blank(target) || FORWARD_OFF.equalsIgnoreCase(target.strip())) {
      return values;
    }
    Map<String, String> forwarding = new LinkedHashMap<>(values);
    forwarding.put(FORWARD_TO_KEY, target.strip());
    return Collections.unmodifiableMap(forwarding);
  }

  /** Whether this main deployment holds a Hetzner token, i.e. is the bootstrap's seed edge. */
  private boolean seed() {
    return !blank(env.apply(ACME_TOKEN_FILE)) || !blank(env.apply(DNS_TOKEN));
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }

  @Override
  public Map<String, String> getProperties() {
    return values();
  }

  @Override
  public Set<String> getPropertyNames() {
    return values().keySet();
  }

  @Override
  public String getValue(String propertyName) {
    return values().get(propertyName);
  }

  @Override
  public String getName() {
    return "qits-edge variant (QITS_VARIANT=private or overlay, or the seed edge)";
  }

  @Override
  public int getOrdinal() {
    return ORDINAL;
  }
}
