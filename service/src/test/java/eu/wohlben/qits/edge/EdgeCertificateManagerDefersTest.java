package eu.wohlben.qits.edge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.edge.acme.HetznerBearer;
import jakarta.enterprise.inject.Vetoed;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * {@link EdgeCertificateManager} with {@link PublicCertificateFetch} (qits-3257 C1): the writing
 * edge installs qits-certificates' certificate first, and orders nothing while qits-certificates
 * answers that it is the writer. Without an answer it orders as it always did.
 */
class EdgeCertificateManagerDefersTest {

  /** Ordering begins with the Hetzner bearer: reaching it is reaching the order. */
  static final class Ordered extends RuntimeException {
    Ordered() {
      super("the order began");
    }
  }

  @Vetoed
  static final class WritingEdge extends HetznerAccess {
    WritingEdge() {
      super(null, null);
    }

    @Override
    public boolean writer() {
      return true;
    }

    @Override
    public HetznerBearer bearer() {
      throw new Ordered();
    }
  }

  @Vetoed
  static final class Fetch extends PublicCertificateFetch {
    final boolean on;
    volatile boolean writer;
    final AtomicInteger passes = new AtomicInteger();

    Fetch(boolean on, boolean writer) {
      this.on = on;
      this.writer = writer;
    }

    @Override
    public boolean enabled() {
      return on;
    }

    @Override
    public Outcome passSafely() {
      passes.incrementAndGet();
      return Outcome.SAME;
    }

    @Override
    public boolean qitsCertificatesOrders() {
      return writer;
    }
  }

  private static EdgeCertificateManager manager(PublicCertificateFetch fetch) {
    EdgeConfig edge =
        (EdgeConfig)
            Proxy.newProxyInstance(
                EdgeConfig.class.getClassLoader(),
                new Class<?>[] {EdgeConfig.class},
                (self, method, args) -> {
                  if (method.getName().equals("domain")) {
                    return "wohlben.eu";
                  }
                  throw new UnsupportedOperationException(method.getName());
                });
    return new EdgeCertificateManager(null, edge, null, null, new WritingEdge(), fetch);
  }

  @Test
  void whileQitsCertificatesIsTheWriterThisEdgeOrdersNothing() throws Exception {
    Fetch fetch = new Fetch(true, true);
    manager(fetch).reconcile();
    assertEquals(1, fetch.passes.get(), "it installed what qits-certificates holds first");
  }

  @Test
  void whileQitsCertificatesFollowsOrIsDownThisEdgeOrders() {
    Fetch fetch = new Fetch(true, false);
    assertThrows(Ordered.class, () -> manager(fetch).reconcile());
    assertEquals(1, fetch.passes.get());
  }

  @Test
  void theWriterSwitchesBackAndForthWithoutARestart() throws Exception {
    Fetch fetch = new Fetch(true, true);
    EdgeCertificateManager manager = manager(fetch);
    assertTrue(manager.deferToQitsCertificates());
    fetch.writer = false;
    assertFalse(manager.deferToQitsCertificates(), "qits-certificates back to follower: order");
    fetch.writer = true;
    assertTrue(manager.deferToQitsCertificates());
  }

  @Test
  void anEdgeThatDoesNotFetchNeitherAsksNorDefers() {
    Fetch off = new Fetch(false, true);
    assertThrows(Ordered.class, () -> manager(off).reconcile());
    assertEquals(0, off.passes.get());
    assertThrows(Ordered.class, () -> manager(null).reconcile(), "the seed and public edges");
  }
}
