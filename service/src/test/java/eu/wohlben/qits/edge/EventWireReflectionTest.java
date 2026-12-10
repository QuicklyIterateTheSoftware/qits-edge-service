package eu.wohlben.qits.edge;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.annotation.JsonIgnore;
import eu.wohlben.qits.eventstream.control.EventEnvelope;
import eu.wohlben.qits.eventstream.control.EventFrame;
import io.quarkus.runtime.annotations.RegisterForReflection;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Guards {@link EventWireReflection}'s <em>completeness</em>, as qits-ci's test of the same name
 * does. On a JVM every class reflects whether registered or not, so nothing here proves the native
 * binary publishes; what is checkable is that the list still names what the publish path touches. A
 * plain JUnit test on purpose: a {@code @QuarkusTest} with its own configuration restarts Quarkus
 * (see {@code OtelLogConfigTest}).
 */
class EventWireReflectionTest {

  private static RegisterForReflection registration() {
    RegisterForReflection registration =
        EventWireReflection.class.getAnnotation(RegisterForReflection.class);
    assertNotNull(registration, "the annotation IS the class");
    return registration;
  }

  @Test
  void theReadPathIsRegistered() {
    Set<Class<?>> targets = Set.of(registration().targets());
    assertTrue(
        targets.contains(ProjectLifecycleSubscriber.ProjectLifecyclePayload.class),
        "the payload this edge reads");
    assertTrue(targets.contains(EventEnvelope.class), "the PUT body");
    assertTrue(targets.contains(EventFrame.class), "what the stream delivers");
    assertTrue(Set.of(registration().classNames()).contains(EventWireReflection.MIXIN));
    assertTrue(
        Set.of(registration().classNames())
            .contains("eu.wohlben.qits.eventstream.control.EventPage"));
  }

  @Test
  void theMixinNamedByStringStillExistsAndStillHidesTheIdentity() throws Exception {
    Class<?> mixin = Class.forName(EventWireReflection.MIXIN);
    assertNotNull(mixin.getDeclaredMethod("eventId").getAnnotation(JsonIgnore.class));
    assertNotNull(mixin.getDeclaredMethod("occurredAt").getAnnotation(JsonIgnore.class));
    Class.forName("eu.wohlben.qits.eventstream.control.EventPage");
  }
}
