package eu.wohlben.qits.edge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.vertx.core.Vertx;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.security.interfaces.RSAPublicKey;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The last idp key set kept in {@code edge_idp_key_set} (qits-2829): a fetch stores it, and a
 * restarted edge that cannot reach idp still verifies with it.
 */
@QuarkusTest
@WithTestResource(StubGateways.class)
class IdpKeyStoreTest {

  /** Nothing listens on the discard port: an idp that is out of reach. */
  private static final String UNREACHABLE = "http://127.0.0.1:9/idp";

  @Inject Vertx vertx;

  @Inject AuthConfig auth;

  @Inject Idp idp;

  @Inject EdgeConfig edgeConfig;

  @Inject
  @DataSource("edge")
  Instance<AgroalDataSource> edge;

  @BeforeEach
  void forgetTheKeySet() throws Exception {
    try (Connection connection = edge.get().getConnection();
        PreparedStatement delete = connection.prepareStatement("delete from edge_idp_key_set")) {
      delete.executeUpdate();
    }
  }

  @Test
  void aFetchedKeySetIsStoredAndServesARestartWithIdpOutOfReach() throws Exception {
    keys(idp)
        .find(TestTokens.KID)
        .toCompletionStage()
        .toCompletableFuture()
        .get(10, TimeUnit.SECONDS);
    awaitStored();

    IdpKeys restarted = keys(unreachable());
    restarted.loadStored();
    assertEquals(1, restarted.size());
    RSAPublicKey key =
        restarted
            .find(TestTokens.KID)
            .toCompletionStage()
            .toCompletableFuture()
            .get(10, TimeUnit.SECONDS);
    assertEquals(TestTokens.IDP.getPublic(), key);
  }

  @Test
  void withNothingStoredAnUnreachableIdpVerifiesNothing() {
    IdpKeys restarted = keys(unreachable());
    restarted.loadStored();
    assertEquals(0, restarted.size());
    assertThrows(
        ExecutionException.class,
        () ->
            restarted
                .find(TestTokens.KID)
                .toCompletionStage()
                .toCompletableFuture()
                .get(10, TimeUnit.SECONDS));
  }

  @Test
  void theKeySetIsFetchedOnTheDialOriginWhateverDiscoveryNames() throws Exception {
    // qits-2836: idp's discovery names its PUBLIC host in jwks_uri; an edge that dials idp by its
    // wire alias must still fetch the keys there, never from the public name.
    java.util.List<String> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
    io.vertx.core.http.HttpServer server =
        vertx
            .createHttpServer()
            .requestHandler(
                request -> {
                  asked.add(request.path());
                  if (request.path().equals("/idp/.well-known/openid-configuration")) {
                    request
                        .response()
                        .end(
                            new io.vertx.core.json.JsonObject()
                                .put("issuer", Idp.issuer(edgeConfig.domain()))
                                .put("jwks_uri", "https://idp.qits.unreachable.invalid/idp/jwks")
                                .encode());
                  } else if (request.path().equals("/idp/jwks")) {
                    request.response().end(TestTokens.jwks().encode());
                  } else {
                    request.response().setStatusCode(404).end();
                  }
                })
            .listen(0, "127.0.0.1")
            .toCompletionStage()
            .toCompletableFuture()
            .get(10, TimeUnit.SECONDS);
    try {
      Idp alias = new Idp();
      alias.edge = edgeConfig;
      alias.configuredDial = "http://127.0.0.1:" + server.actualPort() + "/idp";
      IdpKeys keys = keys(alias);
      assertEquals(
          TestTokens.IDP.getPublic(),
          keys.find(TestTokens.KID)
              .toCompletionStage()
              .toCompletableFuture()
              .get(10, TimeUnit.SECONDS));
      assertEquals("http://127.0.0.1:" + server.actualPort() + "/idp/jwks", keys.jwksUri);
      assertEquals(java.util.List.of("/idp/.well-known/openid-configuration", "/idp/jwks"), asked);
    } finally {
      server.close();
    }
  }

  @Test
  void theOriginIsTheDialsAndThePathIdps() {
    assertEquals(
        "http://dev-qits-idp:8080/idp/jwks",
        IdpKeys.onDialOrigin(
            "https://idp.qits.wohlben.eu/idp/jwks", "http://dev-qits-idp:8080/idp"));
    assertEquals(
        "http://dev-qits-idp:8080/idp/jwks?v=2",
        IdpKeys.onDialOrigin(
            "https://idp.qits.wohlben.eu/idp/jwks?v=2", "http://dev-qits-idp:8080/idp/"));
    assertThrows(
        IllegalArgumentException.class,
        () -> IdpKeys.onDialOrigin("https://idp.qits.wohlben.eu/idp/jwks", "dev-qits-idp"));
  }

  private Idp unreachable() {
    Idp dead = new Idp();
    dead.configuredDial = UNREACHABLE;
    return dead;
  }

  private IdpKeys keys(Idp at) {
    IdpKeys keys = new IdpKeys();
    keys.vertx = vertx;
    keys.config = auth;
    keys.idp = at;
    keys.dataSource = edge;
    keys.open();
    return keys;
  }

  private void awaitStored() throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      try (Connection connection = edge.get().getConnection();
          PreparedStatement select =
              connection.prepareStatement("select count(*) from edge_idp_key_set");
          ResultSet row = select.executeQuery()) {
        row.next();
        if (row.getInt(1) == 1) {
          return;
        }
      }
      Thread.sleep(20);
    }
    assertTrue(false, "the fetched key set was never stored");
  }
}
