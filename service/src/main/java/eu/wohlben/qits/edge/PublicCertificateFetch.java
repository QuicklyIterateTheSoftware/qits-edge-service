package eu.wohlben.qits.edge;

import eu.wohlben.qits.edge.acme.PemCertificateStore;
import eu.wohlben.qits.trust.PlatformTrust;
import io.quarkus.oidc.client.OidcClients;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.vertx.core.json.JsonObject;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.CertPathValidator;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXParameters;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import org.jboss.logging.Logger;

/**
 * The private edge takes the public certificate from qits-certificates (qits-3257 C1) and installs
 * it on the shared {@code qits-edge-letsencrypt} volume, where every edge, qits-certificates' own
 * follower import and every {@code tls: wildcard} service read it. Quarkus' TLS registry reloads
 * the files within a minute, as it does after an ACME order.
 *
 * <p><b>What it asks.</b> {@code GET ${qits.edge.certificates.url}} (qits-certificates' 8443 TLS
 * listener, by wire alias, its server certificate checked against the platform anchors alone) with
 * the {@code qits} client's bearer and {@code If-None-Match} of the serial it saw last. At start,
 * then every 1 s doubling to 30 s until an answer comes, then every {@code poll} (5 min). Off
 * unless {@code qits.edge.certificates.fetch-enabled}, which only the private variant sets.
 *
 * <p><b>What it installs</b>: only a Let's Encrypt certificate, never the temporary platform-CA one
 * qits-certificates serves while it holds no other ({@link #refusal}). The answer must not be
 * {@code temporary}, must not be {@code staging} while ACME mode is production, must chain to a
 * root of the JDK's trust store (production), must match its key, be valid now, and carry the apex
 * and {@code *.<domain>} with no name outside the domain. It replaces what the volume holds only
 * when that is missing, not publicly trusted (the bootstrap's self-signed placeholder) or expires
 * earlier. The install takes the ACME lease, so it never races an order, and reads the volume again
 * under it.
 *
 * <p><b>Who orders.</b> {@link EdgeCertificateManager} asks {@link #qitsCertificatesOrders()}
 * before it orders: while qits-certificates answers that it is the writer, this edge orders
 * nothing. So the live steps are safe in either order (README, "The certificate from
 * qits-certificates").
 *
 * <p>Nothing here logs the key or puts it into an exception message.
 */
@ApplicationScoped
public class PublicCertificateFetch {

  private static final Logger LOG = Logger.getLogger(PublicCertificateFetch.class);

  static final Duration FIRST_DELAY = Duration.ofSeconds(1);

  static final Duration MAX_DELAY = Duration.ofSeconds(30);

  /** What one pass did. */
  enum Outcome {
    /** The answer was installed on the volume. */
    INSTALLED,
    /** The volume already holds this serial, or qits-certificates answered 304. */
    SAME,
    /** The answer is not installed: temporary, staging, untrusted, or not newer. */
    REFUSED,
    /** Another task or edge holds the ACME lease; asked again next pass. */
    BUSY,
    /** No answer: qits-certificates is down, refused, or answered something else. */
    FAILED,
    /** The fetch is off on this edge. */
    OFF
  }

  /** One A1 answer, parsed. The key is kept as given and never printed. */
  record Answer(
      String serial,
      boolean temporary,
      boolean staging,
      X509Certificate[] chain,
      String chainPem,
      PrivateKey key) {

    X509Certificate leaf() {
      return chain[0];
    }

    @Override
    public String toString() {
      return "Answer[serial=" + serial + ", temporary=" + temporary + "]";
    }
  }

  @Inject CertificatesConfig config;

  @Inject AcmeConfig acme;

  @Inject EdgeConfig edge;

  @Inject AcmeLease lease;

  @Inject OidcClients oidcClients;

  @Inject PlatformTrust platformTrust;

  /** The bearer; a seam so a suite need not run an oidc client. */
  Supplier<String> bearer = this::qitsToken;

  /** The roots a production certificate must chain to: the JDK's; a seam for a suite. */
  Supplier<Set<TrustAnchor>> publicRoots = PublicCertificateFetch::jdkRoots;

  /** The serial last answered, sent as {@code If-None-Match}. */
  private volatile String seen;

  /** The serial last refused, so the WARN is written once per serial. */
  private volatile String refused;

  private volatile Thread thread;

  /** Whether this edge fetches at all. */
  public boolean enabled() {
    return config != null && config.fetchEnabled();
  }

  void start(@Observes StartupEvent ignored) {
    if (!enabled()) {
      return;
    }
    LOG.infof(
        "this edge takes the public certificate from %s and installs it on %s",
        config.url(), acme.directory());
    thread = Thread.ofVirtual().name("edge-public-certificate-fetch").start(this::run);
  }

  void stop(@Observes ShutdownEvent ignored) {
    Thread running = thread;
    if (running != null) {
      thread = null;
      running.interrupt();
    }
  }

  private void run() {
    Duration delay = FIRST_DELAY;
    boolean answered = false;
    while (!Thread.currentThread().isInterrupted()) {
      Outcome outcome = passSafely();
      answered |= outcome != Outcome.FAILED;
      try {
        Thread.sleep(answered ? config.poll() : delay);
      } catch (InterruptedException stopped) {
        return;
      }
      delay = delay.multipliedBy(2).compareTo(MAX_DELAY) > 0 ? MAX_DELAY : delay.multipliedBy(2);
    }
  }

  /** One pass that never throws. */
  public Outcome passSafely() {
    try {
      return pass();
    } catch (Exception failed) {
      LOG.warnf(
          "the public certificate from qits-certificates could not be installed: %s; the volume"
              + " keeps what it holds",
          failed.getMessage());
      return Outcome.FAILED;
    }
  }

  /** One pass: fetch, decide, install. */
  synchronized Outcome pass() throws Exception {
    if (!enabled()) {
      return Outcome.OFF;
    }
    HttpResponse<String> response;
    try {
      response = send(URI.create(config.url().strip()), seen == null ? null : "\"" + seen + "\"");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return Outcome.FAILED;
    } catch (Exception unreachable) {
      LOG.debugf("qits-certificates is not reachable: %s", unreachable.toString());
      return Outcome.FAILED;
    }
    if (response.statusCode() == 304) {
      return Outcome.SAME;
    }
    if (response.statusCode() != 200) {
      LOG.debugf("qits-certificates answered %d to the public certificate", response.statusCode());
      return Outcome.FAILED;
    }
    Answer answer = parse(response.body());
    PemCertificateStore store = new PemCertificateStore(acme.directory());
    String why = refusal(answer, installed(), acme.mode(), domain(), publicRoots.get());
    if (SAME_SERIAL.equals(why)) {
      seen = answer.serial();
      return Outcome.SAME;
    }
    if (why != null) {
      refused(answer, why);
      return Outcome.REFUSED;
    }
    if (!lease.acquire(EdgeCertificateManager.ACME_LEASE)) {
      LOG.debug("the ACME lease is held elsewhere; the public certificate is installed next pass");
      return Outcome.BUSY;
    }
    try {
      // Read again under the lease: an order or the other task may have installed meanwhile.
      why = refusal(answer, installed(), acme.mode(), domain(), publicRoots.get());
      if (why != null) {
        if (!SAME_SERIAL.equals(why)) {
          refused(answer, why);
          return Outcome.REFUSED;
        }
        seen = answer.serial();
        return Outcome.SAME;
      }
      store.install(new KeyPair(answer.leaf().getPublicKey(), answer.key()), answer.chainPem());
    } finally {
      lease.release();
    }
    seen = answer.serial();
    refused = null;
    LOG.infof(
        "installed the public certificate %s from qits-certificates on the shared volume (%d"
            + " names, expires %s); every edge serves it within a minute",
        answer.serial(), dnsNames(answer.leaf()).size(), answer.leaf().getNotAfter().toInstant());
    return Outcome.INSTALLED;
  }

  /**
   * Whether qits-certificates answers that it orders the public certificate itself ({@code mode:
   * writer}, its status API). False when it is a follower, and false when it cannot be asked: then
   * this edge orders as it always did.
   */
  public boolean qitsCertificatesOrders() {
    if (!enabled()) {
      return false;
    }
    try {
      HttpResponse<String> response =
          send(URI.create(config.url().strip().replaceAll("/+$", "") + "/status"), null);
      if (response.statusCode() != 200) {
        LOG.debugf("qits-certificates answered %d to its status", response.statusCode());
        return false;
      }
      return "writer".equals(new JsonObject(response.body()).getString("mode"));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    } catch (Exception unreachable) {
      LOG.debugf("qits-certificates' status is not reachable: %s", unreachable.toString());
      return false;
    }
  }

  private HttpResponse<String> send(URI uri, String ifNoneMatch) throws Exception {
    HttpClient.Builder builder =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(config.timeout());
    if ("https".equalsIgnoreCase(uri.getScheme())) {
      builder.sslContext(anchorsOnly());
    }
    HttpRequest.Builder request =
        HttpRequest.newBuilder(uri)
            .timeout(config.timeout())
            .header("Accept", "application/json")
            .header("Authorization", "Bearer " + bearer.get())
            .GET();
    if (ifNoneMatch != null) {
      request.header("If-None-Match", ifNoneMatch);
    }
    try (HttpClient client = builder.build()) {
      return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  /** qits-certificates' 8443 listener holds a platform-CA certificate: the anchors alone. */
  private SSLContext anchorsOnly() throws Exception {
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(null, new TrustManager[] {platformTrust.anchorsOnly()}, null);
    return context;
  }

  private String qitsToken() {
    return oidcClients
        .getClient("qits")
        .getTokens()
        .await()
        .atMost(config.timeout())
        .getAccessToken();
  }

  private String domain() {
    return EdgeRouter.domain(edge.domain());
  }

  /** The chain on the volume now, or none. */
  private Optional<X509Certificate[]> installed() throws Exception {
    Path file = acme.directory().resolve("current/lets-encrypt.crt");
    if (!Files.isRegularFile(file)) {
      return Optional.empty();
    }
    return Optional.of(chain(Files.readString(file, StandardCharsets.US_ASCII)));
  }

  private void refused(Answer answer, String why) {
    seen = answer.serial();
    if (!answer.serial().equals(refused)) {
      refused = answer.serial();
      LOG.warnf(
          "the public certificate %s from qits-certificates is NOT installed: %s",
          answer.serial(), why);
    }
  }

  /** The marker {@link #refusal} answers when the volume holds this very serial. */
  static final String SAME_SERIAL = "the volume holds this serial already";

  /**
   * Why {@code answer} is not installed over {@code installed}, or null to install it. {@link
   * #SAME_SERIAL} when the volume holds it already. A pure function, so every rule is tested
   * without a server.
   */
  static String refusal(
      Answer answer,
      Optional<X509Certificate[]> installed,
      AcmeConfig.Mode mode,
      String domain,
      Set<TrustAnchor> roots) {
    if (answer.temporary()) {
      return "it is the temporary platform-CA certificate, which browsers do not trust";
    }
    X509Certificate leaf = answer.leaf();
    boolean production = mode != AcmeConfig.Mode.STAGING;
    if (production && answer.staging()) {
      return "it is a staging certificate and ACME mode is production";
    }
    if (production && !trusted(answer.chain(), roots)) {
      return "it does not chain to a root of the JDK's trust store";
    }
    if (leaf.getSubjectX500Principal().equals(leaf.getIssuerX500Principal())) {
      return "it is self-signed";
    }
    if (!Arrays.equals(leaf.getPublicKey().getEncoded(), publicKeyOf(answer.key(), leaf))) {
      return "the key does not match the certificate";
    }
    try {
      leaf.checkValidity();
    } catch (Exception notNow) {
      return "it is not valid now";
    }
    Set<String> names = dnsNames(leaf);
    if (!names.contains(domain) || !names.contains("*." + domain)) {
      return "it does not carry " + domain + " and *." + domain;
    }
    for (String name : names) {
      if (!name.equals(domain) && !name.endsWith("." + domain)) {
        return "it carries " + name + ", which is outside " + domain;
      }
    }
    if (installed.isEmpty()) {
      return null;
    }
    X509Certificate current = installed.get()[0];
    if (current.getSerialNumber().equals(leaf.getSerialNumber())) {
      return SAME_SERIAL;
    }
    boolean currentTrusted =
        production
            ? trusted(installed.get(), roots)
            : !current.getSubjectX500Principal().equals(current.getIssuerX500Principal());
    if (currentTrusted && !leaf.getNotAfter().after(current.getNotAfter())) {
      return "the volume holds "
          + current.getSerialNumber().toString(16)
          + ", which expires no earlier ("
          + current.getNotAfter().toInstant()
          + ")";
    }
    return null;
  }

  /** The public key {@code key} belongs to, as encoded: the leaf's when the two match. */
  private static byte[] publicKeyOf(PrivateKey key, X509Certificate leaf) {
    try {
      // A signature made with the key verifies with the leaf's public key only if they are a pair.
      String algorithm =
          switch (leaf.getPublicKey().getAlgorithm()) {
            case "EC" -> "SHA256withECDSA";
            case "RSA" -> "SHA256withRSA";
            default -> throw new IllegalArgumentException(leaf.getPublicKey().getAlgorithm());
          };
      byte[] probe = "qits-edge public certificate".getBytes(StandardCharsets.US_ASCII);
      java.security.Signature sign = java.security.Signature.getInstance(algorithm);
      sign.initSign(key);
      sign.update(probe);
      byte[] signature = sign.sign();
      java.security.Signature verify = java.security.Signature.getInstance(algorithm);
      verify.initVerify(leaf.getPublicKey());
      verify.update(probe);
      return verify.verify(signature) ? leaf.getPublicKey().getEncoded() : new byte[0];
    } catch (Exception unusable) {
      return new byte[0];
    }
  }

  /** Whether {@code chain} validates to one of {@code roots} now (PKIX, no revocation check). */
  static boolean trusted(X509Certificate[] chain, Set<TrustAnchor> roots) {
    if (roots == null || roots.isEmpty()) {
      return false;
    }
    try {
      List<X509Certificate> path = new ArrayList<>(Arrays.asList(chain));
      // A root sent along is not part of the path.
      X509Certificate last = path.getLast();
      if (path.size() > 1 && last.getSubjectX500Principal().equals(last.getIssuerX500Principal())) {
        path.removeLast();
      }
      PKIXParameters parameters = new PKIXParameters(roots);
      parameters.setRevocationEnabled(false);
      CertPathValidator.getInstance("PKIX")
          .validate(CertificateFactory.getInstance("X.509").generateCertPath(path), parameters);
      return true;
    } catch (Exception untrusted) {
      return false;
    }
  }

  /** The JDK's own trust store, as the native image carries it. */
  static Set<TrustAnchor> jdkRoots() {
    try {
      TrustManagerFactory factory =
          TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      factory.init((KeyStore) null);
      Set<TrustAnchor> roots = new HashSet<>();
      for (TrustManager manager : factory.getTrustManagers()) {
        if (manager instanceof X509TrustManager x509) {
          for (X509Certificate root : x509.getAcceptedIssuers()) {
            roots.add(new TrustAnchor(root, null));
          }
        }
      }
      return roots;
    } catch (Exception unreadable) {
      LOG.errorf("the JDK's trust store cannot be read: %s", unreadable.getMessage());
      return Set.of();
    }
  }

  /** A1's body. Throws with no part of the body in the message: it holds the key. */
  static Answer parse(String body) throws Exception {
    JsonObject json;
    try {
      json = new JsonObject(body);
    } catch (RuntimeException notJson) {
      throw new IllegalArgumentException("qits-certificates answered no JSON object");
    }
    String serial = json.getString("serial");
    String chainPem = json.getString("chain");
    if (chainPem == null || chainPem.isBlank()) {
      chainPem = json.getString("certificate");
    }
    String keyPem = json.getString("key");
    if (serial == null || chainPem == null || keyPem == null) {
      throw new IllegalArgumentException("qits-certificates answered without serial, chain or key");
    }
    X509Certificate[] chain = chain(chainPem);
    return new Answer(
        serial.toLowerCase(Locale.ROOT),
        json.getBoolean("temporary", false),
        json.getBoolean("staging", false),
        chain,
        chainPem,
        privateKey(keyPem, chain[0].getPublicKey().getAlgorithm()));
  }

  static X509Certificate[] chain(String pem) throws Exception {
    Collection<? extends java.security.cert.Certificate> read =
        CertificateFactory.getInstance("X.509")
            .generateCertificates(
                new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
    if (read.isEmpty()) {
      throw new IllegalArgumentException("no certificate in the chain");
    }
    return read.stream().map(X509Certificate.class::cast).toArray(X509Certificate[]::new);
  }

  /** A PKCS#8 {@code PRIVATE KEY} PEM, as A1 answers it. */
  static PrivateKey privateKey(String pem, String algorithm) throws Exception {
    String base64 =
        pem.replaceAll("-----BEGIN [A-Z ]*PRIVATE KEY-----", "")
            .replaceAll("-----END [A-Z ]*PRIVATE KEY-----", "")
            .replaceAll("\\s", "");
    try {
      return KeyFactory.getInstance(algorithm)
          .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64)));
    } catch (Exception unreadable) {
      throw new IllegalArgumentException("the key is not a PKCS#8 " + algorithm + " key");
    }
  }

  static Set<String> dnsNames(X509Certificate leaf) {
    try {
      Collection<List<?>> alternatives = leaf.getSubjectAlternativeNames();
      Set<String> names = new HashSet<>();
      if (alternatives != null) {
        for (List<?> entry : alternatives) {
          if (Integer.valueOf(2).equals(entry.getFirst())) {
            names.add(entry.get(1).toString().toLowerCase(Locale.ROOT));
          }
        }
      }
      return names;
    } catch (Exception unreadable) {
      return Set.of();
    }
  }

  /** The serial last answered; for a test. */
  String seen() {
    return seen;
  }
}
