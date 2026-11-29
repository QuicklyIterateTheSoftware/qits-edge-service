package eu.wohlben.qits.edge;

import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.runtime.StartupEvent;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import java.math.BigInteger;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jboss.logging.Logger;

/**
 * qits-idp's public signing keys, cached here and refreshed when a token names one this process has
 * not seen.
 *
 * <p><b>Offline validation is the design</b>, and the campaign's P-idp-2 is why: idp is
 * overlay-only, so a {@code docker login} client on the host cannot reach it — and the edge should
 * not put it on the path of every image pull either. Fetching the key set once and verifying
 * signatures locally keeps idp off that path entirely; the only per-request cost is arithmetic.
 *
 * <p><b>Unknown kid buys ONE fetch, behind a cooldown.</b> A key rotation is an operator retiring a
 * key or an idp landing on an empty database, and until the new set is picked up every token fails.
 * Without a cooldown, that same state lets any caller with a made-up {@code kid} drive one HTTP
 * request per request at the identity provider.
 *
 * <p><b>The key set's address comes from discovery</b>: {@code jwks_uri} in idp's {@code
 * /.well-known/openid-configuration}, read once and kept until a key fetch from it fails. The edge
 * does not compose a key path of its own: it reads the key set at the path idp names, on the origin
 * it dials idp at (qits-2836).
 *
 * <p><b>The last key set is kept in the edge database</b> (qits-2829, {@code edge_idp_key_set}).
 * Each successful fetch stores the JWKS document as idp served it, and the boot loads it before the
 * first request. So a restarted edge that cannot reach idp still verifies a token signed with a key
 * it knew: above all the deployer's route-table push ({@link RouteTableRoute}) on the public edge,
 * which sits on qits-net while idp is private. A key idp has since retired stays accepted until the
 * next successful fetch replaces the set, exactly as it does in memory for a running process.
 */
@ApplicationScoped
public class IdpKeys {

  private static final Logger LOG = Logger.getLogger(IdpKeys.class);

  @Inject Vertx vertx;

  @Inject AuthConfig config;

  @Inject Idp idp;

  /** Where the last fetched key set is kept; null keeps nothing (a bare test). */
  @Inject
  @DataSource("edge")
  Instance<AgroalDataSource> dataSource;

  private HttpClient client;

  /** kid to key. Replaced whole on every successful fetch, never mutated. */
  private volatile Map<String, RSAPublicKey> keys = Map.of();

  private volatile long lastFetchMillis;

  /** The discovery document's {@code jwks_uri}; null until read, and again after a failed fetch. */
  volatile String jwksUri;

  /** The fetch in progress, so a burst of unknown-kid requests makes one request, not a burst. */
  private Future<Map<String, RSAPublicKey>> inFlight;

  @PostConstruct
  void open() {
    // Its own client, not the proxy's: that one is tuned for 256 concurrent layer pushes with no
    // idle timeout, which is the opposite of a small JSON GET that must fail fast.
    client = vertx.createHttpClient();
  }

  /**
   * Loads the stored key set at boot, before the HTTP server takes a request. A row that does not
   * parse is logged and ignored: the next fetch replaces it.
   */
  void load(@Observes @Priority(Interceptor.Priority.PLATFORM_BEFORE) StartupEvent ignored) {
    loadStored();
  }

  /** {@link #load(StartupEvent)}, callable again by a suite. */
  void loadStored() {
    AgroalDataSource store = store();
    if (store == null) {
      return;
    }
    try (Connection connection = store.getConnection();
        PreparedStatement select =
            connection.prepareStatement(
                "select body, fetched_at from edge_idp_key_set where id = 1");
        ResultSet row = select.executeQuery()) {
      if (!row.next()) {
        LOG.info("no stored idp key set: the first token fetches one");
        return;
      }
      Map<String, RSAPublicKey> stored = parse(new JsonObject(row.getString(1)));
      keys = stored;
      LOG.infof(
          "loaded %d stored idp signing key(s), fetched %s (qits-2829)",
          stored.size(), row.getTimestamp(2).toInstant());
    } catch (SQLException | RuntimeException failed) {
      LOG.warnf("the stored idp key set is not usable (%s); the next fetch replaces it", failed);
    }
  }

  /** Stores a fetched key set, off the event loop. A failure is logged: memory still holds it. */
  private void store(String body) {
    AgroalDataSource store = store();
    if (store == null) {
      return;
    }
    vertx
        .executeBlocking(
            () -> {
              try (Connection connection = store.getConnection();
                  PreparedStatement upsert =
                      connection.prepareStatement(
                          "insert into edge_idp_key_set (id, body, fetched_at) values (1, ?, now())"
                              + " on conflict (id) do update set body = excluded.body,"
                              + " fetched_at = excluded.fetched_at")) {
                upsert.setString(1, body);
                upsert.executeUpdate();
              }
              return null;
            },
            false)
        .onFailure(failed -> LOG.warnf("the idp key set was not stored: %s", failed.getMessage()));
  }

  private AgroalDataSource store() {
    return dataSource != null && dataSource.isResolvable() ? dataSource.get() : null;
  }

  /**
   * The key that signed a token, or a failed future when there is none.
   *
   * @param kid the token's {@code kid} header
   */
  public Future<RSAPublicKey> find(String kid) {
    RSAPublicKey known = keys.get(kid);
    if (known != null) {
      return Future.succeededFuture(known);
    }
    return refresh()
        .compose(
            fetched -> {
              RSAPublicKey key = fetched.get(kid);
              return key != null
                  ? Future.succeededFuture(key)
                  : Future.failedFuture("no published key with kid " + kid);
            });
  }

  /** The kids currently held — the readiness payload's way of showing the cache is warm. */
  public int size() {
    return keys.size();
  }

  private synchronized Future<Map<String, RSAPublicKey>> refresh() {
    if (inFlight != null) {
      return inFlight;
    }
    if (System.currentTimeMillis() - lastFetchMillis < config.jwksRefreshCooldownMs()) {
      return Future.succeededFuture(keys);
    }
    Future<Map<String, RSAPublicKey>> fetch = fetch();
    inFlight = fetch;
    fetch.onComplete(
        result -> {
          synchronized (this) {
            inFlight = null;
            lastFetchMillis = System.currentTimeMillis();
          }
          if (result.succeeded()) {
            keys = result.result();
            LOG.infof("read %d signing keys from %s", keys.size(), jwksUri);
          } else {
            // Discover again next time: a moved key set must not strand the edge on the old
            // address.
            jwksUri = null;
            LOG.errorf(result.cause(), "could not read the signing keys of %s", idp.dialBase());
          }
        });
    return fetch;
  }

  private Future<Map<String, RSAPublicKey>> fetch() {
    return discoverJwksUri()
        .compose(this::get)
        .map(
            body -> {
              Map<String, RSAPublicKey> parsed = parse(new JsonObject(body));
              store(body);
              return parsed;
            });
  }

  /** The {@code jwks_uri} idp's discovery document names, read once and then kept. */
  Future<String> discoverJwksUri() {
    String known = jwksUri;
    if (known != null) {
      return Future.succeededFuture(known);
    }
    return get(idp.discoveryUri())
        .map(
            body -> {
              String discovered =
                  onDialOrigin(discovered(new JsonObject(body), idp.issuers()), idp.dialBase());
              jwksUri = discovered;
              return discovered;
            });
  }

  /**
   * The {@code jwks_uri} of a discovery document. Its {@code issuer} is only compared: the accepted
   * issuer is derived from the domain ({@link Idp#issuers()}) and never read from idp, so a
   * mismatch is logged rather than adopted.
   */
  static String discovered(JsonObject document, List<String> issuers) {
    String uri = document.getString("jwks_uri");
    if (uri == null || uri.isBlank()) {
      throw new IllegalArgumentException("idp's discovery document names no jwks_uri");
    }
    String issuer = document.getString("issuer");
    if (issuer != null && !issuers.contains(issuer)) {
      LOG.warnf(
          "idp calls itself %s, but this edge accepts only %s: its tokens will be refused",
          issuer, issuers);
    }
    return uri;
  }

  /**
   * The key set's address on the origin this edge dials idp at (qits-2836): the {@code jwks_uri}'s
   * path and query, under the scheme, host and port of {@code qits.edge.idp.dial-url}.
   *
   * <p>idp names its public host in {@code jwks_uri}, whatever name it was asked on. The variant
   * edges dial idp by its wire alias because the public name is out of their reach once idp is
   * private (the overlay edge resolves it to 100.96.0.1, the private edge to itself). So the path
   * is taken from idp and the origin from this edge. The issuer is not touched: it is compared, and
   * stays the public one ({@link Idp#issuers()}).
   */
  static String onDialOrigin(String jwksUri, String dialBase) {
    URI jwks = URI.create(jwksUri);
    URI dial = URI.create(dialBase);
    if (jwks.getRawPath() == null || dial.getScheme() == null || dial.getRawAuthority() == null) {
      throw new IllegalArgumentException("idp's jwks_uri is not a usable address: " + jwksUri);
    }
    return dial.getScheme()
        + "://"
        + dial.getRawAuthority()
        + jwks.getRawPath()
        + (jwks.getRawQuery() == null ? "" : "?" + jwks.getRawQuery());
  }

  private Future<String> get(String uri) {
    RequestOptions options =
        new RequestOptions()
            .setMethod(HttpMethod.GET)
            .setAbsoluteURI(uri)
            // BOUNDED, and this one is not a nicety either: a fetch is SHARED — every request that
            // met an unknown kid waits on the same future, and `inFlight` is only cleared when it
            // completes. An idp that accepts the connection and never answers would therefore wedge
            // this cache for the life of the process, not for one request.
            .setConnectTimeout(config.idpCallTimeoutMs())
            .setTimeout(config.idpCallTimeoutMs());
    return client
        .request(options)
        .compose(HttpClientRequest::send)
        .compose(
            response ->
                response.statusCode() == 200
                    ? response.body().map(Object::toString)
                    : Future.failedFuture(uri + " answered " + response.statusCode()));
  }

  /**
   * A JWKS document to usable keys. RSA keys with a {@code kid} only — anything else in the
   * document is a key this process could not verify with anyway, and dropping it quietly is right:
   * a JWKS is allowed to carry keys for consumers other than us.
   */
  static Map<String, RSAPublicKey> parse(JsonObject document) {
    Map<String, RSAPublicKey> parsed = new LinkedHashMap<>();
    JsonArray keys = document.getJsonArray("keys");
    if (keys == null) {
      throw new IllegalArgumentException("a JWKS document has a `keys` array");
    }
    for (int i = 0; i < keys.size(); i++) {
      JsonObject jwk = keys.getJsonObject(i);
      String kid = jwk.getString("kid");
      if (kid == null || !"RSA".equals(jwk.getString("kty"))) {
        continue;
      }
      parsed.put(kid, rsa(jwk.getString("n"), jwk.getString("e")));
    }
    return Map.copyOf(parsed);
  }

  private static RSAPublicKey rsa(String modulus, String exponent) {
    try {
      // Sign 1: these are UNSIGNED big-endian values. new BigInteger(byte[]) would read a modulus
      // whose top bit is set as negative, and every signature would then fail to verify.
      RSAPublicKeySpec spec =
          new RSAPublicKeySpec(
              new BigInteger(1, Base64.getUrlDecoder().decode(modulus)),
              new BigInteger(1, Base64.getUrlDecoder().decode(exponent)));
      return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(spec);
    } catch (GeneralSecurityException | RuntimeException e) {
      throw new IllegalArgumentException("a published key is not a usable RSA key", e);
    }
  }
}
