package eu.wohlben.qits.edge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The stripped public edge (qits-3262): no {@link PlatformApps} label, no route table served or
 * accepted. Asserted without a boot, as {@link ExposureClassTest} is, because the suite runs the
 * serving public profile.
 */
class StrippedPublicEdgeTest {

  /** An edge config answering only the two keys the strip reads, and nothing else. */
  private static EdgeConfig config(ExposureClass exposure, boolean serving) {
    EdgeConfig.PublicEdge publicEdge = () -> serving;
    return (EdgeConfig)
        Proxy.newProxyInstance(
            EdgeConfig.class.getClassLoader(),
            new Class<?>[] {EdgeConfig.class},
            (proxy, method, args) ->
                switch (method.getName()) {
                  case "exposure" -> exposure;
                  case "publicEdge" -> publicEdge;
                  default -> throw new UnsupportedOperationException(method.getName());
                });
  }

  @Test
  void onlyAPublicEdgeThatIsNotServingIsStripped() {
    assertTrue(RouteTables.stripped(config(ExposureClass.PUBLIC, false)));
    assertFalse(RouteTables.stripped(config(ExposureClass.PUBLIC, true)), "the seed edge");
    assertFalse(RouteTables.stripped(config(ExposureClass.PRIVATE, false)), "a variant");
  }

  @Test
  void theStrippedEdgeAnswersNoPlatformLabel() {
    assertTrue(EdgeRouter.platformLabels(ExposureClass.PUBLIC, false).isEmpty());
    assertEquals(PlatformApps.labels(), EdgeRouter.platformLabels(ExposureClass.PUBLIC, true));
    assertTrue(EdgeRouter.platformLabels(ExposureClass.PRIVATE, true).isEmpty());

    HostEnvironments names =
        HostEnvironments.of(
            List.of("prod"),
            "prod",
            EdgeRouter.platformLabels(ExposureClass.PUBLIC, false),
            "wohlben.eu");
    for (String label : PlatformApps.labels()) {
      String host = label + ".qits.wohlben.eu";
      HostEnvironments.Route named = names.route(host, Map.of("qits", false));
      assertEquals(HostEnvironments.Reading.UNKNOWN_APP, named.reading(), host);
      assertFalse(EdgeRouter.servedBeforeCatchUp(named), host);
    }
  }

  @Test
  void theStrippedEdgeServesNoTableAndAcceptsNone() {
    EdgeConfig stripped = config(ExposureClass.PUBLIC, false);
    RouteTables tables = new RouteTables();
    tables.config = stripped;
    tables.routes = new EdgeRoutes();
    tables.routes.config = stripped;
    // No data source: neither call may touch the database.
    tables.load();
    assertNull(tables.routes.version(), "nothing served, not even a stored table");
    assertTrue(tables.routes.ready(), "ready with nothing, so it reports healthy and answers 404");

    JsonObject table =
        new JsonObject()
            .put("edge", "public")
            .put("version", 7)
            .put("builtAt", "2026-12-06T10:00:00Z")
            .put("applications", new JsonArray());
    RouteTables.Outcome outcome = tables.offer(table);
    assertInstanceOf(RouteTables.Invalid.class, outcome);
    assertTrue(((RouteTables.Invalid) outcome).reason().contains("qits-3262"));
    assertNull(tables.routes.version());

    RouteTables.Outcome checked = tables.check(table);
    assertInstanceOf(RouteTables.Invalid.class, checked, "the dry run refuses as the push does");
    assertTrue(((RouteTables.Invalid) checked).reason().contains("qits-3262"));
  }
}
