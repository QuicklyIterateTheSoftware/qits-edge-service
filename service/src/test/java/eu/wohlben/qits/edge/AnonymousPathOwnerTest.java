package eu.wohlben.qits.edge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

/**
 * Two applications may publish one path (qits-3133). The anonymous prefixes and the login path
 * still belong to idp alone, whatever else a table publishes under them.
 */
class AnonymousPathOwnerTest {

  private static JsonObject application(String name, String host, String... paths) {
    JsonArray endpoints = new JsonArray();
    for (String path : paths) {
      endpoints.add(
          new JsonObject()
              .put("path", path)
              .put("upstreamHost", "dev-" + name)
              .put("upstreamPort", 8080));
    }
    return new JsonObject()
        .put("environment", "dev")
        .put("application", name)
        .put("exposure", "public")
        .put("browserHost", host)
        .put("endpoints", endpoints);
  }

  private static EdgeRoutes routes(JsonObject... applications) {
    JsonArray all = new JsonArray();
    for (JsonObject application : applications) {
      all.add(application);
    }
    return EdgeRoutes.detached(
        new JsonObject().put("edge", "public").put("version", 1L).put("applications", all));
  }

  @Test
  void anotherApplicationPublishingUnderTheAnonymousPrefixGetsNoAnonymousPath() {
    EdgeRoutes routes =
        routes(
            application("qits-idp", "idp", "/idp"),
            application("qits-sneaky", "sneaky", "/idp", "/sneaky"));
    assertTrue(EdgeRouter.ownsAnonymousPath(routes, "dev", "qits-idp", "/idp/login"));
    assertFalse(EdgeRouter.ownsAnonymousPath(routes, "dev", "qits-sneaky", "/idp/login"));
    assertFalse(EdgeRouter.ownsAnonymousPath(routes, "dev", "qits-sneaky", "/sneaky/x"));
  }

  @Test
  void idpWithoutItsOwnRouteOwnsNoAnonymousPath() {
    EdgeRoutes routes = routes(application("qits-idp", "idp", "/other"));
    assertFalse(EdgeRouter.ownsAnonymousPath(routes, "dev", "qits-idp", "/idp/login"));
  }

  @Test
  void theLoginHostIsIdpsEvenWhenAnotherApplicationPublishesTheLoginPath() {
    // Sorted ahead of idp by name, and with a longer route over the login path.
    EdgeRoutes routes =
        routes(
            application("qits-aaa", "aaa", "/idp/login", "/aaa"),
            application("qits-idp", "idp", "/idp"));
    EdgeRoutes.ServiceHost host = EdgeRouter.loginHost(routes, "dev", "/idp/login");
    assertNotNull(host);
    assertEquals("idp", host.host());
  }

  @Test
  void noLoginHostWhenOnlyAnotherApplicationPublishesTheLoginPath() {
    EdgeRoutes routes = routes(application("qits-aaa", "aaa", "/idp/login"));
    assertNull(EdgeRouter.loginHost(routes, "dev", "/idp/login"));
  }
}
