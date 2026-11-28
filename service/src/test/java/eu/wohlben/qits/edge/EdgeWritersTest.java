package eu.wohlben.qits.edge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.runtime.configuration.DurationConverter;
import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The two writing edges of qits-2784: the public edge and {@code qits-edge-private} plan the same
 * records for the same public table, a failed fetch on the private edge never deletes, and the
 * volume lease keeps their ACME orders single.
 */
class EdgeWritersTest {

  private static final String NODE_IP = "46.224.171.33";
  private static final String TUNNEL = "100.96.0.1";

  @TempDir Path dir;

  private static EdgeConfig config(String exposure) {
    SmallRyeConfig config =
        new SmallRyeConfigBuilder()
            .withMapping(EdgeConfig.class)
            .withSources(
                new EnvConfigSource(
                    Map.of(
                        "QITS_EDGE_DOMAIN", "wohlben.eu",
                        "QITS_EDGE_ENVIRONMENTS", "dev",
                        "QITS_EDGE_DEFAULT_ENVIRONMENT", "dev",
                        "QITS_EDGE_EXPOSURE", exposure,
                        "QITS_EDGE_DNS_NODE_ADDRESS", NODE_IP),
                    300))
            .withConverter(Duration.class, 200, new DurationConverter())
            .build();
    return config.getConfigMapping(EdgeConfig.class);
  }

  /** The deployer's public table: two public hosts and two private withdrawals. */
  private static JsonObject publicTable() {
    return new JsonObject()
        .put("edge", "public")
        .put("version", 1795735116882L)
        .put(
            "applications",
            new JsonArray()
                .add(application("qits-ci", "ci", "/ci"))
                .add(application("qits-landing", "landing", "/")))
        .put(
            "withdrawn",
            new JsonArray()
                .add(withdrawn("qits-projects", "projects"))
                .add(withdrawn("qits-mirror", "mirror")));
  }

  private static JsonObject application(String name, String host, String path) {
    return new JsonObject()
        .put("environment", "dev")
        .put("application", name)
        .put("browserHost", host)
        .put(
            "endpoints",
            new JsonArray()
                .add(
                    new JsonObject()
                        .put("path", path)
                        .put("upstreamHost", "dev-" + name)
                        .put("upstreamPort", 8080)));
  }

  private static JsonObject withdrawn(String name, String host) {
    return new JsonObject()
        .put("environment", "dev")
        .put("application", name)
        .put("host", host)
        .put("exposure", "private");
  }

  /** The public edge's served table, as {@link RouteTables} serves it. */
  private static EdgeRoutes served(JsonObject table) {
    EdgeRoutes routes = new EdgeRoutes();
    routes.config =
        (EdgeConfig)
            Proxy.newProxyInstance(
                EdgeConfig.class.getClassLoader(),
                new Class<?>[] {EdgeConfig.class},
                (proxy, method, args) -> {
                  if ("exposure".equals(method.getName())) {
                    return ExposureClass.PUBLIC;
                  }
                  throw new UnsupportedOperationException(method.getName());
                });
    routes.serve(table.getLong("version"), table);
    return routes;
  }

  private static HostRecords.PublicTable fetched(
      java.util.concurrent.Callable<JsonObject> fetch, EdgeConfig config) {
    return HostRecords.PublicTable.fetched(
        fetch,
        table ->
            RouteTables.problem(
                table,
                RouteTables.PUBLIC,
                config.environments(),
                ExposureClass.PUBLIC,
                config.apps()));
  }

  private static HostRecords records(
      EdgeConfig config, HostRecords.PublicTable table, HostRecordsTest.FakeZone zone) {
    return new HostRecords(
        HostRecords.estate(
            config,
            () -> () -> "not-a-real-token",
            () -> true,
            table,
            () -> Map.of("qits", false),
            () -> true,
            () -> Optional.of(TUNNEL)),
        (bearer, domain) -> zone,
        Duration.ofDays(1));
  }

  /** A zone as a long-running platform leaves it: one stale owned CNAME and one stale private A. */
  private static HostRecordsTest.FakeZone lived() {
    HostRecordsTest.FakeZone zone = new HostRecordsTest.FakeZone();
    zone.put("retired.qits", "CNAME", 60, "public", "node.wohlben.eu.");
    zone.put("gone.qits", "A", 60, "private", TUNNEL);
    return zone;
  }

  // ---- equal plans ----

  @Test
  void bothWritingEdgesMakeTheSamePlanForTheSameTable() throws Exception {
    JsonObject table = publicTable();
    HostRecordsTest.FakeZone byPublic = lived();
    HostRecordsTest.FakeZone byPrivate = lived();

    records(config("public"), HostRecords.PublicTable.served(served(table)), byPublic).reconcile();
    EdgeConfig privateConfig = config("private");
    records(privateConfig, fetched(() -> table.copy(), privateConfig), byPrivate).reconcile();

    assertFalse(byPublic.writes.isEmpty(), "the pass wrote something");
    assertEquals(byPublic.writes, byPrivate.writes, "the same writes, in the same order");
    assertEquals(byPublic.rrsets, byPrivate.rrsets, "the same zone afterwards");
    assertNotNull(byPrivate.at("ci.qits", "CNAME"), byPrivate.rrsets.toString());
    assertNotNull(byPrivate.at("projects.qits", "A"), "the private hosts' A, from withdrawn");
    assertTrue(
        byPrivate.writes.contains("delete retired.qits CNAME"),
        "an authoritative pass deletes what nothing wants: " + byPrivate.writes);

    // ...and an overlap writes nothing more: the second writer finds the zone converged.
    int before = byPublic.writes.size();
    records(privateConfig, fetched(() -> table.copy(), privateConfig), byPublic).reconcile();
    assertEquals(before, byPublic.writes.size(), "idempotent: " + byPublic.writes);
  }

  // ---- the delete guard ----

  @Test
  void aFailedPublicTableFetchIsASeedPassThatDeletesNothing() throws Exception {
    EdgeConfig privateConfig = config("private");
    AtomicInteger fetches = new AtomicInteger();
    HostRecordsTest.FakeZone zone = lived();
    zone.put("registry.qits", "CNAME", 60, "public", "node.wohlben.eu.");

    HostRecords records =
        records(
            privateConfig,
            fetched(
                () -> {
                  fetches.incrementAndGet();
                  throw new IllegalStateException("http://dev-qits-deployments:8080 answered 503");
                },
                privateConfig),
            zone);
    records.reconcile();

    assertEquals(1, fetches.get(), "fetched on the pass");
    assertTrue(
        zone.writes.stream().noneMatch(write -> write.startsWith("delete")),
        "nothing is deleted: " + zone.writes);
    assertNotNull(zone.at("registry.qits", "CNAME"));
    assertNotNull(zone.at("retired.qits", "CNAME"), "not even a record nothing wants");
    assertNotNull(zone.at("gone.qits", "A"));
    assertNotNull(zone.at("node", "A"), "the seed pass still writes what code knows");
  }

  @Test
  void aRefusedPublicTableIsTreatedAsAFailedFetch() throws Exception {
    EdgeConfig privateConfig = config("private");
    HostRecordsTest.FakeZone zone = lived();
    // The private table at the public door's address: wrong edge, refused, so nothing is deleted.
    JsonObject wrong = publicTable().put("edge", "private");

    records(privateConfig, fetched(() -> wrong, privateConfig), zone).reconcile();

    assertTrue(
        zone.writes.stream().noneMatch(write -> write.startsWith("delete")),
        zone.writes.toString());
  }

  @Test
  void aFetchThatFailsAfterOneThatWorkedForgetsTheTable() throws Exception {
    EdgeConfig privateConfig = config("private");
    AtomicBoolean up = new AtomicBoolean(true);
    HostRecords.PublicTable table =
        fetched(
            () -> {
              if (!up.get()) {
                throw new java.io.IOException("connection refused");
              }
              return publicTable();
            },
            privateConfig);
    table.refresh();
    assertTrue(table.routes().isPresent());
    up.set(false);
    table.refresh();
    assertTrue(table.routes().isEmpty(), "a stale table could miss a host and delete its record");
  }

  // ---- the lease ----

  private static final AcmeLease.DatabaseLease OWN_DATABASE =
      new AcmeLease.DatabaseLease() {
        @Override
        public boolean acquire(Duration duration) {
          return true;
        }

        @Override
        public void release() {}
      };

  private AcmeLease lease(String edge, Clock clock) {
    return new AcmeLease(OWN_DATABASE, dir.resolve("acme").resolve("lease"), clock, edge);
  }

  @Test
  void twoEdgesWithTheirOwnDatabasesOnOneVolumeOrderOnce() throws Exception {
    // Each writer's database lease is in its own database, so both always get it: the volume lease
    // is what keeps the order single, and the renewal check read under it is what stops the second.
    AcmeLease publicEdge = lease("qits-edge", Clock.systemUTC());
    AcmeLease privateEdge = lease("qits-edge-private", Clock.systemUTC());
    AtomicBoolean installed = new AtomicBoolean();
    List<String> orders = new ArrayList<>();

    assertTrue(publicEdge.acquire(Duration.ofMinutes(30)));
    assertFalse(
        EdgeCertificateManager.orderOnce(
            privateEdge, Duration.ofMinutes(30), () -> true, () -> orders.add("private")),
        "the other edge holds the volume lease");
    assertTrue(Files.readString(publicEdge.file()).contains("edge=qits-edge\n"));
    installed.set(true); // the public edge's order lands on the volume
    publicEdge.release();
    assertFalse(Files.exists(publicEdge.file()), "released");

    assertFalse(
        EdgeCertificateManager.orderOnce(
            privateEdge,
            Duration.ofMinutes(30),
            () -> !installed.get(),
            () -> orders.add("private")),
        "the certificate is current by the time the second edge holds the lease");
    assertEquals(List.of(), orders);
    assertFalse(Files.exists(privateEdge.file()), "and the lease is released again");

    assertTrue(
        EdgeCertificateManager.orderOnce(
            privateEdge, Duration.ofMinutes(30), () -> true, () -> orders.add("private")));
    assertEquals(List.of("private"), orders);
  }

  @Test
  void aStaleLeaseIsTakenOverAndALiveOneIsNot() throws Exception {
    Instant now = Instant.parse("2027-01-22T10:00:00Z");
    AcmeLease died =
        lease("qits-edge", Clock.fixed(now.minus(Duration.ofHours(1)), ZoneOffset.UTC));
    assertTrue(died.acquire(Duration.ofMinutes(30)), "a holder that died mid-order");

    AcmeLease taker = lease("qits-edge-private", Clock.fixed(now, ZoneOffset.UTC));
    assertTrue(taker.acquire(Duration.ofMinutes(30)), "expired 30 minutes ago: taken over");
    String held = Files.readString(taker.file());
    assertTrue(held.contains("edge=qits-edge-private\n"), held);
    assertTrue(held.contains("expires=2027-01-22T10:30:00Z"), held);

    AcmeLease late = lease("qits-edge", Clock.fixed(now.plusSeconds(60), ZoneOffset.UTC));
    assertFalse(late.acquire(Duration.ofMinutes(30)), "a live lease is not taken over");
    died.release();
    assertTrue(Files.exists(taker.file()), "a holder never releases another's lease");
    try (var stream = Files.list(taker.file().getParent())) {
      assertEquals(List.of("lease"), stream.map(p -> p.getFileName().toString()).toList());
    }
  }

  @Test
  void aRefusedVolumeLeaseReleasesTheDatabaseLease() throws Exception {
    AtomicInteger released = new AtomicInteger();
    AcmeLease.DatabaseLease counting =
        new AcmeLease.DatabaseLease() {
          @Override
          public boolean acquire(Duration duration) {
            return true;
          }

          @Override
          public void release() {
            released.incrementAndGet();
          }
        };
    assertTrue(lease("qits-edge", Clock.systemUTC()).acquire(Duration.ofMinutes(30)));
    AcmeLease second =
        new AcmeLease(counting, dir.resolve("acme").resolve("lease"), Clock.systemUTC(), "x");
    assertFalse(second.acquire(Duration.ofMinutes(30)));
    assertEquals(1, released.get(), "no database lease is left held for 30 minutes");
  }
}
