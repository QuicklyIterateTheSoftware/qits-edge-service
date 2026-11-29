package eu.wohlben.qits.edge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.edge.telemetry.TelemetryBuffer;
import io.vertx.core.json.JsonObject;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link EdgeTelemetryPull.Puller} against a real {@link TelemetryBuffer} behind the drain document
 * the public edge answers (qits-2774): the cursor, the acknowledgement, a full buffer, a restart.
 */
class EdgeTelemetryPullTest {

  /** The public edge's side and qits-observability's, in one. */
  private static final class FakeWire implements EdgeTelemetryPull.Wire {

    TelemetryBuffer buffer = new TelemetryBuffer(100);

    final List<String> forwarded = new ArrayList<>();

    int status = 200;

    @Override
    public JsonObject drain(String epoch, long after) {
      return EdgeTelemetryRoute.document(buffer.drain(epoch, after, 1000));
    }

    @Override
    public int forward(String signal, String contentType, byte[] body) {
      if (status / 100 == 2) {
        forwarded.add(signal + ":" + body.length);
      }
      return status;
    }
  }

  private static void add(FakeWire wire, String signal, int bytes) {
    wire.buffer.add(signal, "application/x-protobuf", new byte[bytes]);
  }

  @Test
  void eachBatchIsForwardedOnceAndAcknowledgedByTheNextPull() throws Exception {
    FakeWire wire = new FakeWire();
    EdgeTelemetryPull.Puller puller = new EdgeTelemetryPull.Puller(wire);
    add(wire, "traces", 10);
    add(wire, "logs", 20);

    assertEquals(2, puller.pullOnce());
    assertEquals(List.of("traces:10", "logs:20"), wire.forwarded);
    assertEquals(2, puller.after());
    assertEquals(30, wire.buffer.bytes(), "held until the next pull acknowledges them");

    add(wire, "metrics", 5);
    assertEquals(1, puller.pullOnce());
    assertEquals(List.of("traces:10", "logs:20", "metrics:5"), wire.forwarded, "no repeats");
    assertEquals(5, wire.buffer.bytes(), "1 and 2 acknowledged");

    assertEquals(0, puller.pullOnce());
    assertEquals(0, wire.buffer.bytes());
  }

  @Test
  void aReceiverThatTakesNothingKeepsTheCursor() throws Exception {
    FakeWire wire = new FakeWire();
    EdgeTelemetryPull.Puller puller = new EdgeTelemetryPull.Puller(wire);
    add(wire, "traces", 10);
    wire.status = 503;
    assertThrows(IllegalStateException.class, puller::pullOnce);
    assertEquals(0, puller.after());
    wire.status = 401;
    assertThrows(IllegalStateException.class, puller::pullOnce, "a bearer problem is retried");

    wire.status = 200;
    assertEquals(1, puller.pullOnce());
    assertEquals(List.of("traces:10"), wire.forwarded);
  }

  @Test
  void aBatchRefusedForGoodIsSkippedRatherThanStalledBehind() throws Exception {
    FakeWire wire = new FakeWire();
    EdgeTelemetryPull.Puller puller = new EdgeTelemetryPull.Puller(wire);
    add(wire, "traces", 10);
    wire.status = 400;
    assertEquals(1, puller.pullOnce(), "handled, though not forwarded");
    assertEquals(1, puller.after(), "skipped, so the next pull acknowledges it");
    wire.status = 200;
    puller.pullOnce();
    assertEquals(0, wire.buffer.bytes());
  }

  @Test
  void aFullBufferLosesTheOldestAndThePullCarriesTheRest() throws Exception {
    FakeWire wire = new FakeWire();
    EdgeTelemetryPull.Puller puller = new EdgeTelemetryPull.Puller(wire);
    for (int i = 0; i < 5; i++) {
      add(wire, "logs", 30);
    }
    assertEquals(3, puller.pullOnce(), "the two oldest were dropped by the cap of 100 bytes");
    assertEquals(5, puller.after());
    assertEquals(2, wire.buffer.dropped());
  }

  @Test
  void aForgedBatchIsSkippedAndCountedAndOnlyConstantsAreForwarded() throws Exception {
    List<String> sent = new ArrayList<>();
    JsonObject drain =
        new JsonObject()
            .put("epoch", "e")
            .put("dropped", 0)
            .put(
                "batches",
                new io.vertx.core.json.JsonArray()
                    .add(batch(1, "../../idp/api/admin", "application/x-protobuf", "AQ=="))
                    .add(batch(2, "traces", "text/html", "AQ=="))
                    .add(batch(3, "logs", "application/x-protobuf", "not base64!"))
                    .add(batch(4, "metrics", "Application/JSON; charset=utf-8", "AQ==")));
    EdgeTelemetryPull.Puller puller =
        new EdgeTelemetryPull.Puller(
            new EdgeTelemetryPull.Wire() {
              @Override
              public JsonObject drain(String epoch, long after) {
                return drain;
              }

              @Override
              public int forward(String signal, String contentType, byte[] body) {
                sent.add(signal + " " + contentType);
                return 200;
              }
            });
    assertEquals(4, puller.pullOnce());
    assertEquals(List.of("metrics application/json"), sent);
    assertEquals(3, puller.skipped());
    assertEquals(4, puller.after());
  }

  private static JsonObject batch(long seq, String signal, String type, String body) {
    return new JsonObject()
        .put("seq", seq)
        .put("signal", signal)
        .put("contentType", type)
        .put("body", body);
  }

  @Test
  void theSignalAndTypeAreLookedUpNeverPassedThrough() {
    assertEquals("traces", EdgeTelemetryRoute.signal("traces"));
    assertEquals(null, EdgeTelemetryRoute.signal("traces/../x"));
    assertEquals(null, EdgeTelemetryRoute.signal("TRACES"));
    assertEquals(null, EdgeTelemetryRoute.signal(null));
    assertEquals(
        "application/x-protobuf", EdgeTelemetryRoute.contentType("application/x-protobuf"));
    assertEquals("application/json", EdgeTelemetryRoute.contentType("application/json; q=1"));
    assertEquals(null, EdgeTelemetryRoute.contentType("text/html"));
    assertEquals(null, EdgeTelemetryRoute.contentType(null));
  }

  @Test
  void aRestartedPublicEdgeIsPulledFromItsFirstBatch() throws Exception {
    FakeWire wire = new FakeWire();
    EdgeTelemetryPull.Puller puller = new EdgeTelemetryPull.Puller(wire);
    add(wire, "traces", 10);
    add(wire, "traces", 10);
    add(wire, "traces", 10);
    puller.pullOnce();
    assertEquals(3, puller.after());
    String before = puller.epoch();

    wire.buffer = new TelemetryBuffer(100);
    add(wire, "logs", 7);
    assertEquals(1, puller.pullOnce(), "seq 1 of the new process, though the cursor was at 3");
    assertTrue(!before.equals(puller.epoch()));
    assertEquals(1, puller.after());
    assertEquals(List.of("traces:10", "traces:10", "traces:10", "logs:7"), wire.forwarded);
  }
}
