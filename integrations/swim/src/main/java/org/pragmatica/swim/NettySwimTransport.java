/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.pragmatica.swim;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.net.quic.SharedUdpPort;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.RateLimiter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.FixedRecvByteBufAllocator;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.resolver.DefaultHostsFileEntriesResolver;
import io.netty.resolver.dns.DnsNameResolver;
import io.netty.resolver.dns.DnsNameResolverBuilder;
import io.netty.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// Netty-based SWIM transport over the cluster's shared UDP socket (#3899), with async DNS resolution.
///
/// SWIM has no UDP port of its own: it rides the QUIC server's socket through a [SharedUdpPort], split off by the first byte
/// of each datagram ahead of the QUIC codec. This transport sends through that port and attaches ONE receiver to it; the
/// receiver copies each frame off the socket's event loop onto a single bounded executor, where it is decrypted and handed
/// to the protocol, so gossip crypto never delays QUIC on the loop it shares. A frame the executor has no room for is
/// dropped and counted: SWIM tolerates loss, QUIC must not be starved.
///
/// The transport never binds, closes or owns the shared socket; [#start] fails with `TRANSPORT_NOT_STARTED` until the QUIC
/// server has bound it, which is what orders SWIM after the bind. The one exception is the STANDALONE form (no port given): it binds
/// its own ephemeral UDP socket with only the demux in the pipeline, for callers that have no QUIC server (the boot-time
/// self-address reflection probe, tests). That socket is not a SWIM listen port: nothing is told to dial it.
///
/// Member addresses are stored unresolved (hostname + port). DNS resolution happens
/// asynchronously at send time via Netty's built-in DnsNameResolver, with TTL-based caching.
/// This eliminates stale IPs from cached InetSocketAddress and handles containers
/// whose DNS entries appear after SWIM starts.
public final class NettySwimTransport implements SwimTransport {
    private static final Logger LOG = LoggerFactory.getLogger(NettySwimTransport.class);
    /// Per-datagram receive buffer of a STANDALONE socket, set explicitly (it equals Netty's default, which used to be implicit).
    /// Senders stay under [PiggybackBuffer#MAX_DATAGRAM_BYTES], well below it.
    static final int RECEIVE_BUFFER_BYTES = 2048;
    /// Frames the receive executor holds before it drops the next one (the default; see [#receiveQueueCapacityForTest]). A frame is at most
    /// [PiggybackBuffer#MAX_DATAGRAM_BYTES], so the queue is bounded at a few MB.
    static final int RECEIVE_QUEUE_CAPACITY = 4096;
    /// ANNOUNCE rate: 10 per second per source IP.
    private static final int ANNOUNCE_RATE_PER_SECOND = 10;
    /// Evict per-source rate limiter entries idle longer than this.
    private static final long ANNOUNCE_LIMITER_IDLE_EVICT_MS = 5 * 60 * 1_000L;
    /// Bound on EACH of the two transport-shutdown waits (#929). Netty's own `shutdownGracefully()`
    /// timeout cannot supply this: it is enforced by `confirmShutdown()`, which runs ON the event
    /// loop, so a wedged loop cannot enforce its own timeout — the caller must. 5 s is far above the
    /// healthy path, which a green nine-node forge teardown measures at a constant 2.00 s per node,
    /// and that 2 s was entirely the quiet period dropped below.
    private static final long SHUTDOWN_TIMEOUT_MS = 5_000L;
    /// No quiet period (#929). Netty defaults to 2 s so a graceful protocol can drain in-flight work.
    /// SWIM is fire-and-forget UDP with nothing to drain, so the wait bought nothing and cost ~2 s
    /// per node — ~18 s of every nine-node forge teardown, on the caller's thread.
    private static final long SHUTDOWN_QUIET_PERIOD_MS = 0L;
    private static final Result<Unit> SHUTDOWN_OK = Result.success(unit());

    private final Serializer serializer;
    private final Deserializer deserializer;
    private final GossipEncryptor encryptor;
    /// The shared cluster socket to ride; empty = the STANDALONE form, which binds an ephemeral socket of its own.
    private final Option<SharedUdpPort> sharedPort;
    /// STANDALONE form only: a group supplied by the caller, which this transport never shuts down.
    private final Option<EventLoopGroup> externalGroup;
    /// The port this transport is attached to; empty before `start` and after `stop`.
    private final AtomicReference<Option<SharedUdpPort>> port = new AtomicReference<>(none());
    /// The receiver attached to [#port], so `stop` detaches exactly the one this transport attached.
    private final AtomicReference<Option<SharedUdpPort.Receiver>> attached = new AtomicReference<>(none());
    /// The single thread that decrypts and dispatches (#3899): never an event-loop thread.
    private final AtomicReference<Option<ExecutorService>> receiveExecutor = new AtomicReference<>(none());
    /// STANDALONE form only: the socket and group this transport bound and must close.
    private final AtomicReference<Option<Channel>> channel = new AtomicReference<>(none());
    private final AtomicReference<Option<EventLoopGroup>> group = new AtomicReference<>(none());
    private final AtomicReference<Option<DnsNameResolver>> nettyResolver = new AtomicReference<>(none());
    /// Frames the receive executor had no room for (or no longer accepted).
    private final AtomicLong receiveDropped = new AtomicLong();
    private volatile int receiveQueueCapacity = RECEIVE_QUEUE_CAPACITY;
    /// Test-only silent-death fault injection for the SWIM UDP plane. Mirrors
    /// `QuicClusterNetwork.blackholed`: when true, outbound sends are dropped and inbound
    /// datagrams are discarded before dispatch, so this node neither acks nor observes SWIM
    /// probes — simulating genuine silent death across BOTH transport planes. Default false
    /// (zero effect in normal operation).
    private volatile boolean blackholed = false;
    /// #1200: per-sender decrypt outcomes, so a node the cluster cannot understand shows up as an operator event on the seeds.
    private volatile GossipDecryptObserver decryptObserver = GossipDecryptObserver.NONE;

    /// Test-only per-peer partition (#1730): datagrams to or from an address it accepts are dropped.
    private volatile java.util.function.Predicate<InetSocketAddress> droppedPeers = _ -> false;

    /// Per-source IP rate limiter map for ANNOUNCE flood protection.
    /// Entries idle > {@value #ANNOUNCE_LIMITER_IDLE_EVICT_MS} ms are evicted lazily.
    private final Map<InetAddress, AnnounceRateLimiterEntry> announceRateLimiters = new ConcurrentHashMap<>();

    private NettySwimTransport(Serializer serializer,
                               Deserializer deserializer,
                               GossipEncryptor encryptor,
                               Option<SharedUdpPort> sharedPort,
                               Option<EventLoopGroup> externalGroup) {
        this.serializer = serializer;
        this.deserializer = deserializer;
        this.encryptor = encryptor;
        this.sharedPort = sharedPort;
        this.externalGroup = externalGroup;
    }

    /// Factory creating a STANDALONE SWIM transport (own ephemeral socket) with gossip encryption.
    public static Result<SwimTransport> nettySwimTransport(Serializer serializer,
                                                           Deserializer deserializer,
                                                           GossipEncryptor encryptor) {
        return Result.success(new NettySwimTransport(serializer, deserializer, encryptor, none(), none()));
    }

    /// Factory creating a STANDALONE SWIM transport without encryption.
    public static Result<SwimTransport> nettySwimTransport(Serializer serializer, Deserializer deserializer) {
        return nettySwimTransport(serializer, deserializer, GossipEncryptor.none());
    }

    /// Factory creating a STANDALONE SWIM transport on a caller-owned EventLoopGroup (never shut down by the transport).
    public static Result<SwimTransport> nettySwimTransport(Serializer serializer,
                                                           Deserializer deserializer,
                                                           GossipEncryptor encryptor,
                                                           EventLoopGroup eventLoopGroup) {
        return Result.success(new NettySwimTransport(serializer, deserializer, encryptor, none(), option(eventLoopGroup)));
    }

    /// Factory creating a SWIM transport on the cluster's shared UDP socket (#3899). `start` attaches to `sharedPort` and fails
    /// until the owner of the socket has bound it; the transport never binds or closes the socket.
    public static Result<SwimTransport> nettySwimTransport(Serializer serializer,
                                                           Deserializer deserializer,
                                                           GossipEncryptor encryptor,
                                                           SharedUdpPort sharedPort) {
        return Result.success(new NettySwimTransport(serializer, deserializer, encryptor, option(sharedPort), none()));
    }

    @Override
    public Promise<Unit> send(InetSocketAddress target, SwimMessage message) {
        if (blackholed || droppedPeers.test(target)) {
            return Promise.unitPromise();
        }

        return port.get()
                   .map(shared -> resolveAndSend(shared, target, message))
                   .or(SwimError.General.TRANSPORT_NOT_STARTED.promise());
    }

    /// Test seam (#3899): shrinks the receive queue so a test can fill it with a handful of frames. Read at `start`.
    @Contract
    void receiveQueueCapacityForTest(int capacity) {
        receiveQueueCapacity = capacity;
    }

    /// Frames dropped because the receive executor was full or stopped (#3899).
    long receiveDroppedCount() {
        return receiveDropped.get();
    }

    @Override
    public Option<Integer> boundPort() {
        return port.get()
                   .flatMap(SharedUdpPort::boundPort);
    }

    @Override
    @Contract
    public void blackhole(boolean enabled) {
        blackholed = enabled;
        LOG.warn("SWIM transport blackhole={} (socket stays open; UDP gossip {})",
                 enabled,
                 enabled
                 ? "DROPPED"
                 : "FLOWING");
    }

    @Override
    public Promise<Unit> start(SwimMessageHandler handler) {
        return Promise.resolved(doStart(handler));
    }

    @Contract
    @Override
    public void decryptObserver(GossipDecryptObserver observer) {
        decryptObserver = observer;
    }

    @Override
    public Promise<Unit> stop() {
        return Promise.resolved(doStop());
    }

    /// Send an ANNOUNCE message to the given seed address, advertising this node's join.
    public Promise<Unit> sendAnnounce(NodeInfo self, String clusterName, long incarnation, InetSocketAddress target) {
        return send(target, SwimMessage.Announce.announce(self, clusterName, incarnation));
    }

    /// Check whether the given source IP is within its per-source ANNOUNCE rate limit.
    /// Returns {@code true} if the message should be processed, {@code false} if it should be dropped.
    /// Evicts entries that have been idle longer than {@value #ANNOUNCE_LIMITER_IDLE_EVICT_MS} ms.
    /// Lock-free, allocation-free admission check.
    boolean isAnnounceAllowed(InetAddress source) {
        evictIdleAnnounceLimiters();
        var entry = announceRateLimiters.computeIfAbsent(source, this::newAnnounceEntry);

        entry.touch();

        return entry.limiter()
                    .tryAcquire();
    }

    /// Resolve DNS asynchronously if target is unresolved, then send.
    private Promise<Unit> resolveAndSend(SharedUdpPort shared, InetSocketAddress target, SwimMessage message) {
        if (!target.isUnresolved()) {
            return Promise.lift(SwimError.TransportFailure::new, () -> doSend(shared, target, message));
        }

        return nettyResolver.get()
                            .map(resolver -> resolveWithNetty(resolver, shared, target, message))
                            .or(() -> resolveSynchronously(shared, target, message));
    }

    /// Async DNS resolution via Netty's built-in DnsNameResolver.
    private Promise<Unit> resolveWithNetty(DnsNameResolver resolver,
                                           SharedUdpPort shared,
                                           InetSocketAddress target,
                                           SwimMessage message) {
        return Promise.promise(promise -> resolver.resolve(target.getHostString())
                                                  .addListener((Future<InetAddress> f) -> completeResolution(f,
                                                                                                             shared,
                                                                                                             target,
                                                                                                             message,
                                                                                                             promise)));
    }

    @SuppressWarnings("JBCT-EX-01")  // Adapter boundary: bridging Netty Future callback to Promise
    private void completeResolution(Future<InetAddress> future,
                                    SharedUdpPort shared,
                                    InetSocketAddress target,
                                    SwimMessage message,
                                    Promise<Unit> promise) {
        if (future.isSuccess()) {
            var resolved = new InetSocketAddress(future.getNow(), target.getPort());

            try {
                doSend(shared, resolved, message);
                promise.succeed(unit());
            } catch (Exception e) {
                promise.fail(new SwimError.TransportFailure(e));
            }
        } else {
            LOG.warn("DNS resolution failed for {}: {}",
                     target.getHostString(),
                     future.cause().getMessage());
            promise.fail(new SwimError.TransportFailure(future.cause()));
        }
    }

    /// Fallback: synchronous DNS resolution when no Netty resolver is available.
    private Promise<Unit> resolveSynchronously(SharedUdpPort shared, InetSocketAddress target, SwimMessage message) {
        var resolved = new InetSocketAddress(target.getHostString(), target.getPort());

        if (resolved.isUnresolved()) {
            LOG.warn("UDP send failed — cannot resolve {}", target.getHostString());

            return SwimError.General.TRANSPORT_NOT_STARTED.promise();
        }

        return Promise.lift(SwimError.TransportFailure::new, () -> doSend(shared, resolved, message));
    }

    private void doSend(SharedUdpPort shared, InetSocketAddress target, SwimMessage message) {
        var bytes = serializer.encode(message);

        encryptor.encrypt(bytes)
                 .onSuccess(encrypted -> sendEncrypted(shared, target, encrypted))
                 .onFailure(cause -> LOG.error("Failed to encrypt gossip message: {}",
                                               cause.message()));
    }

    private static void sendEncrypted(SharedUdpPort shared, InetSocketAddress target, byte[] encrypted) {
        if (encrypted.length > PiggybackBuffer.MAX_DATAGRAM_BYTES) {
            LOG.warn("SWIM datagram to {} is {} B, over the {} B budget — a receiver may drop it",
                     target,
                     encrypted.length,
                     PiggybackBuffer.MAX_DATAGRAM_BYTES);
        }

        shared.send(target, encrypted)
              .onFailure(cause -> LOG.warn("UDP send failed to {}: {}",
                                           target,
                                           cause.message()));
    }

    /// Serialised with [#doStop]: a stop that races a start either runs wholly before it (the start then attaches a fresh
    /// receiver, as a start after a stop always did) or wholly after it (the stop detaches what the start attached). No
    /// receiver, executor or resolver can be left behind by an interleaving of the two.
    private synchronized Result<Unit> doStart(SwimMessageHandler handler) {
        return sharedPort.map(shared -> attachToShared(shared, handler))
                         .or(() -> bindStandalone(handler));
    }

    /// Attach to the cluster's socket: only once the QUIC server has bound it (its event loop is then known).
    private Result<Unit> attachToShared(SharedUdpPort shared, SwimMessageHandler handler) {
        return shared.eventLoop()
                     .toResult(SwimError.General.TRANSPORT_NOT_STARTED)
                     .flatMap(loop -> Result.lift(SwimError.TransportFailure::new,
                                                  () -> attach(shared, loop, handler)));
    }

    private Result<Unit> bindStandalone(SwimMessageHandler handler) {
        return Result.lift(SwimError.TransportFailure::new, () -> bindChannel(handler));
    }

    /// STANDALONE form: an ephemeral UDP socket whose pipeline holds only the demux. A QUIC-looking datagram reaches no
    /// codec and is discarded by the tail of the pipeline.
    @SuppressWarnings("JBCT-EX-01")  // Adapter boundary: Netty bind().sync() throwing supplier for Result.lift
    private void bindChannel(SwimMessageHandler handler) throws InterruptedException {
        var eventLoopGroup = externalGroup.or(() -> new NioEventLoopGroup(1));
        var standalonePort = SharedUdpPort.sharedUdpPort();

        group.set(option(eventLoopGroup));
        var bootstrap = new Bootstrap().group(eventLoopGroup)
                                       .channel(NioDatagramChannel.class)
                                       .option(ChannelOption.RCVBUF_ALLOCATOR,
                                               new FixedRecvByteBufAllocator(RECEIVE_BUFFER_BYTES))
                                       .handler(new ChannelInitializer<DatagramChannel>() {
                                                    @Override
                                                    @Contract
                                                    protected void initChannel(DatagramChannel ch) {
                                                        ch.pipeline().addLast(standalonePort.demux());
                                                    }
                                                });
        var bound = bootstrap.bind(0).sync().channel();

        channel.set(option(bound));
        standalonePort.publish(bound);
        attach(standalonePort, bound.eventLoop(), handler);
        LOG.info("SWIM transport started standalone on ephemeral UDP port {}",
                 ((InetSocketAddress) bound.localAddress()).getPort());
    }

    @Contract
    private void attach(SharedUdpPort shared, EventLoop loop, SwimMessageHandler handler) {
        var executor = newReceiveExecutor();
        var receiver = receiverFor(handler, executor);

        nettyResolver.set(option(newResolver(loop)));
        receiveExecutor.set(option(executor));
        port.set(option(shared));
        attached.set(option(receiver));
        shared.attach(receiver);
        LOG.info("SWIM transport attached to the shared cluster UDP port {}",
                 shared.boundPort().or(0));
    }

    private static DnsNameResolver newResolver(EventLoop loop) {
        return new DnsNameResolverBuilder(loop).channelType(NioDatagramChannel.class)
                                               .negativeTtl(0)
                                               .ndots(1)
                                               .hostsFileEntriesResolver(new DefaultHostsFileEntriesResolver())
                                               .build();
    }

    /// One daemon thread, a bounded queue, and a rejection that counts instead of throwing: the shared socket's event loop must
    /// never block or fail because gossip is behind.
    private ExecutorService newReceiveExecutor() {
        return new ThreadPoolExecutor(1,
                                      1,
                                      0L,
                                      TimeUnit.MILLISECONDS,
                                      new ArrayBlockingQueue<>(receiveQueueCapacity),
                                      NettySwimTransport::receiveThread,
                                      (_, _) -> receiveDropped.incrementAndGet());
    }

    private static Thread receiveThread(Runnable runnable) {
        var thread = new Thread(runnable, "swim-receive");

        thread.setDaemon(true);

        return thread;
    }

    /// Runs on the socket's event loop: a cheap fault-injection check, then the frame goes to the executor. Nothing here decrypts.
    private SharedUdpPort.Receiver receiverFor(SwimMessageHandler handler, ExecutorService executor) {
        return (sender, frame) -> acceptFrame(handler, executor, sender, frame);
    }

    @Contract
    private void acceptFrame(SwimMessageHandler handler,
                             ExecutorService executor,
                             InetSocketAddress sender,
                             byte[] frame) {
        if (blackholed || droppedPeers.test(sender)) {
            // Silent death: drop the inbound datagram before decrypt/dispatch so this node
            // never observes peers' probes nor acks them — mirroring QuicClusterNetwork.
            return;
        }

        executor.execute(() -> receiveFrame(handler, sender, frame));
    }

    /// Exception lifting restored (#929 verification round 1). `stopChannel` calls
    /// `DnsNameResolver::close` and `ch.close()`, neither inside a `Result.lift`, and
    /// [`#awaitBounded`] catches only `InterruptedException` — so without this an unchecked exception
    /// from either would leave `stop()` as a THROWN exception rather than a `Result` failure. The
    /// inner `Result` is flattened so the two error channels stay one.
    private synchronized Result<Unit> doStop() {
        return Result.<Result<Unit>> lift(SwimError.TransportFailure::new, this::stopChannel).flatMap(inner -> inner);
    }

    /// Stop the transport under a BOUND, and report what actually happened (#929).
    ///
    /// Both waits used to be bare `.sync()` — unbounded — and this method logged
    /// "SWIM transport stopped" unconditionally at the end. When a deadlocked SWIM event loop could
    /// neither run the pending close task nor reach `confirmShutdown()`, the wait ran until JUnit's
    /// 8-minute lifecycle backstop interrupted it; `.sync()` then threw, the interrupt flag was
    /// re-asserted, and the success line was logged anyway over a transport that was never stopped
    /// (the surviving `nioEventLoopGroup` thread is visible in the dumps 10 s later). That false
    /// line is why #727, #749 and #750 each looked past the wedge underneath it.
    ///
    /// So a shutdown that does NOT complete now returns a FAILURE and logs a warning INSTEAD of the
    /// success line — never as well as it. Expect this to surface teardown failures that previously
    /// read as clean: those are correctly red, not a regression.
    private Result<Unit> stopChannel() {
        detachReceiver();
        receiveExecutor.getAndSet(none()).onPresent(NettySwimTransport::shutdownReceive);
        nettyResolver.getAndSet(none()).onPresent(DnsNameResolver::close);
        var channelClosed = channel.getAndSet(none()).map(NettySwimTransport::closeChannel).or(SHUTDOWN_OK);
        var groupStopped = externalGroup.isPresent()
                           ? SHUTDOWN_OK
                           : group.getAndSet(none()).map(NettySwimTransport::shutdownGroup).or(SHUTDOWN_OK);

        return channelClosed.flatMap(() -> groupStopped)
                            .onSuccess(_ -> LOG.info("SWIM transport stopped"))
                            .onFailure(cause -> LOG.warn("SWIM transport shutdown did NOT complete: {}",
                                                         cause.message()));
    }

    /// Leaves the caller's interrupt status as found: `shutdownNow` interrupts the receive thread, and a stop can run ON that thread (a
    /// node stop begun by the gossip-key divergence gate runs inline from a decrypt). That thread goes on to stop the node's storage,
    /// where a left-over interrupt would fail every wait and close the files being written.
    @Contract
    private static void shutdownReceive(ExecutorService executor) {
        var interruptedBefore = Thread.currentThread().isInterrupted();

        executor.shutdownNow();
        if (!interruptedBefore) {
            Thread.interrupted();
        }
    }

    /// Leaves the shared port exactly as found: only the receiver THIS transport attached is detached, and a newer
    /// registration (a restarted transport) stays in place.
    @Contract
    private void detachReceiver() {
        var attachedPort = port.getAndSet(none());
        var receiver = attached.getAndSet(none());

        attachedPort.onPresent(shared -> receiver.onPresent(shared::detach));
    }

    private static Result<Unit> closeChannel(Channel ch) {
        return awaitBounded(ch.close(), "channel close");
    }

    private static Result<Unit> shutdownGroup(EventLoopGroup g) {
        return awaitBounded(g.shutdownGracefully(SHUTDOWN_QUIET_PERIOD_MS, SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS),
                            "event loop group shutdown");
    }

    /// Bounded wait on a Netty future, reporting the THREE outcomes that are not success: the bound
    /// elapsing, an interrupt aborting the wait, and the future completing with a failure.
    ///
    /// That third case is why `isSuccess()` is consulted separately (#929 verification round 1).
    /// `Future.await(long)` returns true when the future is DONE, irrespective of outcome — so
    /// testing only its boolean reports a failed close as a clean stop and logs the success line over
    /// it. The pre-#929 `.sync()` rethrew that cause, so treating it as success would have been a NEW
    /// dishonesty introduced by the very change that exists to remove one.
    ///
    /// Package-private rather than private so the failed-but-completed branch can be pinned directly:
    /// it is not reachable through `stopChannel` with a real channel, and an honesty claim whose
    /// third branch no test can reach is exactly the shape this ticket is about.
    @SuppressWarnings("JBCT-EX-01")  // Adapter boundary: wrapping Netty I/O
    static Result<Unit> awaitBounded(Future<?> future, String stage) {
        try {
            if (!future.await(SHUTDOWN_TIMEOUT_MS)) {
                return new SwimError.ShutdownTimeout(stage, SHUTDOWN_TIMEOUT_MS).result();
            }

            return future.isSuccess()
                   ? SHUTDOWN_OK
                   : new SwimError.ShutdownFailed(stage, future.cause()).result();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

            return new SwimError.ShutdownInterrupted(stage).result();
        }
    }

    @Override
    @Contract
    public void dropPeers(java.util.function.Predicate<InetSocketAddress> drop) {
        droppedPeers = drop;
    }

    /// Runs on the receive executor, never on an event loop: decrypts, then hands the message to the protocol. A frame
    /// that fails anywhere is logged and dropped; the executor's thread survives it.
    ///
    /// Recovery: FER (degrade forward). A lost datagram costs SWIM one probe round, which its own protocol periods and indirect
    /// probes already absorb (UDP never promised delivery); the logged line is the record. The same holds for a frame the
    /// executor rejects (`receiveDropped`): dropping is what keeps gossip that is behind from delaying QUIC on the shared loop.
    /// [verified: NettySwimTransportSharedPortTest#fullReceiveQueue_dropsAndCountsFrames_withoutDelayingTheQuicSide]
    @Contract
    private void receiveFrame(SwimMessageHandler handler, InetSocketAddress sender, byte[] frame) {
        Result.lift(SwimError.TransportFailure::new, () -> handleIncoming(handler, sender, frame)).onFailure(cause -> LOG.warn("SWIM datagram from {} failed: {}",
                                                                                                                               sender,
                                                                                                                               cause.message()));
    }

    private void handleIncoming(SwimMessageHandler handler, InetSocketAddress sender, byte[] frame) {
        encryptor.decrypt(frame)
                 .onSuccess(decrypted -> dispatchDecrypted(handler, sender, decrypted))
                 .onFailure(cause -> reportDecryptFailure(sender, cause));
    }

    private void reportDecryptFailure(InetSocketAddress sender, Cause cause) {
        LOG.warn("Failed to decrypt gossip from {}: {}", sender, cause.message());
        if (cause instanceof GossipEncryptionError.UnknownKeyId unknown) {
            decryptObserver.unknownKey(sender, unknown.keyId());
        }
    }

    private void dispatchDecrypted(SwimMessageHandler handler, InetSocketAddress sender, byte[] decrypted) {
        decryptObserver.decrypted(sender);
        SwimMessage message = deserializer.decode(decrypted);

        if (message instanceof SwimMessage.Announce && !isAnnounceAllowed(sender.getAddress())) {
            LOG.debug("ANNOUNCE rate limit exceeded from {}; dropping", sender.getAddress());

            return;
        }

        handler.onMessage(sender, message);
    }

    private AnnounceRateLimiterEntry newAnnounceEntry(InetAddress ignored) {
        return new AnnounceRateLimiterEntry(RateLimiter.rateLimiter(ANNOUNCE_RATE_PER_SECOND,
                                                                    timeSpan(1).seconds())
                                                       .unwrap(),
                                            System.currentTimeMillis());
    }

    private void evictIdleAnnounceLimiters() {
        var now = System.currentTimeMillis();
        Iterator<Map.Entry<InetAddress, AnnounceRateLimiterEntry>> it = announceRateLimiters.entrySet().iterator();

        while (it.hasNext()) {
            if (now - it.next().getValue().lastUsedMs() > ANNOUNCE_LIMITER_IDLE_EVICT_MS) {
                it.remove();
            }
        }
    }

    /// Holds a per-source rate limiter and tracks last-access time for idle eviction.
    private static final class AnnounceRateLimiterEntry {
        private final RateLimiter limiter;
        private volatile long lastUsedMs;

        AnnounceRateLimiterEntry(RateLimiter limiter, long lastUsedMs) {
            this.limiter = limiter;
            this.lastUsedMs = lastUsedMs;
        }

        RateLimiter limiter() {
            return limiter;
        }

        long lastUsedMs() {
            return lastUsedMs;
        }

        @Contract
        void touch() {
            lastUsedMs = System.currentTimeMillis();
        }
    }
}
