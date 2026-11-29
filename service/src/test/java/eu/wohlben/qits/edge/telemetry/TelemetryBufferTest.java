package eu.wohlben.qits.edge.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** {@link TelemetryBuffer}: the cursor, the acknowledgement, the byte cap (qits-2774). */
class TelemetryBufferTest {

  private static byte[] bytes(int n) {
    return new byte[n];
  }

  private static List<Long> seqs(TelemetryBuffer.Drain drain) {
    return drain.batches().stream().map(TelemetryBuffer.Batch::seq).toList();
  }

  @Test
  void aDrainAcknowledgesUpToTheCursorAndReturnsTheRest() {
    TelemetryBuffer buffer = new TelemetryBuffer(1000);
    buffer.add("traces", "application/x-protobuf", bytes(10));
    buffer.add("logs", "application/x-protobuf", bytes(10));
    buffer.add("metrics", "application/x-protobuf", bytes(10));

    TelemetryBuffer.Drain first = buffer.drain(null, 0, 1000);
    assertEquals(List.of(1L, 2L, 3L), seqs(first), "no epoch yet: everything, nothing acked");
    assertEquals(30, buffer.bytes());
    assertEquals(
        List.of("traces", "logs", "metrics"),
        first.batches().stream().map(TelemetryBuffer.Batch::signal).toList());

    TelemetryBuffer.Drain second = buffer.drain(first.epoch(), 2, 1000);
    assertEquals(List.of(3L), seqs(second), "1 and 2 are acknowledged and gone");
    assertEquals(10, buffer.bytes());

    buffer.add("traces", "application/x-protobuf", bytes(10));
    assertEquals(List.of(4L), seqs(buffer.drain(first.epoch(), 3, 1000)));
    assertEquals(List.of(), seqs(buffer.drain(first.epoch(), 4, 1000)));
    assertEquals(0, buffer.bytes());
  }

  @Test
  void anotherEpochAcknowledgesNothing() {
    // A puller still holding the cursor of a public edge that has restarted.
    TelemetryBuffer buffer = new TelemetryBuffer(1000);
    buffer.add("traces", "application/x-protobuf", bytes(10));
    buffer.add("traces", "application/x-protobuf", bytes(10));
    TelemetryBuffer.Drain drain = buffer.drain("an-earlier-process", 5, 1000);
    assertEquals(List.of(1L, 2L), seqs(drain));
    assertNotEquals("an-earlier-process", drain.epoch());
    assertEquals(20, buffer.bytes());
  }

  @Test
  void aDrainStopsAtItsByteBudgetButAlwaysCarriesOne() {
    TelemetryBuffer buffer = new TelemetryBuffer(1000);
    buffer.add("traces", "application/x-protobuf", bytes(300));
    buffer.add("traces", "application/x-protobuf", bytes(300));
    buffer.add("traces", "application/x-protobuf", bytes(300));
    assertEquals(List.of(1L, 2L), seqs(buffer.drain(null, 0, 600)));
    assertEquals(
        List.of(1L), seqs(buffer.drain(null, 0, 10)), "one batch over the budget still goes");
  }

  @Test
  void aFullBufferDropsTheOldestAndCountsThem() {
    TelemetryBuffer buffer = new TelemetryBuffer(100);
    for (int i = 0; i < 5; i++) {
      buffer.add("logs", "application/x-protobuf", bytes(30));
    }
    // 3 x 30 fit in 100: the first two were dropped to make room for the fourth and fifth.
    TelemetryBuffer.Drain drain = buffer.drain(null, 0, 1000);
    assertEquals(List.of(3L, 4L, 5L), seqs(drain));
    assertEquals(2, drain.dropped());
    assertEquals(90, buffer.bytes());

    buffer.add("logs", "application/x-protobuf", bytes(101));
    assertEquals(3, buffer.dropped(), "a batch larger than the whole cap is dropped itself");
    assertEquals(List.of(3L, 4L, 5L), seqs(buffer.drain(null, 0, 1000)));
  }
}
