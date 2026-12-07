package eu.wohlben.qits.edge.dns;

import eu.wohlben.qits.edge.Cidr;
import eu.wohlben.qits.edge.EdgeConfig;
import eu.wohlben.qits.edge.EdgeRouter;
import eu.wohlben.qits.edge.WireguardConfig;
import eu.wohlben.qits.edge.wireguard.PrivateEdgeAnnouncer;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.AddressedEnvelope;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.DatagramPacket;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.dns.DatagramDnsQuery;
import io.netty.handler.codec.dns.DatagramDnsQueryDecoder;
import io.netty.handler.codec.dns.DatagramDnsResponse;
import io.netty.handler.codec.dns.DatagramDnsResponseEncoder;
import io.netty.handler.codec.dns.DefaultDnsQuestion;
import io.netty.handler.codec.dns.DefaultDnsRawRecord;
import io.netty.handler.codec.dns.DefaultDnsResponse;
import io.netty.handler.codec.dns.DnsOpCode;
import io.netty.handler.codec.dns.DnsQuery;
import io.netty.handler.codec.dns.DnsQuestion;
import io.netty.handler.codec.dns.DnsRecord;
import io.netty.handler.codec.dns.DnsRecordType;
import io.netty.handler.codec.dns.DnsResponse;
import io.netty.handler.codec.dns.DnsResponseCode;
import io.netty.handler.codec.dns.DnsSection;
import io.netty.handler.codec.dns.TcpDnsQueryDecoder;
import io.netty.handler.codec.dns.TcpDnsResponseEncoder;
import io.netty.util.NetUtil;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import org.jboss.logging.Logger;

/**
 * The private edge's tunnel DNS responder (epic qits-1976): what a WireGuard peer's resolver asks
 * for every name under {@code qits.edge.domain}.
 *
 * <p><b>One question decides the answer</b>: would this edge route a request with that Host to a
 * snapshot it holds? That is asked of {@link EdgeRouter#reach}, the router's own reading and
 * projection join, so the two cannot disagree. Such a name is answered with the local address the
 * query arrived on — over the tunnel, {@code 100.96.0.1}, this very process — and every other name
 * in the zone, the apex and unknown labels included, with the public edge's address. A peer
 * therefore reaches a private service through the tunnel and everything else the way the rest of
 * the internet does.
 *
 * <p><b>The public address is looked up, not configured</b> ({@link PublicAddress}): the zone
 * apex's A record, resolved through this container's own resolver at start and every {@link
 * #REFRESH} — the address public DNS sends everyone to. {@code qits.edge.dns.public-address}, when
 * set, is used instead and never looked up. A failed lookup keeps the last address known; while
 * none is known, every in-zone name this edge does not route is SERVFAIL rather than a guess.
 *
 * <ul>
 *   <li>A record type other than A for an in-zone name: NOERROR with no answer — this edge has no
 *       IPv6 and no other records, and saying NXDOMAIN would deny the A record too.
 *   <li>A name outside the zone, asked on the tunnel socket: forwarded to the container's own
 *       resolver and the upstream's answer relayed as it came, rcode included ({@link Forwarder},
 *       qits-2262). A WireGuard phone app sets one {@code DNS = 100.96.0.1} for the whole device,
 *       with no split DNS, so a refusal here would take the phone off the internet. The upstreams
 *       are the {@code nameserver} lines of {@code /etc/resolv.conf}, or {@code
 *       qits.edge.dns.upstream} when set, never one of this responder's own sockets; an upstream
 *       that fails or misses {@code qits.edge.dns.upstream-timeout} is SERVFAIL. Forwarding does
 *       not wait for the routes view: an outside name's answer owes nothing to it, and a phone
 *       should keep the internet while the edge catches up. With no usable upstream it is REFUSED,
 *       as on the overlay.
 *   <li>A name outside the zone, asked on an overlay socket: REFUSED, so docker's embedded resolver
 *       asks the container's next {@code --dns}. The overlay never forwards.
 *   <li>A query with other than one question: FORMERR. A packet the codec cannot read at all is
 *       dropped: there is no header to answer it under.
 *   <li>An in-zone name this edge does not route, while no public address is known: SERVFAIL.
 *   <li>Until a route table is served — the readiness {@code /q/health/ready} reports — every query
 *       is SERVFAIL, but a name outside the zone asked on the tunnel, which is forwarded
 *       regardless, so a private name that has not been read yet is never sent to the public
 *       address.
 * </ul>
 *
 * <p>It runs on a small event loop group of its own, closed at shutdown, with netty's DNS codec
 * over both UDP and TCP on {@code qits.edge.dns.bind}:{@code qits.edge.dns.port}. Nothing here is
 * looked up reflectively: channels are built by constructor reference and the codec ships its own
 * native-image configuration.
 *
 * <p><b>The overlay is served too, one socket per address</b> (qits-1991). A host container on
 * {@code qits-private} names this edge's swarm VIP there as its first {@code --dns}, and the tunnel
 * address is not on that network. So with {@code qits.edge.dns.overlay-cidr} set, every IPv4
 * address of this container inside the block — its task address on the overlay, as swarm attached
 * it before the entrypoint ran — gets a UDP and a TCP socket of its own, on the same port and with
 * the same answers, each in a group of its own like the tunnel's. Never the wildcard: netty reads
 * no {@code IP_PKTINFO}, so a UDP socket on {@code 0.0.0.0} reports the wildcard as the recipient,
 * {@link #local} falls back to the bind, and a private name would be answered with {@code
 * 100.96.0.1}, which nothing on the overlay can route. Bound to one concrete address, the address a
 * query arrived on is the socket's own and the answer is the one the caller can reach. The
 * addresses are read once at start: a task's address changes only when the task is replaced, and
 * that is a new process. An overlay address that cannot be bound is logged and skipped, and a block
 * this container has no address in is a WARN; neither stops the tunnel, which is bound first and
 * decides alone whether the responder runs.
 *
 * <p><b>The overlay alone, without a tunnel</b> (qits-2304). The overlay edge, qits-edge-overlay,
 * runs this responder with {@code qits.edge.wireguard.enabled=false}: there is no {@code wg0} and
 * so no tunnel address to bind. With {@code qits.edge.dns.overlay-cidr} set it binds the overlay
 * addresses alone, and they alone decide — none bound, nothing runs, said at ERROR. Everything they
 * answer is the overlay sockets' answer above: out-of-zone REFUSED, an unrouted in-zone name the
 * public address, SERVFAIL until the routes view is ready. Its overlay sockets forward nothing, and
 * it never tells the {@link PrivateEdgeAnnouncer} anything — this edge has nothing to announce.
 * Since qits-3259 T4.2 the private edge starts this way too: qits-gateway holds the tunnel, and the
 * private edge keeps only the tunnel view below, which still forwards names outside the zone.
 *
 * <p><b>A routed name is the service VIP there, not the task</b>. qits-edge-overlay updates
 * start-first, so the task that answered a caller is replaced while the caller still holds the
 * answer for up to the TTL; the service's VIP on {@code qits-private} stays, and swarm balances it
 * onto whichever task is serving. So with {@code qits.edge.dns.service-alias} set — its own wire
 * alias, stated only by the overlay variant — the edge resolves that alias through its own
 * container's resolver at start and every {@link #REFRESH}, off the event loop as {@link
 * PublicAddress} does, and answers a routed name with it ({@link #hereAddress}). Only an IPv4
 * address inside the overlay block is accepted; until one is known the address the query arrived on
 * is the answer, which is what it always was. The private edge never states the alias and keeps
 * answering its task address on the overlay and {@code 100.96.0.1} on the tunnel.
 *
 * <p><b>Forward mode</b> (qits-3256). With {@code qits.edge.dns.forward-to} set to a {@code
 * host:port}, every socket — tunnel and overlay, UDP and TCP — relays every standard query to what
 * the host resolves to, looked up again every {@link #RELAY_REFRESH} ({@link Relay}). The zone is
 * relayed too, and the routes view is not waited for: qits-dns answers. The relay is {@link
 * Forwarder}'s, so the answer comes back as the upstream sent it, with only the id put back. No
 * answer within {@code qits.edge.dns.upstream-timeout}, or no address yet, is SERVFAIL. A malformed
 * query or another opcode is still answered here (FORMERR, NOTIMP). Everything else this edge does
 * stays: the public address lookup and its announcement go on. Unset, nothing changes.
 *
 * <p><b>The tunnel view on 5300</b> (qits-3259). With {@code qits.edge.dns.tunnel-view-port} set
 * (5300 on the private edge), one more UDP and TCP socket on {@code 0.0.0.0} answers as the tunnel
 * does — out-of-zone names forwarded, unrouted in-zone names the public address — but a routed name
 * is the configured tunnel address, {@code qits.edge.wireguard.address} without its prefix, never
 * the address the query came in on. The wildcard is safe here because the answer does not depend on
 * it. The qits-3259 gateway forwards a peer's {@code 100.96.0.1:53} here while {@code
 * <env>-qits-dns} does not resolve. In forward mode it relays like every other socket.
 */
@ApplicationScoped
public class TunnelDns {

  private static final Logger LOG = Logger.getLogger(TunnelDns.class);

  /** How often the apex is looked up again. */
  static final Duration REFRESH = Duration.ofMinutes(5);

  /** How often forward mode looks its target up again (qits-3256). */
  static final Duration RELAY_REFRESH = Duration.ofSeconds(5);

  @Inject TunnelDnsConfig config;

  @Inject EdgeConfig edge;

  @Inject EdgeRouter router;

  /** Whether this edge has a tunnel to answer on: {@code qits.edge.wireguard.enabled}. */
  @Inject WireguardConfig wireguard;

  /** Told the public address whenever it becomes known or changes (epic qits-1977). */
  @Inject PrivateEdgeAnnouncer announcer;

  private volatile Server server;

  private volatile List<Server> overlay = List.of();

  /** The tunnel-view socket (qits-3259), null when none is bound. */
  private volatile Server tunnelView;

  /** This container's IPv4 addresses, the overlay's candidates; a seam so tests choose them. */
  Supplier<List<Inet4Address>> interfaces = TunnelDns::interfaceAddresses;

  /** A name to its IPv4 address through this container's resolver; a seam for a test. */
  Function<String, Inet4Address> resolver = TunnelDns::resolveIpv4;

  /** The overlay edge's VIP lookup, null on every other edge; for a test to read. */
  private volatile ServiceAddress serviceAddress;

  private volatile ScheduledExecutorService refresher;

  /** Forward mode's target, null when this edge answers itself; for a test to read. */
  private volatile Relay relay;

  private volatile ScheduledExecutorService relayRefresher;

  void start(@Observes StartupEvent ignored) {
    if (!config.enabled()) {
      return;
    }
    start(
        EdgeRouter.domain(edge.domain()),
        wireguard.enabled(),
        router::ready,
        name ->
            switch (router.reach(name)) {
              case CATCHING_UP -> Reach.CATCHING_UP;
              case SNAPSHOT -> Reach.HERE;
              case ELSEWHERE -> Reach.ELSEWHERE;
            });
  }

  /**
   * The start itself, with the router's two answers handed in so a test drives it without a boot.
   *
   * @param zone the stated domain, normalised
   * @param tunnel whether wireguard is on: the tunnel socket is bound first and decides, or — off —
   *     the overlay sockets alone ({@link #startOverlayOnly})
   */
  void start(String zone, boolean tunnel, BooleanSupplier ready, Function<String, Reach> reach) {
    String stated = config.publicAddress().filter(value -> !value.isBlank()).orElse(null);
    Inet4Address override = ipv4(stated);
    if (stated != null && override == null) {
      LOG.errorf(
          "the tunnel DNS responder is NOT started: qits.edge.dns.public-address, when set, must"
              + " be an IPv4 literal, and it is `%s`",
          stated);
      return;
    }
    String forwardTo =
        config.forwardTo().map(String::strip).filter(value -> !value.isEmpty()).orElse(null);
    Inet4Address tunnelBind = tunnel ? ipv4(config.bind()) : null;
    Relay relayed = forwardTo == null ? null : Relay.parse(forwardTo, resolver, own(tunnelBind));
    if (forwardTo != null && relayed == null) {
      LOG.errorf(
          "qits.edge.dns.forward-to must be host:port, and it is `%s`: NOT forwarding, this edge"
              + " answers itself",
          forwardTo);
    }
    Forwarder relayForwarder =
        relayed == null ? null : new Forwarder(zone, relayed, config.upstreamTimeout(), true);
    if (!tunnel) {
      startOverlayOnly(zone, override, ready, reach, relayed, relayForwarder);
      return;
    }
    PublicAddress publicAddress =
        new PublicAddress(zone, override, resolver, announcer::publicAddress);
    Inet4Address bind = ipv4(config.bind());
    if (bind == null) {
      LOG.errorf(
          "the tunnel DNS responder is NOT started: qits.edge.dns.bind must be an IPv4 address,"
              + " and it is `%s`",
          config.bind());
      return;
    }
    Answers answers = new Answers(zone, publicAddress, config.ttl().toSeconds(), ready, reach);
    Forwarder forwarder = relayForwarder != null ? relayForwarder : forwarder(zone, bind);
    try {
      server = Server.listen(bind, config.port(), answers, forwarder);
    } catch (Exception failed) {
      LOG.errorf(
          failed,
          "the tunnel DNS responder could not bind %s:%d (UDP and TCP)",
          bind.getHostAddress(),
          config.port());
      return;
    }
    List<Server> overlaid =
        listenOverlay(
            config.overlayCidr(), bind, config.port(), answers, interfaces, relayForwarder);
    overlay = overlaid;
    tunnelView = listenTunnelView(zone, publicAddress, ready, reach, forwarder);
    startRelay(relayed);
    // At once, then every REFRESH, off the event loop: the JDK lookup blocks.
    if (override != null) {
      announcer.publicAddress(override);
    } else {
      ScheduledExecutorService schedule =
          Executors.newSingleThreadScheduledExecutor(
              new DefaultThreadFactory("edge-tunnel-dns-apex", true));
      schedule.scheduleWithFixedDelay(
          publicAddress::refresh, 0, REFRESH.toSeconds(), TimeUnit.SECONDS);
      refresher = schedule;
    }
    LOG.infof(
        "tunnel DNS responder on %s:%d%s (UDP and TCP): zone %s, public address %s, ttl %ds;"
            + " other names on the tunnel %s",
        bind.getHostAddress(),
        config.port(),
        overlaid.isEmpty()
            ? ""
            : overlaid.stream()
                .map(each -> each.address().getHostAddress() + ":" + config.port())
                .collect(Collectors.joining(", ", " and overlay ", "")),
        zone,
        override != null ? override.getHostAddress() : "the A record of " + zone + ", looked up",
        config.ttl().toSeconds(),
        relayed != null
            ? "relayed too: every query goes to " + relayed.target() + " (forward mode)"
            : forwarder == null
                ? "REFUSED"
                : forwarder.upstreams().stream()
                    .map(InetSocketAddress::toString)
                    .collect(Collectors.joining(", ", "forwarded to ", "")));
  }

  /**
   * The tunnel-view socket (qits-3259), or null when {@code qits.edge.dns.tunnel-view-port} is
   * unset, or the socket cannot be bound (an ERROR; the other sockets are served regardless). It
   * answers as the tunnel does, but a routed name gets the configured tunnel address, so a query
   * the gateway forwards from a peer, which arrives on this task's overlay address, still sends the
   * peer to {@code 100.96.0.1}.
   *
   * @param forwarder names outside the zone, or every name in forward mode; null refuses them
   */
  private Server listenTunnelView(
      String zone,
      Supplier<Inet4Address> publicAddress,
      BooleanSupplier ready,
      Function<String, Reach> reach,
      Forwarder forwarder) {
    int port = config.tunnelViewPort().orElse(0);
    if (port <= 0) {
      return null;
    }
    Inet4Address answer = tunnelAddress(wireguard.address());
    Inet4Address bind = ipv4(config.tunnelViewBind());
    if (answer == null || bind == null) {
      LOG.errorf(
          "the tunnel-view DNS socket is NOT bound: qits.edge.wireguard.address (`%s`) must be an"
              + " IPv4 address[/prefix] and qits.edge.dns.tunnel-view-bind (`%s`) an IPv4 literal",
          wireguard.address(), config.tunnelViewBind());
      return null;
    }
    Answers answers =
        new Answers(zone, publicAddress, config.ttl().toSeconds(), ready, reach, local -> answer);
    try {
      Server bound = Server.listen(bind, port, answers, forwarder);
      LOG.infof(
          "tunnel-view DNS socket on %s:%d (UDP and TCP): routed names answer %s",
          bind.getHostAddress(), port, answer.getHostAddress());
      return bound;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return null;
    } catch (Exception failed) {
      LOG.errorf(
          failed,
          "the tunnel-view DNS socket could not bind %s:%d (UDP and TCP); the others are served",
          bind.getHostAddress(),
          port);
      return null;
    }
  }

  /** {@code 100.96.0.1/24} → {@code 100.96.0.1}; null for anything that is not IPv4. */
  static Inet4Address tunnelAddress(String stated) {
    if (stated == null) {
      return null;
    }
    int slash = stated.indexOf('/');
    return ipv4(slash < 0 ? stated : stated.substring(0, slash));
  }

  /** The tunnel-view socket, or null; for a test. */
  Server tunnelViewServer() {
    return tunnelView;
  }

  /** Looks forward mode's target up at once, then every {@link #RELAY_REFRESH}, off the loop. */
  private void startRelay(Relay relayed) {
    if (relayed == null) {
      return;
    }
    ScheduledExecutorService schedule =
        Executors.newSingleThreadScheduledExecutor(
            new DefaultThreadFactory("edge-dns-forward-to", true));
    schedule.scheduleWithFixedDelay(
        relayed::refresh, 0, RELAY_REFRESH.toMillis(), TimeUnit.MILLISECONDS);
    relay = relayed;
    relayRefresher = schedule;
  }

  /** Forward mode's target, or null when this edge answers itself; for a test. */
  Relay relay() {
    return relay;
  }

  /**
   * Every socket of this responder on {@code qits.edge.dns.port}: {@code bind}, when there is a
   * tunnel, and each of this container's addresses. A forward to one of them would loop.
   */
  private List<InetSocketAddress> own(Inet4Address bind) {
    List<InetSocketAddress> own = new ArrayList<>();
    if (bind != null) {
      own.add(new InetSocketAddress(bind, config.port()));
    }
    try {
      interfaces.get().forEach(address -> own.add(new InetSocketAddress(address, config.port())));
    } catch (RuntimeException unreadable) {
      // the bind is still guarded
    }
    return own;
  }

  /**
   * The overlay edge's start (qits-2304): no tunnel, so the overlay sockets alone, no forwarder, no
   * announcement, and a routed name answered with the service VIP once it is known. Without an
   * overlay block, or with no overlay address bound, nothing runs and that is an ERROR: a
   * DNS-enabled edge answering nowhere is a misconfiguration, not a posture.
   */
  private void startOverlayOnly(
      String zone,
      Inet4Address override,
      BooleanSupplier ready,
      Function<String, Reach> reach,
      Relay relayed,
      Forwarder relayForwarder) {
    String block =
        config.overlayCidr().map(String::strip).filter(value -> !value.isEmpty()).orElse(null);
    Cidr overlayBlock;
    try {
      overlayBlock = block == null ? null : Cidr.parse(block);
    } catch (IllegalArgumentException unreadable) {
      overlayBlock = null;
    }
    if (overlayBlock == null) {
      LOG.errorf(
          "the DNS responder is NOT started: wireguard is off, so there is no tunnel, and"
              + " qits.edge.dns.overlay-cidr names no overlay to answer instead (it is `%s`)",
          block == null ? "" : block);
      return;
    }
    // No announcer: an edge without a tunnel has nothing to announce (PrivateEdgeAnnouncer).
    PublicAddress publicAddress = new PublicAddress(zone, override, resolver);
    String alias =
        config.serviceAlias().map(String::strip).filter(value -> !value.isEmpty()).orElse(null);
    ServiceAddress vip = alias == null ? null : new ServiceAddress(alias, overlayBlock, resolver);
    Cidr answeredBlock = overlayBlock;
    Answers answers =
        new Answers(
            zone,
            publicAddress,
            config.ttl().toSeconds(),
            ready,
            reach,
            local -> hereAddress(local, vip == null ? null : vip.get(), answeredBlock));
    List<Server> overlaid =
        listenOverlay(
            config.overlayCidr(), null, config.port(), answers, interfaces, relayForwarder);
    if (overlaid.isEmpty()) {
      LOG.errorf(
          "the DNS responder is NOT started: wireguard is off, so there is no tunnel, and no"
              + " address of this container inside the overlay %s could be bound (see above)",
          overlayBlock);
      return;
    }
    overlay = overlaid;
    serviceAddress = vip;
    // The tunnel view forwards names outside the zone even without a tunnel (qits-3259 T4.2): the
    // private edge behind qits-gateway answers a peer's DNS there while <env>-qits-dns does not
    // resolve, and a phone has no other resolver. The overlay sockets above still refuse them.
    tunnelView =
        listenTunnelView(
            zone,
            publicAddress,
            ready,
            reach,
            relayForwarder != null || config.tunnelViewPort().orElse(0) <= 0
                ? relayForwarder
                : forwarder(zone, null));
    startRelay(relayed);
    if (override == null || vip != null) {
      // At once, then every REFRESH, off the event loop: the JDK lookup blocks.
      ScheduledExecutorService schedule =
          Executors.newSingleThreadScheduledExecutor(
              new DefaultThreadFactory("edge-overlay-dns-lookup", true));
      schedule.scheduleWithFixedDelay(
          () -> {
            publicAddress.refresh();
            if (vip != null) {
              vip.refresh();
            }
          },
          0,
          REFRESH.toSeconds(),
          TimeUnit.SECONDS);
      refresher = schedule;
    }
    LOG.infof(
        "overlay DNS responder on %s (UDP and TCP), no tunnel: zone %s, public address %s, routed"
            + " names %s, ttl %ds; %s",
        overlaid.stream()
            .map(each -> each.address().getHostAddress() + ":" + config.port())
            .collect(Collectors.joining(", ")),
        zone,
        override != null ? override.getHostAddress() : "the A record of " + zone + ", looked up",
        alias == null ? "the task address" : "the VIP of " + alias + ", looked up",
        config.ttl().toSeconds(),
        relayed == null
            ? "other names REFUSED"
            : "every query relayed to " + relayed.target() + " (forward mode)");
  }

  /**
   * What a routed name asked on {@code local} is answered with: the service's {@code vip} when one
   * is known and both it and {@code local} sit inside {@code overlay}, else {@code local} itself —
   * the address the query arrived on, which is what every edge answered before qits-2304. A pure
   * function, so the selection is asserted without a socket.
   *
   * @param vip the overlay edge's service VIP as last looked up, or null while none is known
   * @param overlay the overlay block, or null for none (then always {@code local})
   */
  static Inet4Address hereAddress(Inet4Address local, Inet4Address vip, Cidr overlay) {
    if (vip == null || overlay == null || local == null) {
      return local;
    }
    return overlay.contains(vip) && overlay.contains(local) ? vip : local;
  }

  /** The overlay edge's VIP lookup, or null when this edge does none; for a test. */
  ServiceAddress serviceAddress() {
    return serviceAddress;
  }

  /** The bound overlay sockets; for a test. */
  List<Server> overlayServers() {
    return overlay;
  }

  /** Whether a tunnel socket is bound; for a test. */
  boolean tunnelBound() {
    return server != null;
  }

  /**
   * The tunnel's forwarder, or null — names outside the zone then REFUSED — when no upstream is
   * usable. Its loop guard is every address of this container on the responder's port: the tunnel
   * and the overlay sockets are among them, and nothing else in this container answers DNS there.
   *
   * @param bind the tunnel socket's address, or null on an edge without a tunnel (qits-3259 T4.2)
   */
  Forwarder forwarder(String zone, Inet4Address bind) {
    List<InetSocketAddress> own = new ArrayList<>();
    if (bind != null) {
      own.add(new InetSocketAddress(bind, config.port()));
    }
    try {
      interfaces.get().forEach(address -> own.add(new InetSocketAddress(address, config.port())));
    } catch (RuntimeException unreadable) {
      // the tunnel's own address is still guarded
    }
    List<InetSocketAddress> upstreams =
        Forwarder.upstreams(
            config.upstream(),
            config.upstream().filter(value -> !value.isBlank()).isPresent()
                ? null
                : Forwarder.resolvConf(),
            own);
    if (upstreams.isEmpty()) {
      LOG.warnf(
          "the tunnel DNS responder has no upstream resolver (%s): names outside %s are REFUSED on"
              + " the tunnel, so a peer whose only DNS is this one resolves nothing else",
          config.upstream().filter(value -> !value.isBlank()).isPresent()
              ? "qits.edge.dns.upstream"
              : "/etc/resolv.conf",
          zone);
      return null;
    }
    return new Forwarder(zone, upstreams, config.upstreamTimeout());
  }

  void stop(@Observes ShutdownEvent ignored) {
    ScheduledExecutorService schedule = refresher;
    if (schedule != null) {
      refresher = null;
      schedule.shutdownNow();
    }
    ScheduledExecutorService relaySchedule = relayRefresher;
    if (relaySchedule != null) {
      relayRefresher = null;
      relaySchedule.shutdownNow();
    }
    List<Server> overlaid = overlay;
    overlay = List.of();
    overlaid.forEach(Server::close);
    Server running = server;
    if (running != null) {
      server = null;
      running.close();
    }
    Server view = tunnelView;
    if (view != null) {
      tunnelView = null;
      view.close();
    }
  }

  /**
   * One UDP and one TCP socket on each of {@code addresses}' members inside {@code stated}, on
   * {@code port} — see the class comment for why one per address. Unset or blank, the public edge's
   * case, binds nothing and reads no address. The tunnel's own address is skipped should the block
   * contain it: it is bound already. {@code tunnel} is null on an edge without one (qits-2304), and
   * then every address inside the block is bound. Never throws: an unreadable block, an address
   * that cannot be bound, or a block holding none of this container's addresses is logged, and
   * whatever did bind is returned.
   */
  static List<Server> listenOverlay(
      Optional<String> stated,
      Inet4Address tunnel,
      int port,
      Answers answers,
      Supplier<List<Inet4Address>> addresses) {
    return listenOverlay(stated, tunnel, port, answers, addresses, null);
  }

  /**
   * As {@link #listenOverlay(Optional, Inet4Address, int, Answers, Supplier)}, with every query
   * handed to {@code relay} first: forward mode's forwarder, or null for none (qits-3256).
   */
  static List<Server> listenOverlay(
      Optional<String> stated,
      Inet4Address tunnel,
      int port,
      Answers answers,
      Supplier<List<Inet4Address>> addresses,
      Forwarder relay) {
    String block = stated.map(String::strip).filter(value -> !value.isEmpty()).orElse(null);
    if (block == null) {
      return List.of();
    }
    Cidr overlay;
    try {
      overlay = Cidr.parse(block);
    } catch (IllegalArgumentException unreadable) {
      LOG.errorf(
          "the tunnel DNS responder does NOT serve the overlay: qits.edge.dns.overlay-cidr must be"
              + " an address block, and it is `%s`; %s",
          block, rest(tunnel));
      return List.of();
    }
    List<Inet4Address> inside;
    try {
      inside =
          addresses.get().stream()
              .filter(overlay::contains)
              .filter(address -> !address.equals(tunnel))
              .distinct()
              .toList();
    } catch (RuntimeException failed) {
      LOG.errorf(
          failed,
          "the tunnel DNS responder does NOT serve the overlay %s: this container's addresses"
              + " could not be read; %s",
          overlay,
          rest(tunnel));
      return List.of();
    }
    if (inside.isEmpty()) {
      LOG.warnf(
          "the tunnel DNS responder does NOT serve the overlay %s: this container has no IPv4"
              + " address inside it; %s",
          overlay, rest(tunnel));
      return List.of();
    }
    List<Server> bound = new ArrayList<>();
    for (Inet4Address address : inside) {
      try {
        bound.add(Server.listen(address, port, answers, relay));
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        break;
      } catch (Exception failed) {
        LOG.errorf(
            failed,
            "the tunnel DNS responder could not bind the overlay address %s:%d (UDP and TCP); it"
                + " is not served, the tunnel and any other address still are",
            address.getHostAddress(),
            port);
      }
    }
    return List.copyOf(bound);
  }

  /** What is still answered when the overlay is not: the tunnel, or — without one — nothing. */
  private static String rest(Inet4Address tunnel) {
    return tunnel == null
        ? "there is no tunnel, so nothing is answered"
        : "the tunnel alone is answered";
  }

  /** Every IPv4 address of every interface that is up, as the JDK reads them now. */
  static List<Inet4Address> interfaceAddresses() {
    List<Inet4Address> found = new ArrayList<>();
    try {
      Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
      if (all == null) {
        return List.of();
      }
      for (NetworkInterface nic : Collections.list(all)) {
        if (!nic.isUp()) {
          continue;
        }
        for (InetAddress address : Collections.list(nic.getInetAddresses())) {
          if (address instanceof Inet4Address v4) {
            found.add(v4);
          }
        }
      }
    } catch (SocketException unreadable) {
      throw new IllegalStateException("the network interfaces could not be read", unreadable);
    }
    return found;
  }

  /** An IPv4 literal, or null for anything else — never a name, which would mean a lookup. */
  static Inet4Address ipv4(String literal) {
    if (literal == null || !NetUtil.isValidIpV4Address(literal.strip())) {
      return null;
    }
    try {
      return (Inet4Address)
          InetAddress.getByAddress(NetUtil.createByteArrayFromIpAddressString(literal.strip()));
    } catch (UnknownHostException | ClassCastException impossible) {
      return null;
    }
  }

  /** The first IPv4 address {@code name} resolves to through the JDK resolver, or null. */
  static Inet4Address resolveIpv4(String name) {
    try {
      for (InetAddress address : InetAddress.getAllByName(name)) {
        if (address instanceof Inet4Address v4) {
          return v4;
        }
      }
    } catch (UnknownHostException | SecurityException unresolved) {
      // null: the caller keeps what it knew
    }
    return null;
  }

  /**
   * The public edge's address: the stated override, or the zone apex's A record as last looked up.
   * A lookup that finds nothing keeps the previous answer, because the public edge's address does
   * not vanish when a resolver hiccups.
   */
  static final class PublicAddress implements Supplier<Inet4Address> {

    private final String zone;
    private final Function<String, Inet4Address> resolver;
    private final AtomicReference<Inet4Address> current = new AtomicReference<>();
    private final boolean fixed;
    private final Consumer<Inet4Address> changed;

    PublicAddress(String zone, Inet4Address override, Function<String, Inet4Address> resolver) {
      this(zone, override, resolver, ignored -> {});
    }

    /**
     * @param override the stated address, or null to look the apex up
     * @param resolver a name to its IPv4 address, or null when it has none
     * @param changed told each looked-up address that differs from the one before
     */
    PublicAddress(
        String zone,
        Inet4Address override,
        Function<String, Inet4Address> resolver,
        Consumer<Inet4Address> changed) {
      this.zone = zone;
      this.resolver = resolver;
      this.fixed = override != null;
      this.changed = changed;
      current.set(override);
    }

    @Override
    public Inet4Address get() {
      return current.get();
    }

    /** Look the apex up again; a no-op with an override. */
    void refresh() {
      if (fixed) {
        return;
      }
      Inet4Address found;
      try {
        found = resolver.apply(zone);
      } catch (RuntimeException failed) {
        found = null;
      }
      Inet4Address before = current.get();
      if (found == null) {
        if (before == null) {
          LOG.warnf(
              "the zone apex %s has no A record this container can resolve: in-zone names this"
                  + " edge does not route answer SERVFAIL until it does",
              zone);
        }
        return;
      }
      if (!found.equals(before)) {
        current.set(found);
        LOG.infof(
            "tunnel DNS public address is %s, the A record of %s", found.getHostAddress(), zone);
        try {
          changed.accept(found);
        } catch (RuntimeException failed) {
          // The refresher must keep running: a listener's failure is its own.
          LOG.warnf(failed, "the public address change to %s was not handed on", found);
        }
      }
    }
  }

  /**
   * The overlay edge's own service VIP (qits-2304): its wire alias, resolved through this
   * container's resolver — docker's embedded DNS answers a VIP-mode service's alias with the VIP —
   * at start and every {@link #REFRESH}. Only an IPv4 address inside the overlay block is taken; a
   * lookup that finds nothing or something else keeps the address known before, because a service's
   * VIP does not change for the life of the service and a resolver hiccup is no reason to fall
   * back.
   */
  static final class ServiceAddress implements Supplier<Inet4Address> {

    private final String alias;
    private final Cidr overlay;
    private final Function<String, Inet4Address> resolver;
    private final AtomicReference<Inet4Address> current = new AtomicReference<>();

    /** What the last unusable lookup was, so each kind of miss is logged once. */
    private volatile String missed;

    ServiceAddress(String alias, Cidr overlay, Function<String, Inet4Address> resolver) {
      this.alias = alias;
      this.overlay = overlay;
      this.resolver = resolver;
    }

    @Override
    public Inet4Address get() {
      return current.get();
    }

    /** Look the alias up again. Never throws. */
    void refresh() {
      Inet4Address found;
      try {
        found = resolver.apply(alias);
      } catch (RuntimeException failed) {
        found = null;
      }
      if (found == null) {
        miss(
            "unresolved",
            "the overlay edge's own alias %s resolves to no IPv4 address here: routed names are"
                + " answered with %s",
            alias,
            current.get() == null ? "the task address until it does" : "the VIP known before");
        return;
      }
      if (!overlay.contains(found)) {
        miss(
            "outside " + found.getHostAddress(),
            "the overlay edge's own alias %s resolves to %s, outside the overlay %s: not used,"
                + " routed names are answered with %s",
            alias,
            found.getHostAddress(),
            overlay,
            current.get() == null ? "the task address" : "the VIP known before");
        return;
      }
      missed = null;
      Inet4Address before = current.getAndSet(found);
      if (!found.equals(before)) {
        LOG.infof(
            "overlay DNS answers routed names with the service VIP %s, the address of %s",
            found.getHostAddress(), alias);
      }
    }

    private void miss(String kind, String format, Object... parameters) {
      if (kind.equals(missed)) {
        return;
      }
      missed = kind;
      LOG.warnf(format, parameters);
    }
  }

  /**
   * Forward mode's one target (qits-3256): {@code qits.edge.dns.forward-to}, a {@code host:port}
   * whose host is looked up through this container's resolver every {@link #RELAY_REFRESH}. A
   * failed lookup keeps the address known before, because a hiccup is no reason to go dark; until
   * one is known the list is empty and every query is SERVFAIL. An address that is one of this
   * responder's own sockets is never used: the forward would loop.
   */
  static final class Relay implements Supplier<List<InetSocketAddress>> {

    private final String host;
    private final int port;
    private final Function<String, Inet4Address> resolver;
    private final List<InetSocketAddress> own;
    private final AtomicReference<InetSocketAddress> current = new AtomicReference<>();

    /** What the last unusable lookup was, so each kind of miss is logged once. */
    private volatile String missed;

    private Relay(
        String host,
        int port,
        Function<String, Inet4Address> resolver,
        List<InetSocketAddress> own) {
      this.host = host;
      this.port = port;
      this.resolver = resolver;
      this.own = List.copyOf(own);
    }

    /**
     * {@code host:port}, or {@code host} for port 53; null when it is not that. An IPv4 literal is
     * a host like any other: looking it up returns it.
     */
    static Relay parse(
        String stated, Function<String, Inet4Address> resolver, List<InetSocketAddress> own) {
      String value = stated.strip();
      String host = value;
      int port = Forwarder.DNS_PORT;
      int colon = value.lastIndexOf(':');
      if (colon >= 0) {
        host = value.substring(0, colon);
        try {
          port = Integer.parseInt(value.substring(colon + 1));
        } catch (NumberFormatException unreadable) {
          return null;
        }
      }
      if (host.isEmpty() || host.contains(":") || port < 1 || port > 65535) {
        return null;
      }
      return new Relay(host, port, resolver, own);
    }

    /** The target as stated, normalised: {@code host:port}. */
    String target() {
      return host + ":" + port;
    }

    @Override
    public List<InetSocketAddress> get() {
      InetSocketAddress now = current.get();
      return now == null ? List.of() : List.of(now);
    }

    /** Look the host up again. Never throws. */
    void refresh() {
      Inet4Address found;
      try {
        found = resolver.apply(host);
      } catch (RuntimeException failed) {
        found = null;
      }
      if (found == null) {
        miss(
            "unresolved",
            "forward mode: %s resolves to no IPv4 address here; %s",
            host,
            current.get() == null
                ? "every query is SERVFAIL until it does"
                : "queries go to the address known before");
        return;
      }
      InetSocketAddress target = new InetSocketAddress(found, port);
      if (own.contains(target)) {
        miss(
            "own " + target,
            "forward mode: %s is this responder's own socket %s, a loop; not used",
            target(),
            target);
        return;
      }
      missed = null;
      InetSocketAddress before = current.getAndSet(target);
      if (!target.equals(before)) {
        LOG.infof("forward mode: every DNS query goes to %s, the address of %s", target, target());
      }
    }

    private void miss(String kind, String format, Object... parameters) {
      if (kind.equals(missed)) {
        return;
      }
      missed = kind;
      LOG.warnf(format, parameters);
    }
  }

  /** What the router says about one in-zone name, in this responder's terms. */
  enum Reach {
    /** Nothing may be said yet: SERVFAIL. */
    CATCHING_UP,
    /** Routed to a snapshot this edge holds: the local address. */
    HERE,
    /** Anything else in the zone: the public address. */
    ELSEWHERE
  }

  /**
   * The whole answer logic, free of sockets so it is asserted with constructed queries.
   *
   * @param zone the stated domain, normalised — {@link EdgeRouter#domain}
   * @param publicAddress the public edge's address now, null while none is known
   * @param ready whether the routes view is ready; false answers every query SERVFAIL
   * @param reach a normalised in-zone name to what the router says about it
   * @param here the address a query arrived on to the answer for a routed name: itself on every
   *     edge but the overlay edge, which answers its service VIP ({@link #hereAddress}, qits-2304)
   */
  record Answers(
      String zone,
      Supplier<Inet4Address> publicAddress,
      long ttlSeconds,
      BooleanSupplier ready,
      Function<String, Reach> reach,
      UnaryOperator<Inet4Address> here) {

    /** A routed name is answered with the address the query arrived on: the private edge's. */
    Answers(
        String zone,
        Supplier<Inet4Address> publicAddress,
        long ttlSeconds,
        BooleanSupplier ready,
        Function<String, Reach> reach) {
      this(zone, publicAddress, ttlSeconds, ready, reach, UnaryOperator.identity());
    }

    /**
     * Fill {@code response}, already carrying the query's id and opcode, with the answer to {@code
     * query}.
     *
     * @param local the address the query arrived on, already resolved off a wildcard — see {@link
     *     #local}
     */
    <R extends DnsResponse> R respond(DnsQuery query, Inet4Address local, R response) {
      response.setRecursionDesired(query.isRecursionDesired());
      DnsRecord asked =
          query.count(DnsSection.QUESTION) == 1 ? query.recordAt(DnsSection.QUESTION) : null;
      if (!(asked instanceof DnsQuestion question)) {
        return code(response, DnsResponseCode.FORMERR);
      }
      response.addRecord(
          DnsSection.QUESTION,
          new DefaultDnsQuestion(question.name(), question.type(), question.dnsClass()));
      if (!query.opCode().equals(DnsOpCode.QUERY)) {
        return code(response, DnsResponseCode.NOTIMP);
      }
      if (!ready.getAsBoolean()) {
        return code(response, DnsResponseCode.SERVFAIL);
      }
      String name = normalise(question.name());
      if (!inZone(name, zone)) {
        return code(response, DnsResponseCode.REFUSED);
      }
      Inet4Address answer;
      if (!question.type().equals(DnsRecordType.A)) {
        answer = null;
      } else {
        Reach said = reach.apply(name);
        if (said == Reach.CATCHING_UP) {
          return code(response, DnsResponseCode.SERVFAIL);
        }
        answer = said == Reach.HERE ? here.apply(local) : publicAddress.get();
        if (answer == null) {
          return code(response, DnsResponseCode.SERVFAIL);
        }
      }
      response.setAuthoritativeAnswer(true).setCode(DnsResponseCode.NOERROR);
      if (answer != null) {
        response.addRecord(
            DnsSection.ANSWER,
            new DefaultDnsRawRecord(
                question.name(),
                DnsRecordType.A,
                ttlSeconds,
                Unpooled.wrappedBuffer(answer.getAddress())));
      }
      return response;
    }
  }

  private static <R extends DnsResponse> R code(R response, DnsResponseCode code) {
    response.setCode(code);
    return response;
  }

  /** Whether a normalised {@code name} is {@code zone} or under it. */
  static boolean inZone(String name, String zone) {
    return name.equals(zone) || name.endsWith("." + zone);
  }

  /** Lower case, no trailing root dot: the spelling the zone and the router compare. */
  static String normalise(String name) {
    String normal = name.strip().toLowerCase(Locale.ROOT);
    while (normal.endsWith(".")) {
      normal = normal.substring(0, normal.length() - 1);
    }
    return normal;
  }

  /**
   * The address a query arrived on: the socket's own local address, or the bind address where that
   * is a wildcard (a socket bound to {@code 0.0.0.0} cannot say which of its addresses was asked).
   */
  static Inet4Address local(SocketAddress arrived, Inet4Address bind) {
    if (arrived instanceof InetSocketAddress socket
        && socket.getAddress() instanceof Inet4Address address
        && !address.isAnyLocalAddress()) {
      return address;
    }
    return bind;
  }

  private static void log(DnsResponse response, SocketAddress from) {
    if (LOG.isDebugEnabled()) {
      DnsRecord question = response.recordAt(DnsSection.QUESTION);
      DnsRecord answer = response.recordAt(DnsSection.ANSWER);
      LOG.debugf(
          "%s %s from %s: %s%s",
          question == null ? "?" : question.type().name(),
          question == null ? "?" : question.name(),
          from,
          response.code(),
          answer instanceof DefaultDnsRawRecord raw
              ? " " + NetUtil.bytesToIpAddress(ByteBufUtil.getBytes(raw.content()))
              : "");
    }
  }

  /** The two bound sockets of one address and the group they run on. */
  record Server(EventLoopGroup group, Channel udp, Channel tcp) implements AutoCloseable {

    /**
     * Bind UDP and TCP on {@code bind}:{@code port}. Port 0 binds each to an ephemeral port of its
     * own — {@link #udpPort()} and {@link #tcpPort()} say which.
     */
    static Server listen(Inet4Address bind, int port, Answers answers) throws InterruptedException {
      return listen(bind, port, answers, null);
    }

    /**
     * As {@link #listen(Inet4Address, int, Answers)}, with names outside the zone handed to {@code
     * forwarder} — the tunnel's sockets — or REFUSED by {@code answers} when it is null.
     */
    static Server listen(Inet4Address bind, int port, Answers answers, Forwarder forwarder)
        throws InterruptedException {
      EventLoopGroup group =
          new NioEventLoopGroup(1, new DefaultThreadFactory("edge-tunnel-dns", true));
      try {
        Channel udp =
            new Bootstrap()
                .group(group)
                .channelFactory(NioDatagramChannel::new)
                .handler(new UdpInitializer(new UdpHandler(answers, bind, forwarder)))
                .bind(bind, port)
                .sync()
                .channel();
        Channel tcp;
        try {
          tcp =
              new ServerBootstrap()
                  .group(group)
                  .channelFactory(NioServerSocketChannel::new)
                  .childHandler(new TcpInitializer(new TcpHandler(answers, bind, forwarder)))
                  .bind(bind, port)
                  .sync()
                  .channel();
        } catch (RuntimeException | InterruptedException failed) {
          udp.close();
          throw failed;
        }
        return new Server(group, udp, tcp);
      } catch (RuntimeException | InterruptedException failed) {
        group.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        throw failed;
      }
    }

    /** The one concrete address both sockets are bound to. */
    Inet4Address address() {
      return (Inet4Address) ((InetSocketAddress) udp.localAddress()).getAddress();
    }

    int udpPort() {
      return ((InetSocketAddress) udp.localAddress()).getPort();
    }

    int tcpPort() {
      return ((InetSocketAddress) tcp.localAddress()).getPort();
    }

    @Override
    public void close() {
      udp.close().syncUninterruptibly();
      tcp.close().syncUninterruptibly();
      group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  @RegisterForReflection(methods = true, fields = false)
  static final class UdpInitializer extends ChannelInitializer<DatagramChannel> {

    private final UdpHandler handler;

    UdpInitializer(UdpHandler handler) {
      this.handler = handler;
    }

    @Override
    protected void initChannel(DatagramChannel channel) {
      channel.pipeline().addLast(new DatagramDnsQueryDecoder(), new ResponseEncoder(), handler);
    }
  }

  /**
   * netty's response encoder, but only for a DNS response: a forwarded answer is a {@link
   * DatagramPacket} of the upstream's own bytes and goes past it to the socket as it is. The stock
   * encoder takes any addressed envelope and would cast that packet's buffer to a response.
   */
  @RegisterForReflection(methods = true, fields = false)
  static final class ResponseEncoder extends DatagramDnsResponseEncoder {

    @Override
    public boolean acceptOutboundMessage(Object msg) {
      return msg instanceof AddressedEnvelope<?, ?> envelope
          && envelope.content() instanceof DnsResponse;
    }
  }

  @RegisterForReflection(methods = true, fields = false)
  static final class TcpInitializer extends ChannelInitializer<SocketChannel> {

    private final TcpHandler handler;

    TcpInitializer(TcpHandler handler) {
      this.handler = handler;
    }

    @Override
    protected void initChannel(SocketChannel channel) {
      channel.pipeline().addLast(new TcpDnsQueryDecoder(), new TcpDnsResponseEncoder(), handler);
    }
  }

  @ChannelHandler.Sharable
  @RegisterForReflection(methods = true, fields = false)
  static final class UdpHandler extends SimpleChannelInboundHandler<DatagramDnsQuery> {

    private final Answers answers;
    private final Inet4Address bind;

    /** The tunnel's forwarder; null on an overlay socket, which refuses outside names. */
    private final Forwarder forwarder;

    UdpHandler(Answers answers, Inet4Address bind, Forwarder forwarder) {
      this.answers = answers;
      this.bind = bind;
      this.forwarder = forwarder;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, DatagramDnsQuery query) {
      if (forwarder != null && forwarder.forwards(query)) {
        forwarder.udp(ctx, query);
        return;
      }
      DatagramDnsResponse response =
          answers.respond(
              query,
              local(query.recipient(), bind),
              new DatagramDnsResponse(
                  query.recipient(), query.sender(), query.id(), query.opCode()));
      log(response, query.sender());
      ctx.writeAndFlush(response);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
      // An unreadable datagram: dropped, and the socket stays open for the next one.
      LOG.debugf("dropped an unreadable DNS datagram: %s", cause.toString());
    }
  }

  @ChannelHandler.Sharable
  @RegisterForReflection(methods = true, fields = false)
  static final class TcpHandler extends SimpleChannelInboundHandler<DnsQuery> {

    private final Answers answers;
    private final Inet4Address bind;

    /** The tunnel's forwarder; null on an overlay socket, which refuses outside names. */
    private final Forwarder forwarder;

    TcpHandler(Answers answers, Inet4Address bind, Forwarder forwarder) {
      this.answers = answers;
      this.bind = bind;
      this.forwarder = forwarder;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, DnsQuery query) {
      if (forwarder != null && forwarder.forwards(query)) {
        forwarder.tcp(ctx, query);
        return;
      }
      DefaultDnsResponse response =
          answers.respond(
              query,
              local(ctx.channel().localAddress(), bind),
              new DefaultDnsResponse(query.id(), query.opCode()));
      log(response, ctx.channel().remoteAddress());
      ctx.writeAndFlush(response);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
      LOG.debugf(
          "closed a DNS connection from %s after an unreadable query: %s",
          ctx.channel().remoteAddress(), cause.toString());
      ctx.close();
    }
  }
}
