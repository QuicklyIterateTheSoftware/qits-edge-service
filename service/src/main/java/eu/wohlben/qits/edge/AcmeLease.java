package eu.wohlben.qits.edge;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jboss.logging.Logger;

/**
 * One ACME order at a time, across every edge that may order: two leases, taken in this order and
 * released together.
 *
 * <ol>
 *   <li><b>The database lease</b>, a row in {@code edge_acme_lease} of this edge's own database: it
 *       keeps the rolling tasks of ONE edge application from competing (a start-first swap has
 *       two).
 *   <li><b>The volume lease</b> (qits-2784), {@code <qits.edge.acme.directory>/acme/lease} on the
 *       shared {@code qits-edge-letsencrypt} volume: it keeps the two WRITING edges from competing.
 *       The public edge and {@code qits-edge-private} each hold their database lease in a different
 *       database on a different server, so only the volume both mount read-write is common to them.
 * </ol>
 *
 * <p>The volume lease is a file created with {@code CREATE_NEW} (O_EXCL) holding the owner, the
 * edge application and the expiry. A file whose expiry has passed — its holder died mid-order — is
 * taken over: it is renamed aside atomically (only one taker can rename one file), checked to
 * really be the stale one, and the lease is then created afresh. Its span is the database lease's,
 * 30 minutes, which covers an order's DNS waits. The lease assumes one node, exactly as the shared
 * volume does.
 *
 * <p>The caller reads its renewal decision again once both are held ({@code
 * EdgeCertificateManager}), so an edge that waited behind the other's order finds the new
 * certificate and orders nothing.
 */
@ApplicationScoped
public class AcmeLease {

  private static final Logger LOG = Logger.getLogger(AcmeLease.class);

  /** The per-application half: one edge application's own tasks. */
  interface DatabaseLease {
    boolean acquire(Duration duration) throws Exception;

    void release();
  }

  /** What one lease file says. */
  record Holder(String owner, String edge, Instant expiresAt) {

    String render() {
      return "owner=" + owner + "\nedge=" + edge + "\nexpires=" + expiresAt + "\n";
    }

    static Optional<Holder> parse(String text) {
      String owner = null;
      String edge = null;
      Instant expires = null;
      for (String line : text.split("\\R")) {
        int equals = line.indexOf('=');
        if (equals < 0) {
          continue;
        }
        String value = line.substring(equals + 1).strip();
        switch (line.substring(0, equals).strip()) {
          case "owner" -> owner = value;
          case "edge" -> edge = value;
          case "expires" -> {
            try {
              expires = Instant.parse(value);
            } catch (RuntimeException unreadable) {
              expires = null;
            }
          }
          default -> {}
        }
      }
      return owner == null || expires == null
          ? Optional.empty()
          : Optional.of(new Holder(owner, edge, expires));
    }
  }

  private final DatabaseLease database;
  private final Path file;
  private final Clock clock;
  private final String edge;
  private final String owner = UUID.randomUUID().toString();

  @Inject
  AcmeLease(@io.quarkus.agroal.DataSource("edge") DataSource dataSource, AcmeConfig acme) {
    this(
        database(dataSource),
        acme.directory().resolve("acme").resolve("lease"),
        Clock.systemUTC(),
        Optional.ofNullable(System.getenv("QITS_APPLICATION")).orElse("qits-edge"));
  }

  /** For a suite: the database half, the lease file, the clock and this edge's name. */
  AcmeLease(DatabaseLease database, Path file, Clock clock, String edge) {
    this.database = database;
    this.file = file;
    this.clock = clock;
    this.edge = edge;
  }

  /** The lease file, {@code <directory>/acme/lease}. */
  Path file() {
    return file;
  }

  /**
   * Both leases for {@code duration}, or neither.
   *
   * @return false when another task of this edge, or the other writing edge, holds one
   */
  public boolean acquire(Duration duration) throws Exception {
    if (!database.acquire(duration)) {
      return false;
    }
    boolean held = false;
    try {
      held = acquireFile(duration);
    } finally {
      if (!held) {
        database.release();
      }
    }
    return held;
  }

  /** Releases both; never throws — a lease left behind expires by itself. */
  public void release() {
    try {
      releaseFile();
    } finally {
      database.release();
    }
  }

  private boolean acquireFile(Duration duration) throws IOException {
    Files.createDirectories(file.getParent());
    Holder mine = new Holder(owner, edge, clock.instant().plus(duration));
    if (create(mine)) {
      return true;
    }
    Optional<Holder> there = read(file);
    if (there.isPresent() && there.get().owner().equals(owner)) {
      // Our own, from a reconcile that did not release: renewed in place.
      Path temporary = file.resolveSibling("lease." + owner + ".tmp");
      Files.writeString(temporary, mine.render(), StandardCharsets.UTF_8);
      Files.move(
          temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      return true;
    }
    if (there.isPresent() && !there.get().expiresAt().isBefore(clock.instant())) {
      LOG.infof(
          "the ACME lease on the shared volume is held by %s until %s",
          there.get().edge(), there.get().expiresAt());
      return false;
    }
    // Stale (or unreadable): rename it aside, and only the one taker whose rename succeeds goes on.
    Path aside = file.resolveSibling("lease.stale." + owner);
    try {
      Files.move(file, aside, StandardCopyOption.ATOMIC_MOVE);
    } catch (NoSuchFileException gone) {
      return create(mine);
    }
    Optional<Holder> moved = read(aside);
    if (moved.isPresent() && !moved.get().expiresAt().isBefore(clock.instant())) {
      // Between our read and our rename another taker replaced the stale lease with a live one:
      // put it back where it was and stand aside.
      try {
        Files.move(aside, file, StandardCopyOption.ATOMIC_MOVE);
      } catch (IOException ignored) {
        Files.deleteIfExists(aside);
      }
      return false;
    }
    Files.deleteIfExists(aside);
    LOG.infof(
        "took over the stale ACME lease on the shared volume%s",
        moved.map(holder -> " of " + holder.edge() + ", expired " + holder.expiresAt()).orElse(""));
    return create(mine);
  }

  private boolean create(Holder holder) throws IOException {
    try {
      Files.writeString(
          file,
          holder.render(),
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE_NEW,
          StandardOpenOption.WRITE);
      return true;
    } catch (FileAlreadyExistsException taken) {
      return false;
    }
  }

  private void releaseFile() {
    try {
      Optional<Holder> there = read(file);
      if (there.isPresent() && there.get().owner().equals(owner)) {
        Files.deleteIfExists(file);
      }
    } catch (Exception ignored) {
      // The lease expires by itself; release must never turn a successful issuance into a failure.
    }
  }

  private static Optional<Holder> read(Path path) throws IOException {
    try {
      return Holder.parse(Files.readString(path, StandardCharsets.UTF_8));
    } catch (NoSuchFileException gone) {
      return Optional.empty();
    }
  }

  private static DatabaseLease database(DataSource dataSource) {
    String owner = UUID.randomUUID().toString();
    return new DatabaseLease() {
      @Override
      public boolean acquire(Duration duration) throws Exception {
        String sql =
            """
            INSERT INTO edge_acme_lease (lease_name, owner_id, expires_at)
            VALUES ('certificate', ?, ?)
            ON CONFLICT (lease_name) DO UPDATE
              SET owner_id = EXCLUDED.owner_id, expires_at = EXCLUDED.expires_at
              WHERE edge_acme_lease.expires_at < CURRENT_TIMESTAMP
                 OR edge_acme_lease.owner_id = EXCLUDED.owner_id
            """;
        try (var connection = dataSource.getConnection();
            var statement = connection.prepareStatement(sql)) {
          statement.setString(1, owner);
          statement.setTimestamp(2, Timestamp.from(Instant.now().plus(duration)));
          return statement.executeUpdate() == 1;
        }
      }

      @Override
      public void release() {
        try (var connection = dataSource.getConnection();
            var statement =
                connection.prepareStatement(
                    "DELETE FROM edge_acme_lease WHERE lease_name = 'certificate' AND owner_id = ?")) {
          statement.setString(1, owner);
          statement.executeUpdate();
        } catch (Exception ignored) {
          // The lease expires by itself; release must never turn a successful issuance into a
          // failure.
        }
      }
    };
  }
}
