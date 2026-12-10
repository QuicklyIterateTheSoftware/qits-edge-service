package eu.wohlben.qits.edge.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import au.com.dius.pact.consumer.ConsumerPactRunnerKt;
import au.com.dius.pact.consumer.PactVerificationResult;
import au.com.dius.pact.consumer.model.MockProviderConfig;
import au.com.dius.pact.core.model.PactSpecVersion;
import io.quarkus.oidc.client.NamedOidcClient;
import io.quarkus.oidc.client.OidcClient;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * <b>The consumer half of the token mint</b> (qits-543/qits-1330): the named client {@code qits}
 * that application.properties ships, switched on and pointed at a pact mock server that answers
 * what {@link IdpContract#MINT} promises — and the access token it hands out compared with what the
 * mock answered. Every other property of the client (grant type, token path, discovery off, the
 * {@code qits-platform} audience) is the shipped one, so the request the mock checks is the one the
 * deployed process sends.
 *
 * <p>A {@code @QuarkusTest}, unlike the other rows in {@link IdpContract}: the client is built from
 * config at boot, so this profile points it at a {@link PactMockRelay} held from before the
 * application starts, and the mock server binds a port of its own that the relay forwards to
 * (qits-3703).
 */
@QuarkusTest
@TestProfile(IdpTokenMintPactTest.MockIdp.class)
class IdpTokenMintPactTest {

  static {
    System.setProperty("pact_do_not_track", "true");
  }

  // Outside qits.edge: that prefix is a strict @ConfigMapping (EdgeConfig), so a test-only system
  // property below it is (correctly) rejected as a misspelled production setting.
  static final String RELAY = "qits.test.idp-mock";

  /** The {@code qits} client switched on and pointed at the mock, as the state's client. */
  public static class MockIdp implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      Map<String, String> params = IdpContract.IDP.params(IdpContract.MINT.state());
      // The state hands its client as the Basic credential it sends: id and secret, decoded.
      String basic = params.get("authorization").substring("Basic ".length());
      String[] pair =
          new String(Base64.getDecoder().decode(basic), StandardCharsets.UTF_8).split(":", 2);
      return Map.of(
          "quarkus.oidc-client.qits.client-enabled",
          "true",
          "quarkus.oidc-client.qits.auth-server-url",
          "http://127.0.0.1:" + port() + "/idp",
          "quarkus.oidc-client.qits.client-id",
          pair[0],
          "quarkus.oidc-client.qits.credentials.secret",
          pair[1]);
    }
  }

  @Inject
  @NamedOidcClient("qits")
  OidcClient client;

  @Test
  void theQitsClientMintsTheTokenTheIdpAnswers() {
    String minted =
        IdpContract.IDP
            .json(IdpContract.MINT.state(), IdpContract.MINT.operationId())
            .path("access_token")
            .asText();
    PactVerificationResult result =
        ConsumerPactRunnerKt.runConsumerTest(
            IdpContract.pact(List.of(IdpContract.MINT)),
            MockProviderConfig.Companion.httpConfig("127.0.0.1", 0, PactSpecVersion.V4),
            (mockServer, context) -> {
              PactMockRelay.target(RELAY, mockServer.getPort());
              assertEquals(
                  minted,
                  client.getTokens().await().atMost(Duration.ofSeconds(20)).getAccessToken());
              return null;
            });
    assertInstanceOf(PactVerificationResult.Ok.class, result, String.valueOf(result));
  }

  /**
   * The port the application calls the mock idp on: a {@link PactMockRelay} held for the JVM's
   * life, forwarding to whichever port the running test's mock server bound (qits-3703).
   */
  static int port() {
    return PactMockRelay.port(RELAY);
  }
}
