package eu.wohlben.qits.edge.wireguard;

import eu.wohlben.qits.edge.WireguardConfig;
import eu.wohlben.qits.edge.WireguardPeers;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.quarkus.runtime.ShutdownDelayInitiatedEvent;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/**
 * Where each tunnel peer connects from on the internet (qits-2797): one INFO line on {@link
 * #CATEGORY} per peer whose WireGuard endpoint changed, never one per request.
 *
 * <pre>
 * wireguard peer endpoint: &lt;name&gt; &lt;tunnel ip&gt; at &lt;ip:port&gt; (was &lt;ip:port|none&gt;)
 * </pre>
 *
 * <p><b>Why.</b> The public edge sees every internet client as the swarm ingress ({@code
 * ClientAddress}), and nothing short of a PROXY-protocol front changes that (epic qits-2826). Every
 * person, agent and runner reaches the platform through this tunnel, though, and wireguard-go
 * already knows the real address each peer's last authenticated packet came from. So the answer to
 * "from where is this peer connecting" is read here instead.
 *
 * <p><b>How.</b> Every {@link #INTERVAL} the device is asked {@code get=1} and each peer's {@code
 * endpoint=} is compared with the last one seen. The first answer after start names every peer that
 * has an endpoint ({@code was none}); a peer that roams or reconnects from a new address or port is
 * named again; a peer that is gone from the device is forgotten without a line. A failed ask is a
 * DEBUG line and the next one tries again. The answer also carries the device's private key, which
 * is never read or kept: only the endpoints are parsed out of it ({@link Uapi#endpoints}).
 *
 * <p><b>Stopped before anything else at shutdown, and never a last ask.</b> What held qits-2818's
 * old tasks past their grace period is not known, and a UAPI ask at shutdown is a prime suspect
 * (d5bf30d asked {@code get=1} every 30 s and once more at stop). So the poller is cancelled on
 * {@link ShutdownDelayInitiatedEvent}, Quarkus' first shutdown pass, before the HTTP drain and the
 * linger, and again on {@link ShutdownEvent} in case that pass did not run. Cancelling never waits:
 * {@code shutdownNow} interrupts an ask in flight, which closes its socket channel, and an ask that
 * starts after the cancel returns at once without dialling. Off wherever {@code
 * qits.edge.wireguard.enabled} is false (the public and overlay edges).
 *
 * <p><b>The endpoints are saved too</b> (qits-3259), to {@code qits.edge.wireguard.endpoints-file}
 * ({@code /work/.wireguard/endpoints.json}, on the WireGuard volume beside the key), so the
 * qits-3259 gateway can import the key and the endpoints and start the handshakes itself:
 *
 * <pre>
 * {"peers":[{"publicKey":"&lt;base64&gt;","endpoint":"&lt;ip:port&gt;"}],"savedAt":"&lt;ISO-8601&gt;"}
 * </pre>
 *
 * <p>Peers are sorted by key; {@code endpoint} is {@code ip:port} or {@code [ip6]:port}, as
 * wireguard-go reports it. The file is the last endpoint KNOWN per peer, not only what the device
 * holds this second: a peer that has not handshaken since a restart keeps its saved endpoint, and
 * the file written by the previous task is read at start for that. A peer is dropped once the
 * served peer set ({@code LivePeers}) is known and no longer names it. The file is written only
 * when that content changes, to a temporary file in the same directory that is then moved over the
 * old one, so a reader never sees half a file. A failed write is a WARN, and the next ask tries
 * again.
 */
@ApplicationScoped
public class PeerEndpoints {

  /** The logger the line is written on, beside the per-request peer log. */
  static final String CATEGORY = "eu.wohlben.qits.edge.peer.endpoint";

  /** How often the device is asked. A change is logged at most this late. */
  static final Duration INTERVAL = Duration.ofSeconds(10);

  private static final Logger LOG = Logger.getLogger(CATEGORY);

  @Inject WireguardConfig config;

  @Inject LivePeers peers;

  private Path socket;

  private Supplier<List<WireguardPeers.Peer>> served;

  /** The last endpoint seen per public key; only the poller thread touches it. */
  private final Map<String, String> seen = new HashMap<>();

  private volatile ScheduledExecutorService poller;

  /** Set at the first shutdown pass; from then on nothing dials the device. */
  private volatile boolean stopped;

  /** Where the endpoints are saved; null saves nothing. */
  private Path file;

  /** The last endpoint known per public key, as saved or to be saved; poller thread only. */
  private final Map<String, String> known = new TreeMap<>();

  /** What the file holds now, or null before the first write of this process. */
  private Map<String, String> saved;

  Clock clock = Clock.systemUTC();

  PeerEndpoints() {}

  /** Over {@code socket} with these peers, for a test: no CDI and no timer. */
  PeerEndpoints(Path socket, Supplier<List<WireguardPeers.Peer>> served) {
    this(socket, served, null);
  }

  /** As above, saving to {@code file} (qits-3259). */
  PeerEndpoints(Path socket, Supplier<List<WireguardPeers.Peer>> served, Path file) {
    this.socket = socket;
    this.served = served;
    this.file = file;
    readSaved();
  }

  void start(@Observes StartupEvent ignored) {
    if (!config.enabled()) {
      return;
    }
    socket = Path.of(config.uapiSocket());
    served = peers::peers;
    file = Path.of(config.endpointsFile());
    readSaved();
    schedule(INTERVAL);
  }

  /** Starts asking every {@code interval}, the first ask one interval from now. */
  synchronized void schedule(Duration interval) {
    if (stopped || poller != null) {
      return;
    }
    ScheduledExecutorService schedule =
        Executors.newSingleThreadScheduledExecutor(
            new DefaultThreadFactory("edge-wireguard-peer-endpoints", true));
    schedule.scheduleWithFixedDelay(
        this::pollQuietly, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
    poller = schedule;
  }

  /** Quarkus' first shutdown pass, before the drain and the linger: the poller goes first. */
  void stopping(@Observes ShutdownDelayInitiatedEvent ignored) {
    stop();
  }

  /** The last pass, in case the first did not run. Idempotent. */
  void stopped(@Observes ShutdownEvent ignored) {
    stop();
  }

  /** Cancels the poller without waiting for it, and keeps any later ask from dialling. */
  void stop() {
    stopped = true;
    ScheduledExecutorService schedule;
    synchronized (this) {
      schedule = poller;
      poller = null;
    }
    if (schedule != null) {
      schedule.shutdownNow();
    }
  }

  /** Whether the poller is running, for a test. */
  boolean polling() {
    return poller != null;
  }

  private void pollQuietly() {
    try {
      poll().forEach(LOG::info);
    } catch (RuntimeException failure) {
      // A scheduled task that throws is never run again: one bad answer must not end the log.
      LOG.debugf(failure, "wireguard peer endpoints not read");
    }
  }

  /** One ask: the lines for every endpoint that changed since the last one. */
  List<String> poll() {
    if (stopped) {
      return List.of();
    }
    String answer;
    try {
      answer = Uapi.exchange(socket, Uapi.GET);
    } catch (IOException failed) {
      LOG.debugf("wireguard peer endpoints not read: get=1 failed: %s", failed.getMessage());
      return List.of();
    }
    if (Uapi.errno(answer) != 0) {
      LOG.debugf("wireguard peer endpoints not read: get=1 answered errno=%d", Uapi.errno(answer));
      return List.of();
    }
    Map<String, String> now = Uapi.endpoints(answer);
    List<String> lines = changes(now);
    save(now);
    return lines;
  }

  /** Reads what the previous task saved, so a peer that is quiet now keeps its endpoint. */
  private void readSaved() {
    if (file == null || !Files.isRegularFile(file)) {
      return;
    }
    try {
      JsonArray entries =
          new JsonObject(Files.readString(file, StandardCharsets.UTF_8)).getJsonArray("peers");
      Map<String, String> read = new TreeMap<>();
      for (int i = 0; entries != null && i < entries.size(); i++) {
        JsonObject entry = entries.getJsonObject(i);
        String key = entry.getString("publicKey");
        String endpoint = entry.getString("endpoint");
        if (key != null && endpoint != null && !endpoint.isBlank()) {
          read.put(key, endpoint);
        }
      }
      known.putAll(read);
      saved = read;
    } catch (IOException | RuntimeException unreadable) {
      LOG.warnf("%s could not be read, it is written anew: %s", file, unreadable.toString());
    }
  }

  /**
   * Merges {@code now} into the known endpoints, drops peers the served set no longer names, and
   * writes the file when that changed it. Never throws.
   */
  void save(Map<String, String> now) {
    if (file == null) {
      return;
    }
    known.putAll(now);
    List<WireguardPeers.Peer> current = served.get();
    if (!current.isEmpty()) {
      Set<String> keys = new HashSet<>();
      current.forEach(peer -> keys.add(peer.publicKey()));
      known.keySet().retainAll(keys);
    }
    if (known.equals(saved)) {
      return;
    }
    Map<String, String> content = new TreeMap<>(known);
    try {
      write(file, document(content, clock));
      saved = content;
    } catch (IOException | RuntimeException failed) {
      LOG.warnf("%s not written, the next ask tries again: %s", file, failed.toString());
    }
  }

  /** The file's content: the peers by key, then when it was written. */
  static String document(Map<String, String> endpoints, Clock clock) {
    JsonArray peers = new JsonArray();
    new TreeMap<>(endpoints)
        .forEach(
            (key, endpoint) ->
                peers.add(new JsonObject().put("publicKey", key).put("endpoint", endpoint)));
    return new JsonObject()
            .put("peers", peers)
            .put("savedAt", clock.instant().toString())
            .encodePrettily()
        + "\n";
  }

  /** Writes {@code content} to a temporary file beside {@code target}, then moves it over. */
  static void write(Path target, String content) throws IOException {
    Path temporary = target.resolveSibling(target.getFileName() + ".tmp");
    Files.writeString(temporary, content, StandardCharsets.UTF_8);
    try {
      Files.move(
          temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (AtomicMoveNotSupportedException unsupported) {
      Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  /** Records {@code now} as the endpoints seen and returns a line per peer whose endpoint moved. */
  List<String> changes(Map<String, String> now) {
    Map<String, WireguardPeers.Peer> byKey = new HashMap<>();
    for (WireguardPeers.Peer peer : served.get()) {
      byKey.put(peer.publicKey(), peer);
    }
    List<String> lines = new ArrayList<>();
    now.forEach(
        (key, endpoint) -> {
          String before = seen.get(key);
          if (endpoint.equals(before)) {
            return;
          }
          WireguardPeers.Peer peer = byKey.get(key);
          lines.add(
              "wireguard peer endpoint: "
                  + (peer == null ? "-" : LivePeers.printable(peer.name()))
                  + " "
                  + (peer == null ? "-" : peer.tunnelIp().getHostAddress())
                  + " at "
                  + LivePeers.printable(endpoint)
                  + " (was "
                  + (before == null ? "none" : LivePeers.printable(before))
                  + ")");
        });
    seen.keySet().retainAll(now.keySet());
    seen.putAll(now);
    return lines;
  }
}
