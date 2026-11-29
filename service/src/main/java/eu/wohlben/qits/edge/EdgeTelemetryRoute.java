package eu.wohlben.qits.edge;

import eu.wohlben.qits.edge.telemetry.TelemetryBuffer;
import io.vertx.core.Future;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Base64;
import java.util.Map;
import org.jboss.logging.Logger;

/**
 * The public edge's telemetry, held for the private edge to pull (qits-2774).
 *
 * <p>{@code POST /edge-telemetry/v1/{traces,logs,metrics}} is where the public edge's own exporter
 * sends (its {@code qits.telemetry.endpoint} under {@code %prod}). It is answered only from the
 * loopback and only on the public edge, and holds the body as it came in {@link TelemetryBuffer}.
 *
 * <p>{@code GET /edge-telemetry?epoch=&after=} is the private edge's pull ({@link
 * EdgeTelemetryPull}): admitted for the private edge's own {@code qits:system} bearer alone ({@code
 * qits.edge.telemetry.puller}), because a pull deletes what it acknowledges. It acknowledges every
 * batch up to {@code after} of that epoch and returns the next ones, bodies in base64.
 *
 * <p>Every other edge answers both with 404, and so does every other caller of the ingest.
 */
@ApplicationScoped
public class EdgeTelemetryRoute {

  static final String PATH = "/edge-telemetry";

  /**
   * The three signals, each mapped to the path piece it is sent on. A caller's text is only ever
   * looked up here; what is used is the constant, never the text (qits-2774).
   */
  static final Map<String, String> SIGNALS =
      Map.of("traces", "traces", "logs", "logs", "metrics", "metrics");

  /** The two OTLP/HTTP encodings, by their media type; anything else is refused. */
  static final Map<String, String> CONTENT_TYPES =
      Map.of(
          "application/x-protobuf", "application/x-protobuf",
          "application/json", "application/json");

  /** The fixed path piece for a signal, or null when it is not one of the three. */
  static String signal(String value) {
    return value == null ? null : SIGNALS.get(value);
  }

  /**
   * The fixed media type for a {@code Content-Type} value, parameters dropped and case ignored, or
   * null when it is neither OTLP encoding.
   */
  static String contentType(String value) {
    if (value == null) {
      return null;
    }
    int semicolon = value.indexOf(';');
    String type = (semicolon < 0 ? value : value.substring(0, semicolon)).strip();
    return CONTENT_TYPES.get(type.toLowerCase(java.util.Locale.ROOT));
  }

  /** Far above one export batch, which the exporters keep to a few hundred KB. */
  static final long BODY_LIMIT = 8L * 1024 * 1024;

  private static final Logger LOG = Logger.getLogger(EdgeTelemetryRoute.class);

  @Inject EdgeAuth auth;

  @Inject EdgeConfig config;

  private volatile TelemetryBuffer buffer;

  void register(@Observes Router router) {
    router
        .route(PATH + "/v1/:signal")
        .method(HttpMethod.POST)
        // Ahead of EdgeRouter.ROUTE_ORDER, like /edge-route-table: answered here, never proxied.
        .order(100)
        .handler(BodyHandler.create(false).setBodyLimit(BODY_LIMIT))
        .handler(this::ingest);
    router.route(PATH).method(HttpMethod.GET).order(100).handler(this::drain);
  }

  /** The buffer, made on first use; null on an edge that holds none. */
  TelemetryBuffer buffer() {
    if (config.exposure() != ExposureClass.PUBLIC) {
      return null;
    }
    TelemetryBuffer held = buffer;
    if (held == null) {
      synchronized (this) {
        if (buffer == null) {
          buffer = new TelemetryBuffer(config.telemetry().bufferBytes());
        }
        held = buffer;
      }
    }
    return held;
  }

  private void ingest(RoutingContext context) {
    HttpServerRequest request = context.request();
    TelemetryBuffer held = buffer();
    String signal = signal(context.pathParam("signal"));
    if (held == null || !loopback(request) || signal == null) {
      request.response().setStatusCode(404).end();
      return;
    }
    String type = contentType(request.getHeader(HttpHeaders.CONTENT_TYPE));
    if (type == null) {
      request.response().setStatusCode(415).end();
      return;
    }
    held.add(signal, type, context.body().buffer().getBytes());
    // An empty Export*ServiceResponse: zero bytes is that message in protobuf.
    request
        .response()
        .setStatusCode(200)
        .putHeader(HttpHeaders.CONTENT_TYPE, "application/x-protobuf")
        .end();
  }

  private void drain(RoutingContext context) {
    HttpServerRequest request = context.request();
    TelemetryBuffer held = buffer();
    if (held == null) {
      request.response().setStatusCode(404).end();
      return;
    }
    String presented = request.getHeader(HttpHeaders.AUTHORIZATION);
    admit(request, presented)
        .onSuccess(
            yes -> {
              if (!yes) {
                json(
                    request,
                    403,
                    new JsonObject()
                        .put("error", "telemetry is pulled by the private edge's own bearer"));
                return;
              }
              long after;
              try {
                after = Long.parseLong(firstOr(request.getParam("after"), "0"));
              } catch (NumberFormatException unreadable) {
                json(request, 400, new JsonObject().put("error", "after is a number"));
                return;
              }
              json(
                  request,
                  200,
                  document(
                      held.drain(
                          request.getParam("epoch"), after, config.telemetry().pullBytes())));
            })
        .onFailure(
            failure -> {
              if (failure instanceof EdgeAuth.IdpUnreachable) {
                LOG.warnf("%s; %s answered 503", failure.getMessage(), PATH);
                auth.unavailable(request);
                return;
              }
              LOG.errorf(failure, "could not check the caller of %s", PATH);
              json(request, 403, new JsonObject().put("error", "the caller was not checked"));
            });
  }

  /**
   * The puller's own service bearer, which the edge accepts; a failed future is no check made. The
   * presented value is read before the check, as {@link RouteTableRoute} does: the check rewrites
   * an accepted Basic pair or opaque token into the JWT it stood for.
   */
  private Future<Boolean> admit(HttpServerRequest request, String presented) {
    if (!EdgeAuth.isServiceBearer(presented)
        || !config.telemetry().puller().equals(RouteTableRoute.clientId(presented))) {
      return Future.succeededFuture(false);
    }
    return auth.checkCredential(request).map(problem -> problem == null);
  }

  static JsonObject document(TelemetryBuffer.Drain drain) {
    JsonArray batches = new JsonArray();
    for (TelemetryBuffer.Batch batch : drain.batches()) {
      batches.add(
          new JsonObject()
              .put("seq", batch.seq())
              .put("signal", batch.signal())
              .put("contentType", batch.contentType())
              .put("body", Base64.getEncoder().encodeToString(batch.body())));
    }
    return new JsonObject()
        .put("epoch", drain.epoch())
        .put("dropped", drain.dropped())
        .put("batches", batches);
  }

  static boolean loopback(HttpServerRequest request) {
    if (request.remoteAddress() == null || request.remoteAddress().host() == null) {
      return false;
    }
    try {
      return InetAddress.getByName(request.remoteAddress().host()).isLoopbackAddress();
    } catch (UnknownHostException unreadable) {
      return false;
    }
  }

  private static String firstOr(String value, String fallback) {
    return value == null || value.isBlank() ? fallback : value;
  }

  private static void json(HttpServerRequest request, int status, JsonObject document) {
    request
        .response()
        .setStatusCode(status)
        .putHeader(HttpHeaders.CONTENT_TYPE, "application/json; charset=utf-8")
        .putHeader(HttpHeaders.CACHE_CONTROL, "no-store")
        .end(document.encode());
  }
}
