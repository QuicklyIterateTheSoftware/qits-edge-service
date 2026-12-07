package eu.wohlben.qits.edge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** {@link PrivateVariantConfigSource}: the private edge from QITS_VARIANT alone. */
class PrivateVariantConfigSourceTest {

  @Test
  void thePrivateVariantSuppliesEveryValue() {
    PrivateVariantConfigSource source = new PrivateVariantConfigSource(() -> "private");

    assertEquals("private", source.getValue("qits.edge.exposure"));
    assertEquals(
        "false",
        source.getValue("qits.edge.wireguard.enabled"),
        "qits-gateway holds the tunnel (qits-3259 T4.2)");
    assertNull(source.getValue("qits.edge.wireguard.listen-port"), "nothing listens");
    assertEquals("true", source.getValue("qits.edge.dns.enabled"));
    assertEquals("10.231.0.0/20", source.getValue("qits.edge.dns.overlay-cidr"));
    assertEquals("5300", source.getValue("qits.edge.dns.tunnel-view-port"), "qits-3259");
    assertEquals(
        "10.231.0.0/20",
        source.getValue("qits.edge.listen.allowed-local-cidrs"),
        "no wg0, so no 100.96.0.0/24 (qits-3259 T4.2)");
    assertEquals(
        "${QITS_ENVIRONMENT:dev}-${QITS_APPLICATION:qits-edge-private}",
        source.getValue("qits.edge.dns.service-alias"),
        "start-first: a routed name on the overlay answers the VIP");
    assertNull(
        source.getValue("qits.edge.acme.enabled"),
        "the private edge may order (qits-2784): application.properties' %prod true stands");
    assertNull(
        source.getValue("qits.edge.dns.records.enabled"),
        "no edge writes host records (qits-3256)");
    assertEquals(
        "http://${QITS_ENVIRONMENT:dev}-qits-idp:8080/idp",
        source.getValue("qits.edge.idp.dial-url"),
        "idp by its wire alias on qits-private (qits-2829)");
    assertEquals(
        "http://${QITS_ENVIRONMENT:dev}-qits-events:8080",
        source.getValue("qits.events.url"),
        "qits-events by its wire alias on qits-private (qits-2739)");
    assertEquals(
        "http://${QITS_ENVIRONMENT:dev}-qits-observability:8080",
        source.getValue("qits.observability.url"),
        "by wire alias: 100.96.0.1 is no longer this edge's own wg0 (qits-3259 T4.2)");
    assertEquals(
        "http://${QITS_ENVIRONMENT:dev}-qits-deployments:8080",
        source.getValue("qits.edge.routes.url"),
        "the private edge fetches its route table from the deployer at start (qits-2174)");
    assertEquals("true", source.getValue("qits.trust.enabled"), "the writer polls the anchors");
    assertEquals("true", source.getValue("qits.workload-certificate.enabled"));
    assertEquals(
        "http://${QITS_ENVIRONMENT:dev}-qits-certificates:8080/certificates/api/anchors",
        source.getValue("qits.trust.anchors-url"),
        "by wire alias, as on the overlay edge (qits-3259 T4.2)");
    assertEquals(
        "http://${QITS_ENVIRONMENT:dev}-qits-certificates:8080/certificates/api/workload-certificates",
        source.getValue("qits.workload-certificate.url"));
    assertEquals("80", source.getValue("quarkus.http.port"));
    assertEquals("443", source.getValue("quarkus.http.ssl-port"));
    assertEquals(
        "/work/.letsencrypt/current/lets-encrypt.crt",
        source.getValue("quarkus.tls.key-store.pem.acme.cert"));
    assertEquals(
        "/work/.letsencrypt/current/lets-encrypt.key",
        source.getValue("quarkus.tls.key-store.pem.acme.key"));
    assertEquals("1m", source.getValue("quarkus.tls.reload-period"));
    assertNull(
        source.getValue("quarkus.shutdown.timeout"),
        "start-first since qits-3259 T4.2: application.properties' 9m30s drain stands");
    assertNull(
        source.getValue("qits.edge.shutdown.linger"), "the linger keeps application.properties'");
    assertEquals(25, source.getPropertyNames().size());
    assertEquals(source.getPropertyNames(), source.getProperties().keySet());
    assertNull(source.getValue("qits.edge.domain"), "anything else keeps its default");
    assertNull(
        source.getValue("quarkus.otel.service.name"),
        "the deployer's QUARKUS_OTEL_SERVICE_NAME names it now (qits-2054); this source must not"
            + " compete with it");
    assertEquals(275, source.getOrdinal());
  }

  @Test
  void anAbsentOrOtherVariantIsEmpty() {
    for (String variant : new String[] {null, "", "PRIVATE", "public", "privat", "OVERLAY"}) {
      PrivateVariantConfigSource source = new PrivateVariantConfigSource(() -> variant);
      assertTrue(source.getPropertyNames().isEmpty(), String.valueOf(variant));
      assertTrue(source.getProperties().isEmpty(), String.valueOf(variant));
      assertNull(source.getValue("qits.edge.exposure"), String.valueOf(variant));
      assertNull(
          source.getValue("quarkus.shutdown.timeout"),
          "the public edge keeps application.properties' 9m30s: " + variant);
    }
  }

  @Test
  void theVariantIsReadAtEveryCallNeverCached() {
    String[] variant = {null};
    PrivateVariantConfigSource source = new PrivateVariantConfigSource(() -> variant[0]);
    assertNull(source.getValue("quarkus.http.port"));
    variant[0] = "private";
    assertEquals("80", source.getValue("quarkus.http.port"));
  }

  @Test
  void itBeatsAProdProfileLineInApplicationPropertiesAndLosesToTheEnvironment() {
    SmallRyeConfig config =
        new SmallRyeConfigBuilder()
            .withProfile("prod")
            .withSources(
                new PropertiesConfigSource(
                    Map.of(
                        "%prod.qits.edge.acme.enabled", "true",
                        "quarkus.http.port", "8080",
                        "qits.edge.exposure", "public"),
                    "application.properties",
                    250))
            .withSources(new EnvConfigSource(Map.of("QUARKUS_HTTP_PORT", "8081"), 300))
            .withSources(new PrivateVariantConfigSource(() -> "private"))
            .build();

    assertEquals(
        "true",
        config.getValue("qits.edge.acme.enabled", String.class),
        "the private edge orders under the writer gate (qits-2784)");
    assertEquals("private", config.getRawValue("qits.edge.exposure"));
    assertEquals("8081", config.getRawValue("quarkus.http.port"), "an env var still wins");
  }

  @Test
  void noVariantShortensTheDrain() {
    // qits-2223 bounded the private edge's drain at 30s while it updated stop-first. Since
    // qits-3259 T4.2 it updates start-first, and application.properties' 9m30s stands for all.
    for (String variant : new String[] {null, "private", "overlay"}) {
      SmallRyeConfig config =
          new SmallRyeConfigBuilder()
              .withProfile("prod")
              .withSources(
                  new PropertiesConfigSource(
                      Map.of(
                          "quarkus.shutdown.timeout", "9m30s", "qits.edge.shutdown.linger", "10s"),
                      "application.properties",
                      250))
              .withSources(new PrivateVariantConfigSource(() -> variant))
              .build();

      assertEquals(
          "9m30s", config.getRawValue("quarkus.shutdown.timeout"), String.valueOf(variant));
      assertEquals("10s", config.getRawValue("qits.edge.shutdown.linger"), String.valueOf(variant));
    }
  }

  @Test
  void thePrivateVariantDialsEveryPrivateServiceByWireAlias() {
    SmallRyeConfig privateConfig =
        new SmallRyeConfigBuilder()
            .addDefaultInterceptors()
            .withSources(
                new PropertiesConfigSource(
                    Map.of(
                        "qits.edge.idp.dial-url", "http://dev-qits-idp:8080/idp",
                        "qits.events.url", "http://dev-qits-events:8080",
                        "qits.observability.url", "http://dev-qits-observability:8080",
                        "qits.telemetry.endpoint",
                            "${qits.observability.url}/observability/api/otel"),
                    "application.properties",
                    250))
            .withSources(new EnvConfigSource(Map.of("QITS_DOMAIN", "example.test"), 300))
            .withSources(new PrivateVariantConfigSource(() -> "private"))
            .build();

    assertEquals(
        "http://dev-qits-idp:8080/idp",
        privateConfig.getValue("qits.edge.idp.dial-url", String.class),
        "idp by its wire alias, not its public name (qits-2829)");
    assertEquals(
        "http://dev-qits-events:8080",
        privateConfig.getValue("qits.events.url", String.class),
        "qits-events by its wire alias, not its public name (qits-2739)");
    // qits-3259 T4.2: the public name resolves to 100.96.0.1, which is no longer this edge's own
    // wg0. The OTLP exporter's key (qits.telemetry.endpoint) follows qits.observability.url.
    assertEquals(
        "http://dev-qits-observability:8080",
        privateConfig.getValue("qits.observability.url", String.class));
    assertEquals(
        "http://dev-qits-observability:8080/observability/api/otel",
        privateConfig.getValue("qits.telemetry.endpoint", String.class));

    SmallRyeConfig publicConfig =
        new SmallRyeConfigBuilder()
            .addDefaultInterceptors()
            .withSources(
                new PropertiesConfigSource(
                    Map.of(
                        "qits.edge.idp.dial-url", "http://dev-qits-idp:8080/idp",
                        "qits.events.url", "http://dev-qits-events:8080",
                        "qits.observability.url", "http://dev-qits-observability:8080",
                        "qits.telemetry.endpoint",
                            "${qits.observability.url}/observability/api/otel"),
                    "application.properties",
                    250))
            .withSources(new EnvConfigSource(Map.of("QITS_DOMAIN", "example.test"), 300))
            .withSources(new PrivateVariantConfigSource(() -> null))
            .build();

    assertEquals(
        "http://dev-qits-idp:8080/idp",
        publicConfig.getValue("qits.edge.idp.dial-url", String.class));
    assertEquals(
        "http://dev-qits-events:8080", publicConfig.getValue("qits.events.url", String.class));
    assertEquals(
        "http://dev-qits-observability:8080",
        publicConfig.getValue("qits.observability.url", String.class));
    // The public edge keeps dialling the internal alias — it never left qits-net, and this is the
    // defect qits-2188 fixed: the exporter now carries a bearer either way, but the public edge's
    // own telemetry still must not loop through its own listener (qits-1403, exception E1).
    assertEquals(
        "http://dev-qits-observability:8080/observability/api/otel",
        publicConfig.getValue("qits.telemetry.endpoint", String.class));
  }

  @Test
  void theOverlayVariantIsThePrivateEdgeWithoutTheTunnelOrTheShortDrain() {
    // qits-2304: qits-edge-overlay serves qits-private alone and updates start-first.
    PrivateVariantConfigSource source = new PrivateVariantConfigSource(() -> " overlay ");

    assertEquals("private", source.getValue("qits.edge.exposure"));
    assertEquals("false", source.getValue("qits.edge.wireguard.enabled"), "no tunnel");
    assertNull(source.getValue("qits.edge.wireguard.listen-port"), "nothing listens");
    assertEquals("true", source.getValue("qits.edge.dns.enabled"));
    assertEquals("10.231.0.0/20", source.getValue("qits.edge.dns.overlay-cidr"));
    assertNull(source.getValue("qits.edge.dns.tunnel-view-port"), "no tunnel view (qits-3259)");
    assertEquals(
        "10.231.0.0/20",
        source.getValue("qits.edge.listen.allowed-local-cidrs"),
        "the overlay alone, no tunnel block");
    assertEquals("false", source.getValue("qits.edge.acme.enabled"), "never a writer (qits-2784)");
    assertNull(source.getValue("qits.edge.dns.records.enabled"), "no such key (qits-3256 D3)");
    assertEquals(
        "http://${QITS_ENVIRONMENT:dev}-qits-idp:8080/idp",
        source.getValue("qits.edge.idp.dial-url"),
        "idp by its wire alias on qits-private (qits-2829)");
    assertEquals(
        "http://${QITS_ENVIRONMENT:dev}-qits-events:8080",
        source.getValue("qits.events.url"),
        "qits-events by its wire alias on qits-private (qits-2739)");
    assertEquals(
        "https://observability.qits.${QITS_DOMAIN}", source.getValue("qits.observability.url"));
    assertEquals(
        "http://${QITS_ENVIRONMENT:dev}-qits-deployments:8080",
        source.getValue("qits.edge.routes.url"),
        "it fetches the private table at start, as the private edge does");
    // qits-2816: never the public name, which resolves for the resolver edge to the tunnel address.
    assertEquals("true", source.getValue("qits.trust.enabled"));
    assertEquals("true", source.getValue("qits.workload-certificate.enabled"));
    assertEquals(
        "http://${QITS_ENVIRONMENT:dev}-qits-certificates:8080/certificates/api/anchors",
        source.getValue("qits.trust.anchors-url"));
    assertEquals(
        "http://${QITS_ENVIRONMENT:dev}-qits-certificates:8080/certificates/api/workload-certificates",
        source.getValue("qits.workload-certificate.url"));
    assertEquals("80", source.getValue("quarkus.http.port"));
    assertEquals("443", source.getValue("quarkus.http.ssl-port"));
    assertEquals(
        "/work/.letsencrypt/current/lets-encrypt.crt",
        source.getValue("quarkus.tls.key-store.pem.acme.cert"));
    assertEquals(
        "/work/.letsencrypt/current/lets-encrypt.key",
        source.getValue("quarkus.tls.key-store.pem.acme.key"));
    assertEquals("1m", source.getValue("quarkus.tls.reload-period"));
    assertNull(
        source.getValue("quarkus.shutdown.timeout"),
        "start-first: application.properties' 9m30s drain stands");
    assertEquals(
        "${QITS_ENVIRONMENT:dev}-${QITS_APPLICATION:qits-edge-overlay}",
        source.getValue("qits.edge.dns.service-alias"));
    assertEquals(24, source.getPropertyNames().size());
    assertEquals(source.getPropertyNames(), source.getProperties().keySet());
    assertEquals(
        "${QITS_ENVIRONMENT:dev}-${QITS_APPLICATION:qits-edge-private}",
        new PrivateVariantConfigSource(() -> "private").getValue("qits.edge.dns.service-alias"),
        "the private edge states its own alias since it updates start-first (qits-3259 T4.2)");
  }

  @Test
  void theOverlayAliasAndDrainResolveAsDeployed() {
    SmallRyeConfig config =
        new SmallRyeConfigBuilder()
            .addDefaultInterceptors()
            .withProfile("prod")
            .withSources(
                new PropertiesConfigSource(
                    Map.of("quarkus.shutdown.timeout", "9m30s", "qits.edge.shutdown.linger", "10s"),
                    "application.properties",
                    250))
            .withSources(
                new EnvConfigSource(
                    Map.of("QITS_ENVIRONMENT", "prod", "QITS_APPLICATION", "qits-edge-overlay"),
                    300))
            .withSources(new PrivateVariantConfigSource(() -> "overlay"))
            .build();

    assertEquals(
        "prod-qits-edge-overlay", config.getValue("qits.edge.dns.service-alias", String.class));
    assertEquals("9m30s", config.getRawValue("quarkus.shutdown.timeout"));
    assertEquals("10s", config.getRawValue("qits.edge.shutdown.linger"));
  }

  @Test
  void theTrustPollersAreOnlyOnForTheEdgesOnQitsPrivate() {
    // qits-2816: application.properties turns both off for the public edge, which cannot reach the
    // private qits-certificates; the variant source turns them back on and, for the overlay edge,
    // names qits-certificates by its wire alias.
    Map<String, String> applicationProperties =
        Map.of("qits.trust.enabled", "false", "qits.workload-certificate.enabled", "false");
    for (String variant : new String[] {null, "private", "overlay"}) {
      SmallRyeConfig config =
          new SmallRyeConfigBuilder()
              .addDefaultInterceptors()
              .withProfile("prod")
              .withSources(
                  new PropertiesConfigSource(applicationProperties, "application.properties", 250))
              .withSources(new EnvConfigSource(Map.of("QITS_ENVIRONMENT", "prod"), 300))
              .withSources(new PrivateVariantConfigSource(() -> variant))
              .build();
      boolean on = variant != null;
      assertEquals(on, config.getValue("qits.trust.enabled", Boolean.class), variant);
      assertEquals(
          on, config.getValue("qits.workload-certificate.enabled", Boolean.class), variant);
      if (variant != null) {
        assertEquals(
            "http://prod-qits-certificates:8080/certificates/api/anchors",
            config.getValue("qits.trust.anchors-url", String.class));
        assertEquals(
            "http://prod-qits-certificates:8080/certificates/api/workload-certificates",
            config.getValue("qits.workload-certificate.url", String.class));
      } else {
        assertTrue(config.getOptionalValue("qits.trust.anchors-url", String.class).isEmpty());
      }
    }
  }

  @Test
  void bothVariantsReadQitsEvents() {
    // qits-2773: application.properties turns the bus off for the deployed public edge.
    for (String variant : new String[] {"private", "overlay"}) {
      PrivateVariantConfigSource source = new PrivateVariantConfigSource(() -> variant);
      assertEquals("true", source.getValue("qits.eventstream.enabled"), variant);
      assertEquals("true", source.getValue("qits.edge.catchup.required"), variant);
    }
  }

  @Test
  void theSeedEdgeReadsQitsEventsAndStillServesPublicly() {
    // qits-2773: a main deployment with a Hetzner token is the bootstrap's seed edge, a writer.
    for (Map<String, String> env :
        List.of(
            Map.of("QITS_EDGE_ACME_HETZNER_TOKEN_FILE", "/run/secrets/hetzner"),
            Map.of("QITS_DNS_HETZNER_TOKEN", "secret"))) {
      PrivateVariantConfigSource source = new PrivateVariantConfigSource(env::get);
      assertEquals(
          Map.of(
              "qits.edge.public.enabled", "true",
              "qits.eventstream.enabled", "true",
              "qits.edge.catchup.required", "true",
              "qits.telemetry.endpoint", "${qits.observability.url}/observability/api/otel",
              "qits.telemetry.bearer.enabled", "true"),
          source.getProperties(),
          env.keySet().toString());
      assertNull(source.getValue("qits.edge.exposure"));
    }
  }

  @Test
  void theMainDeploymentWithoutATokenIsStillEmpty() {
    for (Map<String, String> env :
        List.of(
            Map.<String, String>of(),
            Map.of("QITS_EDGE_ACME_HETZNER_TOKEN_FILE", " "),
            Map.of("QITS_DNS_HETZNER_TOKEN", ""))) {
      PrivateVariantConfigSource source = new PrivateVariantConfigSource(env::get);
      assertTrue(source.getProperties().isEmpty(), env.toString());
      assertNull(source.getValue("qits.eventstream.enabled"), env.toString());
    }
  }

  @Test
  void aVariantWithATokenGetsItsVariantMap() {
    Map<String, String> env =
        Map.of("QITS_VARIANT", "private", "QITS_EDGE_ACME_HETZNER_TOKEN_FILE", "/run/secrets/h");
    PrivateVariantConfigSource source = new PrivateVariantConfigSource(env::get);
    assertEquals(PrivateVariantConfigSource.VALUES, source.getProperties());
  }

  @Test
  void theTokenIsReadAtEveryCallNeverCached() {
    Map<String, String> env = new java.util.HashMap<>();
    PrivateVariantConfigSource source = new PrivateVariantConfigSource(env::get);
    assertNull(source.getValue("qits.eventstream.enabled"));
    env.put("QITS_DNS_HETZNER_TOKEN", "secret");
    assertEquals("true", source.getValue("qits.eventstream.enabled"));
  }

  @Test
  void theSeedValuesBeatTheProdLines() {
    SmallRyeConfig config =
        new SmallRyeConfigBuilder()
            .withProfile("prod")
            .withSources(
                new PropertiesConfigSource(
                    Map.of(
                        "%prod.qits.eventstream.enabled", "false",
                        "%prod.qits.edge.catchup.required", "false",
                        "%prod.qits.edge.public.enabled", "false"),
                    "application.properties",
                    250))
            .withSources(
                new PrivateVariantConfigSource(
                    Map.of("QITS_EDGE_ACME_HETZNER_TOKEN_FILE", "/run/secrets/h")::get))
            .build();
    assertEquals(true, config.getValue("qits.eventstream.enabled", Boolean.class));
    assertEquals(true, config.getValue("qits.edge.catchup.required", Boolean.class));
    assertEquals(
        true,
        config.getValue("qits.edge.public.enabled", Boolean.class),
        "the seed edge keeps serving publicly (qits-3262)");
  }

  @Test
  void theDeployedPublicEdgeIsStrippedAndEveryOtherEdgeIsNot() throws Exception {
    // qits-3262: application.properties as shipped, under %prod, then each edge on top.
    Map<String, String> shipped = new java.util.HashMap<>();
    // The main file, not the test resources' one of the same name on the classpath.
    try (var in =
        java.nio.file.Files.newInputStream(
            java.nio.file.Path.of("src/main/resources/application.properties"))) {
      java.util.Properties properties = new java.util.Properties();
      properties.load(in);
      properties.stringPropertyNames().stream()
          .filter(key -> key.endsWith("qits.edge.public.enabled"))
          .forEach(key -> shipped.put(key, properties.getProperty(key)));
    }
    assertEquals(
        Map.of("qits.edge.public.enabled", "true", "%prod.qits.edge.public.enabled", "false"),
        shipped);
    Map<String, Boolean> expected =
        Map.of(
            "public", false,
            "seed", true,
            "operator", true);
    Map<String, Map<String, String>> envs =
        Map.of(
            "public", Map.of(),
            "seed", Map.of("QITS_EDGE_ACME_HETZNER_TOKEN_FILE", "/run/secrets/h"),
            "operator", Map.of("QITS_EDGE_PUBLIC_ENABLED", "true"));
    for (Map.Entry<String, Map<String, String>> edge : envs.entrySet()) {
      SmallRyeConfig config =
          new SmallRyeConfigBuilder()
              .withProfile("prod")
              .withSources(new PropertiesConfigSource(shipped, "application.properties", 250))
              .withSources(new EnvConfigSource(edge.getValue(), 300))
              .withSources(new PrivateVariantConfigSource(edge.getValue()::get))
              .build();
      assertEquals(
          expected.get(edge.getKey()),
          config.getValue("qits.edge.public.enabled", Boolean.class),
          edge.getKey());
    }
  }

  @Test
  void onlyThePublicEdgeExportsToItsLoopbackAndNoEdgePullsIt() {
    // qits-2774: the %prod lines of application.properties, then each variant on top.
    Map<String, String> applicationProperties =
        Map.of(
            "qits.observability.url", "http://dev-qits-observability:8080",
            "qits.telemetry.endpoint", "${qits.observability.url}/observability/api/otel",
            "qits.telemetry.bearer.enabled", "true",
            "%prod.qits.telemetry.endpoint", "http://127.0.0.1:8080/edge-telemetry",
            "%prod.qits.telemetry.bearer.enabled", "false");
    Map<String, Map<String, String>> envs =
        Map.of(
            "public", Map.of(),
            "private", Map.of("QITS_VARIANT", "private"),
            "overlay", Map.of("QITS_VARIANT", "overlay"),
            "seed", Map.of("QITS_DNS_HETZNER_TOKEN", "secret"));
    for (Map.Entry<String, Map<String, String>> edge : envs.entrySet()) {
      SmallRyeConfig config =
          new SmallRyeConfigBuilder()
              .addDefaultInterceptors()
              .withProfile("prod")
              .withSources(
                  new PropertiesConfigSource(applicationProperties, "application.properties", 250))
              .withSources(new EnvConfigSource(Map.of("QITS_DOMAIN", "example.test"), 300))
              .withSources(new PrivateVariantConfigSource(edge.getValue()::get))
              .build();
      String name = edge.getKey();
      boolean loopback = name.equals("public");
      assertEquals(
          loopback
              ? "http://127.0.0.1:8080/edge-telemetry"
              : name.equals("overlay")
                  ? "https://observability.qits.example.test/observability/api/otel"
                  // the seed edge keeps the alias; the private edge dials it since qits-3259 T4.2
                  : "http://dev-qits-observability:8080/observability/api/otel",
          config.getValue("qits.telemetry.endpoint", String.class),
          name);
      assertEquals(
          !loopback, config.getValue("qits.telemetry.bearer.enabled", Boolean.class), name);
      assertEquals(
          java.util.Optional.empty(),
          config.getOptionalValue("qits.edge.telemetry.pull-url", String.class),
          name + ": nothing pulls from node.<domain> since qits-3262");
    }
  }

  @Test
  void theServiceFileRegistersIt() throws Exception {
    // Main and test resources each carry a service file: read them all.
    boolean listed = false;
    var files =
        getClass()
            .getClassLoader()
            .getResources("META-INF/services/org.eclipse.microprofile.config.spi.ConfigSource");
    while (files.hasMoreElements()) {
      try (var in = files.nextElement().openStream()) {
        listed |=
            new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                .lines()
                .anyMatch(line -> line.strip().equals(PrivateVariantConfigSource.class.getName()));
      }
    }
    assertTrue(listed);
  }

  /** A source for {@code variant} whose environment holds {@code vars} too. */
  private static PrivateVariantConfigSource source(String variant, Map<String, String> vars) {
    return new PrivateVariantConfigSource(
        name -> PrivateVariantConfigSource.VARIANT.equals(name) ? variant : vars.get(name));
  }

  @Test
  void forwardModeIsOffWhenTheVariablesAreUnsetBlankOrOff() {
    // qits-3256: unset, blank, or the stored word `off` (no setting is stored empty) is today's
    // edge exactly.
    for (Map<String, String> vars :
        List.of(
            Map.<String, String>of(),
            Map.of(
                PrivateVariantConfigSource.PRIVATE_FORWARD_TO, "",
                PrivateVariantConfigSource.OVERLAY_FORWARD_TO, "  "),
            Map.of(
                PrivateVariantConfigSource.PRIVATE_FORWARD_TO, "off",
                PrivateVariantConfigSource.OVERLAY_FORWARD_TO, " OFF "))) {
      PrivateVariantConfigSource privateEdge = source("private", vars);
      PrivateVariantConfigSource overlayEdge = source("overlay", vars);
      assertNull(privateEdge.getValue(PrivateVariantConfigSource.FORWARD_TO_KEY), vars.toString());
      assertNull(overlayEdge.getValue(PrivateVariantConfigSource.FORWARD_TO_KEY), vars.toString());
      assertEquals(PrivateVariantConfigSource.VALUES, privateEdge.getProperties());
      assertEquals(PrivateVariantConfigSource.OVERLAY, overlayEdge.getProperties());
    }
  }

  @Test
  void eachVariantForwardsToItsOwnTarget() {
    Map<String, String> vars =
        Map.of(
            PrivateVariantConfigSource.PRIVATE_FORWARD_TO, " dev-qits-dns:5300 ",
            PrivateVariantConfigSource.OVERLAY_FORWARD_TO, "dev-qits-dns:53");

    PrivateVariantConfigSource privateEdge = source("private", vars);
    assertEquals(
        "dev-qits-dns:5300", privateEdge.getValue(PrivateVariantConfigSource.FORWARD_TO_KEY));
    assertTrue(privateEdge.getPropertyNames().contains(PrivateVariantConfigSource.FORWARD_TO_KEY));
    assertEquals(
        "dev-qits-dns:53",
        source("overlay", vars).getValue(PrivateVariantConfigSource.FORWARD_TO_KEY));

    assertNull(
        source(null, vars).getValue(PrivateVariantConfigSource.FORWARD_TO_KEY),
        "the public edge reads neither");
    assertNull(
        source("private", Map.of(PrivateVariantConfigSource.OVERLAY_FORWARD_TO, "dev-qits-dns:53"))
            .getValue(PrivateVariantConfigSource.FORWARD_TO_KEY),
        "the private edge never takes the overlay edge's target");
  }

  @Test
  void theForwardTargetReachesTheConfigAndAnEnvVarStillWins() {
    SmallRyeConfig forwarding =
        new SmallRyeConfigBuilder()
            .withSources(
                source(
                    "overlay",
                    Map.of(PrivateVariantConfigSource.OVERLAY_FORWARD_TO, "dev-qits-dns:53")))
            .build();
    assertEquals(
        "dev-qits-dns:53",
        forwarding.getOptionalValue("qits.edge.dns.forward-to", String.class).orElseThrow());

    SmallRyeConfig overridden =
        new SmallRyeConfigBuilder()
            .withSources(new EnvConfigSource(Map.of("QITS_EDGE_DNS_FORWARD_TO", "other:53"), 300))
            .withSources(
                source(
                    "overlay",
                    Map.of(PrivateVariantConfigSource.OVERLAY_FORWARD_TO, "dev-qits-dns:53")))
            .build();
    assertEquals("other:53", overridden.getRawValue("qits.edge.dns.forward-to"));

    SmallRyeConfig off =
        new SmallRyeConfigBuilder()
            .withSources(
                source("private", Map.of(PrivateVariantConfigSource.PRIVATE_FORWARD_TO, "")))
            .build();
    assertTrue(off.getOptionalValue("qits.edge.dns.forward-to", String.class).isEmpty());
  }
}
