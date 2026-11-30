package eu.wohlben.qits.edge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.HostAndPort;
import io.vertx.core.net.SelfSignedCertificate;
import io.vertx.ext.web.Router;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link MisdirectedConnections} on a plain Vert.x server: the handler the edge installs first, and
 * behind it routes standing for an edge's own 421, a relayed one, a slow stream and a 200.
 *
 * <p>The server echoes the client's source port, which is how a test tells a new connection from
 * the old one — on the wire, not from the client's bookkeeping.
 */
class MisdirectedConnectionsTest {

  private static final long WAIT_SECONDS = 10;

  private Vertx vertx;
  private final List<String> lines = new CopyOnWriteArrayList<>();
  private final List<LogRecord> warnings = new CopyOnWriteArrayList<>();
  private final java.util.logging.Logger logger =
      java.util.logging.Logger.getLogger(MisdirectedConnections.class.getName());
  private final Handler warningTap =
      new Handler() {
        @Override
        public void publish(LogRecord record) {
          if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
            warnings.add(record);
          }
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
      };

  /** Completed by a test to let {@code /slow} answer. */
  private volatile Promise<Void> slowReleased;

  /** Counts down once per {@code /slow} that has reached the server. */
  private volatile CountDownLatch slowArrived;

  /** {@code /421-pair} waits for this many arrivals before answering any of them. */
  private volatile CountDownLatch pairArrived;

  @BeforeEach
  void open() {
    vertx = Vertx.vertx();
    slowReleased = Promise.promise();
    slowArrived = new CountDownLatch(1);
    pairArrived = new CountDownLatch(2);
    logger.addHandler(warningTap);
  }

  @AfterEach
  void close() throws Exception {
    logger.removeHandler(warningTap);
    vertx.close().toCompletionStage().toCompletableFuture().get(WAIT_SECONDS, TimeUnit.SECONDS);
  }

  // --- HTTP/2 ----------------------------------------------------------------------------------

  @Test
  void aJdkClientThatGets421OnHttp2OpensANewConnectionForItsNextRequest() throws Exception {
    // The client that stayed pinned for two hours (qits-2743): the JDK HttpClient, h2 over TLS,
    // one pooled connection reused for every request until something closes it.
    int port = serve(true);
    java.net.http.HttpClient jdk =
        java.net.http.HttpClient.newBuilder()
            .version(java.net.http.HttpClient.Version.HTTP_2)
            .sslContext(trustingEverything())
            .proxy(java.net.http.HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(WAIT_SECONDS))
            .build();
    try {
      HttpResponse<String> before = jdkGet(jdk, port, "/port");
      assertEquals(java.net.http.HttpClient.Version.HTTP_2, before.version());
      assertEquals(before.body(), jdkGet(jdk, port, "/port").body(), "pooled: one connection");

      HttpResponse<String> misdirected = jdkGet(jdk, port, "/421");
      assertEquals(421, misdirected.statusCode());

      HttpResponse<String> after = jdkGet(jdk, port, "/port");
      assertEquals(200, after.statusCode());
      assertNotEquals(before.body(), after.body(), "the request after the 421 dialled again");
      assertEquals(1, lines.size(), lines.toString());
      assertTrue(
          lines.get(0).contains("via HTTP/2, connection GOAWAY sent, closing after its open"),
          lines.get(0));
    } finally {
      jdk.close();
    }
  }

  @Test
  void aVertxClientGetsGoAwayAndItsNextRequestOpensANewConnection() throws Exception {
    int port = serve(false);
    HttpClient client = h2c(1);
    AtomicInteger connections = new AtomicInteger();
    // Completed once the client has retired the connection, not merely seen the frame (qits-2902).
    // Vert.x calls goAwayHandler first and evicts the connection from its pool only after it
    // returns, in the same event-loop task. Completing from that handler woke the test, whose next
    // request could take the connection before the eviction, and Netty then refused stream 5
    // locally, past the GOAWAY's Last-Stream-ID 3: about one run in four. Completing from a task
    // queued on the connection's own context runs after the eviction, so that is the condition the
    // test waits on.
    CompletableFuture<Long> goAway = new CompletableFuture<>();
    client.connectionHandler(
        connection -> {
          connections.incrementAndGet();
          connection.goAwayHandler(
              frame ->
                  Vertx.currentContext()
                      .runOnContext(retired -> goAway.complete(frame.getErrorCode())));
        });

    String before = body(client, port, "a.qits.example", "/port");
    assertEquals(421, status(client, port, "a.qits.example", "/421"));
    assertEquals(0L, goAway.get(WAIT_SECONDS, TimeUnit.SECONDS), "GOAWAY(NO_ERROR): graceful");
    String after = body(client, port, "a.qits.example", "/port");

    assertNotEquals(before, after);
    assertEquals(2, connections.get());
  }

  @Test
  void aStreamForAnotherCoalescedHostOnTheConnectionCompletesAfterA421() throws Exception {
    // A browser coalesces every *.qits name onto one connection under the wildcard certificate.
    // A 421 for one of them must not cost the streams of the others.
    int port = serve(false);
    HttpClient client = h2c(1);
    CompletableFuture<Void> goAway = new CompletableFuture<>();
    CompletableFuture<Void> closed = new CompletableFuture<>();
    AtomicInteger connections = new AtomicInteger();
    client.connectionHandler(
        connection -> {
          connections.incrementAndGet();
          connection.goAwayHandler(frame -> goAway.complete(null));
          connection.closeHandler(v -> closed.complete(null));
        });

    Future<HttpClientResponse> slow = get(client, port, "projects.qits.example", "/slow");
    Future<Object> slowBody = slow.compose(r -> r.body().map(b -> (Object) b));
    assertTrue(slowArrived.await(WAIT_SECONDS, TimeUnit.SECONDS), "the slow stream is open");

    HttpClientResponse misdirected = await(get(client, port, "githost.qits.example", "/421"));
    assertEquals(421, misdirected.statusCode());
    assertEquals(1, connections.get(), "both hosts shared one connection");
    goAway.get(WAIT_SECONDS, TimeUnit.SECONDS);
    assertFalse(closed.isDone(), "the connection waits for its open stream");

    slowReleased.complete();
    HttpClientResponse finished = await(slow);
    assertEquals(200, finished.statusCode());
    assertEquals("slow done", await(slowBody).toString());
    assertEquals(misdirected.request().connection(), finished.request().connection());
    closed.get(WAIT_SECONDS, TimeUnit.SECONDS);
    assertTrue(lines.get(0).contains("GET /421 on githost.qits.example via HTTP/2"), lines.get(0));
  }

  @Test
  void aSecond421OnAConnectionAlreadyShuttingDownNeitherThrowsNorLogsAgain() throws Exception {
    int port = serve(false);
    HttpClient client = h2c(1);

    // Both streams are open before either is answered, so the second 421 ends on a connection
    // the first one already shut down.
    Future<HttpClientResponse> first = get(client, port, "a.qits.example", "/421-pair");
    Future<HttpClientResponse> second = get(client, port, "b.qits.example", "/421-pair");

    assertEquals(421, await(first).statusCode());
    assertEquals(421, await(second).statusCode());
    assertEquals(await(first).request().connection(), await(second).request().connection());
    assertEquals(1, lines.size(), lines.toString());
    assertEquals(List.of(), warnings);
  }

  @Test
  void aNon421OnHttp2KeepsItsConnection() throws Exception {
    int port = serve(false);
    HttpClient client = h2c(1);
    String before = body(client, port, "a.qits.example", "/port");
    assertEquals(before, body(client, port, "a.qits.example", "/port"));
    assertEquals(List.of(), lines);
  }

  // --- HTTP/1.x: unchanged ---------------------------------------------------------------------

  @Test
  void anHttp1RelayedMisdirectionKeepsItsConnectionAsBefore() throws Exception {
    int port = serve(false);
    HttpClient client = vertx.createHttpClient(new HttpClientOptions().setMaxPoolSize(1));
    String before = body(client, port, "a.qits.example", "/port");
    assertEquals(421, status(client, port, "a.qits.example", "/421"));
    assertEquals(before, body(client, port, "a.qits.example", "/port"), "not touched");
    assertTrue(lines.get(0).contains("via HTTP/1.1, connection kept"), lines.get(0));
  }

  @Test
  void anHttp1MisdirectionThatClosesIsLoggedAsClosed() throws Exception {
    int port = serve(false);
    try (Socket socket = new Socket("127.0.0.1", port)) {
      socket
          .getOutputStream()
          .write(
              "GET /421-close HTTP/1.1\r\nHost: a.qits.example\r\n\r\n"
                  .getBytes(StandardCharsets.US_ASCII));
      String answer = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      assertTrue(answer.startsWith("HTTP/1.1 421"), answer);
      assertTrue(answer.toLowerCase().contains("connection: close"), answer);
    }
    awaitTrue(() -> !lines.isEmpty());
    assertTrue(lines.get(0).contains("via HTTP/1.1, connection closed"), lines.get(0));
  }

  // --- the log line ----------------------------------------------------------------------------

  @Test
  void theLineNamesEveryIdentityTheRequestCarries() throws Exception {
    int port = serve(false);
    HttpClient client = h2c(1);
    RequestOptions options =
        new RequestOptions()
            .setMethod(HttpMethod.GET)
            .setPort(port)
            .setHost("127.0.0.1")
            .setURI("/421-principal")
            .putHeader(HttpHeaders.USER_AGENT, "Java-http-client/25 \"x\"")
            .putHeader("traceparent", "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01")
            .putHeader(EdgeHeaders.FOR, "203.0.113.7, 10.0.0.2");
    await(client.request(options).compose(r -> r.send()));

    String line = lines.get(0);
    assertTrue(
        line.startsWith("answered 421 (misdirected to this edge): GET /421-principal"), line);
    assertTrue(line.contains("via HTTP/2, connection GOAWAY sent"), line);
    assertTrue(
        line.contains("peer 127.0.0.1, x-forwarded-for 203.0.113.7, 10.0.0.2 (client-supplied)"),
        "the header is marked as the client's claim, and a loopback peer is not the ingress: "
            + line);
    assertTrue(line.contains("user-agent \"Java-http-client/25 ?x?\""), "laundered: " + line);
    assertTrue(line.contains("trace 0af7651916cd43dd8448eb211c80319c"), line);
    assertTrue(line.endsWith("principal sub=tok-agent azp=dev-qits-maintenance"), line);
  }

  @Test
  void thePrincipalIsReadFromTheAcceptedJwtOnly() {
    String claims =
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(
                new JsonObject()
                    .put("sub", "tok-agent")
                    .put("azp", "dev-qits-maintenance\n")
                    .encode()
                    .getBytes(StandardCharsets.UTF_8));
    String header = Base64.getUrlEncoder().withoutPadding().encodeToString("{}".getBytes());
    String jwt = header + "." + claims + ".c2ln";
    assertEquals(
        "sub=tok-agent azp=dev-qits-maintenance?",
        MisdirectedConnections.principal("Bearer " + jwt));
    assertEquals("verified", MisdirectedConnections.principal("Basic Zm9vOmJhcg=="));
    assertEquals("verified", MisdirectedConnections.principal("Bearer not-a-jwt"));
    assertEquals("verified", MisdirectedConnections.principal(null));
  }

  // --- the server ------------------------------------------------------------------------------

  private int serve(boolean tls) throws Exception {
    Router router = Router.router(vertx);
    router
        .route()
        .order(EdgeListener.ROUTE_ORDER)
        .handler(MisdirectedConnections.handler(lines::add));
    router
        .get("/port")
        .handler(rc -> rc.response().end(String.valueOf(rc.request().remoteAddress().port())));
    router.get("/421").handler(rc -> rc.response().setStatusCode(421).end("relayed"));
    router
        .get("/421-close")
        .handler(
            rc -> {
              rc.put(MisdirectedConnections.PRINCIPAL, "none");
              rc.response()
                  .setStatusCode(421)
                  .putHeader(HttpHeaders.CONNECTION, HttpHeaders.CLOSE)
                  .end("misdirected")
                  .onComplete(v -> rc.request().connection().close());
            });
    router
        .get("/421-principal")
        .handler(
            rc -> {
              rc.put(MisdirectedConnections.PRINCIPAL, "sub=tok-agent azp=dev-qits-maintenance");
              rc.response().setStatusCode(421).end("misdirected");
            });
    router
        .get("/421-pair")
        .handler(
            rc -> {
              pairArrived.countDown();
              vertx
                  .executeBlocking(() -> pairArrived.await(WAIT_SECONDS, TimeUnit.SECONDS), false)
                  .onComplete(v -> rc.response().setStatusCode(421).end("misdirected"));
            });
    router
        .get("/slow")
        .handler(
            rc -> {
              slowArrived.countDown();
              slowReleased.future().onComplete(v -> rc.response().end("slow done"));
            });
    HttpServerOptions options = new HttpServerOptions().setHost("127.0.0.1").setPort(0);
    if (tls) {
      SelfSignedCertificate certificate = SelfSignedCertificate.create("localhost");
      options.setSsl(true).setUseAlpn(true).setKeyCertOptions(certificate.keyCertOptions());
    }
    HttpServer server =
        vertx
            .createHttpServer(options)
            .requestHandler(router)
            .listen()
            .toCompletionStage()
            .toCompletableFuture()
            .get(WAIT_SECONDS, TimeUnit.SECONDS);
    return server.actualPort();
  }

  // --- the clients -----------------------------------------------------------------------------

  /** h2c with prior knowledge, as {@link EdgeClient}; one connection, so every stream shares it. */
  private HttpClient h2c(int connections) {
    return vertx.createHttpClient(
        new HttpClientOptions()
            .setProtocolVersion(HttpVersion.HTTP_2)
            .setHttp2ClearTextUpgrade(false)
            .setHttp2MaxPoolSize(connections));
  }

  /** A request to the server whose {@code :authority} (or {@code Host}) is {@code host}. */
  private static Future<HttpClientResponse> get(
      HttpClient client, int port, String host, String uri) {
    return client
        .request(HttpMethod.GET, port, "127.0.0.1", uri)
        .compose(
            request -> {
              request.authority(HostAndPort.create(host, port));
              return request.send();
            });
  }

  /** A response's status, its body read to the end so the connection is left clean. */
  private static int status(HttpClient client, int port, String host, String uri) throws Exception {
    return await(
        get(client, port, host, uri)
            .compose(answered -> answered.body().map(read -> answered.statusCode())));
  }

  /** A 200's body, read on the event loop as the response arrives so none of it is missed. */
  private static String body(HttpClient client, int port, String host, String uri)
      throws Exception {
    return await(
        get(client, port, host, uri)
            .compose(
                answered -> {
                  assertEquals(200, answered.statusCode());
                  return answered.body();
                })
            .map(Object::toString));
  }

  private static HttpResponse<String> jdkGet(java.net.http.HttpClient jdk, int port, String path)
      throws Exception {
    return jdk.send(
        HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(WAIT_SECONDS))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static <T> T await(Future<T> future) throws Exception {
    return future.toCompletionStage().toCompletableFuture().get(WAIT_SECONDS, TimeUnit.SECONDS);
  }

  private static void awaitTrue(java.util.function.BooleanSupplier condition) throws Exception {
    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
    while (!condition.getAsBoolean()) {
      assertTrue(System.nanoTime() < until, "timed out");
      Thread.sleep(20);
    }
  }

  /** The self-signed test certificate, trusted for any name. A test's client only. */
  private static SSLContext trustingEverything() throws Exception {
    TrustManager everything =
        new X509ExtendedTrustManager() {
          @Override
          public void checkClientTrusted(X509Certificate[] chain, String auth, Socket socket) {}

          @Override
          public void checkServerTrusted(X509Certificate[] chain, String auth, Socket socket) {}

          @Override
          public void checkClientTrusted(X509Certificate[] chain, String auth, SSLEngine engine) {}

          @Override
          public void checkServerTrusted(X509Certificate[] chain, String auth, SSLEngine engine) {}

          @Override
          public void checkClientTrusted(X509Certificate[] chain, String auth) {}

          @Override
          public void checkServerTrusted(X509Certificate[] chain, String auth) {}

          @Override
          public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
          }
        };
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(null, new TrustManager[] {everything}, null);
    return context;
  }
}
