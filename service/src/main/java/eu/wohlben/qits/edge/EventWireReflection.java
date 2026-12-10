package eu.wohlben.qits.edge;

import eu.wohlben.qits.eventstream.control.EventEnvelope;
import eu.wohlben.qits.eventstream.control.EventFrame;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * Native registrations for both live event frames and catch-up pages, plus the consumer's DTO.
 * qits-eventstream reads them through its own {@code ObjectMapper}, which Quarkus' reflection scan
 * cannot see. On a JVM every class reflects registered or not, so only the binary proves it. {@code
 * EventWireReflectionTest} keeps the list complete.
 */
@RegisterForReflection(
    targets = {
      EventFrame.class,
      EventEnvelope.class,
      ProjectLifecycleSubscriber.ProjectLifecyclePayload.class
    },
    classNames = {"eu.wohlben.qits.eventstream.control.EventPage", EventWireReflection.MIXIN})
final class EventWireReflection {

  /** Private in qits-eventstream, so named by string; the test resolves it. */
  static final String MIXIN = "eu.wohlben.qits.eventstream.control.CanonicalJson$QitsEventMixin";

  private EventWireReflection() {}
}
