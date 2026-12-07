package eu.wohlben.qits.edge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The two writing edges of qits-2784: the volume lease keeps their ACME orders single. (Their host
 * records left with qits-3256 D3; qits-dns writes the zone.)
 */
class EdgeWritersTest {

  @TempDir Path dir;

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
