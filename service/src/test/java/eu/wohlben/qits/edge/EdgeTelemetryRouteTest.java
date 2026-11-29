package eu.wohlben.qits.edge;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Base64;
import org.junit.jupiter.api.Test;

/**
 * {@code /edge-telemetry} on a running public edge (qits-2774): the loopback ingest holds a batch
 * as it came, and only the private edge's own bearer may pull it.
 */
@QuarkusTest
@WithTestResource(StubGateways.class)
class EdgeTelemetryRouteTest {

  @TestHTTPResource("/")
  URL base;

  @Inject EdgeConfig config;

  @Test
  void aLoopbackBatchIsHeldAndPulledByAServiceBearer() throws Exception {
    byte[] body = {1, 2, 3, 4};
    HttpResponse<String> posted =
        send(
            HttpRequest.newBuilder(uri("/edge-telemetry/v1/traces"))
                .header("Content-Type", "application/x-protobuf")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)));
    assertEquals(200, posted.statusCode(), posted.body());

    HttpResponse<String> pulled = get(StubGateways.serviceBearer(config.telemetry().puller()), "");
    assertEquals(200, pulled.statusCode(), pulled.body());
    JsonObject drain = new JsonObject(pulled.body());
    JsonArray batches = drain.getJsonArray("batches");
    JsonObject last = batches.getJsonObject(batches.size() - 1);
    assertEquals("traces", last.getString("signal"));
    assertEquals("application/x-protobuf", last.getString("contentType"));
    assertEquals(Base64.getEncoder().encodeToString(body), last.getString("body"));

    // Acknowledged by the next pull of the same epoch.
    HttpResponse<String> after =
        get(
            StubGateways.serviceBearer(config.telemetry().puller()),
            "?epoch=" + drain.getString("epoch") + "&after=" + last.getLong("seq"));
    assertEquals(0, new JsonObject(after.body()).getJsonArray("batches").size());
  }

  @Test
  void onlyThePrivateEdgesOwnBearerMayPullAndAnotherDrainsNothing() throws Exception {
    send(
        HttpRequest.newBuilder(uri("/edge-telemetry/v1/logs"))
            .header("Content-Type", "application/x-protobuf")
            .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[] {9})));
    JsonObject before =
        new JsonObject(get(StubGateways.serviceBearer(config.telemetry().puller()), "").body());
    long seq = lastSeq(before);

    assertEquals(403, get(null, "").statusCode());
    assertEquals(403, get(StubGateways.platformBearer(), "").statusCode());
    // Another service, even one acknowledging with the right epoch and cursor: refused, and the
    // batch is still held afterwards.
    assertEquals(
        403,
        get(
                StubGateways.serviceBearer("dev-qits-ci"),
                "?epoch=" + before.getString("epoch") + "&after=" + seq)
            .statusCode());
    JsonObject after =
        new JsonObject(get(StubGateways.serviceBearer(config.telemetry().puller()), "").body());
    assertEquals(seq, lastSeq(after), "not drained by the refused caller");
    assertEquals(
        400, get(StubGateways.serviceBearer(config.telemetry().puller()), "?after=x").statusCode());
  }

  private static long lastSeq(JsonObject drain) {
    JsonArray batches = drain.getJsonArray("batches");
    return batches.getJsonObject(batches.size() - 1).getLong("seq");
  }

  @Test
  void anUnknownSignalIsNotHeld() throws Exception {
    HttpResponse<String> posted =
        send(
            HttpRequest.newBuilder(uri("/edge-telemetry/v1/profiles"))
                .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[] {1})));
    assertEquals(404, posted.statusCode());

    HttpResponse<String> html =
        send(
            HttpRequest.newBuilder(uri("/edge-telemetry/v1/traces"))
                .header("Content-Type", "text/html")
                .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[] {1})));
    assertEquals(415, html.statusCode(), "only the two OTLP encodings enter the buffer");
  }

  private URI uri(String path) {
    return URI.create(base.toString()).resolve(path);
  }

  private HttpResponse<String> get(String authorization, String query) throws Exception {
    HttpRequest.Builder request = HttpRequest.newBuilder(uri("/edge-telemetry" + query)).GET();
    if (authorization != null) {
      request.header("Authorization", authorization);
    }
    return send(request);
  }

  private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
    try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
      return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
  }
}
