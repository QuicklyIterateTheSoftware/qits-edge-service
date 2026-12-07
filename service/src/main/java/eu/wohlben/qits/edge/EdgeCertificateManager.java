package eu.wohlben.qits.edge;

import eu.wohlben.qits.edge.acme.AcmeCertificateIssuer;
import eu.wohlben.qits.edge.acme.AuthoritativeDnsPropagation;
import eu.wohlben.qits.edge.acme.CertificateNames;
import eu.wohlben.qits.edge.acme.CertificateRequest;
import eu.wohlben.qits.edge.acme.HetznerBearer;
import eu.wohlben.qits.edge.acme.HetznerDnsChallengeProvider;
import eu.wohlben.qits.edge.acme.PemCertificateStore;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import io.quarkus.scheduler.Scheduled.ConcurrentExecution;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jboss.logging.Logger;

/**
 * Reconciles the one certificate served by the edge; request handling never waits for it.
 *
 * <p>Three inputs decide the names on it: the configured environments, the projects {@link
 * EdgeProjects} has learnt from the log, and the additional names a deployment spells out. Two of
 * them are static and the third moves on its own, which is why this manager has a trigger as well
 * as a schedule — see {@link #requestReconcile()}.
 */
@ApplicationScoped
public class EdgeCertificateManager {

  private static final Logger LOG = Logger.getLogger(EdgeCertificateManager.class);
  private static final URI STAGING =
      URI.create("https://acme-staging-v02.api.letsencrypt.org/directory");
  private static final URI PRODUCTION =
      URI.create("https://acme-v02.api.letsencrypt.org/directory");

  /**
   * The point at which the SAN list is close enough to Let's Encrypt's hard ceiling to say so.
   *
   * <p>Ten names of headroom, which is ten more env-less projects and three more on a
   * two-environment edge. The CAP itself lives in {@code CertificateNames}, which drops whole
   * project tiers past it; this is the line that appears while there is still time to do something
   * other than read the drop after the fact.
   */
  private static final int NAMES_WARNING_THRESHOLD = 90;

  /**
   * The shortest a lost request waits before asking again — see {@link #reArmDelay()}. A second is
   * nothing against an ACME order and is a bound rather than a tuning knob, which is why it is a
   * constant and not a key.
   */
  static final Duration RE_ARM_FLOOR = Duration.ofSeconds(1);

  private final AcmeConfig acme;
  private final EdgeConfig edge;
  private final AcmeLease lease;
  private final EdgeProjects projects;
  private final HetznerAccess hetzner;
  private final PublicCertificateFetch fetch;
  private final AtomicBoolean running = new AtomicBoolean();
  private final AtomicBoolean pending = new AtomicBoolean();

  /** Whether the last pass deferred to qits-certificates, so the line is written once a change. */
  private volatile Boolean deferred;

  /** For a suite: an edge that takes no certificate from qits-certificates. */
  EdgeCertificateManager(
      AcmeConfig acme,
      EdgeConfig edge,
      AcmeLease lease,
      EdgeProjects projects,
      HetznerAccess hetzner) {
    this(acme, edge, lease, projects, hetzner, null);
  }

  @jakarta.inject.Inject
  EdgeCertificateManager(
      AcmeConfig acme,
      EdgeConfig edge,
      AcmeLease lease,
      EdgeProjects projects,
      HetznerAccess hetzner,
      PublicCertificateFetch fetch) {
    this.acme = acme;
    this.edge = edge;
    this.lease = lease;
    this.projects = projects;
    this.hetzner = hetzner;
    this.fetch = fetch;
  }

  void start(@Observes StartupEvent ignored) {
    CompletableFuture.runAsync(this::reconcileSafely);
  }

  /**
   * Asks for a reconcile because the desired name set may have grown, after a debounce.
   *
   * <p><b>Debounced, and that is the whole reason this method exists</b> rather than a direct call.
   * The projection that feeds it is filled by epoch replay, so a fresh edge learns about every
   * project ever created within a second or two: the first announcement would otherwise order a
   * certificate missing all the others, and the correction would spend one of the five duplicate
   * certificates Let's Encrypt allows per week. The first request opens a window of {@link
   * AcmeConfig#reconcileDebounce()}; everything arriving inside it rides the same order.
   *
   * <p><b>It never runs inline.</b> The caller is the event funnel's delivery thread, and the work
   * behind a reconcile is an ACME order with DNS propagation waits in it — minutes, in the worst
   * case, during which no other frame would be delivered. The delayed executor guarantees the
   * separation: this method schedules and returns.
   *
   * <p>The pending flag is cleared before the work rather than after, so a project announced while
   * an order is in flight opens a fresh window instead of being swallowed by the one running.
   *
   * <p><b>A request that loses to a run already in flight RE-ARMS.</b> It used to be dropped, and
   * the boot it was written for is exactly where that cost the most: the startup reconcile holds
   * the guard for as long as an ACME order takes — up to {@link AcmeConfig#dnsTimeout()} — and
   * {@code ProjectSansBootstrap}'s post-catch-up request lands inside that window, so the first
   * certificate carried no project SANs at all until the 12h sweep. The re-arm is bounded by the
   * pending flag rather than a queue: at most one request is ever outstanding, and it retries one
   * window at a time until it actually runs.
   */
  public void requestReconcile() {
    if (!pending.compareAndSet(false, true)) {
      return;
    }
    schedule(acme.reconcileDebounce());
  }

  /**
   * One armed request: wait, clear the flag, and run — or ask again on the retry cadence.
   *
   * <p>The pending flag is re-taken before the next window is opened, so an ordinary request
   * arriving in the meantime is the one that is outstanding and this one stops: the invariant is
   * still "at most one".
   */
  private void schedule(Duration delay) {
    CompletableFuture.runAsync(
        () -> {
          pending.set(false);
          if (reconcileSafely() || !pending.compareAndSet(false, true)) {
            return;
          }
          LOG.infof(
              "a certificate reconcile lost to one already running; asking again in %s",
              reArmDelay());
          schedule(reArmDelay());
        },
        CompletableFuture.delayedExecutor(delay.toMillis(), TimeUnit.MILLISECONDS));
  }

  /**
   * How long a LOST request waits before asking again — the debounce, but never less than {@link
   * #RE_ARM_FLOOR}.
   *
   * <p><b>The floor is on the retry and not on the first fire</b>, because the two are answering
   * different questions. The debounce is how long to collect frames before ordering, and a
   * deployment that wants that at zero is entitled to it. The retry is how often to ask a run that
   * is already in flight whether it has finished, and that run is an ACME order with DNS
   * propagation waits in it — minutes. At a zero debounce the re-arm becomes a spin: measured at
   * ~580,000 re-arms and 4.6 seconds of CPU across a three-second order, with an INFO line each
   * time, and a real 10-minute order would hold a thread at it. The window that is actually
   * configurable is the one that decides when the order is placed; this one only decides how often
   * a waiting request looks up.
   */
  Duration reArmDelay() {
    Duration debounce = acme.reconcileDebounce();
    return debounce.compareTo(RE_ARM_FLOOR) < 0 ? RE_ARM_FLOOR : debounce;
  }

  @Scheduled(every = "12h", concurrentExecution = ConcurrentExecution.SKIP)
  void scheduledReconcile() {
    reconcileSafely();
  }

  /**
   * @return whether this call did the deciding — true when it ran a reconcile, and true for an edge
   *     with no ACME to do, because there is nothing there for a caller to ask again for. False
   *     means only that another thread held the guard, which is the one outcome a debounced request
   *     must not treat as done.
   */
  boolean reconcileSafely() {
    // Two keys decide whether there is anything to do, and the domain is no longer one of them: it
    // is the platform's one stated domain (QITS_DOMAIN) and every deployment has one, so an edge
    // with ACME enabled and a mode has a certificate to own. Reading it is reconcile()'s job.
    if (!acme.enabled() || acme.mode() == AcmeConfig.Mode.OFF) {
      return true;
    }
    if (!running.compareAndSet(false, true)) {
      return false;
    }
    try {
      reconcile();
    } catch (Exception failure) {
      LOG.error(
          "Edge certificate reconciliation failed; the current certificate remains active",
          failure);
    } finally {
      running.set(false);
    }
    return true;
  }

  /**
   * The domain this certificate is ordered for, which is the platform's one stated domain — the
   * same value, normalised the same way, that the router reads every served name against. It was
   * {@code qits.edge.acme.domain}: a second spelling of one fact, and one a deployment could set to
   * something the router disagreed with.
   *
   * <p>Package-visible so the SAN set can be derived without a boot; see {@code AcmeConfigTest}.
   */
  String domain() {
    return EdgeRouter.domain(edge.domain());
  }

  /** Package-visible so {@code EdgeCertificateDebounceTest} can hold the real guard down. */
  void reconcile() throws Exception {
    String domain = domain();
    if (domain.isEmpty()) {
      throw new IllegalStateException(
          "ACME is on but this deployment states no domain: set QITS_DOMAIN.");
    }
    // The writer gate (qits-2784): only the edge on whose network qits-egress' alias resolves
    // orders. The other serves the shared volume, which this one's renewal lands on.
    if (!hetzner.writer()) {
      return;
    }
    // qits-3257 C1: take what qits-certificates holds first, and order nothing while it orders
    // itself. Without an answer from it this edge orders as it always did.
    if (deferToQitsCertificates()) {
      return;
    }
    // Decided per pass: an empty token file refuses here, before anything is ordered. No token is
    // not a refusal — the DNS-01 calls then go through qits-egress with the edge's own bearer.
    HetznerBearer bearer = hetzner.bearer();
    CertificateNames.Names derived =
        CertificateNames.capped(
            domain,
            edge.environments(),
            projects.projects(),
            acme.additionalNames().orElseGet(List::of));
    Set<String> desired = derived.names();
    if (!derived.droppedProjects().isEmpty()) {
      // ERROR, on EVERY reconcile, for as long as anything is dropped: this is the alarm. The
      // certificate is orderable and renewable, and some project's names are not on it — a
      // condition nothing else in the platform will ever surface, because every name that IS on
      // the certificate keeps working perfectly.
      LOG.errorf(
          "The edge certificate cannot carry every project: %d of %d project(s) are left off it to"
              + " stay inside Let's Encrypt's %d names, and their hosts will fail the TLS"
              + " handshake. Dropped: %s. The remedy is fewer environments on this domain or a"
              + " second certificate; a project costs 1 name, and 1 + %d when it supports"
              + " environments.",
          derived.droppedProjects().size(),
          projects.slugs().size(),
          CertificateNames.MAX_SANS,
          String.join(", ", derived.droppedProjects()),
          edge.environments().size());
    }
    if (desired.size() > NAMES_WARNING_THRESHOLD) {
      LOG.warnf(
          "The edge certificate is at %d of the %d names Let's Encrypt issues per certificate;"
              + " %d project(s) across %d environment(s) is what the project tiers cost. Past the"
              + " ceiling whole projects are left off the certificate, and their hosts fail the"
              + " TLS handshake.",
          desired.size(),
          CertificateNames.MAX_SANS,
          projects.slugs().size(),
          edge.environments().size());
    }
    PemCertificateStore store = new PemCertificateStore(acme.directory());
    if (!due(store, desired, true)) {
      return;
    }
    boolean ordered =
        orderOnce(
            lease,
            ACME_LEASE,
            // Read again under the lease: the other writing edge may have installed a certificate
            // while this one waited, and then there is nothing left to order (qits-2784).
            () -> due(store, desired, false),
            () -> {
              URI directory = acme.mode() == AcmeConfig.Mode.PRODUCTION ? PRODUCTION : STAGING;
              String email = acme.email().map(String::strip).orElse("hostmaster@" + domain);
              var issuer =
                  new AcmeCertificateIssuer(
                      new HetznerDnsChallengeProvider(hetzner.route(bearer), domain),
                      new AuthoritativeDnsPropagation(),
                      store);
              issuer.issue(
                  new CertificateRequest(
                      directory,
                      email,
                      desired,
                      acme.directory()
                          .resolve("acme")
                          .resolve(acme.mode().name().toLowerCase(Locale.ROOT)),
                      acme.dnsTimeout()));
              LOG.infof(
                  "%s installed a new %s edge certificate for %d names on the shared volume",
                  EDGE_NAME, acme.mode(), desired.size());
            });
    if (!ordered) {
      LOG.debug("no certificate was ordered by this pass");
    }
  }

  /**
   * Installs qits-certificates' certificate when it is newer ({@link PublicCertificateFetch}), and
   * answers whether qits-certificates orders the certificate itself, so this edge must not: two
   * writers would order the same names twice against Let's Encrypt's limit of 5 duplicates a week.
   * One INFO line whenever the answer changes.
   */
  boolean deferToQitsCertificates() {
    if (fetch == null || !fetch.enabled()) {
      return false;
    }
    fetch.passSafely();
    boolean now = fetch.qitsCertificatesOrders();
    Boolean before = deferred;
    if (before == null || before != now) {
      deferred = now;
      LOG.info(
          now
              ? "qits-certificates orders the public certificate (writer mode): this edge orders"
                  + " nothing and installs what qits-certificates holds"
              : "qits-certificates does not order the public certificate (follower, or not"
                  + " reachable): this edge orders when the certificate is due");
    }
    return now;
  }

  /** How long one order holds both leases: an order's DNS waits, with room. */
  static final Duration ACME_LEASE = Duration.ofMinutes(30);

  /** Which edge this is, as the deployer names it: logged beside every installed certificate. */
  private static final String EDGE_NAME =
      java.util.Optional.ofNullable(System.getenv("QITS_APPLICATION")).orElse("qits-edge");

  /** One order's work, which may throw. */
  interface Order {
    void place() throws Exception;
  }

  /**
   * Places {@code order} under {@code lease} if {@code stillDue} still says so once the lease is
   * held (qits-2784). Two writing edges that both found the certificate due order once: the second
   * waits for the lease, reads the renewal decision again, and finds the first one's certificate.
   *
   * @return whether the order was placed
   */
  static boolean orderOnce(
      AcmeLease lease, Duration span, java.util.concurrent.Callable<Boolean> stillDue, Order order)
      throws Exception {
    if (!lease.acquire(span)) {
      LOG.info("Another edge task owns certificate reconciliation");
      return false;
    }
    try {
      if (!stillDue.call()) {
        LOG.info(
            "The edge certificate became current while this edge waited for the lease; nothing is"
                + " ordered");
        return false;
      }
      order.place();
      return true;
    } finally {
      lease.release();
    }
  }

  /** Whether a certificate is to be ordered, read off the store now; {@code say} logs why not. */
  private boolean due(PemCertificateStore store, Set<String> desired, boolean say)
      throws Exception {
    var current = store.current();
    boolean staging =
        current
            .map(value -> value.issuer().toUpperCase(Locale.ROOT).contains("STAGING"))
            .orElse(false);
    boolean production =
        current
            .map(value -> value.issuer().toUpperCase(Locale.ROOT))
            .map(issuer -> !issuer.contains("STAGING") && issuer.contains("LET'S ENCRYPT"))
            .orElse(false);
    if (acme.mode() == AcmeConfig.Mode.STAGING && production) {
      if (say) {
        LOG.info("Keeping the production edge certificate while ACME mode is staging");
      }
      return false;
    }
    boolean due =
        current.isEmpty()
            || !current.orElseThrow().dnsNames().containsAll(desired)
            || current.orElseThrow().expiresAt().isBefore(Instant.now().plus(acme.renewBefore()))
            || (acme.mode() == AcmeConfig.Mode.PRODUCTION && staging);
    if (!due && say) {
      LOG.infof(
          "Edge certificate is current: %s, %d names, expires %s",
          acme.mode(), desired.size(), current.orElseThrow().expiresAt());
    }
    return due;
  }
}
