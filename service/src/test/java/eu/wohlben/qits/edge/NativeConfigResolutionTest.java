package eu.wohlben.qits.edge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.smallrye.config.ConfigSourceFactory;
import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.ServiceLoader;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * The edge's configuration resolved the way the NATIVE image resolves it (qits-3259 T4.2).
 *
 * <p>The native binary has no {@code application.properties} source at ordinal 250: Quarkus records
 * the file's values at build time into "Runtime Values", at ordinal 0 (measured on qits-idp's
 * 2026.1207.134213, see its NativeConfigResolutionTest). The JVM build reads the file at 250. So a
 * run-time source such as {@link PrivateVariantConfigSource} (275) can outrank a properties line in
 * the native image where it would not on the JVM. A {@code @QuarkusTest} cannot show that, so this
 * test builds the configuration from the parts the binary has: this module's {@code
 * application.properties} (prod profile) as "Runtime Values" at 0, the deployer's variables as the
 * environment at 300, the variant source, and the run-time config source factories found on the
 * class path. Every key the variant source and {@code application.properties} both set must resolve
 * to the same value both ways.
 */
class NativeConfigResolutionTest {

  /** What the deployer sets on qits-edge-private on the estate (2026-12-07). */
  static final Map<String, String> PRIVATE_EDGE =
      Map.of(
          "QITS_VARIANT", "private",
          "QITS_APPLICATION", "qits-edge-private",
          "QITS_ENVIRONMENT", "dev",
          "QITS_DOMAIN", "wohlben.eu",
          "QITS_EDGE_ACME_EMAIL", "hostmaster@wohlben.eu",
          "QITS_EDGE_PRIVATE_DNS_FORWARD_TO", "dev-qits-dns:5300",
          "QITS_EDGE_DNS_NODE_ADDRESS", "46.224.171.33",
          "QITS_EDGE_DNS_RECORDS_ENABLED", "false");

  /** What the deployer sets on qits-edge-overlay. */
  static final Map<String, String> OVERLAY_EDGE =
      Map.of(
          "QITS_VARIANT", "overlay",
          "QITS_APPLICATION", "qits-edge-overlay",
          "QITS_ENVIRONMENT", "dev",
          "QITS_DOMAIN", "wohlben.eu",
          "QITS_EDGE_OVERLAY_DNS_FORWARD_TO", "dev-qits-dns:53");

  /** The bootstrap's seed edge: no variant, a Hetzner token file. */
  static final Map<String, String> SEED_EDGE =
      Map.of(
          "QITS_ENVIRONMENT", "dev",
          "QITS_DOMAIN", "wohlben.eu",
          "QITS_EDGE_ACME_HETZNER_TOKEN_FILE", "/run/secrets/qits-dns-hetzner-token");

  /** The deployed public edge: no variant, no token. */
  static final Map<String, String> PUBLIC_EDGE =
      Map.of("QITS_ENVIRONMENT", "dev", "QITS_DOMAIN", "wohlben.eu");

  @Test
  void everyKeyTheVariantAndThePropertiesBothSetResolvesAlikeNativeAndOnTheJvm() throws Exception {
    Map<String, String> file = runtimeValues();
    for (Map<String, String> edge : new Map[] {PRIVATE_EDGE, OVERLAY_EDGE, SEED_EDGE}) {
      PrivateVariantConfigSource variant = new PrivateVariantConfigSource(edge::get);
      TreeSet<String> both = new TreeSet<>(variant.getPropertyNames());
      both.retainAll(file.keySet());
      assertFalse(both.isEmpty(), "the two overlap: " + edge);
      SmallRyeConfig nativeConfig = config(file, 0, edge);
      SmallRyeConfig jvmConfig = config(file, 250, edge);
      for (String key : both) {
        String expected = variant.getValue(key);
        assertEquals(
            expected, nativeConfig.getConfigValue(key).getRawValue(), key + " native, " + edge);
        assertEquals(expected, jvmConfig.getConfigValue(key).getRawValue(), key + " JVM, " + edge);
      }
    }
  }

  @Test
  void thePrivateEdgeHasNoTunnelAndDrainsLikeTheOverlayEdgeInTheNativeImage() throws Exception {
    SmallRyeConfig config = config(runtimeValues(), 0, PRIVATE_EDGE);
    assertEquals("false", config.getRawValue("qits.edge.wireguard.enabled"));
    assertEquals("private", config.getRawValue("qits.edge.exposure"));
    assertEquals("10.231.0.0/20", config.getRawValue("qits.edge.listen.allowed-local-cidrs"));
    assertEquals("5300", config.getRawValue("qits.edge.dns.tunnel-view-port"));
    assertEquals(
        "100.96.0.1/24",
        config.getValue("qits.edge.wireguard.address", String.class),
        "the tunnel view's configured answer");
    assertEquals("9m30s", config.getRawValue("quarkus.shutdown.timeout"), "start-first");
    assertEquals("dev-qits-dns:5300", config.getRawValue("qits.edge.dns.forward-to"));
    assertEquals(
        "dev-qits-edge-private", config.getValue("qits.edge.dns.service-alias", String.class));
    assertEquals(
        "http://dev-qits-observability:8080/observability/api/otel",
        config.getValue("qits.telemetry.endpoint", String.class));
    assertEquals(
        "http://dev-qits-certificates:8080/certificates/api/anchors",
        config.getValue("qits.trust.anchors-url", String.class));
    assertEquals("true", config.getRawValue("qits.trust.enabled"));
    assertEquals("true", config.getRawValue("qits.edge.acme.enabled"), "still orders: %prod true");
    assertEquals("80", config.getRawValue("quarkus.http.port"));
    assertEquals("true", config.getRawValue("qits.edge.certificates.fetch-enabled"));
  }

  @Test
  void theOrderingSwitchIsTheInheritedSettingInTheNativeImage() throws Exception {
    // qits-3257 C1: QITS_EDGE_ACME_ENABLED=false turns the private edge's ordering off, over the
    // properties' %prod true, at whatever ordinal the file sits.
    Map<String, String> off = new HashMap<>(PRIVATE_EDGE);
    off.put("QITS_EDGE_ACME_ENABLED", "false");
    for (int ordinal : new int[] {0, 250}) {
      SmallRyeConfig config = config(runtimeValues(), ordinal, off);
      assertEquals("false", config.getValue("qits.edge.acme.enabled", String.class), "" + ordinal);
      assertEquals(
          "true",
          config.getValue("qits.edge.certificates.fetch-enabled", String.class),
          "it still installs qits-certificates' certificate");
    }
    off.put("QITS_EDGE_ACME_ENABLED", "true");
    assertEquals(
        "true", config(runtimeValues(), 0, off).getValue("qits.edge.acme.enabled", String.class));
  }

  @Test
  void noOtherEdgeFetchesTheCertificate() throws Exception {
    for (Map<String, String> edge : List.of(OVERLAY_EDGE, SEED_EDGE, PUBLIC_EDGE)) {
      SmallRyeConfig config = config(runtimeValues(), 0, edge);
      assertTrue(
          config.getOptionalValue("qits.edge.certificates.fetch-enabled", String.class).isEmpty()
              || "false".equals(config.getRawValue("qits.edge.certificates.fetch-enabled")),
          edge.toString());
    }
  }

  @Test
  void theRetiredRecordSettingsStillSetOnAnEdgeBreakNothing() throws Exception {
    // qits-3256 D3: no edge reads QITS_EDGE_DNS_NODE_ADDRESS or QITS_EDGE_DNS_RECORDS_ENABLED any
    // more. The bootstrap's seed edge, or a deployment from before, may still carry them: the
    // mappings must start all the same, with unknown keys refused, and no source here may state
    // either key.
    for (Map<String, String> edge : List.of(PRIVATE_EDGE, SEED_EDGE, OVERLAY_EDGE)) {
      Map<String, String> env = new HashMap<>(edge);
      env.put("QITS_EDGE_DNS_NODE_ADDRESS", "46.224.171.33");
      env.put("QITS_EDGE_DNS_RECORDS_ENABLED", "false");
      SmallRyeConfig config = mapped(runtimeValues(), env);
      EdgeConfig mapped = config.getConfigMapping(EdgeConfig.class);
      assertEquals("wohlben.eu", mapped.domain(), edge.toString());
      for (var source : config.getConfigSources()) {
        if (source instanceof EnvConfigSource) {
          continue;
        }
        for (String key : source.getPropertyNames()) {
          assertFalse(
              key.startsWith("qits.edge.dns.node-address")
                  || key.startsWith("qits.edge.dns.records"),
              key + " in " + source.getName());
        }
      }
    }
  }

  @Test
  void thePublicEdgeKeepsThePropertiesInTheNativeImage() throws Exception {
    SmallRyeConfig config = config(runtimeValues(), 0, PUBLIC_EDGE);
    assertEquals("false", config.getRawValue("qits.edge.public.enabled"));
    assertEquals("false", config.getRawValue("qits.trust.enabled"));
    assertEquals("9m30s", config.getRawValue("quarkus.shutdown.timeout"));
    assertEquals("8080", config.getRawValue("quarkus.http.port"));
    assertTrue(config.getOptionalValue("qits.edge.wireguard.enabled", String.class).isEmpty());
  }

  /**
   * The configuration with {@code application.properties} at {@code ordinal}: 0 as the native image
   * has it, 250 as the JVM does.
   */
  static SmallRyeConfig config(Map<String, String> file, int ordinal, Map<String, String> env) {
    SmallRyeConfigBuilder builder =
        new SmallRyeConfigBuilder()
            .addDefaultInterceptors()
            .withSources(
                new PropertiesConfigSource(
                    file, ordinal == 0 ? "Runtime Values" : "application.properties", ordinal))
            .withSources(new EnvConfigSource(env, 300))
            .withSources(new PrivateVariantConfigSource(env::get));
    for (ConfigSourceFactory factory : ServiceLoader.load(ConfigSourceFactory.class)) {
      if (factory.getClass().getName().startsWith("eu.wohlben.qits.")) {
        builder.withSources(factory);
      }
    }
    return builder.build();
  }

  /**
   * {@link #config} at ordinal 0 with every {@code qits.edge} mapping of this module, unknown keys
   * refused: a properties or variant line for a retired key fails here.
   */
  static SmallRyeConfig mapped(Map<String, String> file, Map<String, String> env) {
    SmallRyeConfigBuilder builder =
        new SmallRyeConfigBuilder()
            .addDefaultInterceptors()
            .withMapping(EdgeConfig.class)
            .withMapping(AuthConfig.class)
            .withMapping(CertificatesConfig.class)
            .withMapping(WireguardConfig.class)
            .withMapping(SessionsConfig.class)
            .withMapping(AcmeConfig.class)
            .withMapping(IdpConfig.class)
            .withMapping(eu.wohlben.qits.edge.dns.TunnelDnsConfig.class)
            .withValidateUnknown(true)
            .withConverter(
                java.time.Duration.class,
                200,
                new io.quarkus.runtime.configuration.DurationConverter())
            .withSources(new PropertiesConfigSource(file, "Runtime Values", 0))
            .withSources(new EnvConfigSource(env, 300))
            .withSources(new PrivateVariantConfigSource(env::get));
    return builder.build();
  }

  /** This module's application.properties as the prod build records it. */
  static Map<String, String> runtimeValues() throws Exception {
    Properties file = new Properties();
    try (Reader reader =
        Files.newBufferedReader(Path.of("src/main/resources/application.properties"))) {
      file.load(reader);
    }
    Map<String, String> values = new HashMap<>();
    for (String key : file.stringPropertyNames()) {
      if (!key.startsWith("%")) {
        values.putIfAbsent(key, file.getProperty(key));
      }
    }
    for (String key : file.stringPropertyNames()) {
      if (key.startsWith("%prod.")) {
        values.put(key.substring("%prod.".length()), file.getProperty(key));
      }
    }
    return values;
  }
}
