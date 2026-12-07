package eu.wohlben.qits.edge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.vertx.core.json.JsonObject;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link PublicCertificateFetch} (qits-3257 C1): the private edge installs qits-certificates' Let's
 * Encrypt certificate on the shared volume, and never the temporary platform-CA one.
 */
class PublicCertificateFetchTest {

  private static final String DOMAIN = "wohlben.eu";

  /** Stands in for a root of the JDK's trust store (Let's Encrypt's, live). */
  private static final Issuer PUBLIC_ROOT = Issuer.root("CN=Public Test Root");

  /** Stands in for the platform CA, which no browser trusts. */
  private static final Issuer PLATFORM_CA = Issuer.root("CN=qits platform CA");

  private static final Set<TrustAnchor> ROOTS =
      Set.of(new TrustAnchor(PUBLIC_ROOT.certificate(), null));

  @TempDir Path volume;

  private HttpServer server;

  @AfterEach
  void stopServer() {
    if (server != null) {
      server.stop(0);
    }
  }

  // --- the rules, without a server ---------------------------------------------------------------

  @Test
  void theTemporaryCertificateIsNeverInstalled() throws Exception {
    Leaf temporary = PLATFORM_CA.leaf(DOMAIN, "*." + DOMAIN);
    assertEquals(
        "it is the temporary platform-CA certificate, which browsers do not trust",
        refusal(temporary.answer(true, false), Optional.empty()));
    // Even with the flag missing, the chain gives it away: it does not reach a public root.
    assertEquals(
        "it does not chain to a root of the JDK's trust store",
        refusal(temporary.answer(false, false), Optional.empty()));
  }

  @Test
  void aStagingCertificateIsNotInstalledWhileTheModeIsProduction() throws Exception {
    Leaf leaf = PUBLIC_ROOT.leaf(DOMAIN, "*." + DOMAIN);
    assertEquals(
        "it is a staging certificate and ACME mode is production",
        refusal(leaf.answer(false, true), Optional.empty()));
    assertNull(
        PublicCertificateFetch.refusal(
            leaf.answer(false, true), Optional.empty(), AcmeConfig.Mode.STAGING, DOMAIN, Set.of()),
        "in staging mode a staging certificate is what is wanted");
  }

  @Test
  void theKeyMustMatchTheCertificate() throws Exception {
    Leaf leaf = PUBLIC_ROOT.leaf(DOMAIN, "*." + DOMAIN);
    Leaf other = PUBLIC_ROOT.leaf(DOMAIN, "*." + DOMAIN);
    PublicCertificateFetch.Answer mismatched =
        new PublicCertificateFetch.Answer(
            leaf.serial(), false, false, leaf.chain(), leaf.chainPem(), other.keys().getPrivate());
    assertEquals("the key does not match the certificate", refusal(mismatched, Optional.empty()));
  }

  @Test
  void theNamesMustBeTheDomainsAndCarryTheApexAndItsWildcard() throws Exception {
    assertEquals(
        "it does not carry wohlben.eu and *.wohlben.eu",
        refusal(PUBLIC_ROOT.leaf("*." + DOMAIN).answer(false, false), Optional.empty()));
    assertEquals(
        "it carries example.com, which is outside wohlben.eu",
        refusal(
            PUBLIC_ROOT.leaf(DOMAIN, "*." + DOMAIN, "example.com").answer(false, false),
            Optional.empty()));
    assertNull(
        refusal(
            PUBLIC_ROOT.leaf(DOMAIN, "*." + DOMAIN, "*.qits." + DOMAIN).answer(false, false),
            Optional.empty()));
  }

  @Test
  void anExpiredCertificateIsNotInstalled() throws Exception {
    Leaf expired =
        PUBLIC_ROOT.leaf(
            Instant.now().minus(Duration.ofDays(100)),
            Instant.now().minus(Duration.ofDays(10)),
            DOMAIN,
            "*." + DOMAIN);
    // PKIX already refuses it; either way it is not installed.
    assertNotNull(refusal(expired.answer(false, false), Optional.empty()));
  }

  @Test
  void itReplacesOnlyAMissingPlaceholderOrEarlierExpiringCertificate() throws Exception {
    Instant now = Instant.now();
    Leaf current = PUBLIC_ROOT.leaf(now, now.plus(Duration.ofDays(40)), DOMAIN, "*." + DOMAIN);
    Leaf newer = PUBLIC_ROOT.leaf(now, now.plus(Duration.ofDays(90)), DOMAIN, "*." + DOMAIN);
    Leaf older = PUBLIC_ROOT.leaf(now, now.plus(Duration.ofDays(20)), DOMAIN, "*." + DOMAIN);
    Leaf placeholder = Issuer.root("CN=" + DOMAIN).selfSigned();

    assertNull(refusal(newer.answer(false, false), Optional.empty()), "nothing installed");
    assertNull(refusal(newer.answer(false, false), Optional.of(current.chain())), "expires later");
    assertEquals(
        PublicCertificateFetch.SAME_SERIAL,
        refusal(current.answer(false, false), Optional.of(current.chain())));
    assertTrue(
        refusal(older.answer(false, false), Optional.of(current.chain()))
            .contains("which expires no earlier"));
    assertNull(
        refusal(older.answer(false, false), Optional.of(placeholder.chain())),
        "the bootstrap's self-signed placeholder is always replaced");
  }

  // --- a pass against qits-certificates --------------------------------------------------------

  @Test
  void aPassInstallsTheCertificateAndAsksWithItsSerialNextTime() throws Exception {
    Leaf leaf = PUBLIC_ROOT.leaf(DOMAIN, "*." + DOMAIN, "*.qits." + DOMAIN);
    List<Map<String, String>> asked = new ArrayList<>();
    serve(asked, exchange -> leaf.body(false));
    PublicCertificateFetch fetch = fetch();

    assertEquals(PublicCertificateFetch.Outcome.INSTALLED, fetch.pass());
    Path current = volume.resolve("current");
    assertEquals(
        leaf.chainPem(),
        Files.readString(current.resolve("lets-encrypt.crt"), StandardCharsets.US_ASCII));
    assertTrue(
        Files.readString(current.resolve("lets-encrypt.key")).contains("PRIVATE KEY"),
        "the key is on the volume, where Quarkus' TLS registry reads it");
    assertEquals("Bearer edge-token", asked.getFirst().get("authorization"));
    assertNull(asked.getFirst().get("if-none-match"));

    assertEquals(PublicCertificateFetch.Outcome.SAME, fetch.pass(), "304");
    assertEquals("\"" + leaf.serial() + "\"", asked.get(1).get("if-none-match"));
    assertFalse(Files.exists(volume.resolve("acme/lease")), "the lease is released");
  }

  @Test
  void aTemporaryAnswerWritesNothing() throws Exception {
    Leaf temporary = PLATFORM_CA.leaf(DOMAIN, "*." + DOMAIN);
    serve(new ArrayList<>(), exchange -> temporary.body(true));
    PublicCertificateFetch fetch = fetch();

    assertEquals(PublicCertificateFetch.Outcome.REFUSED, fetch.pass());
    assertFalse(Files.exists(volume.resolve("current")));
    assertEquals(temporary.serial(), fetch.seen(), "asked with its serial next, so 304 after");
  }

  @Test
  void anAnswerOlderThanTheVolumesIsNotInstalled() throws Exception {
    Instant now = Instant.now();
    Leaf onVolume = PUBLIC_ROOT.leaf(now, now.plus(Duration.ofDays(80)), DOMAIN, "*." + DOMAIN);
    Leaf answered = PUBLIC_ROOT.leaf(now, now.plus(Duration.ofDays(60)), DOMAIN, "*." + DOMAIN);
    new eu.wohlben.qits.edge.acme.PemCertificateStore(volume)
        .install(onVolume.keys(), onVolume.chainPem());
    serve(new ArrayList<>(), exchange -> answered.body(false));

    assertEquals(PublicCertificateFetch.Outcome.REFUSED, fetch().pass());
    assertEquals(onVolume.chainPem(), Files.readString(volume.resolve("current/lets-encrypt.crt")));
  }

  @Test
  void aBusyLeaseInstallsNothingThisPass() throws Exception {
    Leaf leaf = PUBLIC_ROOT.leaf(DOMAIN, "*." + DOMAIN);
    serve(new ArrayList<>(), exchange -> leaf.body(false));
    PublicCertificateFetch fetch = fetch();
    fetch.lease =
        new AcmeLease(
            new AcmeLease.DatabaseLease() {
              @Override
              public boolean acquire(Duration duration) {
                return false;
              }

              @Override
              public void release() {}
            },
            volume.resolve("acme/lease"),
            Clock.systemUTC(),
            "qits-edge-private");

    assertEquals(PublicCertificateFetch.Outcome.BUSY, fetch.pass());
    assertFalse(Files.exists(volume.resolve("current")));
  }

  @Test
  void anUnreachableOrRefusingQitsCertificatesIsAFailedPassAndNoWriter() throws Exception {
    PublicCertificateFetch down = fetch();
    down.config = certificates("http://127.0.0.1:1/certificates/api/public-certificate");
    assertEquals(PublicCertificateFetch.Outcome.FAILED, down.passSafely());
    assertFalse(down.qitsCertificatesOrders(), "no answer: this edge orders as it always did");

    serve(new ArrayList<>(), exchange -> null);
    assertEquals(PublicCertificateFetch.Outcome.FAILED, fetch().passSafely(), "503");
    assertFalse(Files.exists(volume.resolve("current")));
  }

  @Test
  void theWriterModeIsReadFromTheStatusApi() throws Exception {
    AtomicReference<String> mode = new AtomicReference<>("follower");
    List<Map<String, String>> asked = new ArrayList<>();
    serve(asked, exchange -> null, () -> new JsonObject().put("mode", mode.get()).encode());
    PublicCertificateFetch fetch = fetch();

    assertFalse(fetch.qitsCertificatesOrders());
    mode.set("writer");
    assertTrue(fetch.qitsCertificatesOrders());
    assertEquals("/certificates/api/public-certificate/status", asked.getLast().get("path"));
    assertEquals("Bearer edge-token", asked.getLast().get("authorization"));

    fetch.config = certificates(url(), false);
    assertFalse(fetch.qitsCertificatesOrders(), "an edge that does not fetch never defers");
  }

  @Test
  void anEdgeThatDoesNotFetchAsksNothing() throws Exception {
    PublicCertificateFetch fetch = fetch();
    fetch.config = certificates("http://127.0.0.1:1/x", false);
    assertEquals(PublicCertificateFetch.Outcome.OFF, fetch.pass());
    assertFalse(fetch.enabled());
  }

  // --- the parts -------------------------------------------------------------------------------

  private String refusal(PublicCertificateFetch.Answer answer, Optional<X509Certificate[]> on) {
    return PublicCertificateFetch.refusal(answer, on, AcmeConfig.Mode.PRODUCTION, DOMAIN, ROOTS);
  }

  /** A fetch against the stub, installing on {@link #volume}, trusting {@link #ROOTS}. */
  private PublicCertificateFetch fetch() {
    PublicCertificateFetch fetch = new PublicCertificateFetch();
    fetch.config = certificates(url());
    fetch.acme = acme(volume);
    fetch.edge = edge();
    fetch.lease =
        new AcmeLease(
            new AcmeLease.DatabaseLease() {
              @Override
              public boolean acquire(Duration duration) {
                return true;
              }

              @Override
              public void release() {}
            },
            volume.resolve("acme/lease"),
            Clock.systemUTC(),
            "qits-edge-private");
    fetch.bearer = () -> "edge-token";
    fetch.publicRoots = () -> ROOTS;
    return fetch;
  }

  private String url() {
    return server == null
        ? "http://127.0.0.1:1/certificates/api/public-certificate"
        : "http://127.0.0.1:"
            + server.getAddress().getPort()
            + "/certificates/api/public-certificate";
  }

  interface Body {
    /** The 200 body, or null for a 503. */
    String of(com.sun.net.httpserver.HttpExchange exchange) throws Exception;
  }

  private void serve(List<Map<String, String>> asked, Body certificate) throws Exception {
    serve(asked, certificate, () -> new JsonObject().put("mode", "follower").encode());
  }

  /** A stand-in for qits-certificates' A1 and A2, answering 304 to the serial it served last. */
  private void serve(
      List<Map<String, String>> asked, Body certificate, java.util.function.Supplier<String> status)
      throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    AtomicReference<String> served = new AtomicReference<>();
    server.createContext(
        "/certificates/api/public-certificate",
        exchange -> {
          try {
            String path = exchange.getRequestURI().getPath();
            String ifNoneMatch = exchange.getRequestHeaders().getFirst("If-None-Match");
            Map<String, String> request = new java.util.HashMap<>();
            request.put("path", path);
            request.put("authorization", exchange.getRequestHeaders().getFirst("Authorization"));
            request.put("if-none-match", ifNoneMatch);
            asked.add(request);
            String body;
            int code;
            if (path.endsWith("/status")) {
              body = status.get();
              code = 200;
            } else {
              body = certificate.of(exchange);
              code = body == null ? 503 : 200;
              if (body != null) {
                String serial = new JsonObject(body).getString("serial");
                if (ifNoneMatch != null && ifNoneMatch.equals("\"" + serial + "\"")) {
                  exchange.sendResponseHeaders(304, -1);
                  return;
                }
                served.set(serial);
              } else {
                body = "{\"error\":\"no certificate yet\"}";
              }
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(code, bytes.length);
            exchange.getResponseBody().write(bytes);
          } catch (Exception failed) {
            exchange.sendResponseHeaders(500, -1);
          } finally {
            exchange.close();
          }
        });
    server.start();
  }

  private static CertificatesConfig certificates(String url) {
    return certificates(url, true);
  }

  private static CertificatesConfig certificates(String url, boolean enabled) {
    return proxy(
        CertificatesConfig.class,
        Map.of(
            "fetchEnabled",
            enabled,
            "url",
            url,
            "poll",
            Duration.ofMinutes(5),
            "timeout",
            Duration.ofSeconds(5)));
  }

  private static AcmeConfig acme(Path directory) {
    return proxy(
        AcmeConfig.class, Map.of("directory", directory, "mode", AcmeConfig.Mode.PRODUCTION));
  }

  private static EdgeConfig edge() {
    return proxy(EdgeConfig.class, Map.of("domain", DOMAIN));
  }

  @SuppressWarnings("unchecked")
  private static <T> T proxy(Class<T> type, Map<String, Object> values) {
    return (T)
        Proxy.newProxyInstance(
            type.getClassLoader(),
            new Class<?>[] {type},
            (self, method, args) -> {
              if (values.containsKey(method.getName())) {
                return values.get(method.getName());
              }
              throw new UnsupportedOperationException(method.getName());
            });
  }

  /** A CA that signs test leaves. */
  record Issuer(KeyPair keys, X509Certificate certificate) {

    static Issuer root(String subject) {
      try {
        KeyPair keys = ec();
        X500Name name = new X500Name(subject);
        Instant now = Instant.now();
        JcaX509v3CertificateBuilder builder =
            new JcaX509v3CertificateBuilder(
                name,
                BigInteger.valueOf(System.nanoTime()),
                Date.from(now.minus(Duration.ofDays(1))),
                Date.from(now.plus(Duration.ofDays(3650))),
                name,
                keys.getPublic());
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
        return new Issuer(keys, sign(builder, keys));
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }

    Leaf leaf(String... names) throws Exception {
      Instant now = Instant.now();
      return leaf(now.minus(Duration.ofHours(1)), now.plus(Duration.ofDays(90)), names);
    }

    Leaf leaf(Instant notBefore, Instant notAfter, String... names) throws Exception {
      KeyPair keys = ec();
      JcaX509v3CertificateBuilder builder =
          new JcaX509v3CertificateBuilder(
              new X500Name(certificate.getSubjectX500Principal().getName()),
              new BigInteger(64, new java.security.SecureRandom()).abs().add(BigInteger.ONE),
              Date.from(notBefore),
              Date.from(notAfter),
              new X500Name("CN=" + names[0]),
              keys.getPublic());
      GeneralName[] alternatives = new GeneralName[names.length];
      for (int i = 0; i < names.length; i++) {
        alternatives[i] = new GeneralName(GeneralName.dNSName, names[i]);
      }
      builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(alternatives));
      X509Certificate leaf = sign(builder, this.keys);
      return new Leaf(keys, new X509Certificate[] {leaf, certificate});
    }

    /** This CA's own certificate as a leaf: the bootstrap's self-signed placeholder. */
    Leaf selfSigned() {
      return new Leaf(keys, new X509Certificate[] {certificate});
    }

    private static X509Certificate sign(JcaX509v3CertificateBuilder builder, KeyPair by)
        throws Exception {
      return new JcaX509CertificateConverter()
          .getCertificate(
              builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(by.getPrivate())));
    }

    private static KeyPair ec() throws Exception {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
      generator.initialize(new ECGenParameterSpec("secp256r1"));
      return generator.generateKeyPair();
    }
  }

  /** A leaf with its chain and key. */
  record Leaf(KeyPair keys, X509Certificate[] chain) {

    String serial() {
      return chain[0].getSerialNumber().toString(16);
    }

    String chainPem() {
      StringBuilder pem = new StringBuilder();
      for (X509Certificate certificate : chain) {
        try {
          pem.append(pem("CERTIFICATE", certificate.getEncoded()));
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
      }
      return pem.toString();
    }

    String keyPem() {
      return pem("PRIVATE KEY", keys.getPrivate().getEncoded());
    }

    PublicCertificateFetch.Answer answer(boolean temporary, boolean staging) throws Exception {
      return PublicCertificateFetch.parse(body(temporary, staging));
    }

    String body(boolean temporary) {
      return body(temporary, false);
    }

    /** A1's body, as qits-certificates answers it. */
    String body(boolean temporary, boolean staging) {
      return new JsonObject()
          .put("kind", "public")
          .put("serial", serial())
          .put("names", List.of())
          .put("notBefore", chain[0].getNotBefore().toInstant().toString())
          .put("notAfter", chain[0].getNotAfter().toInstant().toString())
          .put("issuer", chain[0].getIssuerX500Principal().getName())
          .put("staging", staging)
          .put("certificate", pem("CERTIFICATE", encoded(chain[0])))
          .put("chain", chainPem())
          .put("key", keyPem())
          .put("temporary", temporary)
          .encode();
    }

    private static byte[] encoded(X509Certificate certificate) {
      try {
        return certificate.getEncoded();
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }

    private static String pem(String type, byte[] der) {
      StringWriter out = new StringWriter();
      out.write("-----BEGIN " + type + "-----\n");
      out.write(
          Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der));
      out.write("\n-----END " + type + "-----\n");
      return out.toString();
    }
  }
}
