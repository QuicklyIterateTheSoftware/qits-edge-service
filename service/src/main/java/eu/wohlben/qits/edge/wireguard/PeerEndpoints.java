package eu.wohlben.qits.edge.wireguard;

import eu.wohlben.qits.edge.WireguardConfig;
import eu.wohlben.qits.edge.WireguardPeers;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.quarkus.runtime.ShutdownDelayInitiatedEvent;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

  PeerEndpoints() {}

  /** Over {@code socket} with these peers, for a test: no CDI and no timer. */
  PeerEndpoints(Path socket, Supplier<List<WireguardPeers.Peer>> served) {
    this.socket = socket;
    this.served = served;
  }

  void start(@Observes StartupEvent ignored) {
    if (!config.enabled()) {
      return;
    }
    socket = Path.of(config.uapiSocket());
    served = peers::peers;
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
    return changes(Uapi.endpoints(answer));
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
