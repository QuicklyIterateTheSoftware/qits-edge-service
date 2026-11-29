package eu.wohlben.qits.edge;

import io.quarkus.oidc.client.OidcClients;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;
import java.util.function.Supplier;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The private edge pulls the public edge's telemetry and forwards it to qits-observability
 * (qits-2774).
 *
 * <p>The public edge sits on qits-net for good and cannot reach a private qits-observability; this
 * edge is on qits-private and reaches the public edge on its public host. Every {@code
 * qits.edge.telemetry.pull-interval} it asks {@code GET /edge-telemetry} ({@link
 * EdgeTelemetryRoute}) with its own {@code qits:system} bearer, and sends each batch unchanged to
 * {@code <qits.telemetry.endpoint>/v1/<signal>}, so the public edge's resource attributes stay its
 * own. The cursor moves past a batch only once it is forwarded (or refused for good, a 4xx no retry
 * changes), and the next pull acknowledges it. A pull that forwarded anything is followed at once.
 *
 * <p><b>What is lost.</b> A public-edge restart loses what it held, at most one interval; the new
 * epoch tells this puller to start again from the first batch. A full buffer drops the oldest
 * batches; the count is logged here once per pull that saw it grow.
 *
 * <p>The JDK client, not Vert.x': its calls make no spans, so forwarding telemetry makes none.
 */
@ApplicationScoped
public class EdgeTelemetryPull {

  static final Duration CALL_TIMEOUT = Duration.ofSeconds(10);

  private static final Logger LOG = Logger.getLogger(EdgeTelemetryPull.class);

  @Inject EdgeConfig config;

  @Inject OidcClients oidcClients;

  @ConfigProperty(name = "qits.telemetry.endpoint")
  String telemetryEndpoint;

  private volatile boolean running;

  private volatile Thread thread;

  /** The two calls a pull makes, so a suite can stand in for both. */
  interface Wire {

    /** {@code GET /edge-telemetry?epoch=&after=}: the drain document. */
    JsonObject drain(String epoch, long after) throws Exception;

    /** One batch to qits-observability: the status it answered. */
    int forward(String signal, String contentType, byte[] body) throws Exception;
  }

  /** The cursor and what a pull does with it; one per process. */
  static final class Puller {

    private final Wire wire;

    private String epoch;

    private long after;

    private long dropped;

    private long skipped;

    Puller(Wire wire) {
      this.wire = wire;
    }

    /**
     * One pull: drains, forwards in order, and stops at the first batch not taken.
     *
     * @return how many batches were handled: forwarded, or skipped as refused for good
     */
    int pullOnce() throws Exception {
      JsonObject drain = wire.drain(epoch, after);
      String answered = drain.getString("epoch");
      if (answered != null && !answered.equals(epoch)) {
        if (epoch != null) {
          LOG.info(
              "the public edge restarted: the telemetry it held before is lost, and its new"
                  + " batches are pulled from the first");
        }
        epoch = answered;
        after = 0;
        dropped = 0;
      }
      long droppedNow = drain.getLong("dropped", 0L);
      if (droppedNow > dropped) {
        LOG.warnf(
            "the public edge dropped %d telemetry batch(es) since the last pull, its buffer full;"
                + " %d since it started",
            droppedNow - dropped, droppedNow);
        dropped = droppedNow;
      }
      int forwarded = 0;
      JsonArray batches = drain.getJsonArray("batches", new JsonArray());
      for (int i = 0; i < batches.size(); i++) {
        JsonObject batch = batches.getJsonObject(i);
        long seq = batch.getLong("seq", after);
        // What a pulled batch says is only looked up: the path piece and the media type forwarded
        // are this process' constants, so no pulled text can steer this edge's bearer elsewhere.
        String signal = EdgeTelemetryRoute.signal(batch.getString("signal"));
        String type = EdgeTelemetryRoute.contentType(batch.getString("contentType"));
        byte[] body = decode(batch.getString("body"));
        if (signal == null || type == null || body == null || seq <= after) {
          skipped++;
          LOG.warnf(
              "a pulled telemetry batch is not one this edge forwards (signal, type or body);"
                  + " skipped, %d in all",
              skipped);
          if (seq > after) {
            after = seq;
          }
          forwarded++;
          continue;
        }
        int status = wire.forward(signal, type, body);
        if (status / 100 != 2) {
          if (!refusedForGood(status)) {
            // qits-observability is not taking anything now: keep the cursor, try again later.
            throw new IllegalStateException("qits-observability answered " + status);
          }
          // This one batch is refused whatever happens: skip it rather than stall behind it.
          LOG.warnf("qits-observability refused a %s batch with %d; it is skipped", signal, status);
        }
        after = batch.getLong("seq");
        forwarded++;
      }
      return forwarded;
    }

    /** A 4xx that a retry cannot change; 401, 403, 408 and 429 can. */
    static boolean refusedForGood(int status) {
      return status / 100 == 4 && status != 401 && status != 403 && status != 408 && status != 429;
    }

    private static byte[] decode(String body) {
      if (body == null) {
        return null;
      }
      try {
        return Base64.getDecoder().decode(body);
      } catch (IllegalArgumentException unreadable) {
        return null;
      }
    }

    /** The batches this process skipped as not forwardable. */
    long skipped() {
      return skipped;
    }

    long after() {
      return after;
    }

    String epoch() {
      return epoch;
    }
  }

  void start(@Observes StartupEvent ignored) {
    Optional<String> url = config.telemetry().pullUrl();
    if (config.exposure() != ExposureClass.PRIVATE || url.isEmpty() || url.get().isBlank()) {
      return;
    }
    String source = url.get().replaceAll("/+$", "") + EdgeTelemetryRoute.PATH;
    String sink = telemetryEndpoint.replaceAll("/+$", "") + "/v1/";
    Supplier<String> bearer =
        () ->
            oidcClients.getClient("qits").getTokens().await().atMost(CALL_TIMEOUT).getAccessToken();
    running = true;
    thread =
        Thread.ofVirtual()
            .name("edge-telemetry-pull")
            .start(() -> loop(source, sink, bearer, config.telemetry().pullInterval()));
    LOG.infof(
        "pulling the public edge's telemetry from %s every %s (qits-2774)",
        source, config.telemetry().pullInterval());
  }

  void stop(@Observes ShutdownEvent ignored) {
    running = false;
    Thread started = thread;
    if (started != null) {
      started.interrupt();
    }
  }

  private void loop(String source, String sink, Supplier<String> bearer, Duration interval) {
    try (HttpClient client =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(CALL_TIMEOUT)
            .build()) {
      Puller puller = new Puller(wire(client, source, sink, bearer));
      boolean failing = false;
      while (running) {
        boolean again = false;
        try {
          again = puller.pullOnce() > 0;
          if (failing) {
            LOG.info("the public edge's telemetry is pulled again");
            failing = false;
          }
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return;
        } catch (Exception failed) {
          if (!failing) {
            LOG.warnf(
                "could not pull the public edge's telemetry: %s; retrying every %s",
                failed.getMessage(), interval);
            failing = true;
          }
        }
        if (!again) {
          try {
            Thread.sleep(interval);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return;
          }
        }
      }
    }
  }

  private static Wire wire(HttpClient client, String source, String sink, Supplier<String> bearer) {
    return new Wire() {
      @Override
      public JsonObject drain(String epoch, long after) throws Exception {
        String query =
            "?after="
                + after
                + (epoch == null
                    ? ""
                    : "&epoch=" + URLEncoder.encode(epoch, StandardCharsets.UTF_8));
        HttpResponse<String> response =
            client.send(
                HttpRequest.newBuilder(URI.create(source + query))
                    .timeout(CALL_TIMEOUT)
                    .header("Authorization", "Bearer " + bearer.get())
                    .header("Accept", "application/json")
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
          throw new IllegalStateException(source + " answered " + response.statusCode());
        }
        return new JsonObject(response.body());
      }

      @Override
      public int forward(String signal, String contentType, byte[] body) throws Exception {
        HttpResponse<Void> response =
            client.send(
                HttpRequest.newBuilder(URI.create(sink + signal))
                    .timeout(CALL_TIMEOUT)
                    .header("Authorization", "Bearer " + bearer.get())
                    .header("Content-Type", contentType)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build(),
                HttpResponse.BodyHandlers.discarding());
        return response.statusCode();
      }
    };
  }
}
