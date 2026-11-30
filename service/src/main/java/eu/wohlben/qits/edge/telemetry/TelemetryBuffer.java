package eu.wohlben.qits.edge.telemetry;

import eu.wohlben.qits.id.Ids;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * The public edge's own OTLP export batches, held until the private edge pulls them (qits-2774).
 *
 * <p><b>Why a buffer.</b> Once qits-observability is private, nothing on qits-net reaches it, and
 * the public edge stays on qits-net for good. A private service can call a public one, so the
 * private edge pulls these batches over the public edge's own host and forwards them.
 *
 * <p><b>Byte-capped.</b> A batch that does not fit drops the oldest ones until it does, and each
 * drop is counted; a batch larger than the whole cap is dropped itself. So a long outage of the
 * puller costs the oldest telemetry, never memory.
 *
 * <p><b>The cursor.</b> Every batch gets the next sequence number of this process, and {@link
 * #epoch()} names the process. A drain with the same epoch and {@code after} acknowledges every
 * batch up to {@code after}: those are removed, and the batches after it are returned, up to a byte
 * budget. A drain with another epoch (the public edge restarted, so its numbers start again)
 * acknowledges nothing and returns from the start.
 */
public final class TelemetryBuffer {

  /** One export batch as the exporter sent it: {@code traces}, {@code logs} or {@code metrics}. */
  public record Batch(long seq, String signal, String contentType, byte[] body) {}

  /** What one drain hands over. */
  public record Drain(String epoch, long dropped, List<Batch> batches) {}

  private final long capBytes;

  private final String epoch = Ids.newId().toString();

  private final Deque<Batch> held = new ArrayDeque<>();

  private long bytes;

  private long nextSeq = 1;

  private long dropped;

  public TelemetryBuffer(long capBytes) {
    this.capBytes = capBytes;
  }

  /** This process' name for its sequence numbers. */
  public String epoch() {
    return epoch;
  }

  /** Holds one batch, dropping the oldest ones while it does not fit. */
  public synchronized void add(String signal, String contentType, byte[] body) {
    if (body.length > capBytes) {
      dropped++;
      return;
    }
    while (bytes + body.length > capBytes && !held.isEmpty()) {
      bytes -= held.removeFirst().body().length;
      dropped++;
    }
    held.addLast(new Batch(nextSeq++, signal, contentType, body));
    bytes += body.length;
  }

  /**
   * Acknowledges everything up to {@code after} when {@code epoch} is this process', then returns
   * the held batches after it, oldest first, up to {@code maxBytes} (always at least one).
   */
  public synchronized Drain drain(String epoch, long after, long maxBytes) {
    if (this.epoch.equals(epoch)) {
      while (!held.isEmpty() && held.peekFirst().seq() <= after) {
        bytes -= held.removeFirst().body().length;
      }
    }
    List<Batch> out = new ArrayList<>();
    long budget = 0;
    for (Batch batch : held) {
      if (!out.isEmpty() && budget + batch.body().length > maxBytes) {
        break;
      }
      out.add(batch);
      budget += batch.body().length;
    }
    return new Drain(this.epoch, dropped, out);
  }

  /** The bytes held now. */
  public synchronized long bytes() {
    return bytes;
  }

  /** Every batch dropped by this process so far. */
  public synchronized long dropped() {
    return dropped;
  }
}
