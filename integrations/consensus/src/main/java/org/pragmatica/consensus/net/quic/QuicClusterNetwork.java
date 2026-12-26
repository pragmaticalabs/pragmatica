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
package org.pragmatica.consensus.net.quic;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.ConnectionError;
import org.pragmatica.consensus.net.InboundMessageAuthority;
import org.pragmatica.consensus.net.NetworkMessage;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NetworkServiceMessage.ListConnectedNodes;
import org.pragmatica.consensus.net.NoOfflineBuffering;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.net.ReadmitGrace;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.consensus.net.quic.QuicTransportMetrics.DropSite;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.consensus.topology.TransportObservation;
import org.pragmatica.consensus.topology.TransportObservation.ObservationSource;
import org.pragmatica.consensus.topology.TransportView;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.concurrent.CancellableTask;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.JitterUtil;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.messaging.Message;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.messaging.StreamType;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.net.tcp.Server;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.quic.QuicSslContext;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;

import static org.pragmatica.consensus.net.NetworkServiceMessage.ConnectNode;
import static org.pragmatica.consensus.net.NetworkServiceMessage.DisconnectNode;
import static org.pragmatica.consensus.net.quic.QuicClusterNetwork.ViewChangeOperation.*;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.consensus.net.quic.QuicTransportError.General.NETWORK_STOPPED;
import static org.pragmatica.lang.Unit.unit;


/// Manages network connections between nodes using QUIC transport.
///
/// The sole cluster transport: QUIC, providing stream multiplexing, built-in TLS 1.3, and
/// independent flow control per message type. Connection direction is deterministic: the
/// lower NodeId always initiates. (The legacy TCP/Netty transport was retired in the
/// cluster-topology-overhaul Wave 9 dead-code strip.)
///
/// ## Per-peer state
///
/// Peer lifecycle is encapsulated in [PeerState] (one instance per NodeId in [peers]).
/// Phases: `INIT → CONNECTING → CONNECTED ⇄ EVICTED → REMOVED`. Transitions are driven by:
///
///   - `connect(ConnectNode)` / `connectPeer(NodeInfo)` → `beginConnecting`
///   - `onPeerConnected(...)` → `attach`, and drains the peer's offline buffer (an accepted link: at the dialer's first frame)
///   - `sendToConnection(...)` discovers a dead channel → `evict`
///   - `disconnect(DisconnectNode)` → `evict` (soft; terminal removal is `departurePermanent`)
///   - `stop()` / `closePeerConnections()` → `authoritativeRemove` on all
///
/// Every transition flows through ONE chokepoint (`onPeerTransition`, Wave 5): the Wave-1
/// journal record AND the typed transport emission (`emitPeerTransition` →
/// `processViewChange`) are projections of [PeerState] transitions — no call site emits
/// view-changes ad hoc (sole exception: `disconnect` of a peer with NO transport state,
/// where there is no transition to project).
///
/// The [PeerState] offline buffer is peer-level and survives transient evictions so
/// consensus broadcasts delivered during a reconnect storm are not lost.
public class QuicClusterNetwork implements ClusterNetwork {
    private static final Logger log = LoggerFactory.getLogger(QuicClusterNetwork.class);

    private final NodeInfo self;
    private final Serializer serializer;
    private final Deserializer deserializer;
    private final TopologyObserver topologyManager;
    private final MessageRouter router;
    /// Longest an offline-buffered request frame may be held (#1996). A policy default replaced at boot from the
    /// cluster timeout configuration; 30s matches the longest caller wait the cluster ships with.
    private volatile TimeSpan offlineBufferCap = TimeSpan.timeSpan(30).seconds();
    private volatile QuicSslContext serverSslContext;
    private volatile QuicSslContext clientSslContext;
    private final Map<NodeId, PeerState> peers = new ConcurrentHashMap<>();
    /// #2981 step 6: the labels each peer presented in its most recent Hello; present iff the peer has completed a
    /// handshake on this node. Written before routing in the attach funnel, overwritten on every reconnection (an
    /// upgraded peer reconnects with new labels), dropped on terminal departure and shutdown. Read by the join guard
    /// instead of the asynchronous SWIM descriptor.
    private final Map<NodeId, Map<String, String>> helloLabels = new ConcurrentHashMap<>();
    /// #487 self-loopback lane. A send-to-self is delivered to the local handler on the SAME dispatch
    /// path real inbound frames use (an event-loop thread), NOT inline on the caller thread — otherwise
    /// self-delivery would break the per-sender FIFO + event-loop-thread contract every protocol on this
    /// transport assumes. `peers` never contains self, so before this a self-send was silently DROPPED
    /// (the #467/#457 root cause). One loop is pinned from the server's group after start, so self is a
    /// single ordered inbound lane; empty in the pre-start window (a self-send then takes the drop path).
    private volatile Option<EventLoop> loopbackLoop = Option.empty();
    /// Per-peer rate-limit gate so a dead-or-never-connected peer cannot flood the log with the
    /// "no peer state — dropping" WARN: at most one WARN per peer per [#DROP_WARN_INTERVAL_NANOS].
    private final Map<NodeId, Long> lastDropWarnNanos = new ConcurrentHashMap<>();

    private static final long DROP_WARN_INTERVAL_NANOS = 30_000_000_000L;
    /// #2583 P0: window of the per-(peer, lane) rate limit on the refusal WARN and on the retry give-up WARN. Every
    /// refusal and every give-up is counted; only the log line is limited, so a flood is visible as a number.
    private static final long LOSS_WARN_INTERVAL_NANOS = 30_000_000_000L;

    private final Map<BackpressureLane, Long> lastRefusalWarnNanos = new ConcurrentHashMap<>();
    private final Map<BackpressureLane, Long> lastGiveUpWarnNanos = new ConcurrentHashMap<>();
    /// #2583 P0: held frames whose OWN lane is CONSENSUS (not DHT: a [LaneBacklog] holds both, and a DHT frame can share
    /// the CONSENSUS stream). Incremented under the backlog lock when a frame is held, decremented once per frame when the
    /// drain writes it or gives it up ([#writeHeld], [#giveUpHeld]).
    /// The pressure signal of the §6.2 gate: above zero, this node has a CONSENSUS write that cannot be written.
    private final AtomicInteger consensusRetriesInFlight = new AtomicInteger();

    /// #3168: the frames backpressure holds back, per lane stream, in send order. An entry is created only when a frame
    /// must be held ([#writeOrHold]); a stream written without backpressure never gets one. It is removed by the drain
    /// pass that writes or discards the last held frame, or that finds the stream closed or the peer REMOVED
    /// ([#drainTick]); a write that meets a retired entry first removes it. Keyed by stream identity.
    private final ConcurrentHashMap<QuicStreamChannel, LaneBacklog<HeldFrame>> laneBacklogs = new ConcurrentHashMap<>();

    /// #2580: one open backpressure episode per (peer, lane). The first write that finds the lane unwritable opens
    /// it with one WARN; later ones only count. Logging every backpressured write was measured at 785,923 WARN lines in
    /// 4.5 minutes, the log volume landing exactly when the cluster is overloaded (CI run 41243342645).
    ///
    /// #3313 invariant: the episode of (peer, lane) is open exactly while (a) a frame of that (peer, lane) is held in ANY
    /// backlog of that peer, or (b) the lane's latest counted write found a stream unwritable that is still active and
    /// still unwritable; or until the peer departed (REMOVED, or its channel closed). (a) is not stored here: it is read
    /// from the backlogs' own per-lane slots ([#holdsFrameOf], [LaneBacklog#heldOf]), which change with the queue
    /// before any callback sees the frame (a DHT frame can be held on the CONSENSUS stream, and a reconnect leaves
    /// frames held on the old stream's backlog). Only [#settleUnderMonitor] ends an episode, with one INFO summary, once
    /// (a) and (b) are false. The episode has no stream identity: it remembers only the stream of its latest counted
    /// write, to evaluate (b). A departed peer's episodes end too: worker NodeIds are new per incarnation, so an entry
    /// kept for a gone peer would grow the map without bound over a long uptime.
    ///
    /// Read and written with plain `get`/`put`/`remove`, never `compute`, and only under the peer's episode monitor
    /// ([#episodeMonitor]): its lines are logged under that monitor, never under a map bin lock.
    private final Map<BackpressureLane, BackpressureEpisode> backpressureEpisodes = new ConcurrentHashMap<>();

    /// #3313: the per-peer exclusion every episode change and every evaluation runs under, a fixed set of monitors
    /// striped by peer (a lock per peer would need its own lifecycle, and peer NodeIds are new per incarnation). Lock
    /// order: a backlog's lock ([LaneBacklog], held by [#countHeld], [#writeHeld] and [#giveUpHeld], which run as its
    /// callbacks), then the monitor. Nothing under a monitor takes a backlog lock ([LaneBacklog#heldOf] is lock-free) or
    /// another monitor, so the order has no reverse.
    private static final int EPISODE_MONITOR_STRIPES = 64;

    private final Object[] episodeMonitors = Stream.generate(Object::new).limit(EPISODE_MONITOR_STRIPES).toArray();

    private record BackpressureLane(NodeId peerId, StreamType streamType) {}

    /// `latestUnwritable`: the stream the episode's latest counted write found unwritable (a refused write, or a frame
    /// held because its stream was unwritable), kept only to evaluate condition (b).
    private record BackpressureEpisode(long startedNanos, AtomicLong writes, QuicStreamChannel latestUnwritable) {
        static BackpressureEpisode backpressureEpisode(long startedNanos,
                                                       AtomicLong writes,
                                                       QuicStreamChannel latestUnwritable) {
            return new BackpressureEpisode(startedNanos, writes, latestUnwritable);
        }

        BackpressureEpisode countedOn(QuicStreamChannel latest) {
            writes.incrementAndGet();

            return backpressureEpisode(startedNanos, writes, latest);
        }
    }

    /// #3168: a frame a [LaneBacklog] holds, with what its eventual write needs: its OWN lane (a DHT frame can share the
    /// CONSENSUS stream, and the pressure count and loss accounting are per lane), the #1578 resend target of the write
    /// it replaces, and when it was held, for the head-age bound of [#drainTick].
    private record HeldFrame(byte[] bytes,
                             NodeId peerId,
                             StreamType lane,
                             Option<QuicPeerConnection> resendVia,
                             long heldAtNanos) {
        static HeldFrame heldFrame(byte[] bytes, NodeId peerId, StreamType lane, Option<QuicPeerConnection> resendVia) {
            return new HeldFrame(bytes, peerId, lane, resendVia, System.nanoTime());
        }
    }

    private final AtomicBoolean isRunning = new AtomicBoolean(false);
    /// Orders this transport's view-carrying observations (#2971). Each `processViewChange` takes the next value
    /// BEFORE it reads `currentView()`, so the observation holding the highest sequence carries a view taken after
    /// every lower-sequence observation's peer transition: a consumer that drops an observation older than the last
    /// one it applied never loses a change, and a delayed older view cannot overwrite a newer one.
    private final AtomicLong observationSequence = new AtomicLong(TransportObservation.NO_SEQUENCE);
    /// #1461: set by the first `stop()`, whether or not the network had started, and never cleared. A stop that
    /// arrived before `startOnPort` used to be a silent no-op (its CAS on `isRunning` failed), and the later start
    /// then armed a server, reconciler and keepalive nothing could stop. `isRunning` still says whether the
    /// transport is up; `closed` says the network must never come up again. Cert rotation is not a stop and does
    /// not touch it.
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final QuicTransportMetrics quicMetrics = QuicTransportMetrics.quicTransportMetrics();
    /// Transport-ready callbacks (registered via [#whenReady(Runnable)]) and the latch that
    /// gates them. `transportReady` is distinct from `isRunning`: `isRunning` flips true at the
    /// TOP of `startOnPort` before the server binds, whereas `transportReady` flips true only
    /// after `server.start(port)` resolves — i.e. the node can actually dial and accept.
    private final List<Runnable> readyHooks = new CopyOnWriteArrayList<>();
    private final AtomicBoolean transportReady = new AtomicBoolean(false);
    /// Test-only fault injection: when set, this node silently drops ALL application traffic
    /// (outbound send/broadcast become no-ops; inbound frames are dropped before routing) while
    /// keeping every QUIC channel open and `connectedPeers()` unchanged. This reproduces a hard
    /// `docker kill` with QUIC MAX_IDLE_TIMEOUT disabled: peers still believe the link is
    /// CONNECTED yet the node never acks SWIM probes, ClusterSync pongs, or consensus. Distinct
    /// from `stop()`, which closes channels and triggers an immediate transport-disconnect on
    /// peers. Used by the in-process Ember chaos substrate to reproduce — on the fast loop — the
    /// silent-death failure-detection bug otherwise only observable on Docker.
    private volatile boolean blackholed = false;

    /// Per-peer eviction-driven reconnect backoff. Without this, an eviction storm at the
    /// 1Hz consensus heartbeat tempo (writeToStream → evictStaleConnection → connectPeer →
    /// next heartbeat sees same dead channel) reproducibly leaks one ephemeral UDP socket
    /// per cycle. Initial 100ms, capped at 5s, jittered by 0.5..1.5 to prevent thundering
    /// herd when N peers all evict in lock-step.
    private static final long BACKOFF_INITIAL_MS = 100L;
    private static final long BACKOFF_CAP_MS = 5_000L;
    private static final double BACKOFF_JITTER_MIN = 0.5;
    private static final double BACKOFF_JITTER_MAX = 1.5;

    private final Map<NodeId, ReconnectBackoff> reconnectBackoff = new ConcurrentHashMap<>();
    /// Tracks the wall-clock millis at which each peer was first observed missing from
    /// `connectedPeers()` despite being in topology. Cleared when the peer reconnects or
    /// is authoritatively removed. Used to gate the higher-id side's reconciler attempts:
    /// `ConnectionDirection.shouldInitiate` normally restricts dialing to the lower-id
    /// side (preventing dual-Hello collapse at cold start). If the peer has been observed
    /// unreachable for longer than `RECONCILE_BACKOFF_CAP_MS`, the lower-id side has
    /// already saturated its backoff curve without success — the higher-id side may then
    /// also attempt, since one side is provably stuck and the cold-boot dual-Hello race
    /// window has long since passed.
    private final Map<NodeId, Long> firstObservedMissingMs = new ConcurrentHashMap<>();
    /// Refuted identities already reported at WARN: the addresses where a dial for the id was answered by another node
    /// (#1749). An entry ends when its id answers as itself (a successful attach), leaves the desired set or is removed.
    private final Map<NodeId, Set<String>> refutedDials = new ConcurrentHashMap<>();
    private volatile LongSupplier wallClockMs = System::currentTimeMillis;
    private volatile LongSupplier reconcileTickOffsetMs = QuicClusterNetwork::drawReconcileTickOffsetMs;

    /// Periodic missing-peer reconciler tunables. The reconciler runs every
    /// `RECONCILE_TICK` and, for any configured peer whose `PeerState.phase()` is
    /// not CONNECTED, dispatches a `connectPeer(...)` call gated by a per-peer
    /// jittered exponential backoff (initial 5s, cap 60s — matches Theme I patterns); while the
    /// raw-SWIM liveness gate reports the peer alive the cap is the initial 5s (one dial per tick).
    /// Closes the asymmetric-recreation gap: when a node container is recreated
    /// mid-cluster it may handshake with most peers but permanently miss one, leaving
    /// no traffic to clear the sticky SUSPECTED snapshot state.
    private static final TimeSpan RECONCILE_TICK = TimeSpan.timeSpan(5L).seconds();
    private static final long RECONCILE_BACKOFF_INITIAL_MS = 5_000L;
    private static final long RECONCILE_BACKOFF_CAP_MS = 60_000L;

    /// Minimum spacing between reconciler dials to a peer SWIM reports alive: the lower jitter bound of the
    /// initial delay (4 s). With SWIM alive the backoff cap equals its initial value; a peer SWIM does not see
    /// alive keeps the 60 s cap. The spacing sits below the smallest gap between two jittered ticks
    /// (`RECONCILE_TICK` - `RECONCILE_TICK_JITTER_MS` = 4.2 s), so every tick may dial.
    private static final long RECONCILE_ALIVE_SPACING_MS = Math.round(RECONCILE_BACKOFF_INITIAL_MS * JitterUtil.LIGHT_MIN_FACTOR);

    /// Each fixed-rate tick runs a random `[0, RECONCILE_TICK_JITTER_MS)` after its slot, drawn per node and per
    /// tick, so nodes that all see a healed peer (same start time, same tick phase) do not dial it in lockstep.
    /// The jitter acts on the dial instant itself; a jitter on the spacing gate alone cannot, because the dial
    /// only ever happens on a tick.
    private static final long RECONCILE_TICK_JITTER_MS = 800L;
    /// Multiple of the QUIC hello/handshake timeout after which a peer pinned in CONNECTING is
    /// treated as a hung dial and force-evicted by the reconciler so a fresh re-dial can proceed.
    /// A dial that neither completes (`onPeerConnected`) nor fails (`onConnectFailed`) — e.g. a
    /// `client.connect(...)` that hangs with no resolution — otherwise wedges the peer in
    /// CONNECTING forever, and the in-flight dedup guard in `considerPeerForReconcile` /
    /// `considerDesiredPeerForReconcile` silently skips it on every tick. The `* 3` factor matches
    /// the protection-window precedent in `disconnect` (`helloTimeout().nanos() * 3`): wide enough
    /// that a legitimately-slow handshake under load is NOT aborted, tight enough that a hung dial
    /// clears within a few reconciler ticks.
    private static final long CONNECTING_STALENESS_HELLO_TIMEOUT_FACTOR = 3L;
    /// Multiple of the transport keepalive interval (= ClusterSync `pingInterval`) after which a
    /// CONNECTED peer that has received NO inbound frame on ANY lane is treated as a silent zombie
    /// and evicted for re-dial. Sized generously (`pingInterval * 8`): the transport sends a
    /// CONTROL-lane [NetworkMessage.KeepAlive] to every CONNECTED peer each `pingInterval`
    /// (see [#sendKeepalivesUnsafe]), so a healthy-but-quiet link always refreshes the receipt
    /// clock well within the window and is never falsely evicted; a genuine silent-death zombie
    /// (the `isActive()`-lies-true / blackholed substrate) clears within a couple of sweep ticks.
    /// NOTE (Wave 5 pre-check finding): SWIM probes ride their OWN UDP socket
    /// (`port + swimPortOffset`), NOT the QUIC lanes, and ClusterSync ping/pong covers only
    /// leader<->follower links — the transport-owned keepalive is the ONLY guaranteed periodic
    /// inbound on an idle follower<->follower link, so this sweep's correctness depends on it.
    private static final long LIVENESS_TTL_PING_INTERVAL_FACTOR = 8L;
    private static final long RECEIPT_FLOOR_PING_INTERVAL_FACTOR = 3L;

    private final CancellableTask reconcilerTask = CancellableTask.cancellableTask();
    /// Periodic CONTROL-lane keepalive sender (Wave 5 receipt-evidence TTL). Scheduled at
    /// `pingInterval` alongside the reconciler; cancelled on [#stop].
    private final CancellableTask keepaliveTask = CancellableTask.cancellableTask();
    /// QUIC consensus-stream resilience tunables (retry attempts/backoff + CONSENSUS stream
    /// write-buffer watermarks). Defaults cover the observed deploy-burst backpressure window
    /// while staying well under the 30s `cluster.apply` deadline. See [QuicTransportTuning].
    /// The retry interval paces the drain of held frames and attempts x interval bounds how long
    /// one is held ([#drainTick]); drain passes are scheduled via `SharedScheduler`, never
    /// blocking the Netty event loop or the submit thread.
    private final QuicTransportTuning tuning;
    /// Late-bound listener for QUIC peer-state changes (join / reconnect / leave).
    /// Higher layers (e.g. `ClusterTopologyManager`) consume these to keep stability
    /// bookkeeping aligned with the transport's view. Defaults to no-op so consensus-
    /// only fixtures and unit tests do not need to wire this.
    private volatile QuicPeerStateListener peerStateListener = QuicPeerStateListener.noop();

    /// Wave-1 transition journal feed (Enrichment A). Forwarded into every [PeerState] this
    /// network creates (via a volatile-reading indirection, so late wiring reaches peers created
    /// earlier) and fed directly with the dialer expected-vs-actual Hello diagnostic
    /// ([#journalDialerHello]). Diagnostic-only; defaults to a no-op.
    private volatile Consumer<PeerTransitionRecord> peerTransitionListener = ignored -> {};

    /// Test hook (transport overhaul N33): told of every attach decision, DUPLICATE and REJECTED included, which
    /// no [PeerTransitionRecord] reports. Defaults to a no-op; set only through [#attachObserverForTests].
    private volatile Consumer<AttachObservation> attachObserver = ignored -> {};

    /// Test hook (#2971): told of every view `currentView()` reads, on the reading thread, before the read returns to
    /// the observation it builds. Lets a test hold an observation between its view read and anything after it, the
    /// window the observation sequence must not depend on. Defaults to a no-op; set only through
    /// [#viewReadObserverForTests].
    private volatile Consumer<List<NodeId>> viewReadObserver = ignored -> {};

    /// Test hook (#3313): told of every lane stream's writability or inactive event after the closer ran for it
    /// ([#onLaneStreamEvent]). Lets a test tell the event itself, not a write, reached the closer. Defaults to a no-op;
    /// set only through [#writabilityEventObserverForTests].
    private volatile Consumer<QuicStreamChannel> writabilityEventObserver = ignored -> {};

    /// Test hook (#3313): told of every held frame that found its stream unwritable, on the holding thread, just before
    /// its backpressure episode is counted ([#countHeld], under the backlog lock). Lets a test run a drain against the
    /// window between a frame's hold and its episode's opening. Defaults to a no-op; set only through
    /// [#beforeHeldEpisodeCountForTests].
    private volatile Consumer<StreamType> beforeHeldEpisodeCount = ignored -> {};

    /// REMOVE view-changes report a connectivity observation upstream via
    /// `PeerConnectivityReporter` on leader and follower alike (#691 removed the leader-only
    /// `QuicDisconnectListener`, a v1 surface whose only consumer was deleted with the
    /// HealthSignal bus). See `aether/docs/specs/clustersync-refactor-spec.md` commit 2.
    private volatile PeerConnectivityReporter connectivityReporter;
    private volatile ObservedEpochSupplier observedEpochSupplier;

    /// SWIM health gate for the missing-peer reconciler. When present, the reconciler
    /// calls this predicate before dialling an EVICTED peer: `true` means SWIM considers
    /// the peer healthy enough to attempt reconnection (HEALTHY or SUSPECTED); `false`
    /// means FAULTY or UNKNOWN — skip until SWIM signals recovery.
    ///
    /// Defaults to empty (absent) → reconciler allows all reconnects, preserving existing
    /// behaviour until AetherNode wires the gate post-construction.
    @Override
    public Result<Unit> validateOutboundMessage(ProtocolMessage message) {
        return org.pragmatica.consensus.net.OutboundMessageLimit.validate(serializer, message);
    }

    private volatile java.util.function.BiPredicate<NodeId, NodeId> connectionInitiator = ConnectionDirection::shouldInitiate;

    @Override
    public Unit setConnectionInitiator(java.util.function.BiPredicate<NodeId, NodeId> policy) {
        connectionInitiator = policy;

        return Unit.unit();
    }

    private volatile java.util.function.Predicate<NodeId> proposalRelayMembership = _ -> false;

    private volatile java.util.function.BiPredicate<NodeId, Message.Wired> inboundFaultFilter = (_, _) -> true;

    @Override
    public Unit setInboundFaultFilter(java.util.function.BiPredicate<NodeId, Message.Wired> filter) {
        inboundFaultFilter = filter;

        return Unit.unit();
    }

    private volatile java.util.function.BiPredicate<NodeId, ProtocolMessage> outboundRefusalFilter = (_, _) -> false;

    private volatile OutboundFaultMode outboundFaultMode = OutboundFaultMode.REFUSE;

    /// What the test-only outbound filter does to a send it matches (#2583 P0).
    public enum OutboundFaultMode {
        /// The frame is dropped and the caller is told [WriteOutcome.BackpressureRefused]: a loss the sender sees.
        REFUSE,
        /// The frame is dropped and the caller is told [WriteOutcome.Sent]: the post-`Sent` loss (D1-D9) the sender cannot
        /// see. No transport counter moves: this stands in for a loss the transport cannot count, not for one it does.
        DROP_AFTER_SENT
    }

    /// Test-only fault injection (#2574), on the QUIC transport alone (no [ClusterNetwork] method): a unicast send whose
    /// peer and message the filter matches is refused before it is written, as a backpressured fast-fail lane refuses it --
    /// the frame is dropped, and a caller that asks for the outcome gets [WriteOutcome.BackpressureRefused]. It stands in for
    /// the FORWARD-lane refusal a loopback cluster cannot produce on demand. Broadcasts are not filtered.
    public Unit setOutboundRefusalFilter(java.util.function.BiPredicate<NodeId, ProtocolMessage> filter) {
        return setOutboundRefusalFilter(filter, OutboundFaultMode.REFUSE);
    }

    /// As [#setOutboundRefusalFilter(java.util.function.BiPredicate)], with the verdict a matched send gets: refused, or
    /// dropped after being reported `Sent` ([OutboundFaultMode#DROP_AFTER_SENT]).
    public Unit setOutboundRefusalFilter(java.util.function.BiPredicate<NodeId, ProtocolMessage> filter,
                                         OutboundFaultMode mode) {
        outboundFaultMode = mode;
        outboundRefusalFilter = filter;

        return Unit.unit();
    }

    /// The outcome the test-only outbound filter dictates for this send, or empty when it does not match; the drop is
    /// logged (no transport counter moves: it is not a real backpressure drop).
    private Option<WriteOutcome> faultedOutcome(NodeId peerId, ProtocolMessage message) {
        if (!outboundRefusalFilter.test(peerId, message)) {
            return Option.empty();
        }

        log.warn("Outbound fault filter dropped {} to peer {} (simulated {})",
                 message.getClass().getSimpleName(),
                 peerId,
                 outboundFaultMode);

        return Option.some(faultVerdict(peerId));
    }

    private WriteOutcome faultVerdict(NodeId peerId) {
        return switch (outboundFaultMode) {
            case REFUSE -> new WriteOutcome.BackpressureRefused(peerId);
            case DROP_AFTER_SENT -> new WriteOutcome.Sent(peerId);
        };
    }

    private volatile java.util.function.BiPredicate<NodeId, Message.Wired> inboundMessagePolicy = (_, _) -> true;

    @Override
    public Unit setInboundMessagePolicy(java.util.function.BiPredicate<NodeId, Message.Wired> policy) {
        inboundMessagePolicy = policy;

        return Unit.unit();
    }

    @Override
    public Unit setProposalRelayMembership(java.util.function.Predicate<NodeId> membership) {
        proposalRelayMembership = membership;

        return Unit.unit();
    }

    private volatile Option<Function<NodeId, Boolean>> swimHealthGate = Option.empty();
    /// Per-process boot-token registry shared with SWIM (terminal removal, owner ruling session 28).
    /// The Hello handshake admits every peer through it; a retired NodeId is refused at attach,
    /// never dialed by the reconciler, and its inbound traffic is dropped before routing.
    private volatile BootTokens bootTokens = BootTokens.bootTokens(0L);
    /// RAW-SWIM proof-of-life predicate for the INBOUND tombstone-readmit path (Fix A,
    /// safety-critical split-brain root). Returns `true` when the SWIM protocol layer — NOT the
    /// FSM, whose terminal-DEAD verdict poisons `swimMembershipAllows`/`coreNodes()` — currently
    /// observes the peer as recently ALIVE (HEALTHY or SUSPECTED). The inbound readmit lives ONLY
    /// on the dial path today (`swimMembershipAllows`, FSM-snapshot-backed), so the LOWEST-id node
    /// — which nobody ever dials by the single-dialer rule — has no readmit path: a false-FAULTY
    /// storm tombstones it and it re-dials forever while the peer kills each fresh link in ~6ms
    /// (the #185-class livelock). A completed authenticated Hello is itself strong proof of life
    /// (a genuinely partitioned / deliberately-halted node cannot complete one), but a
    /// drained-but-not-yet-halted node CAN still handshake — so the readmit additionally requires
    /// raw-SWIM recent-aliveness, which a deliberate departure (DepartedObserved / decommission)
    /// clears. The two together discriminate a false-DEAD survivor (handshakes AND SWIM-alive →
    /// readmit) from a deliberately-removed node (SWIM not alive → stays tombstoned). Default
    /// `Option.empty()` = unwired: the inbound readmit falls back to the FSM-membership gate alone
    /// (legacy behaviour) until `AetherNode` wires the raw-SWIM predicate post-construction.
    private volatile Option<Function<NodeId, Boolean>> swimLivenessGate = Option.empty();
    /// Per-peer count of inbound connection rejections since the most recent tombstone
    /// (`authoritativeRemove`), for the Fix D observability WARN. A peer livelocking against a
    /// tombstone re-dials every `RECONCILE_BACKOFF_INITIAL_MS` and is rejected each time; the
    /// counter makes the ~240-rejection storm one-grep diagnosable instead of DEBUG-silent. Reset
    /// to zero when the peer is readmitted (a fresh tombstone starts a fresh count).
    private final Map<NodeId, AtomicLong> tombstoneRejectionCount = new ConcurrentHashMap<>();
    /// #1578 dial-attempt journal: a process-wide attempt number, so every outbound attach can be
    /// traced to the one dial that produced it and a re-dial of an already-connected peer shows the
    /// route it took.
    private final AtomicLong dialAttempts = new AtomicLong();
    /// Membership-view supplier gating consensus broadcast targets — MANDATORY (Wave 5,
    /// #68-class retry-storm prevention). The transport `peers` table is a connection CACHE,
    /// not the membership AUTHORITY: a peer absent from the membership view (evicted / dead per
    /// the FSM) must never be a broadcast target, even if a stale CONNECTED QUIC link to it
    /// lingers. There is NO unfiltered default path: from construction the view is
    /// `topologyManager.coreNodes()` (the SWIM-fed authoritative membership, which falls back
    /// to the configured seed set at cold start — the same gate the reconciler's
    /// `swimMembershipAllows` uses, so formation broadcasts are unaffected). `AetherNode`
    /// upgrades the view post-construction to `MembershipFsm.broadcastEligibleMembers()` via
    /// [#setBroadcastMembership]. A DEAD-but-cached zombie is therefore never a broadcast
    /// target in ANY wiring state — the dead-ULID CONSENSUS retry-storm (#68) cannot start.
    private volatile Supplier<Set<NodeId>> broadcastMembership;
    /// FSM-published desired-connection set for the missing-peer reconciler. When present, the
    /// reconciler reconciles ACTUAL connections against THIS FSM core-member set instead of the
    /// static `topologyManager.topology()`, and SKIPS the legacy SWIM membership/health gates
    /// (`swimMembershipAllows` / `swimHealthAllows`): the FSM projection already encodes
    /// membership AND health — it contains MEMBER+SUSPECT core members and excludes DEAD/worker
    /// peers, so a peer present in this set is by definition both a member and reconnect-eligible.
    ///
    /// `NodeInfo` is the carried type (a consensus type) so the adapter in `AetherNode` maps the
    /// FSM `desiredConnections` + per-member descriptors → `NodeInfo`. Single-dialer ordering,
    /// the higher-id grace window, and per-peer reconcile backoff stay MECHANICAL and are applied
    /// to this path unchanged.
    ///
    /// Back-compat default: the default supplier yields `Option.none()`, i.e. UNWIRED — the
    /// reconciler runs the legacy topology-driven path with both SWIM gates exactly as before,
    /// until `AetherNode` wires the FSM-backed supplier post-construction.
    private volatile Supplier<Option<Collection<NodeInfo>>> desiredConnections = Option::none;

    /// Minimal cross-module shape for the follower's observed epoch — keeps the
    /// consensus module free of `aether/slice` types. Upper layers translate.
    public interface ObservedEpochSupplier {
        /// Rabia term currently observed by this node.
        long term();
        /// Local epoch counter currently observed by this node.
        long counter();

        static ObservedEpochSupplier zero() {
            return new ObservedEpochSupplier() {
                @Override
                public long term() {
                    return 0L;
                }

                @Override
                public long counter() {
                    return 0L;
                }
            };
        }
    }

    private volatile QuicClusterServer server;
    private volatile QuicClusterClient client;

    /// #3635 test seam — see [#builtObserverForTests]. No-op unless a test installs one.
    private volatile BiConsumer<QuicClusterServer, QuicClusterClient> builtObserver = (_, _) -> {};

    /// #3635 test seam — see [#beforeRebuildForTests]. No-op unless a test installs one.
    private volatile Runnable beforeRebuild = () -> {};

    /// #3635 test seam — see [#releaseTapForTests]. Identity unless a test installs one.
    private volatile UnaryOperator<Promise<Unit>> releaseTap = release -> release;

    enum ViewChangeOperation {
        ADD,
        REMOVE,
        /// Reconnect after a transient eviction. The peer is already known to upstream
        /// consumers (TopologyObserver, CTM, Rabia) via a prior `ADD`, so we MUST NOT emit
        /// a duplicate `nodeAdded` notification. Used to refresh QUIC peer-state without
        /// re-triggering downstream membership recomputation.
        RECONNECT
    }

    public QuicClusterNetwork(TopologyObserver topologyManager,
                              Serializer serializer,
                              Deserializer deserializer,
                              MessageRouter router,
                              QuicSslContext serverSslContext,
                              QuicSslContext clientSslContext) {
        this(topologyManager,
             serializer,
             deserializer,
             router,
             serverSslContext,
             clientSslContext,
             PeerConnectivityReporter.noop(),
             ObservedEpochSupplier.zero());
    }

    public QuicClusterNetwork(TopologyObserver topologyManager,
                              Serializer serializer,
                              Deserializer deserializer,
                              MessageRouter router,
                              QuicSslContext serverSslContext,
                              QuicSslContext clientSslContext,
                              PeerConnectivityReporter connectivityReporter,
                              ObservedEpochSupplier observedEpochSupplier) {
        this(topologyManager,
             serializer,
             deserializer,
             router,
             serverSslContext,
             clientSslContext,
             connectivityReporter,
             observedEpochSupplier,
             QuicTransportTuning.defaults());
    }

    public QuicClusterNetwork(TopologyObserver topologyManager,
                              Serializer serializer,
                              Deserializer deserializer,
                              MessageRouter router,
                              QuicSslContext serverSslContext,
                              QuicSslContext clientSslContext,
                              PeerConnectivityReporter connectivityReporter,
                              ObservedEpochSupplier observedEpochSupplier,
                              QuicTransportTuning tuning) {
        this.self = topologyManager.self();
        this.topologyManager = topologyManager;
        this.serializer = serializer;
        this.deserializer = deserializer;
        this.router = router;
        this.serverSslContext = serverSslContext;
        this.clientSslContext = clientSslContext;
        this.connectivityReporter = connectivityReporter == null
                                    ? PeerConnectivityReporter.noop()
                                    : connectivityReporter;
        this.observedEpochSupplier = observedEpochSupplier == null
                                     ? ObservedEpochSupplier.zero()
                                     : observedEpochSupplier;
        this.tuning = tuning == null
                      ? QuicTransportTuning.defaults()
                      : tuning;
        // Wave 5: the broadcast membership filter is mandatory from construction — the
        // SWIM-fed authoritative membership (cold-start fallback: configured seeds) until
        // AetherNode upgrades it to the FSM broadcast set. No unfiltered path exists.
        this.broadcastMembership = topologyManager::coreNodes;
        quicMetrics.bindBackpressureQueueDepth(this::offlineBufferedFrames);
    }

    /// Late-bound connectivity reporter. REMOVE view-changes report connectivity observations
    /// via the reporter on every node.
    @Contract
    public void setFollowerObservationWiring(PeerConnectivityReporter connectivityReporter,
                                             ObservedEpochSupplier observedEpochSupplier) {
        this.connectivityReporter = connectivityReporter == null
                                    ? PeerConnectivityReporter.noop()
                                    : connectivityReporter;
        this.observedEpochSupplier = observedEpochSupplier == null
                                     ? ObservedEpochSupplier.zero()
                                     : observedEpochSupplier;
    }

    /// Attach a SWIM health gate for the missing-peer reconciler. The predicate receives
    /// a `NodeId` and returns `true` when SWIM considers the peer healthy enough to
    /// reconnect (HEALTHY or SUSPECTED); `false` when FAULTY or UNKNOWN.
    /// A `null` argument removes the gate (all reconnects allowed — default behaviour).
    /// Install the node's boot-token registry — the SAME instance SWIM consults — before [#start].
    /// Read when the QUIC server and client are built, so it must be set before the transport starts.
    @Override
    public Unit setBootTokens(BootTokens registry) {
        this.bootTokens = registry;
        registry.onRetired(this::onIdentityRetired);

        return Unit.unit();
    }

    /// A NodeId just retired by a boot-token conflict (#1558): its known process is treated as dead, so the
    /// peer is permanently departed now — dropped from `connectedPeers()` and never re-dialed — instead of
    /// lingering until the liveness TTL evicts the dead link.
    private void onIdentityRetired(NodeId peer) {
        log.warn("QUIC evicting retired identity {} (boot-token conflict) — permanent departure", peer);
        departurePermanent(peer);
    }

    /// The boot-token registry this transport admits peers through.
    public BootTokens bootTokens() {
        return bootTokens;
    }

    @Contract
    public void setSwimHealthGate(Function<NodeId, Boolean> gate) {
        this.swimHealthGate = Option.option(gate);
    }

    /// Attach the RAW-SWIM proof-of-life predicate for the inbound tombstone-readmit path (Fix A).
    /// The predicate receives a `NodeId` and returns `true` when the SWIM protocol layer currently
    /// observes the peer as recently ALIVE (HEALTHY or SUSPECTED) — independent of the FSM's
    /// terminal-DEAD verdict. A `null` argument removes the gate (inbound readmit falls back to the
    /// FSM-membership gate alone — legacy behaviour). See [#swimLivenessGate].
    @Contract
    public void setSwimLivenessGate(Function<NodeId, Boolean> gate) {
        this.swimLivenessGate = Option.option(gate);
    }

    /// Attach the FSM-backed membership-view supplier that gates consensus broadcast targets.
    /// The supplier returns the set of NodeIds the membership authority still considers members
    /// (FSM core members: MEMBER + SUSPECT, worker-excluded). `broadcastPayload` skips any
    /// connected peer absent from this set — a stale CONNECTED link to an evicted node is never
    /// a broadcast target, dissolving the #68 CONSENSUS retry-storm at the source.
    /// The filter is MANDATORY (Wave 5): a `null` argument — or a wired supplier momentarily
    /// returning `null` — falls back to the construction-time default
    /// (`topologyManager.coreNodes()`, the SWIM-fed authoritative membership), NEVER to
    /// "no filter / all peers".
    @Contract
    public void setBroadcastMembership(Supplier<Set<NodeId>> membershipView) {
        this.broadcastMembership = membershipView == null
                                   ? topologyManager::coreNodes
                                   : () -> membershipViewOrFallback(membershipView);
    }

    /// Resolve the wired membership view, falling back to the SWIM-fed authoritative membership
    /// when the wired supplier yields `null` (defensive — the FSM adapter should never).
    private Set<NodeId> membershipViewOrFallback(Supplier<Set<NodeId>> wired) {
        var view = wired.get();

        return view == null
               ? topologyManager.coreNodes()
               : view;
    }

    /// Attach the FSM-published desired-connection supplier. When present, the missing-peer
    /// reconciler reconciles actual connections against THIS FSM core-member set instead of the
    /// static topology, and skips the legacy SWIM membership/health gates (the set already
    /// encodes them). When absent (default), the legacy topology-driven path runs unchanged.
    /// A `null` argument (or a supplier returning `null`) restores the default unwired behaviour.
    @Contract
    public void setDesiredConnections(Supplier<Collection<NodeInfo>> supplier) {
        this.desiredConnections = supplier == null
                                  ? Option::none
                                  : () -> Option.option(supplier.get());
    }

    /// Attach a QUIC peer-state listener post-construction. Fires on join/reconnect/leave
    /// so higher layers (e.g. CTM) can track peer-state churn even when the upstream
    /// `TransportObservation.PeerJoined` is suppressed for transient reconnects.
    /// A `null` argument resets the listener to the no-op implementation.
    @Contract
    public void setPeerStateListener(QuicPeerStateListener listener) {
        this.peerStateListener = listener == null
                                 ? QuicPeerStateListener.noop()
                                 : listener;
    }

    /// Wave-1 transition journal feed (Enrichment A): attach the per-peer transition listener
    /// post-construction (same late-wiring shape as [#setPeerStateListener]). Receives one
    /// [PeerTransitionRecord] per [PeerState] phase mutation and per dialer expected-vs-actual
    /// Hello completion. Diagnostic-only — installing or invoking it changes no control flow.
    /// A `null` argument resets the listener to the no-op.
    @Override
    @Contract
    public void setPeerTransitionListener(Consumer<PeerTransitionRecord> listener) {
        this.peerTransitionListener = listener == null
                                      ? ignored -> {}
                                      : listener;
    }

    @Override
    @Contract
    public void listNodes(ListConnectedNodes listConnectedNodes) {
        router.route(new NetworkServiceMessage.ConnectedNodesList(connectedPeers().stream().toList()));
    }

    @Override
    @Contract
    public void handleSend(NetworkServiceMessage.Send send) {
        var _ = dispatchPayloadWithOutcome(send.target(), send.payload());
    }

    @Override
    @Contract
    public void handleBroadcast(NetworkServiceMessage.Broadcast broadcast) {
        broadcastPayload(broadcast.payload());
    }

    @Override
    public Promise<Unit> start() {
        return startOnPort(self.address().port());
    }

    /// Start the network on a specific UDP port.
    /// Package-private to allow tests to bind to port 0 (OS-assigned).
    @SuppressWarnings("JBCT-PAT-01")  // Lifecycle: server start then client creation
    Promise<Unit> startOnPort(int port) {
        if (closed.get()) {
            return NETWORK_STOPPED.promise();
        }

        if (!isRunning.compareAndSet(false, true)) {
            return Promise.unitPromise();
        }

        server = QuicClusterServer.quicClusterServer(self.id(),
                                                     self.address(),
                                                     self.labels(),
                                                     serializer,
                                                     deserializer,
                                                     quicMetrics,
                                                     serverSslContext,
                                                     Option.empty(),
                                                     acceptorHandler(),
                                                     this::onMessageReceived,
                                                     bootTokens,
                                                     this::onLaneStreamEvent);
        client = QuicClusterClient.quicClusterClient(self.id(),
                                                     self.address(),
                                                     self.labels(),
                                                     serializer,
                                                     deserializer,
                                                     quicMetrics,
                                                     clientSslContext,
                                                     Option.empty(),
                                                     this::onMessageReceived,
                                                     bootTokens,
                                                     this::onLaneStreamEvent);
        builtObserver.accept(server, client);
        // #1461: a stop() that overtook this start (after the check above) may have read `server`/`client`
        // before they were assigned and released nothing. Re-checked after the assignment, this start then
        // releases what it just created itself.
        if (closed.get()) {
            return releaseAndReportStopped();
        }

        var serverRef = server;
        // #1461: arming is a DEPENDENT step (`withSuccess`), not an `onSuccess` handler, which runs asynchronously and
        // may land after the returned promise resolves: a completed start then implies the periodic tasks are armed.
        // The same holds for the ready hooks (a caller that awaited the start has them fired) and for the failed-start
        // reset of `isRunning` (a retry after the failure is not turned away by a CAS the late handler had not cleared).
        // The start promise resolves on a Netty I/O thread and a dependent step runs on the resolving thread, so the hooks
        // run after a `continueOn()` hop (`fireReadyHooks`): the start still waits for them, but they never run on the
        // I/O thread (the only production hook binds SWIM's UDP port and awaits it).
        return serverRef.start(port)
                        .map(unit -> captureLoopbackLoop(serverRef, unit))
                        .withSuccess(_ -> armPeriodicTasks())
                        .withSuccess(_ -> transportReady.set(true))
                        .continueOn()
                        .withSuccess(_ -> fireReadyHooks())
                        .fold(outcome -> outcome.fold(this::onStartFailed,
                                                      _ -> Promise.<Unit> unitPromise()));
    }

    /// #1461: the reconciler and keepalive are armed only while the network is not closed, and cancelled again
    /// if a stop landed while they were being armed; `stop()` sets `closed` before it cancels them, so one of
    /// the two sides always sees the other.
    private void armPeriodicTasks() {
        if (closed.get()) {
            return;
        }

        startMissingPeerReconciler();
        startKeepalive();
        if (closed.get()) {
            reconcilerTask.cancel();
            keepaliveTask.cancel();
        }
    }

    @Override
    @Contract
    public void whenReady(Runnable hook) {
        if (transportReady.get()) {
            hook.run();
        } else {
            readyHooks.add(hook);
        }
    }

    /// Runs as a dependent step after `continueOn()` (off the I/O thread, before the start resolves), so a hook that throws must not fail the start it reports on: each hook is
    /// isolated and a throw is logged (the hooks after it still run, as the detached handler never guaranteed).
    ///
    /// FER (degrade forward): the start has already succeeded, so a hook's throw is absorbed with a WARN rather than reported
    /// as a failed start. Guarantee earned: the start's outcome is the transport's, not a hook's. Mechanism: a single run per
    /// hook; the WARN is the only record of a lost hook.
    @Contract
    private void fireReadyHooks() {
        readyHooks.forEach(this::runReadyHook);
        readyHooks.clear();
    }

    @Contract
    private void runReadyHook(Runnable hook) {
        Result.lift(hook::run).onFailure(cause -> log.warn("Transport-ready hook failed: {}", cause.message()));
    }

    /// #487: pin ONE event loop from the (now-started) server's group as the self-loopback lane, so a
    /// send-to-self delivers on the same kind of thread — and in the same FIFO order — as a real inbound
    /// frame. Threaded via `.map` on the start chain (NOT `.onSuccess`): the loop MUST be pinned before
    /// the start promise the caller awaits resolves, otherwise a send-to-self racing start-completion
    /// finds no pinned loop and drops. Re-run after each (re)start: cert rotation ([#rebuildAndStart])
    /// rebuilds the server and its event loop group, invalidating the previously pinned loop.
    /// Reads the server started by the caller, not the field: a stop racing the start nulls `server` (#1366's
    /// shape, one step later).
    private Unit captureLoopbackLoop(QuicClusterServer startedServer, Unit unit) {
        loopbackLoop = startedServer.loopbackEventLoop();

        return unit;
    }

    @Override
    public Promise<Unit> stop() {
        closed.set(true);
        if (!isRunning.compareAndSet(true, false)) {
            return Promise.unitPromise();
        }
        // #487: unpin the loopback loop before the server's event loop group shuts down, so a post-stop
        // self-send takes the drop path rather than executing on a terminating loop.
        loopbackLoop = Option.empty();
        log.debug("Stopping QuicClusterNetwork");
        reconcilerTask.cancel();
        keepaliveTask.cancel();

        return closePeerConnections().flatMap(this::stopServerAndClient);
    }

    /// Schedule the periodic missing-peer reconciler. Idempotent — second invocation
    /// (rare; `startOnPort` is gated by `isRunning.compareAndSet`) replaces the prior
    /// task via `CancellableTask.set` which cancels the old future first.
    @Contract
    private void startMissingPeerReconciler() {
        var future = SharedScheduler.scheduleAtFixedRate(this::scheduleJitteredReconcileTick,
                                                         RECONCILE_TICK,
                                                         RECONCILE_TICK);

        reconcilerTask.set(future);
        log.debug("Missing-peer reconciler scheduled (tick={}ms, backoff initial={}ms, cap={}ms)",
                  RECONCILE_TICK.millis(),
                  RECONCILE_BACKOFF_INITIAL_MS,
                  RECONCILE_BACKOFF_CAP_MS);
    }

    /// Schedule the periodic CONTROL-lane keepalive sender (Wave 5 receipt-evidence TTL).
    /// Cadence = `pingInterval`, the same interval the liveness TTL is derived from
    /// ([#livenessTtlNanos] = ×[LIVENESS_TTL_PING_INTERVAL_FACTOR]), so a healthy idle link
    /// refreshes its receipt clock 8× per TTL window and is never falsely evicted.
    @Contract
    private void startKeepalive() {
        var interval = topologyManager.pingInterval();

        keepaliveTask.set(SharedScheduler.scheduleAtFixedRate(this::keepaliveTick, interval, interval));
        log.debug("Transport keepalive scheduled (interval={}ms, liveness TTL={}ms)",
                  interval.millis(),
                  interval.millis() * LIVENESS_TTL_PING_INTERVAL_FACTOR);
    }

    /// Periodic keepalive tick — exception-contained so a single failed send cannot kill the
    /// fixed-rate schedule (mirrors [#reconcileMissingPeersTick]).
    @Contract
    void keepaliveTick() {
        if (!isRunning.get()) {
            return;
        }

        Result.lift(this::sendKeepalivesUnsafe).onFailure(cause -> log.warn("Transport keepalive tick failed: {}",
                                                                            cause.message()));
    }

    /// Send one [NetworkMessage.KeepAlive] to every CONNECTED peer on the CONTROL lane. The
    /// receiving transport refreshes its inbound receipt clock and swallows the frame (see
    /// [#onMessageReceived]). Suppressed while blackholed: a silently-dead node must not keep
    /// refreshing its peers' receipt clocks, so their TTL sweeps still detect it. Writes go
    /// directly to the live connection (never the offline buffer), and a dead channel
    /// discovered by the write engages the normal write-path eviction.
    @SuppressWarnings("JBCT-PAT-01")  // Iterate connected peers, write beacon
    private Unit sendKeepalivesUnsafe() {
        if (blackholed) {
            return unit();
        }

        var keepalive = new NetworkMessage.KeepAlive(self.id());

        for (var state : peers.values()) {
            // #4801: a dialer that has not taken the link yet would drop it.
            state.activeConnection()
                 .filter(conn -> !conn.awaitsPeerFrame())
                 .onPresent(conn -> keepAliveAndResumeDrain(state.peerId(),
                                                            keepalive,
                                                            conn));
        }

        return unit();
    }

    /// #4801: a drain that stopped because a lane could not be opened has no lane event to wait for, so the tick runs it again. It
    /// opens the lane anew; once the backoff window is over, a failure evicts the link and the frames wait for the next one.
    @Contract
    private void keepAliveAndResumeDrain(NodeId peerId, Message.Wired keepalive, QuicPeerConnection connection) {
        sendKeepaliveTo(peerId, keepalive, connection);
        onEventLoop(connection, connection::laneReady);
    }

    @Contract
    private void sendKeepaliveTo(NodeId peerId, Message.Wired keepalive, QuicPeerConnection connection) {
        var _ = writeToStream(peerId, keepalive, connection);
    }

    @Override
    @Contract
    public void connect(ConnectNode connectNode) {
        if (!isRunning.get()) {
            log.error("Attempt to connect {} while node is not running", connectNode.node());

            return;
        }

        if (connectNode.node().equals(self.id())) {
            return;
        }
        // #491 Q3: never dial a peer whose PeerState is REMOVED — a killed/decommissioned node is a
        // terminal departure, and retrying it forever spammed "NOT dialing <dead peer>" every second (the
        // sof-3 case). A genuine transient-partition survivor is readmitted REMOVED->INIT by the
        // missing-peer reconciler (incarnation-fenced) and never arrives here still REMOVED.
        if (isRemovedPeer(connectNode.node())) {
            log.debug("connect({}) skipped — PeerState is REMOVED (terminal departure); reconciler owns any re-admit",
                      connectNode.node());

            return;
        }

        topologyManager.get(connectNode.node())
                       .onPresent(this::connectPeer)
                       .onEmpty(() -> log.error("Unknown {}",
                                                connectNode.node()));
    }

    private boolean isRemovedPeer(NodeId peerId) {
        return Option.option(peers.get(peerId))
                     .map(state -> state.phase() == PeerState.Phase.REMOVED)
                     .or(false);
    }

    @Override
    @Contract
    public void connect(NodeInfo nodeInfo) {
        if (!isRunning.get() || nodeInfo.id().equals(self.id())) {
            return;
        }

        connectPeer(nodeInfo);
    }

    @Override
    @Contract
    @SuppressWarnings("JBCT-PAT-01")  // Channel protection window check + soft-evict + view change
    public void disconnect(DisconnectNode disconnectNode) {
        var nodeId = disconnectNode.nodeId();
        var peer = peers.get(nodeId);
        // SWIM-driven DisconnectNode is the authoritative "this peer is gone right now"
        // signal. Topology projection is updated regardless of whether the local QUIC
        // link is still up — otherwise a peer pruned by SWIM but with a still-alive
        // (zombie) QUIC connection would stay in coreNodes forever.
        if (peer != null && peer.phase() == PeerState.Phase.CONNECTED) {
            var protectionNanos = topologyManager.helloTimeout().nanos() * CONNECTING_STALENESS_HELLO_TIMEOUT_FACTOR;

            if (peer.phaseAgeNanos(System.nanoTime()) < protectionNanos) {
                log.debug("DisconnectNode for {} ignored: connection is fresh (protection window)", nodeId);

                return;
            }
        }
        // Soft-evict (CONNECTED → EVICTED), NOT authoritativeRemove (any → REMOVED).
        // Reasoning: EVICTED is the transient live-peer flap state. A peer whose QUIC link
        // momentarily drops (heartbeat-loop reconnect, brief partition) re-attaches via
        // `attach`, which returns RECONNECTED (EVICTED → CONNECTED), preserves the offline
        // buffer, and routes ConnectionEstablished upstream — without firing a spurious
        // duplicate ADD. Terminal removal of a *confirmed-dead* peer is a separate concern
        // handled by `departurePermanent` (the leader's co-confirmed-death verdict /
        // DECOMMISSIONED / SWIM DepartedObserved), which drives the peer to REMOVED. Because
        // restart is disabled cluster-wide, a restarted process (new boot token) is refused; only the same process the
        // cluster wrongly declared dead can come back, through `readmit`; the only paths from
        // EVICTED to REMOVED are `departurePermanent` and shutdown — `disconnect` itself never
        // makes the transition terminal.
        //
        // REMOVE-emission idempotency is STRUCTURAL (Wave 5): five independent producers
        // (SWIM departure, health reconciler, topology pruning, etc.) can call `disconnect`
        // for the same peer in a tight window, but the REMOVE emission rides the CONNECTED →
        // EVICTED transition itself (PeerState chokepoint → `emitPeerTransition`), and only
        // the FIRST call transitions — repeats are no-ops with no transition record, so a
        // single departure cannot flood ReachabilityAggregator/SWIM with duplicate
        // PeerDisconnected observations. A null peer is treated as a first-time authoritative
        // departure and emits AT THE SITE (there is no PeerState to transition) — SWIM may
        // confirm a peer gone before we ever held a live QUIC link, and topology projection
        // must still prune it. The at-site emission is pinned by
        // `disconnect_unknownPeer_emitsConnectivityObservation_withoutAPriorLink`; the downstream
        // topology prune is not asserted there.
        if (peer == null) {
            processViewChange(REMOVE, nodeId);

            return;
        }

        var evicted = peer.evict(System.nanoTime());

        if (evicted.isEmpty()) {
            log.debug("DisconnectNode for {} suppressed: peer already EVICTED/REMOVED (no transition)", nodeId);

            return;
        }

        evicted.onPresent(this::closeDroppedConnection);
        // Only a real transition fires the connection-closed metric.
        quicMetrics.onConnectionClosed();
        // Drop the per-peer ephemeral UDP socket; client opens a fresh one on reconnect.
        var clientRef = client;

        if (clientRef != null) {
            clientRef.closeDatagramChannel(nodeId);
        }

        resetReconnectBackoff(nodeId);
    }

    @Override
    @Contract
    @SuppressWarnings("JBCT-PAT-01")  // Peer removal + channel close
    public void departurePermanent(NodeId nodeId) {
        var peer = peers.get(nodeId);

        firstObservedMissingMs.remove(nodeId);
        helloLabels.remove(nodeId);
        if (peer == null) {
            forgetLossWarnGates(nodeId);
            settlePeerGone(nodeId);
            log.debug("departurePermanent for {} suppressed: peer absent (no transition)", nodeId);

            return;
        }
        // Keep the REMOVED-phase PeerState RESIDENT in `peers` (no `peers.remove`): a
        // reconciler tick with this id still present in `topologyManager.topology()` would
        // otherwise `getOrCreatePeer` a fresh INIT state and re-dial the corpse. Resident
        // REMOVED makes `considerPeerForReconcile`'s REMOVED-skip and `beginConnecting`→false
        // fire, so no re-dial path can revive a confirmed-dead NodeId (restart disabled).
        //
        // Emission idempotency is STRUCTURAL (Wave 5): `authoritativeRemove` records a
        // transition (→ the single REMOVE emission via the PeerState chokepoint) only on the
        // first call; a repeated departurePermanent() finds the peer already REMOVED and
        // records nothing — no duplicate PeerDisconnected flood, no REMOVED→REMOVED journal noise.
        peer.authoritativeRemove(System.nanoTime()).onPresent(this::closeDroppedConnection);
        // After REMOVED, not before: a write racing this departure is ended by the closer, whichever runs second (T-e).
        // A refused write runs it after counting (countRefusedWrite, T-f) and finds the peer REMOVED; a held frame's
        // drain gives it up on REMOVED and runs it then (giveUpHeld, #3313 T-a). The loss-WARN gates follow the same order
        // (see admitLossWarn): a refusal or retry give-up after the departure leaves no entry.
        settlePeerGone(nodeId);
        forgetLossWarnGates(nodeId);
        var clientRef = client;

        if (clientRef != null) {
            clientRef.closeDatagramChannel(nodeId);
        }
    }

    /// The new connection lost the arbitration. When the incumbent was dialed by the other end this is the dual-dial
    /// race: the peer may already have written on the loser, so it drains like [#closeSupersededConnection] (#2030).
    private void closeDuplicate(QuicPeerConnection loser, PeerState state) {
        var kept = state.activeConnection();

        kept.onPresent(survivor -> observeSupersede(loser, survivor));
        if (kept.filter(survivor -> isDualDialLoser(loser, survivor)).isPresent()) {
            drainLoser(loser);
        } else {
            loser.close();
        }
    }

    /// #4716: the new connection lost the arbitration before its Hello was answered. Neither end has written a frame on it, so
    /// there is nothing to drain, and a drain would put its end marker where the dialer expects the Hello.
    private void refuseDuplicate(QuicPeerConnection loser) {
        quicMetrics.onSupersededClose(0);
        log.info("Refused a second link from peer {}: the existing link is kept; the peer keeps its frames",
                 loser.peerId());
        loser.closeRefused();
    }

    /// #2030: finish the loser's lanes and close it when they have flushed or the bound passes; how it ended is
    /// counted and logged so the bound can be tuned from the field.
    private void drainLoser(QuicPeerConnection loser) {
        loser.closeAfterDrain(QuicPeerConnection.DRAIN_BOUND_MS, end -> recordDrainEnd(loser, end));
    }

    @Contract
    private void recordDrainEnd(QuicPeerConnection loser, QuicPeerConnection.DrainEnd end) {
        quicMetrics.onLoserDrainEnded(end == QuicPeerConnection.DrainEnd.FLUSHED);
        log.info("Dual-dial loser to peer {} closed: {}",
                 loser.peerId(),
                 end == QuicPeerConnection.DrainEnd.FLUSHED
                 ? "every lane flushed"
                 : "drain bound of " + QuicPeerConnection.DRAIN_BOUND_MS + " ms reached with lanes still open");
    }

    private void closeDroppedConnection(QuicPeerConnection connection) {
        connection.close()
                  .onFailure(cause -> log.warn("Failed to close dropped connection for peer {}: {}",
                                               connection.peerId(),
                                               cause.message()));
    }

    /// Close an incumbent connection superseded by a fresh adopt-newer handshake. Routes through
    /// the same close path evictStaleConnection uses: counts the close in metrics, then closes.
    private void closeSupersededConnection(QuicPeerConnection superseded, QuicPeerConnection replacement) {
        observeSupersede(superseded, replacement);
        quicMetrics.onConnectionClosed();
        if (isDualDialLoser(superseded, replacement)) {
            // #2030 shape 2: both peers are alive and dialed each other, so the loser still carries frames the peer
            // is reading; let what is written on it flush before it closes. Shape 1 (the same dialer re-dialed over a
            // link it judged dead) keeps the immediate close: its peer has abandoned the link, a drain would only burn
            // its bound.
            drainLoser(superseded);
        } else {
            closeDroppedConnection(superseded);
        }
    }

    /// What becomes of the loser, for the supersede log line.
    static String closeDisposition(QuicPeerConnection loser, QuicPeerConnection winner) {
        return isDualDialLoser(loser, winner)
               ? "draining before close"
               : "closing at once, writes not yet delivered are discarded";
    }

    /// The two links were dialed by different ends — the dual-dial race — as opposed to one end re-dialing.
    static boolean isDualDialLoser(QuicPeerConnection loser, QuicPeerConnection winner) {
        return loser.initiator()
                    .flatMap(old -> winner.initiator()
                                          .map(current -> !old.equals(current)))
                    .or(false);
    }

    /// #1727 — what a superseded or duplicate connection holds when its arbitration is decided: frames quiche
    /// accepted but the peer has not acked. There is no public API for acked bytes, so this counts what IS observable:
    /// lanes with writes not yet accepted by quiche (unflushed) and lanes written within
    /// [QuicPeerConnection#SUPERSEDE_RISK_WINDOW_NANOS] (possibly unacked). An immediate close discards them; the
    /// loser of a dual dial is drained instead (#2030), so for it the figure is what the drain has to flush.
    /// `quic_superseded_lane_streams_at_risk_total` accumulates it for both shapes.
    @Contract
    private void observeSupersede(QuicPeerConnection superseded, QuicPeerConnection replacement) {
        var risk = superseded.laneWritesAtRisk(System.nanoTime());

        quicMetrics.onSupersededClose(risk.lanesAtRisk());
        log.info("Superseding connection to peer {} ({}): {} lane stream(s) with unflushed or recent writes — {} with"
                + " unflushed writes, {} written within {} ms (unacked writes are not observable); {}",
                 superseded.peerId(),
                 supersedeShape(superseded, replacement),
                 risk.lanesAtRisk(),
                 risk.unflushedLanes(),
                 risk.recentLanes(),
                 TimeUnit.NANOSECONDS.toMillis(QuicPeerConnection.SUPERSEDE_RISK_WINDOW_NANOS),
                 closeDisposition(superseded, replacement));
    }

    /// Same dialer on both connections = the designated dialer re-dialed (same-direction re-dial); different
    /// dialers = the dual-dial race, and the superseded connection is the loser.
    static String supersedeShape(QuicPeerConnection superseded, QuicPeerConnection replacement) {
        return superseded.initiator()
                         .flatMap(old -> replacement.initiator()
                                                    .map(old::equals))
                         .map(same -> same
                                      ? "same-direction re-dial"
                                      : "dual-dial loser")
                         .or("unknown direction");
    }

    /// Test seam for the supersede-time observation and close.
    @Contract
    void closeSupersededConnectionForTests(QuicPeerConnection superseded, QuicPeerConnection replacement) {
        closeSupersededConnection(superseded, replacement);
    }

    @Override
    public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId peerId, M message) {
        if (blackholed) {
            return Promise.success(new WriteOutcome.Sent(peerId));
        }

        return faultedOutcome(peerId, message).fold(() -> Promise.success(dispatchPayloadWithOutcome(peerId, message)),
                                                    Promise::success);
    }

    @Override
    public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId peerId, M message, TimeSpan offlineTtl) {
        if (blackholed) {
            return Promise.success(new WriteOutcome.Sent(peerId));
        }

        return faultedOutcome(peerId, message).fold(() -> Promise.success(dispatchPayloadWithOutcome(peerId,
                                                                                                     message,
                                                                                                     expiryWithin(offlineTtl))),
                                                    Promise::success);
    }

    @Override
    public Unit setOfflineBufferCap(TimeSpan cap) {
        offlineBufferCap = cap;

        return unit();
    }

    /// The instant a frame with NO caller deadline (state-convergence traffic, responses, fire-and-forget calls) buffered now
    /// must be dropped by: the cluster-wide cap. Nothing this transport buffers is held unbounded (#1996).
    private PeerState.Expiry capExpiry() {
        return PeerState.Expiry.after(offlineBufferCap, System.nanoTime());
    }

    /// The instant a frame buffered now must be dropped by, for a caller that waits `ttl`: never later than the
    /// cluster-wide cap, so no request frame outlives the longest wait the cluster permits (#1996).
    private PeerState.Expiry expiryWithin(TimeSpan ttl) {
        var cap = offlineBufferCap;

        return PeerState.Expiry.after(ttl.compareTo(cap) < 0
                                      ? ttl
                                      : cap,
                                      System.nanoTime());
    }

    @Override
    public <M extends ProtocolMessage> Unit broadcast(M message) {
        if (blackholed) {
            return unit();
        }

        broadcastPayload(message);

        return unit();
    }

    /// Test-only: toggle silent-death fault injection. See the `blackholed` field doc.
    @Override
    @Contract
    public void blackhole(boolean enabled) {
        blackholed = enabled;
        log.warn("QUIC transport for {} blackhole={} (channels stay open; app traffic {})",
                 self.id(),
                 enabled,
                 enabled
                 ? "DROPPED"
                 : "FLOWING");
    }

    /// Test-only: whether silent-death fault injection is currently active.
    public boolean isBlackholed() {
        return blackholed;
    }

    @Override
    public int connectedNodeCount() {
        return (int) peers.values()
                          .stream()
                          .filter(p -> p.phase() == PeerState.Phase.CONNECTED)
                          .count();
    }

    @Override
    public Set<NodeId> connectedPeers() {
        return peers.values()
                    .stream()
                    .filter(p -> p.phase() == PeerState.Phase.CONNECTED)
                    .map(PeerState::peerId)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    @Override
    public Set<NodeId> activePeers() {
        // Mirror `activeConnectedCount` semantics: include EVICTED (transient stale-link
        // awaiting reconcile) so external counts do not flicker on momentary evictions.
        return peers.values()
                    .stream()
                    .filter(p -> p.phase() == PeerState.Phase.CONNECTED || p.phase() == PeerState.Phase.EVICTED)
                    .map(PeerState::peerId)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    @Override
    public Option<Server> server() {
        // QUIC transport does not use a TCP Server instance.
        return Option.empty();
    }

    @Override
    /// QUIC transport counters plus `boot_token_refusals_total` — every admission the shared boot-token
    /// registry refused (SWIM and QUIC Hello together; terminal removal, #1528).
    public Map<String, Number> transportMetrics() {
        var metrics = new HashMap<String, Number>(quicMetrics.snapshot());

        metrics.put("boot_token_refusals_total", bootTokens.refusals());
        metrics.put("identity_ledger_durable",
                    bootTokens.ledgerDurable()
                    ? 1
                    : 0);

        return Map.copyOf(metrics);
    }

    /// Frames held right now across every peer's offline buffer: the `quic_backpressure_queue_depth` gauge (D-W1C-06).
    private int offlineBufferedFrames() {
        return peers.values()
                    .stream()
                    .mapToInt(PeerState::offlineBufferSize)
                    .sum();
    }

    /// Get the typed QUIC transport metrics collector.
    public QuicTransportMetrics quicMetrics() {
        return quicMetrics;
    }

    /// Get the actual UDP port the QUIC server is bound to.
    /// Useful when started on port 0 (OS-assigned).
    Option<Integer> boundPort() {
        var srv = server;

        return srv != null
               ? srv.boundPort()
               : Option.empty();
    }

    /// Rotate TLS certificates by restarting the QUIC server with new SSL contexts.
    /// Connections this node accepted close with the old server and their dialers reconnect; connections it dialed
    /// are not drained and keep the old certificate until they end.
    @SuppressWarnings("JBCT-PAT-01")  // Lifecycle: stop old server, update contexts, start new
    public Promise<Unit> rotateCertificate(QuicSslContext newServerSsl, QuicSslContext newClientSsl) {
        return boundPort().async(QuicTransportError.CertificateRotationFailed.FACTORY.apply("Server not running"))
                        .flatMap(port -> stopAndRestartServer(port, newServerSsl, newClientSsl));
    }

    @SuppressWarnings("JBCT-PAT-01")  // Lifecycle: update contexts, stop old, start new
    private Promise<Unit> stopAndRestartServer(int port, QuicSslContext newServerSsl, QuicSslContext newClientSsl) {
        // Update client context immediately — new outbound connections use the new cert
        clientSslContext = newClientSsl;
        // #3635: the one client serves every rotation (see rebuildAndStart); dials that start from here use the new cert.
        option(client).onPresent(current -> current.renewSslContext(newClientSsl));
        serverSslContext = newServerSsl;
        // #487: unpin the loopback loop before the OLD server's event loop group is shut down, so a
        // self-send during the cert-rotation window takes the drop+WARN fallback (NoPeerState) instead of
        // a RejectedExecutionException on a terminating loop. `rebuildAndStart` re-pins the new loop.
        // Invariant: loopbackLoop is empty OR points at a live loop — never a stopped one.
        loopbackLoop = Option.empty();
        // Stop old server, then immediately create and start new one
        var oldServer = server;
        var stopPromise = oldServer != null
                          ? oldServer.stop()
                          : Promise.unitPromise();
        // #4645: the old server's stop is bounded and can fail. FER (degrade forward): the failure is logged and the new
        // server is started anyway, because without it the node accepts no peer until the next renewal. Guarantee earned:
        // the rebuild is attempted whatever the stop's outcome; an old channel that still holds the port fails the bind,
        // which the rotation reports.
        return stopPromise.onFailure(cause -> log.warn("Stopping the old QUIC server did not complete, starting the new one anyway: {}",
                                                       cause.message()))
                          .fold(_ -> rebuildAndStart(port, newServerSsl, newClientSsl));
    }

    /// The release a re-check performs when it finds the network stopped, at both sites ([#startOnPort] #1461, [#rebuildAndStart]
    /// #3635). Close-chain rule: every release runs, the FIRST failure wins. The first failure is the stop the re-check
    /// observed: it is what triggers the release, so the outcome is `NETWORK_STOPPED` whatever the release does after it.
    ///
    /// FER (degrade forward): a failed release is absorbed with a WARN rather than displacing the stop. Guarantee earned: the
    /// caller learns that the network is stopped, which is the fact it must act on; the release itself was attempted for both the server and the
    /// client (`stopServerAndClient` initiates both before it joins them), and the WARN is the only record of a release that failed.
    private Promise<Unit> releaseAndReportStopped() {
        return releaseTap.apply(stopServerAndClient(unit()))
                         .onFailure(cause -> log.warn("Releasing the transport built after stop() failed: {}",
                                                      cause.message()))
                         .fold(_ -> NETWORK_STOPPED.<Unit> promise());
    }

    /// #3635: a rotation racing stop() builds nothing after the stop, in the #1461 shape of [#startOnPort]. A stop that
    /// landed while the old server was stopping is seen by the first check, and nothing is built. A stop that overtakes
    /// the first check may have read `server`/`client` before they were assigned and released nothing, so the check
    /// is repeated after the assignment and this rotation releases what it just built. Either way the rotation fails
    /// with `NETWORK_STOPPED`.
    private Promise<Unit> rebuildAndStart(int port, QuicSslContext newServerSsl, QuicSslContext newClientSsl) {
        if (closed.get()) {
            return NETWORK_STOPPED.promise();
        }

        beforeRebuild.run();
        server = QuicClusterServer.quicClusterServer(self.id(),
                                                     self.address(),
                                                     self.labels(),
                                                     serializer,
                                                     deserializer,
                                                     quicMetrics,
                                                     newServerSsl,
                                                     Option.empty(),
                                                     acceptorHandler(),
                                                     this::onMessageReceived,
                                                     bootTokens,
                                                     this::onLaneStreamEvent);
        // #3635: the client is NOT rebuilt. It owns an event-loop group and the per-peer datagram-channel map, and a
        // replacement orphaned both with the old client's dialed connections (documented to outlive a rotation). Only
        // its TLS context for later dials changes (stopAndRestartServer). None exists only when a stop() overtook the first
        // check and cleared it; the one built here is then released by the re-check below.
        if (client == null) {
            client = QuicClusterClient.quicClusterClient(self.id(),
                                                         self.address(),
                                                         self.labels(),
                                                         serializer,
                                                         deserializer,
                                                         quicMetrics,
                                                         newClientSsl,
                                                         Option.empty(),
                                                         this::onMessageReceived,
                                                         bootTokens,
                                                         this::onLaneStreamEvent);
        }

        builtObserver.accept(server, client);
        if (closed.get()) {
            return releaseAndReportStopped();
        }

        var serverRef = server;

        return serverRef.start(port)
                        .map(unit -> captureLoopbackLoop(serverRef, unit))
                        .onSuccess(_ -> log.info("QUIC server restarted on port {} with renewed certificate", port))
                        .onFailure(cause -> log.error("Failed to restart QUIC server after certificate rotation: {}",
                                                      cause.message()))
                        .mapToUnit();
    }

    /// #3635: a failed start releases what it built, server AND client, before the failure is reported: both own an
    /// event-loop group, and the fields are overwritten by the next `startOnPort`, so an unreleased pair is orphaned for
    /// the life of the process. The fields are cleared and both releases are INITIATED here; the client's group then
    /// terminates on its own time, which a failed start does not wait for (the server's own group was already terminated by
    /// its failed bind). A retry therefore finds the fields empty and builds its own pair. A release
    /// failure is logged; the start's own cause is what the caller sees.
    private Promise<Unit> onStartFailed(Cause cause) {
        log.error("Failed to start QUIC server: {}", cause.message());
        stopServerAndClient(unit()).onFailure(releaseCause -> log.warn("Release after failed QUIC start did not complete: {}",
                                                                       releaseCause.message()));
        isRunning.set(false);

        return cause.<Unit> promise();
    }

    /// Routes incoming messages received from peers after Hello handshake.
    /// Protocol messages (consensus, KV) go through the message router.
    /// Network messages (discovery) are handled as service messages.
    @SuppressWarnings("JBCT-PAT-01")  // Message routing dispatch
    private void onMessageReceived(NodeId sender, Object message) {
        if (blackholed) {
            // Silent death: receive the frame off the wire (keeps the QUIC channel alive and
            // CONNECTED on the peer) but never route it, so this node neither acks SWIM probes
            // nor replies to ClusterSync pings nor participates in consensus.
            return;
        }
        // Liveness clock refresh: this is the SINGLE inbound funnel for ALL lanes (transport
        // keepalives, ClusterSync pongs, consensus) and the ONLY refresher of the per-peer
        // receipt-evidence clock (Wave 5 — attach never refreshes it). Refreshing here (AFTER
        // the blackhole early-return so a silently-dropping link is never refreshed) feeds the
        // CONNECTED-zombie TTL sweep without adding a new stream/lane.
        var peer = peers.get(sender);

        if (peer != null) {
            peer.markInbound(System.nanoTime());
        }

        if (fromRetiredProcess(sender, message)) {
            return;
        }

        if (message instanceof NetworkMessage.KeepAlive) {
            // Transport-internal liveness beacon: its entire purpose was the markInbound above.
            // Never routed, never counted as an application message.
            return;
        }

        quicMetrics.onMessageReceived();
        if (message instanceof Message.Wired wired) {
            routeWired(sender, wired);
        } else {
            log.trace("Non-routable message from {}: {}",
                      sender,
                      option(message).map(Object::getClass).map(Class::getSimpleName));
        }
    }

    /// Routes a wired message past the three inbound refusal gates, in order: origin binding, the
    /// installed policy, the fault filter. Each refusal is counted on its own counter (#1535).
    @Contract
    private void routeWired(NodeId sender, Message.Wired wired) {
        if (!InboundMessageAuthority.isBound(sender, wired, proposalRelayMembership)) {
            refuse("claimed origin is not the authenticated peer", sender, wired, quicMetrics.onUnboundDrop());
        } else if (!inboundMessagePolicy.test(sender, wired)) {
            refuse("inbound message policy", sender, wired, quicMetrics.onPolicyDrop());
        } else if (!inboundFaultFilter.test(sender, wired)) {
            log.trace("Inbound fault filter dropped {} from {}",
                      wired.getClass().getSimpleName(),
                      sender);
            quicMetrics.onFaultFilterDrop();
        } else {
            router.route(wired);
        }
    }

    /// Operator-visible refusal: WARN on the first and then on every power-of-two occurrence, so a peer
    /// that keeps sending refused traffic cannot flood the log. The counter carries the exact total.
    @Contract
    private void refuse(String gate, NodeId sender, Message.Wired wired, long total) {
        if (isLoggedRefusal(total)) {
            log.warn("Refused inbound {} from {} ({}); {} refused by this gate so far",
                     wired.getClass().getSimpleName(),
                     sender,
                     gate,
                     total);
        }
    }

    /// The first refusal and every power-of-two occurrence after it (1, 2, 4, 8, ...) is logged.
    static boolean isLoggedRefusal(long total) {
        return Long.bitCount(total) == 1;
    }

    /// Consensus defence in depth (terminal removal): traffic from a retired NodeId — whether the
    /// connection's peer or a relayed protocol message's claimed sender — never reaches the router,
    /// so Rabia cannot count a vote, proposal or sync response from it. Admission already refuses a
    /// different process at Hello, and the recorded token never changes once set, so "retired" is
    /// exactly "not the admitted process" for every connection that could still be open.
    private boolean fromRetiredProcess(NodeId sender, Object message) {
        var retired = bootTokens.isRetired(sender) || message instanceof ProtocolMessage protocol && bootTokens.isRetired(protocol.sender());

        if (retired) {
            quicMetrics.onBootTokenDrop();
            log.debug("Dropped a message from retired identity (connection {}): {}",
                      sender,
                      option(message).map(Object::getClass).map(Class::getSimpleName));
        }

        return retired;
    }

    // --- Internal: peer state lookup ---
    private PeerState getOrCreatePeer(NodeId peerId) {
        // Every PeerState transition flows through `onPeerTransition` — the single chokepoint
        // feeding the Wave-1 journal AND the Wave-5 typed transport emission. The journal
        // listener is read through the volatile field at EACH invocation, so wiring installed
        // after a PeerState was created still observes its transitions.
        return peers.computeIfAbsent(peerId,
                                     id -> PeerState.peerState(id,
                                                               System.nanoTime(),
                                                               this::onPeerTransition,
                                                               receiptFloorNanos()));
    }

    /// THE single per-transition chokepoint (Wave 5, invariant A3): every [PeerState] phase
    /// mutation delivers exactly one [PeerTransitionRecord] here — journal first, typed
    /// emission second. Invoked OUTSIDE the per-peer monitor (PeerState flushes its queued
    /// records after releasing it), so the emission may route messages without forming a
    /// cross-peer lock chain.
    @SuppressWarnings("JBCT-PAT-01")  // Sequential journal feed + emission
    private void onPeerTransition(PeerTransitionRecord record) {
        peerTransitionListener.accept(record);
        emitPeerTransition(record);
    }

    /// Map one [PeerState] transition onto exactly one typed transport emission (Wave 5 —
    /// `processViewChange` becomes a pure projection of PeerState transitions; the six
    /// scattered per-site emissions with per-site suppression flags collapse here):
    ///
    ///   - `attach-accepted`                 → ADD (fresh `PeerJoined`)
    ///   - `attach-reconnected` / `attach-supersede` / `attach-stale-replace`
    ///                                       → RECONNECT (`PeerReconnected`, no duplicate ADD)
    ///   - `evict` (CONNECTED → EVICTED, from disconnect / write-path / close-listener / sweep)
    ///                                       → REMOVE (`PeerDisconnected`) — previously the
    ///                                         write-path/close-listener/sweep evictions were
    ///                                         SILENT upstream (audit C2)
    ///   - `authoritative-remove`            → REMOVE (idempotent: PeerState records no
    ///                                         REMOVED→REMOVED transition, so no duplicate)
    ///   - `begin-connecting` / `evict-stale-connecting` / `readmit`
    ///                                       → journal-only (mechanical dial state; the
    ///                                         dial-failure's typed event is the richer
    ///                                         `ConnectionFailed` routed at the failure site)
    ///
    /// Suppressed while not running: `stop()` flips `isRunning` before tearing every peer down
    /// via `authoritativeRemove` — without the gate, shutdown would flood N spurious REMOVEs.
    /// Records still reach the journal.
    @SuppressWarnings("JBCT-PAT-01")  // Transition → emission mapping
    private void emitPeerTransition(PeerTransitionRecord record) {
        if (!isRunning.get()) {
            return;
        }

        switch (record.cause()) {
            case PeerState.CAUSE_ATTACH_ACCEPTED -> processViewChange(ADD, record.peerId());
            case PeerState.CAUSE_ATTACH_RECONNECTED, PeerState.CAUSE_ATTACH_SUPERSEDE, PeerState.CAUSE_ATTACH_STALE_REPLACE -> processViewChange(RECONNECT,
                                                                                                                                                 record.peerId());
            // CAUSE_EVICT is an ORGANIC REMOVE (transient soft-evict / peer-initiated channel
            // close via the close-listener) → independent death evidence, feeds liveness-gone.
            case PeerState.CAUSE_EVICT -> processViewChange(REMOVE, record.peerId(), false);
            // CAUSE_AUTHORITATIVE_REMOVE is a DEATH-PATH REMOVE (departurePermanent fired off a
            // SWIM-FAULTY / gossip verdict) → must NOT co-confirm the death it caused (Wave 9 Fix B).
            case PeerState.CAUSE_AUTHORITATIVE_REMOVE -> processViewChange(REMOVE, record.peerId(), true);
            default -> { /* journal-only transition */ }
        }
    }

    // --- Internal: peer connection lifecycle ---
    /// Dial a peer. DNS resolution is deferred to dial time and performed **non-blocking** on the
    /// client's Netty event loop (NOT an inline blocking lookup on the reconciler thread): a stale
    /// hostname that yields an *unresolved* `InetSocketAddress` would otherwise be rejected by
    /// `QuicClusterClient.initiateConnection` on every reconciler tick, wedging the peer in a
    /// never-reconnect loop. `beginConnecting` is deferred into the resolution-SUCCESS continuation
    /// so the CONNECTING phase always means "a real dial is in flight" — a resolution stall is bounded
    /// only by the existing per-peer reconcile backoff (the next tick re-attempts) and never pins the
    /// peer in CONNECTING.
    ///
    /// Gate note: re-resolution applies only to peers already approved by
    /// `considerPeerForReconcile` / `considerDesiredPeerForReconcile` (or the explicit `connect`
    /// paths). A DEAD peer is excluded from the desired set upstream (FSM / SWIM membership) and never
    /// reaches `connectPeer`, so deferred resolution cannot revive a confirmed-dead NodeId.
    @SuppressWarnings("JBCT-PAT-01")  // Netty future callback chain
    private void connectPeer(NodeInfo peer) {
        connectPeer(peer, false);
    }

    /// Dial overload with an explicit `forceInitiate` override. The missing-peer reconciler sets
    /// it once the higher-id grace window has elapsed ([#higherIdGracePeriodElapsed]) so a
    /// HIGHER-id node that has waited out a long partition CAN initiate — the grace bypass at the
    /// reconciler was previously DEFEATED by the unconditional `shouldInitiate` guard here, which
    /// silently `return`ed (debug-only) on every tick, pinning the peer in INIT forever (FIX 3
    /// root). The explicit `connect(...)` paths and the lower-id reconcile path pass `false` and
    /// keep the strict single-dialer ordering.
    @SuppressWarnings("JBCT-PAT-01")  // Netty future callback chain
    private void connectPeer(NodeInfo peer, boolean forceInitiate) {
        var peerId = peer.id();

        if (bootTokens.isRetired(peerId)) {
            log.debug("Not dialing retired identity {} (boot-token conflict)", peerId);

            return;
        }
        // Deterministic connection policy selects one initiator. The default uses NodeId
        // ordering; directed hierarchy edges can select the worker as initiator. Bypassing this caused both sides to dial
        // concurrently at cold start — both Hellos completed, the second arrival closed
        // its own QuicChannel as duplicate, and that close cascaded a CONNECTION_CLOSE
        // to the OTHER side's peer link, silently killing reachability for cluster pairs.
        // `forceInitiate` overrides this ONLY on the reconciler's grace-elapsed path, where the
        // 60s window makes the cold-boot dual-Hello race irrelevant (both sides discovered each
        // other in <1s on cold boot; reaching grace means a real partition was attempted-and-failed).
        if (!forceInitiate && !connectionInitiator.test(self.id(), peerId)) {
            log.info("Missing-peer reconciler: NOT dialing {} — designated accepting peer waits for inbound "
                    + "(strict single-dialer); will force-dial once higher-id grace ({}ms) elapses",
                     peerId,
                     RECONCILE_BACKOFF_CAP_MS);

            return;
        }

        if (forceInitiate && !connectionInitiator.test(self.id(), peerId)) {
            log.warn("Missing-peer reconciler: force-dialing {} as non-designated initiator — selected dialer "
                    + "has not initiated within higher-id grace ({}ms) (FIX 3 partition-recovery override)",
                     peerId,
                     RECONCILE_BACKOFF_CAP_MS);
        }
        // Dial the resolved (SWIM-observed IP : advertised QUIC port) address when available;
        // it defaults to peer.address() for non-SWIM-discovered peers, so behavior is unchanged
        // there. peer.address() remains the identity/reporting address everywhere below.
        var dialAddress = peer.resolvedAddress();
        // #1366: `client` is nulled by stop(); read it ONCE. A stopped network does not dial (no phase
        // change, so nothing is left CONNECTING), and a stop racing past this read closes the instance
        // captured here, which fails the dial through the ordinary failure path instead of an NPE.
        var clientRef = client;

        if (clientRef == null) {
            log.debug("Not dialing {}: the network is stopped", peerId);

            return;
        }
        // Resolve the hostname FRESH at dial time, non-blocking, on the Netty resolver. On success
        // we begin CONNECTING and dial the resolved InetAddress (the (InetAddress, port) constructor
        // never re-resolves). On failure we leave the peer untouched (no phase change) — the next
        // reconciler tick re-attempts under the existing backoff.
        clientRef.resolve(dialAddress.host())
                 .onSuccess(inetAddress -> dialResolved(peer,
                                                        inetAddress,
                                                        dialAddress.port()))
                 .onFailure(cause -> log.info("Missing-peer reconciler: dial to {} DEFERRED — address {} "
                                             + "did not resolve ({}); next tick re-attempts under backoff",
                                              peerId,
                                              dialAddress.asString(),
                                              cause.message()));
    }

    /// Resolution-success continuation: now that a real IP is in hand, begin CONNECTING (so the
    /// phase reflects an in-flight dial) and dial the resolved address. Construct the dial target
    /// from the resolved `InetAddress` — `new InetSocketAddress(InetAddress, port)` never re-resolves,
    /// unlike the eager two-arg `(String host, port)` constructor.
    @SuppressWarnings("JBCT-PAT-01")  // Netty future callback chain
    private void dialResolved(NodeInfo peer, InetAddress inetAddress, int port) {
        var peerId = peer.id();
        // #1366: the resolve can complete after stop() nulled `client`. Read it once, BEFORE the peer is
        // marked CONNECTING, so a stopped network leaves no CONNECTING peer behind and never dereferences null.
        var clientRef = client;

        if (clientRef == null) {
            log.debug("Not dialing {} after its address resolved: the network is stopped", peerId);

            return;
        }

        var state = getOrCreatePeer(peerId);

        if (!state.beginConnecting(System.nanoTime())) {
            // Already CONNECTING, CONNECTED, or REMOVED — nothing to do.
            attachObserver.accept(new AttachObservation(peerId, "dial skipped", Option.none()));

            return;
        }

        var address = new InetSocketAddress(inetAddress, port);
        var attempt = dialAttempts.incrementAndGet();
        // #2138: the dial's generation outranks every link of this pair seen so far, so both ends rank this link
        // against any other identically; taken after beginConnecting succeeded, so each dial gets its own.
        var generation = state.nextDialGeneration();

        log.atLevel(dialLevel(peerId)).log("Dial journal: attempt #{} to {} at {} started", attempt, peerId, address);
        // Per-ATTEMPT dial timeout (H10, Wave 5): the timeout must NOT fail the dial promise —
        // `Promise.timeout` would race the Netty completion callbacks and DISCARD a late
        // handshake success (the established connection was orphaned, never attached, never
        // closed). Instead a side timer ([#armDialAttemptTimeout]) evicts a still-CONNECTING
        // peer after the window so the reconciler re-dials. The promise itself is never failed by
        // the timer, but the eviction closes this attempt's socket ([#evictStaleConnecting] →
        // `closeDatagramChannel`, and the next dial closes the previous socket too), so a timed-out
        // attempt cannot complete late (#1578, pinned by QuicDialAttemptTest). A completion inside
        // the window runs `onDialCompleted` and attaches normally — unless the peer went CONNECTED
        // over another link first, which abandons this attempt while its QUIC handshake is
        // incomplete (#1578). A late attach never refreshes the receipt-evidence liveness clock —
        // it only restarts the attach-grace phase age, see PeerState#markInbound.
        clientRef.connect(peerId, address, generation)
                 .onSuccess(conn -> onDialCompleted(peer, conn, attempt))
                 .onFailure(cause -> onDialFailed(peer, cause, attempt));
        armDialAttemptTimeout(peer);
    }

    /// Arm the per-attempt dial timeout: a one-shot timer at 1.1× [#connectTimeout] (the margin
    /// guarantees the CONNECTING phase age has exceeded the staleness window when the timer
    /// fires, so [#evictStaleConnecting]'s window check passes for THIS attempt but never evicts
    /// a NEWER in-flight dial). Fire-and-forget: the timer no-ops when the dial already
    /// completed (phase left CONNECTING).
    @Contract
    private void armDialAttemptTimeout(NodeInfo peer) {
        var deadline = TimeSpan.timeSpan(connectTimeout().nanos() * 11L / 10L).nanos();
        var _ = SharedScheduler.schedule(() -> onDialAttemptTimeout(peer), deadline);
    }

    /// Per-attempt dial-timeout expiry: if the peer is STILL CONNECTING (the dial neither
    /// completed nor failed within the window), force CONNECTING → EVICTED so the reconciler
    /// re-dials, and route the typed dial-failure event. The timer does not fail the dial promise,
    /// but the eviction closes this attempt's socket, so the attempt cannot complete late (#1578).
    @SuppressWarnings("JBCT-PAT-01")  // Guard + evict + failure routing
    private void onDialAttemptTimeout(NodeInfo peer) {
        var state = peers.get(peer.id());

        if (state == null || state.phase() != PeerState.Phase.CONNECTING) {
            return;
        }

        if (!evictStaleConnecting(peer.id(), state)) {
            return;
        }

        router.route(new NetworkServiceMessage.ConnectionFailed(peer.id(),
                                                                ConnectionError.networkError(peer.address().asString(),
                                                                                             "per-attempt dial timeout (the attempt is released)")));
    }

    /// Dial-success continuation. Journals the Wave-1 §6.1 dialer expected-vs-actual identity
    /// observation, then delegates to the unchanged attach path. Wave-3 enforcement lives in
    /// `QuicClusterClient.completePeerConnection`: a mismatched Hello sender is rejected there
    /// (connection closed, dial failed down [#onConnectFailed]), so this continuation only ever
    /// sees connections whose identity was verified against the dialed NodeId.
    private void onDialCompleted(NodeInfo dialed, QuicPeerConnection connection, long attempt) {
        journalDialerHello(dialed, connection);
        helloLabels.put(connection.peerId(), connection.helloLabels());
        onPeerConnected(connection, dialed.address(), dialed.labels(), "dial attempt #" + attempt, Option.none());
    }

    private void abandonPendingDial(NodeId peerId) {
        var clientRef = client;

        if (clientRef != null) {
            clientRef.abandonPendingDial(peerId);
        }
    }

    private void onDialFailed(NodeInfo peer, Cause cause, long attempt) {
        // #1578: an attempt abandoned because the peer is already CONNECTED over another link is not a
        // failure — the connect-failure path would evict, count a handshake failure and report the peer.
        // #4716: so is a dial the acceptor refused because the link it dialed to us won: that link is CONNECTED here.
        if (cause instanceof QuicTransportError.DialAbandoned || refusedWhileConnected(peer.id(), cause)) {
            quicMetrics.onDialAbandoned();
            log.info("Dial journal: attempt #{} to {} abandoned: connected over another link", attempt, peer.id());

            return;
        }

        log.atLevel(dialLevel(peer.id()))
           .log("Dial journal: attempt #{} to {} failed: {}",
                attempt,
                peer.id(),
                cause.message());
        onConnectFailed(peer, cause);
        // #4716: a refusal proves the acceptor alive, so the next reconcile tick redials. Any other failure keeps its growing
        // backoff, a certificate refusal and an unidentified close included.
        if (cause instanceof QuicTransportError.RefusedByAcceptor) {
            getOrCreatePeer(peer.id()).resetReconcileBackoff();
        }
    }

    private boolean refusedWhileConnected(NodeId peerId, Cause cause) {
        return cause instanceof QuicTransportError.RefusedByAcceptor && getOrCreatePeer(peerId).phase() == PeerState.Phase.CONNECTED;
    }

    /// Feed the PEER transition journal with the completed outbound handshake identity
    /// observation (`cause = dialer-hello …`, `from == to` — no phase mutation here).
    /// Wave-3: `expected == actual` always holds here (the client rejects mismatches before
    /// dial success); the WARN below is a regression tripwire, not a live code path.
    @Contract
    private void journalDialerHello(NodeInfo dialed, QuicPeerConnection connection) {
        var actual = connection.peerId();

        if (!dialed.id().equals(actual)) {
            log.warn("QUIC dialer identity mismatch reached the attach path — Wave-3 client-side enforcement should have rejected it: dialed={} helloSender={} dialAddress={}",
                     dialed.id(),
                     actual,
                     dialed.resolvedAddress().asString());
        }

        var phase = getOrCreatePeer(dialed.id()).phase();

        peerTransitionListener.accept(new PeerTransitionRecord(dialed.id(),
                                                               phase,
                                                               phase,
                                                               "dialer-hello expected=" + dialed.id().id()
                                                              + " actual=" + actual.id()
                                                              + " addr=" + dialed.resolvedAddress().asString(),
                                                               System.currentTimeMillis()));
    }

    /// Feed the PEER transition journal with a REJECTED dialer Hello identity mismatch
    /// (Wave-3 enforcement, `QuicClusterClient.completePeerConnection`): the handshake
    /// completed but the Hello sender's claimed identity did not match the dialed identity,
    /// so the connection was closed un-attached. `from == to` — the rejection itself does not
    /// mutate the phase; the normal connect-failed eviction (CONNECTING → EVICTED) follows in
    /// [#onConnectFailed] and journals its transition separately via [PeerState].
    @Contract
    private void journalDialerHelloRejected(NodeInfo dialed, QuicTransportError.IdentityMismatch mismatch) {
        var phase = getOrCreatePeer(dialed.id()).phase();

        peerTransitionListener.accept(new PeerTransitionRecord(dialed.id(),
                                                               phase,
                                                               phase,
                                                               "dialer-hello-REJECTED expected=" + mismatch.expected()
                                                                                                           .id()
                                                              + " actual=" + mismatch.actual().id()
                                                              + " addr=" + mismatch.address(),
                                                               System.currentTimeMillis()));
    }

    /// Per-dial connect timeout: a safe multiple of the QUIC hello/handshake timeout (same factor
    /// as the reconciler CONNECTING-staleness window), so a legitimately-slow handshake under load
    /// is not aborted while a genuinely hung dial still resolves to failure deterministically.
    private TimeSpan connectTimeout() {
        return TimeSpan.timeSpan(topologyManager.helloTimeout().nanos() * CONNECTING_STALENESS_HELLO_TIMEOUT_FACTOR).nanos();
    }

    private void onConnectFailed(NodeInfo peer, Cause cause) {
        // Wave-3 dialer-side identity verification: a rejected Hello identity mismatch flows
        // down this normal connect-failure path (so backoff/eviction engage as for any failed
        // dial), but additionally feeds the PEER transition journal with the REJECTED record and
        // tells the peer-state listener the dialed identity was refuted (#1830).
        if (cause instanceof QuicTransportError.IdentityMismatch mismatch) {
            journalDialerHelloRejected(peer, mismatch);
            peerStateListener.onPeerIdentityRefuted(mismatch.expected(), mismatch.actual());
        }
        // #1489: every failed dial is a dial failure; only a TLS handshake failure is a handshake failure.
        quicMetrics.onDialFailure();
        if (cause instanceof QuicTransportError.HandshakeFailed) {
            quicMetrics.onHandshakeFailure();
        }

        logDialFailure(peer, cause);
        // Reset phase to EVICTED so a subsequent retry (via topology reconciler) can re-enter
        // CONNECTING. The dial failed from CONNECTING, so use `evictStaleConnecting`
        // (CONNECTING → EVICTED); the plain `evict()` only handles CONNECTED → EVICTED and would
        // be a silent no-op here, re-wedging the peer in CONNECTING.
        var state = peers.get(peer.id());

        if (state != null && state.phase() == PeerState.Phase.CONNECTING) {
            var _ = state.evictStaleConnecting(System.nanoTime());
        }

        router.route(new NetworkServiceMessage.ConnectionFailed(peer.id(),
                                                                ConnectionError.networkError(peer.address().asString(),
                                                                                             cause.message())));
    }

    /// A dead id whose address another node now answers is re-dialed for as long as it stays desired: the first
    /// refutation of an id at an address is a WARN, each repeat a DEBUG. Every other dial failure stays a WARN.
    private void logDialFailure(NodeInfo peer, Cause cause) {
        if (cause instanceof QuicTransportError.IdentityMismatch mismatch && !firstRefutation(mismatch)) {
            log.debug("Failed to connect from {} to {}: {}", self, peer, cause.message());

            return;
        }

        log.warn("Failed to connect from {} to {}: {}", self, peer, cause.message());
    }

    /// The level of the lines every dial writes: a refuted id is re-dialed on every backoff step, so its lines drop to
    /// DEBUG (#1749).
    private Level dialLevel(NodeId peerId) {
        return refutedDials.containsKey(peerId)
               ? Level.DEBUG
               : Level.INFO;
    }

    private boolean firstRefutation(QuicTransportError.IdentityMismatch mismatch) {
        return refutedDials.computeIfAbsent(mismatch.expected(),
                                            _ -> ConcurrentHashMap.newKeySet())
                           .add(mismatch.address());
    }

    /// #4716: the server hands every admitted Hello over unanswered; the attach below decides whether it is answered.
    private QuicClusterServer.PeerConnectionHandler acceptorHandler() {
        return new QuicClusterServer.PeerConnectionHandler() {
            @Override
            @Contract
            public void onPeerConnected(QuicPeerConnection connection,
                                        NodeAddress peerAddress,
                                        Map<String, String> peerLabels) {
                onInboundHello(connection, peerAddress, peerLabels, Option.none());
            }

            @Override
            @Contract
            public void onHello(QuicPeerConnection connection,
                                NodeAddress peerAddress,
                                Map<String, String> peerLabels,
                                QuicClusterServer.HelloReply reply) {
                onInboundHello(connection, peerAddress, peerLabels, Option.some(reply));
            }
        };
    }

    private void onInboundHello(QuicPeerConnection connection,
                                NodeAddress peerAddress,
                                Map<String, String> peerLabels,
                                Option<QuicClusterServer.HelloReply> reply) {
        helloLabels.put(connection.peerId(), Map.copyOf(peerLabels));
        onPeerConnected(connection, peerAddress, peerLabels, "inbound Hello", reply);
    }

    /// `reply` is the pending answer to an inbound Hello; none when the Hello exchange is already complete (a dialed link).
    @SuppressWarnings("JBCT-PAT-01")  // Multi-step peer registration with attach outcome dispatch
    private void onPeerConnected(QuicPeerConnection connection,
                                 NodeAddress peerAddress,
                                 Map<String, String> peerLabels,
                                 String origin,
                                 Option<QuicClusterServer.HelloReply> reply) {
        var peerId = connection.peerId();
        // Never register self as a peer — self-connections cause removal cascades
        // (processViewChange REMOVE for self → leader re-election → CDM rebuild)
        if (peerId.equals(self.id())) {
            log.debug("Ignoring self-connection from {}", peerId);
            connection.close();

            return;
        }
        // Boot-token gate, attach side: a NodeId retired AFTER its Hello was admitted (e.g. SWIM saw
        // the conflict) is never attached — not as ADD, not as RECONNECT of an EVICTED/SUSPECT peer,
        // not through any tombstone re-admission authority below.
        if (bootTokens.isRetired(peerId)) {
            log.warn("QUIC refusing to attach retired identity {} (boot-token conflict; refusals={})",
                     peerId,
                     bootTokens.refusals());
            reply.onPresent(QuicClusterServer.HelloReply::refuseRetired).onEmpty(connection::close);

            return;
        }
        // Check for unknown node — build NodeInfo from Hello data (NodeId, address, labels)
        Option<NodeInfo> unknownNodeInfo = topologyManager.get(peerId).isEmpty()
                                           ? buildUnknownNodeInfo(peerId, peerAddress, peerLabels)
                                           : Option.empty();
        // The Hello's labels are the peer's own statement of its role/source, so they are forwarded upward
        // for a topology-KNOWN peer too whenever it supplied any: a peer introduced earlier by label-less
        // gossip must still have its role reach the membership layer (a core counts only with `role=core`).
        // `unknownNodeInfo` stays the sole trigger of topology discovery below.
        var announcedNodeInfo = unknownNodeInfo.orElse(() -> labelledNodeInfo(peerId, peerAddress, peerLabels));
        var state = getOrCreatePeer(peerId);

        if (state.phase() == PeerState.Phase.REMOVED && inboundReadmitAllowed(peerId, state)) {
            // Inbound connection from a tombstoned peer that presents PROOF OF LIFE. Three
            // independent re-admit authorities:
            //   (1) FSM-membership re-admission (`swimMembershipAllows`/coreNodes()) — the
            //       incarnation-superseded transient-partition survivor the dial path already
            //       honoured; OR
            //   (2) RAW-SWIM proof-of-life (`swimLivenessAllows`) — the completed authenticated
            //       Hello (we are inside onPeerConnected) PLUS raw-SWIM recent-aliveness. This is
            //       the LOWEST-id-node fix: nobody ever dials it (single-dialer rule), so the
            //       dial-path readmit can never run for it; the FSM still holds it terminal-DEAD
            //       so (1) is false — but a genuine false-DEAD survivor handshakes AND is SWIM-alive,
            //       while a deliberately-removed node is NOT SWIM-alive and stays tombstoned; OR
            //   (3) AUTHENTICATED-HELLO past the tombstone grace floor (P3) — BOTH (1) and (2)
            //       false, but the authenticated Hello itself is proof-of-life and the tombstone is
            //       OLDER than the drain grace-terminate window, so this cannot be a deliberately-
            //       drained ghost (it would have halted within the window). The both-sources-dead
            //       unwedge for a survivor whose SWIM/FSM evidence is itself unrecoverable.
            // Honour the re-admit: REMOVED->INIT so attach below accepts it rather than REJECTED.
            if (state.readmit(System.nanoTime())) {
                var rejections = clearTombstoneRejectionCount(peerId);

                logReadmit(peerId, state, rejections);
            }
        }
        // The attach transition IS the emission (Wave 5): ACCEPTED routed processViewChange(ADD)
        // and RECONNECTED routed processViewChange(RECONNECT) from the PeerState chokepoint
        // before attach() returned. Only post-attach bookkeeping remains here.
        var phaseBefore = state.phase();

        installActivityKick(connection);
        reply.onPresent(_ -> holdUntilPeerFrame(state, connection));
        var outcome = state.attach(connection,
                                   System.nanoTime(),
                                   () -> reply.onPresent(QuicClusterServer.HelloReply::accept),
                                   reply.isPresent()
                                   ? PeerState.LinkUse.AWAITS_DIALER
                                   : PeerState.LinkUse.AFTER_BUFFER);

        journalAttach(peerId, origin, phaseBefore, outcome);
        // Adopt-newer: a still-active but aged incumbent was displaced by this fresh handshake.
        // Close the displaced OLD link through the same path evictStaleConnection uses.
        outcome.superseded().onPresent(old -> closeSupersededConnection(old, connection));
        attachObserver.accept(new AttachObservation(peerId,
                                                    origin,
                                                    Option.some(outcome.result())));
        boolean isReconnect;

        switch (outcome.result()) {
            case PeerState.AttachResult.REJECTED -> {
                // Fix D.1: a peer livelocking against a tombstone re-dials every reconcile-backoff
                // window and is rejected each time (the ~240 silent DEBUG rejections of the #185
                // root). WARN with the running per-tombstone rejection count so the storm is
                // one-grep diagnosable. The count resets on readmit (fresh tombstone, fresh count).
                var rejections = tombstoneRejectionCount.computeIfAbsent(peerId, _ -> new AtomicLong()).incrementAndGet();

                log.warn("Rejecting inbound connection from REMOVED peer {} (phase={}, rejections-since-tombstone={}) " + "— no proof-of-life (fsmMembership={} swimAlive={})",
                         peerId,
                         PeerState.Phase.REMOVED,
                         rejections,
                         swimMembershipAllows(peerId),
                         swimLivenessAllows(peerId));
                reply.onPresent(_ -> connection.closeRefused()).onEmpty(connection::close);

                return;
            }
            case PeerState.AttachResult.DUPLICATE -> {
                log.debug("Duplicate connection from {}, closing new (existing is active)", peerId);
                reply.onPresent(_ -> refuseDuplicate(connection)).onEmpty(() -> closeDuplicate(connection, state));

                return;
            }
            case PeerState.AttachResult.ACCEPTED -> {
                quicMetrics.onConnectionEstablished();
                isReconnect = false;
            }
            case PeerState.AttachResult.RECONNECTED -> {
                quicMetrics.onConnectionEstablished();
                isReconnect = true;
            }
            default -> {
                // Exhaustive — unreachable but required for definite assignment.
                connection.close();

                return;
            }
        }
        // Successful attach — clear any reconnect backoff so a future flap starts at the
        // initial delay rather than carrying over the doubled value. Same for the
        // missing-peer reconciler backoff (handles the asymmetric-handshake recovery path).
        resetReconnectBackoff(peerId);
        state.resetReconcileBackoff();
        // #1578: the peer is CONNECTED, so our own dial to it that has not passed its QUIC handshake is dropped
        // rather than left to complete late and supersede this link (the late designated dial of #1554's
        // skewed cold start: a second handshake per pair). An attempt already past its handshake is untouched.
        abandonPendingDial(peerId);
        // Fix D.1: a successful attach means the peer is no longer livelocking against a tombstone —
        // drop its rejection counter so a future fresh tombstone starts counting from zero.
        tombstoneRejectionCount.remove(peerId);
        // #487: the peer now has a live PeerState, so sends to it succeed — reset its drop-warn gate so a
        // LATER disconnect+drop warns immediately, and bound `lastDropWarnNanos` to live/recent peers
        // (same connect-time lifecycle as the sibling maps above).
        lastDropWarnNanos.remove(peerId);
        // #1749: the id answered as itself, so a later refutation is a new fault and is a WARN again.
        refutedDials.remove(peerId);
        // Event-driven eviction: a genuine channel close now evicts immediately, independent
        // of any outbound traffic (an idle follower<->follower link never writes, so the
        // write-path evictor would never notice). Registered EXACTLY ONCE per successful
        // attach (ACCEPTED + RECONNECTED — DUPLICATE/REJECTED returned early above) on the
        // just-bound `connection`.
        registerCloseListener(peerId, connection);
        reply.onEmpty(() -> confirmAndDrain(state, connection));
        if (isReconnect) {
            finalizeReconnect(peerId, announcedNodeInfo);

            return;
        }
        // R5 (spec §4.1): transport never mutates the topology projection. The Hello
        // handshake was reported upward via the attach-transition emission
        // (processViewChange(ADD) → peerStateListener → SWIM hint path) inside
        // `state.attach(...)` above. The membership layer (Aether's `MembershipFsm`,
        // fed by those hints) projects the resulting membership view for Layer 3 —
        // membership is presence-derived in v2, with no node-state KV write.
        // P1 fix: forward `unknownNodeInfo` so SWIM can learn the peer's full identity
        // (id + address) without falling back to a stale static-topology lookup. This
        // closes the QUIC eviction storm under topology-forgot-peer reconnects.
        router.route(new NetworkServiceMessage.ConnectionEstablished(peerId, announcedNodeInfo));
        // Initiate topology discovery only for unknown nodes
        unknownNodeInfo.onPresent(_ -> router.route(new NetworkServiceMessage.Send(peerId,
                                                                                   new NetworkMessage.DiscoverNodes(self.id()))));
        log.debug("Node {} connected via QUIC Hello handshake", peerId);
    }

    /// #1578 dial-attempt journal: one line per attach, naming where the connection came from (a
    /// numbered dial attempt or an inbound Hello), the phase it found and what the attach did — so a
    /// RECONNECT of an already-connected peer can be traced to the route that produced it.
    private void journalAttach(NodeId peerId,
                               String origin,
                               PeerState.Phase phaseBefore,
                               PeerState.AttachOutcome outcome) {
        log.info("Dial journal: attach {} via {} found {} -> {}{}",
                 peerId,
                 origin,
                 phaseBefore,
                 outcome.result(),
                 outcome.superseded().map(_ -> " (superseded the incumbent)").or(""));
    }

    private Option<NodeInfo> buildUnknownNodeInfo(NodeId peerId,
                                                  NodeAddress peerAddress,
                                                  Map<String, String> peerLabels) {
        log.info("Unknown node {} connected via QUIC Hello with address {}", peerId, peerAddress.asString());

        return Option.some(NodeInfo.nodeInfo(peerId, peerAddress, peerLabels));
    }

    /// NodeInfo of a topology-known peer, built from its Hello data only when the Hello carried labels;
    /// empty otherwise, so a label-less Hello for a known peer adds nothing upstream.
    private static Option<NodeInfo> labelledNodeInfo(NodeId peerId,
                                                     NodeAddress peerAddress,
                                                     Map<String, String> peerLabels) {
        return peerLabels.isEmpty()
               ? Option.empty()
               : Option.some(NodeInfo.nodeInfo(peerId, peerAddress, peerLabels));
    }

    /// Finalize a RECONNECTED attach. The RECONNECT view-change (duplicate-ADD suppression)
    /// already rode the attach transition through the PeerState chokepoint (Wave 5); this
    /// method only routes the `ConnectionEstablished` service message.
    /// R5 (spec §4.1): transport never mutates topology — the resilient peer-state
    /// machinery (`PeerState`) is the only memory of the peer at the QUIC layer; any
    /// recovered view of the peer is projected into Layer 3 via SWIM hints.
    /// Package-private to allow direct exercise from regression tests without driving a
    /// full QUIC handshake.
    @Contract
    void finalizeReconnect(NodeId peerId, Option<NodeInfo> unknownNodeInfo) {
        // unknownNodeInfo is retained for diagnostic logging in the surrounding caller; the
        // R4 pre-cursor version called topologyManager.registerPeer here, that mutation has
        // been removed (transport is read-only against TopologyObserver).
        // P1 fix: propagate `unknownNodeInfo` into the routed `ConnectionEstablished`
        // so downstream SWIM (AetherNode handler) can learn the peer's full identity
        // even after topology forgot the peer (CTM scale-down/replace path).
        router.route(new NetworkServiceMessage.ConnectionEstablished(peerId, unknownNodeInfo));
        log.debug("Node {} reconnected via QUIC Hello handshake (suppressed duplicate ADD), unknownNodeInfo={}",
                  peerId,
                  unknownNodeInfo);
    }

    /// #4801, acceptor side: the Hello answer does not prove that the dialer takes the link (it can still refuse it, or be slow to
    /// admit this node), so nothing leaves the offline buffer until a frame of the dialer arrives on this same connection. The
    /// drain is queued on the event loop: the lanes whose preambles came in the same read are registered before it runs.
    @Contract
    private void holdUntilPeerFrame(PeerState state, QuicPeerConnection connection) {
        var heldSince = System.nanoTime();

        connection.onFirstPeerFrame(() -> onPeerFrame(state, connection, heldSince));
    }

    @Contract
    private void onPeerFrame(PeerState state, QuicPeerConnection connection, long heldSince) {
        log.debug("Peer {} took the link {} us after it was bound",
                  state.peerId(),
                  (System.nanoTime() - heldSince) / 1_000);
        drainOnEventLoop(state, connection);
    }

    /// The drain runs on the connection's event loop, where every lane event runs too: a lane cannot become ready between the
    /// drain finding it blocked and asking for its next event. A connection without an event loop (unit fixtures) drains here.
    @Contract
    private void drainOnEventLoop(PeerState state, QuicPeerConnection connection) {
        onEventLoop(connection, () -> drainOfflineBufferInto(state, connection));
    }

    @Contract
    private static void onEventLoop(QuicPeerConnection connection, Runnable action) {
        Option.option(connection.connection().eventLoop()).onPresent(loop -> loop.execute(action)).onEmpty(action);
    }

    /// #4801, dialer side: this node has attached the link, so it tells the acceptor at once instead of at the next keepalive
    /// tick. Silent while blackholed, like the tick.
    @Contract
    private void confirmAndDrain(PeerState state, QuicPeerConnection connection) {
        if (!blackholed) {
            sendKeepaliveTo(state.peerId(),
                            new NetworkMessage.KeepAlive(self.id()),
                            connection);
        }

        drainOnEventLoop(state, connection);
    }

    /// Write the offline buffer of the peer to `connection`, oldest frame first. The buffer holds the messages offered while the
    /// peer had no link, or a link the dialer had not taken yet. A frame leaves the buffer only when its lane takes it now.
    /// A full lane keeps its own frames in order while the others go on; when no lane takes a frame the drain stops until a lane is
    /// ready again (#4801). One drain runs per connection: it is started once, and [QuicPeerConnection#laneReady] hands a stopped
    /// one to a single caller.
    @Contract
    private void drainOfflineBufferInto(PeerState state, QuicPeerConnection connection) {
        reportExpiredFrames(state.peerId(),
                            state.removeExpired(System.nanoTime()));
        // A dead link takes nothing: its close listener evicts it and the frames wait for the next one.
        while (connection.isActive()) {
            switch (state.pollHeld(connection, connection::takesFrame)) {
                case PeerState.HeldFrame.Next(PeerState.Buffered frame) -> writeHeldFrame(state.peerId(),
                                                                                          frame,
                                                                                          connection);
                case PeerState.HeldFrame.Blocked(Set<StreamType> lanes) -> {
                    connection.onNextLaneReady(() -> drainOfflineBufferInto(state, connection));
                    lanes.forEach(lane -> openMissingLane(state.peerId(), lane, connection));

                    return;
                }
                case PeerState.HeldFrame.Finished _ -> {
                    return;
                }
            }
        }
    }

    /// #4801: the lane is opened before a frame leaves the buffer for it, so a failed open loses nothing.
    @Contract
    private void openMissingLane(NodeId peerId, StreamType lane, QuicPeerConnection connection) {
        if (connection.beginLaneOpen(lane)) {
            var _ = startLaneOpen(peerId, lane, connection);
        }
    }

    @Contract
    private void writeHeldFrame(NodeId peerId, PeerState.Buffered frame, QuicPeerConnection connection) {
        countLostAfterSent(frame.message().streamType(),
                           DropSite.DRAIN,
                           writeToStream(peerId,
                                         frame.message(),
                                         connection,
                                         frame.expiry(),
                                         Option.some(DropSite.DRAIN)));
    }

    /// Request frames that were still buffered when their caller gave up are DROPPED at the flush, never delivered
    /// (#1996): the receiver would execute work whose answer nobody collects. The drop is operator-visible — a counter,
    /// a WARN, and a [NetworkServiceMessage.OfflineFramesExpired] routed up to the event stream — carrying how many
    /// frames and of which message types (the path), since one reattach can flush several paths at once.
    private void reportExpiredFrames(NodeId peerId, List<Message.Wired> expired) {
        if (expired.isEmpty()) {
            return;
        }

        var byPath = new TreeMap<String, Integer>();

        expired.forEach(frame -> byPath.merge(frame.getClass().getSimpleName(),
                                              1,
                                              Integer::sum));
        quicMetrics.onOfflineExpired(expired.size());
        log.warn("Dropped {} buffered request frame(s) for reattached peer {}: their callers had already given up {}",
                 expired.size(),
                 peerId,
                 byPath);
        router.route(new NetworkServiceMessage.OfflineFramesExpired(peerId, expired.size(), Map.copyOf(byPath)));
    }

    // --- Internal: message send ---
    /// Dispatch a typed message to a single peer — runs through the PeerState machine:
    /// SendNow → write to captured connection; Queued → buffered for reconnect; Dropped → REMOVED.
    /// The lane is resolved once here (from the message's `streamType()`); the message object is
    /// never threaded past this point. Returns the synchronous local-transport verdict that `send` reports.
    private WriteOutcome dispatchPayloadWithOutcome(NodeId peerId, Message.Wired message) {
        return dispatchPayloadWithOutcome(peerId, message, capExpiry());
    }

    /// As [#dispatchPayloadWithOutcome(NodeId, Message.Wired)], for a request frame whose caller stops waiting at
    /// `expiry`: held in the offline buffer past that instant it is dropped at the flush, not delivered (#1996).
    private WriteOutcome dispatchPayloadWithOutcome(NodeId peerId, Message.Wired message, PeerState.Expiry expiry) {
        if (peerId.equals(self.id())) {
            return loopbackToSelf(message);
        }

        var state = peers.get(peerId);

        if (state == null) {
            return dispatchToAbsentPeer(peerId, message, expiry);
        }

        return dispatchToPeer(state, message, expiry);
    }

    /// #491: a unicast to a peer with NO PeerState. An authoritative MEMBER ([#swimMembershipAllows]) gets an
    /// eager INIT PeerState and the message is BUFFERED in its offline buffer — the exact `Queued` path
    /// `broadcast` uses ([#dispatchToPeer] → [PeerState#offerOutbound], `OFFLINE_BUFFER_MAX`-bounded, drained
    /// on attach), reported as `Sent` per the offline-buffer convention. This closes the #491 backfill-unicast
    /// race: the catch-up send from the backfill thread can precede the missing-peer reconciler's eager
    /// creation, and without this the null-state unicast hard-dropped forever while `broadcast` alone buffered.
    /// A NON-member null peer is genuinely gone (departed / never a member): drop with the rate-limited WARN +
    /// metric, unchanged. Only the previously-dropping branch pays this — the connected-peer hot path is
    /// untouched.
    private WriteOutcome dispatchToAbsentPeer(NodeId peerId, Message.Wired message) {
        return dispatchToAbsentPeer(peerId, message, capExpiry());
    }

    private WriteOutcome dispatchToAbsentPeer(NodeId peerId, Message.Wired message, PeerState.Expiry expiry) {
        if (!swimMembershipAllows(peerId)) {
            warnDroppedToUnknownPeer(peerId);

            return new WriteOutcome.NoPeerState(peerId);
        }

        return dispatchToPeer(getOrCreatePeer(peerId), message, expiry);
    }

    /// #487 self-loopback: deliver a send-to-self to the local handler on the SAME dispatch path real
    /// inbound frames use — the pinned server event loop — reusing the full receive funnel
    /// ([#onMessageReceived]) so self and remote delivery are equivalent (minus the wire). The typed
    /// record is delivered directly: all `ProtocolMessage` types are immutable records, so skipping
    /// serialize/deserialize introduces no aliasing. Before the loop is pinned (the pre-start window)
    /// there is no ordered lane to deliver on, so the message is dropped with a WARN — no queue: a
    /// self-send cannot legitimately precede start, and `peers` is empty then anyway.
    private WriteOutcome loopbackToSelf(Message.Wired message) {
        return loopbackLoop.map(loop -> deliverLoopback(loop, message))
                           .or(() -> dropLoopbackBeforeStart(message));
    }

    private WriteOutcome deliverLoopback(EventLoop loop, Message.Wired message) {
        loop.execute(() -> onMessageReceived(self.id(), message));

        return new WriteOutcome.Sent(self.id());
    }

    /// Pre-start (or cert-rotation) self-send with no pinned loop: report the drop HONESTLY (#487
    /// finding 4) rather than a false `Sent` — a `send` to self must not claim delivery
    /// while dropping. Matches the unknown-peer outcome (`NoPeerState`): no delivery happened.
    private WriteOutcome dropLoopbackBeforeStart(Message.Wired message) {
        warnLoopbackBeforeStart(message);

        return new WriteOutcome.NoPeerState(self.id());
    }

    private void warnLoopbackBeforeStart(Message.Wired message) {
        log.warn("Self-loopback with no pinned event loop (pre-start / cert-rotation window) — dropping {}",
                 message.getClass().getSimpleName());
    }

    /// Rate-limited "no peer state — dropping" WARN: at most one per peer per [#DROP_WARN_INTERVAL_NANOS].
    /// A `null` peer state for a non-self peer means it is dead or was never connected. This was a silent
    /// `log.debug` whose invisibility hid the #467/#457 self-send drops for months; a WARN makes the path
    /// visible, and the per-peer gate keeps a dead peer from flooding the log. The metric counts EVERY
    /// drop (not just the warned ones) so ops see true drop volume. Best-effort (a rare concurrent
    /// double-WARN is acceptable).
    private void warnDroppedToUnknownPeer(NodeId peerId) {
        quicMetrics.onDropToUnknownPeer();
        var now = System.nanoTime();
        var last = lastDropWarnNanos.get(peerId);

        if (last == null || now - last >= DROP_WARN_INTERVAL_NANOS) {
            lastDropWarnNanos.put(peerId, now);
            log.warn("No peer state for {} — dropping message (dead or never-connected peer)", peerId);
        }
    }

    /// Broadcast a typed message to all known peers.
    ///
    /// Serialization happens at the single write site, and only for peers that are actually
    /// CONNECTED (SendNow) — so `broadcast` stays a true no-op when `peers` is empty or all
    /// peers are filtered/offline, preserving test fixtures that broadcast unregistered codec
    /// types in isolation. Each connected peer encodes independently (the message rides a
    /// per-peer stream); the prior serialize-once-across-peers reuse is intentionally dropped
    /// in favour of one serialization site and a message-typed offline buffer.
    /// A peer the membership view excludes (FSM-evicted, or absent from the SWIM-fed
    /// authoritative membership pre-FSM-wiring) is skipped even while a stale CONNECTED QUIC
    /// link to it lingers — this is the #68 storm fix: consensus never re-targets a dead ULID,
    /// so `Retry N/200 @25ms` against it cannot start. The filter is mandatory; there is no
    /// unfiltered path (see [#broadcastMembership]).
    @SuppressWarnings("JBCT-PAT-01")  // Iterate eligible peers, dispatch
    private void broadcastPayload(Message.Wired message) {
        var membershipView = broadcastMembership.get();

        for (var state : peers.values()) {
            if (!isBroadcastEligible(state, membershipView)) {
                continue;
            }

            var _ = dispatchToPeer(state, message);
        }
    }

    /// Broadcast-eligibility decision for a single peer. A peer is eligible unless it is
    /// absent from the membership view. The view is the membership AUTHORITY: an
    /// evicted-but-still-CONNECTED peer (present in the `peers` cache, absent from the view)
    /// is NOT eligible — the #68 storm fix.
    private static boolean isBroadcastEligible(PeerState state, Set<NodeId> membershipView) {
        return membershipView.contains(state.peerId());
    }

    private WriteOutcome dispatchToPeer(PeerState state, Message.Wired message) {
        return dispatchToPeer(state, message, capExpiry());
    }

    @SuppressWarnings("JBCT-PAT-01")  // Outcome dispatch with metrics + write
    private WriteOutcome dispatchToPeer(PeerState state, Message.Wired message, PeerState.Expiry expiry) {
        var outcome = state.offerOutbound(message, expiry);

        return switch (outcome) {
            case PeerState.OfferOutcome.SendNow(QuicPeerConnection connection) -> writeToStream(state.peerId(),
                                                                                                message,
                                                                                                connection,
                                                                                                expiry,
                                                                                                Option.none());
            case PeerState.OfferOutcome.Queued(Option<StreamType> evictedLane) -> {
                recordQueued(state, evictedLane);
                // Queued in the offline buffer — the message has been accepted for eventual
                // delivery on reconnect. Report as Sent so callers (DHT) treat it as enqueued
                // success; if the peer never reconnects within the operation deadline the
                // collector will time out via its existing mechanism.
                yield new WriteOutcome.Sent(state.peerId());
            }
            case PeerState.OfferOutcome.Dropped ignored -> {
                log.debug("Message to REMOVED peer {} dropped", state.peerId());
                yield new WriteOutcome.NoPeerState(state.peerId());
            }
            case PeerState.OfferOutcome.NotBuffered ignored -> {
                log.debug("{} to peer {} not buffered (no live connection, never held for late delivery)",
                          message.getClass().getSimpleName(),
                          state.peerId());
                yield new WriteOutcome.ConnectionDead(state.peerId());
            }
        };
    }

    /// D5 is attributed to `evictedLane`, the lane of the frame the full offline buffer dropped, not to the lane of the
    /// send that displaced it. The dropped frame is usually one whose caller was told `Sent`; it can also be one re-buffered
    /// by [#redispatchAfterDeadConnection] for a caller told `ConnectionDead`, which this site cannot tell apart.
    private void recordQueued(PeerState state, Option<StreamType> evictedLane) {
        quicMetrics.onBackpressureQueued();
        evictedLane.onPresent(lane -> recordOldestEvicted(state, lane));
    }

    @Contract
    private void recordOldestEvicted(PeerState state, StreamType lane) {
        quicMetrics.onBackpressureDrop();
        quicMetrics.onDroppedAfterSent(lane, DropSite.OFFLINE_OLDEST, 1);
        log.debug("Offline buffer for peer {} at capacity — dropped oldest ({} frame)", state.peerId(), lane);
    }

    /// The re-dispatch of a frame whose captured connection turned out dead. It reports what happened to the frame, not
    /// what happened to the connection it was captured on (#1973): if the peer's state is by now bound to a NEW live
    /// connection (the stale capture lost a race), the frame is written there and the outcome is that write's, because
    /// reporting ConnectionDead for a frame that was written would tell a caller "not sent" about a command that was.
    /// Buffered (an ordinary frame) or dropped (a [NoOfflineBuffering] one, a REMOVED peer) it stays ConnectionDead.
    /// A dropped frame whose caller was already told `Sent` (`afterSent` present) is counted here, at that site: the
    /// ConnectionDead it yields is indistinguishable from a buffered one to [#countLostAfterSent].
    private WriteOutcome redispatchAfterDeadConnection(PeerState state,
                                                       Message.Wired message,
                                                       PeerState.Expiry expiry,
                                                       Option<DropSite> afterSent) {
        return switch (state.offerOutbound(message, expiry)) {
            case PeerState.OfferOutcome.SendNow(QuicPeerConnection live) -> writeToStream(state.peerId(),
                                                                                          message,
                                                                                          live,
                                                                                          expiry,
                                                                                          afterSent);
            case PeerState.OfferOutcome.Queued(Option<StreamType> evictedLane) -> {
                recordQueued(state, evictedLane);
                yield new WriteOutcome.ConnectionDead(state.peerId());
            }
            case PeerState.OfferOutcome.Dropped ignored -> unbufferedConnectionDead(state.peerId(), message, afterSent);
            case PeerState.OfferOutcome.NotBuffered ignored -> unbufferedConnectionDead(state.peerId(),
                                                                                        message,
                                                                                        afterSent);
        };
    }

    /// A frame the dead-connection path did not put back into the offline buffer is gone: if its caller was told `Sent`
    /// (`afterSent` present) it is counted at that site.
    private WriteOutcome unbufferedConnectionDead(NodeId peerId, Message.Wired message, Option<DropSite> afterSent) {
        afterSent.onPresent(site -> quicMetrics.onDroppedAfterSent(message.streamType(), site, 1));

        return new WriteOutcome.ConnectionDead(peerId);
    }

    private WriteOutcome writeToStream(NodeId peerId, Message.Wired message, QuicPeerConnection connection) {
        return writeToStream(peerId, message, connection, capExpiry(), Option.none());
    }

    /// `expiry` follows the frame through the dead-connection re-dispatch: a frame that loses its connection mid-write
    /// goes back into the offline buffer with the SAME instant its caller stops waiting, never a fresh one (#1996).
    /// `afterSent` is empty for a send whose caller receives this outcome. It names the drop site for a frame whose caller
    /// was already told `Sent` (the offline-buffer drain): such a frame is lost silently to its caller, so a refusal of it
    /// is not counted as a refused send, and a frame the dead-connection path drops without buffering is counted at the site.
    ///
    /// A fast-fail lane that is not writable refuses BEFORE the encode (#2583 P0). Accepted consequence (ruling N2): a frame
    /// whose encode would fail gets `BackpressureRefused` while its lane is unwritable, not `EncodeFailed` with its ERROR
    /// (#492 class), so a codec bug on such a lane surfaces only once the lane is writable again.
    @SuppressWarnings("JBCT-PAT-01")  // Stream selection, lazy serialize, write
    private WriteOutcome writeToStream(NodeId peerId,
                                       Message.Wired message,
                                       QuicPeerConnection connection,
                                       PeerState.Expiry expiry,
                                       Option<DropSite> afterSent) {
        if (!connection.isActive()) {
            // Connection went dead between offerOutbound capture and write. Evict and re-dispatch
            // so the message lands in the offline buffer for the next attach.
            evictStaleConnection(peerId, connection);
            var state = peers.get(peerId);
            // The re-dispatch goes through offerOutbound, which DROPS a NoOfflineBuffering message instead of buffering it
            // (#1973): held for the reattach it would be delivered after the caller was told ConnectionDead means not sent.
            return state == null
                   ? unbufferedConnectionDead(peerId, message, afterSent)
                   : redispatchAfterDeadConnection(state, message, expiry, afterSent);
        }

        var lane = message.streamType();
        var stream = connection.stream(lane).fold(() -> connection.stream(StreamType.CONSENSUS), Option::some);

        if (stream.isEmpty()) {
            // PRIMARY (stream-zombie fix): a CONNECTED+active peer whose data lane is not yet (or no
            // longer) open. The acceptor publishes CONNECTED with ONLY the CONTROL lane and the data
            // lanes register asynchronously as the dialer's preamble frames arrive — a write racing
            // that window otherwise failed "No stream available" on a healthy link, starving SWIM
            // probes / consensus and livelocking the peer at SUSPECT. Instead of failing, lazily
            // (re)open the lane on the live channel and deliver this message once it is up.
            return lazyOpenLaneAndWrite(peerId, message, lane, connection);
        }
        // Sole serialization site: encode only once a writable lane stream is confirmed. A fast-fail lane that is not
        // writable is refused BEFORE the encode: the frame would be refused after it, and under a refusal storm the
        // encode is the cost (#2583 P0). CONSENSUS and DHT retry instead of refusing, so they encode first.
        if (refusesBeforeEncode(lane, stream.unwrap())) {
            var opened = countRefusedWrite(peerId, lane, stream.unwrap());

            return refuseBackpressured(peerId, lane, afterSent, opened);
        }

        return encodeLoudly(message, peerId).fold(_ -> encodeFailedOutcome(peerId, message),
                                                  bytes -> writeIfWritable(stream.unwrap(),
                                                                           bytes,
                                                                           peerId,
                                                                           lane,
                                                                           option(connection),
                                                                           afterSent));
    }

    private static boolean refusesBeforeEncode(StreamType lane, QuicStreamChannel stream) {
        return lane != StreamType.CONSENSUS
               && lane != StreamType.DHT
               && !stream.isWritable();
    }

    /// Encode with the failure made LOUD (the #492 orphaned-codec class): an encode throw previously
    /// ESCAPED the send path — the caller's promise chain died unresolved on synchronous sends, and
    /// periodic broadcast tasks were silently cancelled — producing ZERO log lines across four cloud
    /// runs while every entity forward vanished. One ERROR naming the message class, and a typed
    /// [WriteOutcome.EncodeFailed] the existing non-`Sent` handling already fails fast on.
    private Result<byte[]> encodeLoudly(Message.Wired message, NodeId peerId) {
        return Result.lift(() -> serializer.encode(message))
                     .flatMap(QuicClusterNetwork::nonEmptyFrame)
                     .onFailure(cause -> log.error("Message encode FAILED for {} to {} — message dropped: {}",
                                                   message.getClass().getName(),
                                                   peerId,
                                                   cause.message()));
    }

    /// #1727 (M1) — a zero-length frame is the lane-end marker ([QuicPeerConnection#laneEndFrame]); the
    /// receiver ends the lane on it. A message that encoded to nothing would end the lane mid-stream,
    /// so it is refused here like any other encode failure.
    private static Result<byte[]> nonEmptyFrame(byte[] bytes) {
        return bytes.length == 0
               ? Causes.cause("message encoded to zero bytes — a zero-length frame ends the lane").result()
               : Result.success(bytes);
    }

    /// The single lane data write: accounts it on the owning connection (#1727 supersede-time observation:
    /// unflushed and recent writes) and opens (or extends) the connection's activity kick window (#1727 M2).
    /// The owner is the connection the stream belongs to, not the peer's active one. A stream without an
    /// owner (a fixture) is just written.
    ///
    /// CONTROL-lane writes do not open the kick window: the transport's own 1 s KeepAlive and the kick itself
    /// ride the CONTROL lane, so noting them would keep the kick running forever (measured by v-2023: 9.8
    /// kicks/s on an idle link). Control traffic is covered by that keepalive.
    @Contract
    private ChannelFuture trackedWrite(QuicStreamChannel ch, StreamType messageLane, byte[] bytes) {
        var owner = Option.option(ch.parent()).flatMap(parent -> Option.option(parent.attr(PeerOpenedLaneRouter.PEER_CONNECTION)
                                                                                     .get()));
        // Keyed by the stream actually written: a message falls back to the CONSENSUS stream when its own lane
        // has none, so the message's lane would mis-attribute the write (and the CONTROL exclusion with it).
        var lane = owner.flatMap(connection -> connection.laneOf(ch)).or(messageLane);

        owner.onPresent(connection -> connection.laneWriteStarted(lane));
        var future = ch.writeAndFlush(Unpooled.wrappedBuffer(bytes));

        owner.onPresent(connection -> future.addListener(_ -> connection.laneWriteCompleted(lane)));

        return future;
    }

    /// #1727 (M2) — give the connection its activity kick before it can carry traffic. The frame is the
    /// existing KeepAlive, encoded once; the kick is silenced while blackholed like the keepalive itself.
    @Contract
    private void installActivityKick(QuicPeerConnection connection) {
        Result.lift(() -> serializer.encode(new NetworkMessage.KeepAlive(self.id())))
              .onSuccess(frame -> connection.activityKick(frame,
                                                          () -> blackholed))
              .onFailure(cause -> log.warn("Activity kick not installed for peer {}: {}",
                                           connection.peerId(),
                                           cause.message()));
    }

    private static WriteOutcome encodeFailedOutcome(NodeId peerId, Message.Wired message) {
        return new WriteOutcome.EncodeFailed(peerId,
                                             message.getClass().getName());
    }

    /// PRIMARY stream-zombie heal: serialize the message once, then ask the connection to lazily
    /// (re)open the missing `lane` on its live channel. On success the message is written to the
    /// freshly-opened stream; on failure (no installed opener, or the open could not complete) the
    /// BACKSTOP evicts the connection so the reconciler re-dials cleanly. Reports `Sent`
    /// optimistically (the open + write complete asynchronously on the event loop) — consistent with
    /// the backpressure-retry and offline-buffer conventions, where consensus/SWIM own eventual
    /// delivery via their own retransmit.
    private WriteOutcome lazyOpenLaneAndWrite(NodeId peerId,
                                              Message.Wired message,
                                              StreamType lane,
                                              QuicPeerConnection connection) {
        return encodeLoudly(message, peerId).fold(_ -> encodeFailedOutcome(peerId, message),
                                                  bytes -> admitLaneOpen(peerId, lane, connection, bytes));
    }

    /// #718 — ONE in-flight lazy open per (peer, lane). The heal was firing per outbound message, and
    /// each firing created a stream: the failed opens equalled the `STREAM_LIMIT_ERROR`s exactly
    /// (857==857, 639==639 across two measured runs), so a transiently missing lane was exhausting the
    /// connection's 64-stream credit. Messages arriving inside the open window now ride the open
    /// already in flight instead of starting their own.
    ///
    /// Note what did NOT change: the BACKSTOP stays reachable. A coalesced message is a distinct
    /// admission outcome from a FAILED open, so deduplication never reports "unhealable" and never
    /// suppresses the eviction that a genuinely dead lane still needs.
    private WriteOutcome admitLaneOpen(NodeId peerId, StreamType lane, QuicPeerConnection connection, byte[] bytes) {
        return switch (connection.beginLaneOpen(lane, bytes)) {
            case QuicPeerConnection.LaneOpenAdmission.Started _ -> startLaneOpen(peerId, lane, connection);
            case QuicPeerConnection.LaneOpenAdmission.Coalesced(boolean oldestDropped) -> coalesceOntoInFlightOpen(peerId,
                                                                                                                   lane,
                                                                                                                   oldestDropped);
        };
    }

    /// This caller owns the open: announce the heal once, then drive it. The WARN sits HERE rather
    /// than at the write site so its volume is one line per open cycle, not one per message.
    private WriteOutcome startLaneOpen(NodeId peerId, StreamType lane, QuicPeerConnection connection) {
        quicMetrics.onStreamZombieLazyOpen();
        log.warn("No {} stream for CONNECTED peer {} — lazily (re)opening the lane (stream-zombie heal)", lane, peerId);

        return openLaneAndDeliver(peerId, lane, connection);
    }

    /// The message joined an open already in flight. Reported as optimistically `Sent`, consistent
    /// with the owning open's own return: the bytes are queued on the connection and are written when
    /// that open completes.
    private WriteOutcome coalesceOntoInFlightOpen(NodeId peerId, StreamType lane, boolean oldestDropped) {
        quicMetrics.onStreamZombieLazyOpenCoalesced();

        return oldestDropped
               ? droppedOldestPendingLaneWrite(peerId, lane)
               : new WriteOutcome.Sent(peerId);
    }

    /// Pending-queue overflow inside one open window. Counted always, logged at DEBUG — the same
    /// split `dispatchToPeer` uses for the offline buffer's drop-oldest, and deliberately not a WARN:
    /// this path exists because an unbounded WARN on a hot send path is what #718 is about.
    private WriteOutcome droppedOldestPendingLaneWrite(NodeId peerId, StreamType lane) {
        quicMetrics.onStreamZombieLazyOpenDrop();
        quicMetrics.onDroppedAfterSent(lane, DropSite.LANE_OPEN_OLDEST, 1);
        log.debug("Pending {} writes for peer {} at capacity while the lane open is in flight — dropped the oldest",
                  lane,
                  peerId);

        return new WriteOutcome.Sent(peerId);
    }

    private WriteOutcome openLaneAndDeliver(NodeId peerId, StreamType lane, QuicPeerConnection connection) {
        connection.openLane(lane, opened -> onLaneOpened(peerId, lane, connection, opened));

        return new WriteOutcome.Sent(peerId);
    }

    /// Lazy-open callback: write every message that waited on this open to the freshly-opened stream,
    /// or engage the BACKSTOP when the open could not heal the lane. The marker is released on BOTH
    /// outcomes — a leak here would make the lane unhealable for the rest of the connection's life.
    /// Only an open that succeeded makes the lane ready (#4801): after a failed one a stopped drain would open it again at once.
    private void onLaneOpened(NodeId peerId,
                              StreamType lane,
                              QuicPeerConnection connection,
                              Option<QuicStreamChannel> opened) {
        var pending = connection.completeLaneOpen(lane);

        opened.onPresent(stream -> writeLaneOpened(stream, pending, peerId, lane))
              .onPresent(_ -> connection.laneReady())
              .onEmpty(() -> laneOpenFailed(peerId, lane, connection, pending));
    }

    /// #1578 — a lane open fails when its connection is dead. If that connection is still the bound
    /// one, the link is a zombie and the BACKSTOP evicts it. If it was REPLACED (the losing side of a
    /// duplicate dial, closed while writes captured it), evicting would tear down the survivor: the
    /// waiting messages go to the lane on the bound connection instead, or are reported as dropped.
    private void laneOpenFailed(NodeId peerId, StreamType lane, QuicPeerConnection connection, List<byte[]> pending) {
        boundConnection(peerId).filter(bound -> bound != connection)
                       .onPresent(bound -> resendOnBoundConnection(peerId, lane, bound, pending))
                       .onEmpty(() -> backstopDropsPending(peerId, lane, connection, pending));
    }

    /// The pending messages of a lane whose open failed on the bound connection are never written: the backstop evicts
    /// the connection (or is suppressed by its grace window) and nothing re-sends them (D8).
    @Contract
    private void backstopDropsPending(NodeId peerId,
                                      StreamType lane,
                                      QuicPeerConnection connection,
                                      List<byte[]> pending) {
        quicMetrics.onDroppedAfterSent(lane, DropSite.BACKSTOP_EVICTION, pending.size());
        backstopUnhealableStream(peerId, connection);
    }

    private Option<QuicPeerConnection> boundConnection(NodeId peerId) {
        return Option.option(peers.get(peerId)).flatMap(PeerState::activeConnection);
    }

    /// #4801: a bound link whose dialer has not taken it is not written to either; the frames are reported as dropped.
    private void resendOnBoundConnection(NodeId peerId,
                                         StreamType lane,
                                         QuicPeerConnection bound,
                                         List<byte[]> pending) {
        if (pending.isEmpty()) {
            return;
        }

        laneStream(bound, lane).filter(stream -> stream.isActive() && !bound.awaitsPeerFrame())
                  .onPresent(stream -> pending.forEach(bytes -> resendOnKeptStream(stream, bytes, peerId, lane)))
                  .onEmpty(() -> warnPendingDropped(peerId,
                                                    lane,
                                                    pending.size()));
    }

    private void warnPendingDropped(NodeId peerId, StreamType lane, int count) {
        quicMetrics.onWriteFailure();
        quicMetrics.onDroppedAfterSent(lane, DropSite.REPLACED_CONNECTION, count);
        log.warn("Lane open for {} on a replaced connection to peer {} failed and the bound connection has no {} stream to write to yet — {} pending message(s) dropped",
                 lane,
                 peerId,
                 lane,
                 count);
    }

    @Contract
    private void writeLaneOpened(QuicStreamChannel stream, List<byte[]> pending, NodeId peerId, StreamType lane) {
        pending.forEach(bytes -> writePendingLaneMessage(stream, bytes, peerId, lane));
    }

    @Contract
    private void writePendingLaneMessage(QuicStreamChannel stream, byte[] bytes, NodeId peerId, StreamType lane) {
        countLostAfterSent(lane,
                           DropSite.PENDING_LANE_WRITE,
                           writeIfWritable(stream,
                                           bytes,
                                           peerId,
                                           lane,
                                           Option.none(),
                                           Option.some(DropSite.PENDING_LANE_WRITE)));
    }

    /// A frame the caller was told `Sent` whose later write came back as anything but a write or a held frame is lost:
    /// count it at `site`. `ConnectionDead` is excluded: either the frame went back into the offline buffer, where D5 and
    /// D11 account for it, or it was not buffered and [#unbufferedConnectionDead] already counted it at `site`.
    @Contract
    private void countLostAfterSent(StreamType lane, DropSite site, WriteOutcome outcome) {
        if (! (outcome instanceof WriteOutcome.Sent) && !(outcome instanceof WriteOutcome.ConnectionDead)) {
            quicMetrics.onDroppedAfterSent(lane, site, 1);
        }
    }

    /// BACKSTOP: a write found a CONNECTED peer with no usable stream AND the lazy open could not
    /// heal it — a transport-integrity violation. Treat it as a dead link: evict the connection (the
    /// existing event-driven eviction) so the reconciler re-dials cleanly, converting a residual
    /// zombie into a self-healing blip instead of a probe-ack livelock. Bounded against flap loops by
    /// the per-peer reconnect backoff grace window (`backoffAllowsReconnect`): at most one eviction
    /// per grace window per peer. Logged at WARN with the running eviction counter.
    @Contract
    private void backstopUnhealableStream(NodeId peerId, QuicPeerConnection connection) {
        if (!backoffAllowsReconnect(peerId)) {
            log.warn("No usable stream for CONNECTED peer {} and lazy open failed — eviction suppressed by backoff grace window",
                     peerId);

            return;
        }

        quicMetrics.onStreamZombieEviction();
        log.warn("No usable stream for CONNECTED peer {} and lazy open failed — evicting for clean re-dial "
                + "(stream-zombie BACKSTOP, evictions={})",
                 peerId,
                 quicMetrics.streamZombieEvictionCount());
        evictStaleConnection(peerId, connection);
    }

    /// `resendVia` is the connection whose lane a failed write may be re-sent on (see
    /// [#onLaneWriteResult]); empty where the caller already writes to the stream the lane resolves to.
    /// `afterSent` is as in `writeToStream`: present for a frame whose caller was already told `Sent`.
    private WriteOutcome writeIfWritable(QuicStreamChannel ch,
                                         byte[] bytes,
                                         NodeId peerId,
                                         StreamType streamType,
                                         Option<QuicPeerConnection> resendVia,
                                         Option<DropSite> afterSent) {
        if (keepsSendOrderUnderBackpressure(ch, streamType)) {
            return writeInOrder(ch, bytes, peerId, streamType, resendVia);
        }

        if (ch.isWritable()) {
            writeDirect(ch, bytes, peerId, streamType, resendVia);

            return new WriteOutcome.Sent(peerId);
        }
        // Backpressure: channel is at netty's high-watermark. Three divergent policies by stream:
        //
        //  - CONSENSUS: NEVER silently drop. A burst of consensus commands (deploy → ACTIVATE)
        //    backpressures the consensus stream; the old silent-drop relied on "Rabia/SWIM will
        //    retransmit", but retransmits hit the same backpressure and ALSO dropped, denying
        //    quorum until the 30s cluster.apply timeout. We now hold the send in the stream's
        //    LaneBacklog (#3168: in send order), drained on SharedScheduler — never blocking the
        //    event loop or submit thread — and report Sent optimistically (mirrors the offline-buffer
        //    Queued→Sent pattern; consensus callers send/broadcast are fire-and-forget).
        //  - DHT: gated by channel liveness. A DHT GetResponse (64KB block) to a LIVE-but-
        //    momentarily-backpressured reader was being fast-failed, dropping a good response so
        //    blocks never reached read-quorum → 30s operationTimeout. When the channel is ACTIVE
        //    the peer is alive and just transiently backpressured: hold it the same way
        //    so the response is delivered when writability returns (the QuorumCollector
        //    waits on the real response). When the channel is INACTIVE the replica is genuinely
        //    dead: STILL refuse so the DHT QuorumCollector fast-fails (no 30s stall on a dead
        //    replica). See aether/docs/specs/dht-resilience-spec.md.
        //  - Everything else (KV / METRICS / INVOKE / FORWARD / CONTROL / SYNC): UNCHANGED
        //    fast-fail BackpressureRefused.
        // Backpressure entry: name the lane so a stalled stream is identifiable in the logs.
        // One WARN per backpressure entry, not per write (#2580); per-write and per-retry logging stay at debug.
        var opened = countRefusedWrite(peerId, streamType, ch);

        return refuseBackpressured(peerId, streamType, afterSent, opened);
    }

    /// CONSENSUS, and DHT while its channel is live, hold a backpressured frame instead of refusing it (see the policy
    /// list in [#writeIfWritable]); those frames keep their send order through [LaneBacklog].
    private static boolean keepsSendOrderUnderBackpressure(QuicStreamChannel ch, StreamType streamType) {
        return streamType == StreamType.CONSENSUS || (streamType == StreamType.DHT && ch.isActive());
    }

    private void writeDirect(QuicStreamChannel ch,
                             byte[] bytes,
                             NodeId peerId,
                             StreamType streamType,
                             Option<QuicPeerConnection> resendVia) {
        quicMetrics.onMessageSent();
        quicMetrics.onBytesSent(bytes.length);
        trackedWrite(ch, streamType, bytes).addListener(future -> onLaneWriteResult(future,
                                                                                    ch,
                                                                                    bytes,
                                                                                    peerId,
                                                                                    streamType,
                                                                                    resendVia));
    }

    /// #3168 — one decision per frame. While no frame is held for the stream, a writable stream takes the frame at once
    /// and an unwritable one starts a [LaneBacklog] for it; once a backlog exists the frame joins it, and only the
    /// backlog's drain writes held frames, head first. So a frame never overtakes one sent before it on the same stream
    /// (the guarantee and its limits are stated on [LaneBacklog]). Reports `Sent` optimistically for a held frame, as the
    /// per-frame retry did: the drain, and the layer above's retransmit, own delivery.
    private WriteOutcome writeInOrder(QuicStreamChannel ch,
                                      byte[] bytes,
                                      NodeId peerId,
                                      StreamType streamType,
                                      Option<QuicPeerConnection> resendVia) {
        if (isPeerRemoved(peerId) && !ch.isWritable()) {
            quicMetrics.onDroppedAfterSent(streamType, DropSite.REMOVED_AT_RETRY, 1);
            log.debug("{} write to {} dropped: peer is REMOVED (terminal) — not held", streamType, peerId);

            return new WriteOutcome.Sent(peerId);
        }

        return option(laneBacklogs.get(ch)).fold(() -> writeOrHold(ch, bytes, peerId, streamType, resendVia),
                                                 backlog -> hold(backlog,
                                                                 ch,
                                                                 HeldFrame.heldFrame(bytes,
                                                                                     peerId,
                                                                                     streamType,
                                                                                     resendVia),
                                                                 !ch.isWritable()));
    }

    /// No frame is held for the stream: a writable stream takes the frame now, so a stream that never sees backpressure
    /// never gets a backlog. An unwritable one gets a backlog that is published before the frame joins it, so a
    /// concurrent writer finds it and queues behind; of two such writers, the one whose backlog lost the race joins the
    /// winner's.
    private WriteOutcome writeOrHold(QuicStreamChannel ch,
                                     byte[] bytes,
                                     NodeId peerId,
                                     StreamType streamType,
                                     Option<QuicPeerConnection> resendVia) {
        if (ch.isWritable()) {
            writeDirect(ch, bytes, peerId, streamType, resendVia);

            return new WriteOutcome.Sent(peerId);
        }

        var fresh = new LaneBacklog<HeldFrame>(peerId, QuicClusterNetwork::slotOf);
        var backlog = option(laneBacklogs.putIfAbsent(ch, fresh)).or(fresh);

        return hold(backlog, ch, HeldFrame.heldFrame(bytes, peerId, streamType, resendVia), true);
    }

    /// The frame's lane enters the pressure count under the backlog lock ([LaneBacklog#admit]), so the drain, which
    /// leaves it frame by frame under the same lock, can never count a frame out before it was counted in.
    /// `unwritable`: this frame found the stream unwritable, so it counts toward the (peer, lane) backpressure episode
    /// (#2580). A frame held only because frames are held ahead of it on a writable stream does not: its entry WARN would
    /// say `isWritable=false` about a writable stream. #3313: the backlog counts the frame into its lane's slot, and
    /// the callback counts the episode, under the same lock, so a drain cannot write the frame, and settle its lane,
    /// before either exists.
    ///
    /// #3313 C6: the evaluation reads (a) from the backlogs tagged with the episode's peer ([#holdsFrameOf]), so a
    /// backlog holds frames of its own peer only. A stream belongs to one connection and a connection to one peer, so a
    /// frame of another peer cannot reach here; one that does is refused ([#refuseForeignFrame]), never held where its
    /// episode would not see it.
    private WriteOutcome hold(LaneBacklog<HeldFrame> backlog,
                              QuicStreamChannel ch,
                              HeldFrame frame,
                              boolean unwritable) {
        return backlog.peer()
                      .equals(frame.peerId())
               ? admitHeld(backlog, ch, frame, unwritable)
               : refuseForeignFrame(backlog, frame);
    }

    private WriteOutcome admitHeld(LaneBacklog<HeldFrame> backlog,
                                   QuicStreamChannel ch,
                                   HeldFrame frame,
                                   boolean unwritable) {
        return switch (backlog.admit(frame, held -> countHeld(held, ch, unwritable))) {
            case HELD_FIRST -> holdAndDrain(backlog, ch, frame);
            case HELD_BEHIND -> new WriteOutcome.Sent(frame.peerId());
            case RETIRED -> retiredBacklogRewrite(backlog, ch, frame);
        };
    }

    /// #3313 C6: a frame whose peer is not its stream's backlog's peer is a defect of the stream lookup. It fails loudly
    /// where assertions are enabled (tests); otherwise it is counted lost as a failed write (D4) and logged, and the
    /// layer above's retransmit owns it, as for any failed write: holding it would let its episode end while it is held.
    private WriteOutcome refuseForeignFrame(LaneBacklog<HeldFrame> backlog, HeldFrame frame) {
        assert false : "a frame to " + frame.peerId() + " reached the backlog of " + backlog.peer();
        quicMetrics.onDroppedAfterSent(frame.lane(), DropSite.WRITE_FAILED, 1);
        log.error("{} frame to {} refused: its stream's backlog belongs to peer {}",
                  frame.lane(),
                  frame.peerId(),
                  backlog.peer());

        return new WriteOutcome.Sent(frame.peerId());
    }

    private WriteOutcome retiredBacklogRewrite(LaneBacklog<HeldFrame> backlog, QuicStreamChannel ch, HeldFrame frame) {
        laneBacklogs.remove(ch, backlog);

        return writeInOrder(ch, frame.bytes(), frame.peerId(), frame.lane(), frame.resendVia());
    }

    private WriteOutcome holdAndDrain(LaneBacklog<HeldFrame> backlog, QuicStreamChannel ch, HeldFrame frame) {
        drainTick(backlog, ch, frame.peerId());

        return new WriteOutcome.Sent(frame.peerId());
    }

    /// Runs under the backlog lock, from [LaneBacklog#admit], after the backlog counted the frame into its lane's slot.
    /// The pressure count (#3293) is taken first; everything after it (the test hook, the episode count under the peer's
    /// monitor, the retry metric, the debug line) is one lift, so nothing this callback runs can throw out of `admit`:
    /// a throw there would skip [#hold]'s drain start and strand a HELD_FIRST frame with no drainer (#3313 C1).
    /// Recovery FER (degrade forward): a fault costs that frame's episode count, metric or line, never its drain; the
    /// frame is still in its lane's slot, so the episode model's facts are untouched, and the fault is logged best effort.
    @Contract
    private void countHeld(HeldFrame frame, QuicStreamChannel ch, boolean unwritable) {
        beginRetry(frame.lane());
        Result.lift(() -> countHeldAfterRetry(frame, ch, unwritable)).onFailure(cause -> warnHeldCountFault(frame, cause));
    }

    @Contract
    private void countHeldAfterRetry(HeldFrame frame, QuicStreamChannel ch, boolean unwritable) {
        if (unwritable) {
            beforeHeldEpisodeCount.accept(frame.lane());
            countHeldEpisode(frame, ch);
        }

        quicMetrics.onBackpressureRetry();
        log.debug("{} channel to {} not writable or frames held ahead — holding in send order (not dropping)",
                  frame.lane(),
                  frame.peerId());
    }

    /// A held frame that found its stream unwritable counts toward its lane's episode. No evaluation follows: (a) is
    /// true at this moment (the frame is in its lane's slot), so the frame's own exit is the trigger (T-a).
    @Contract
    private void countHeldEpisode(HeldFrame frame, QuicStreamChannel ch) {
        synchronized (episodeMonitor(frame.peerId())) {
            var _ = countBackpressuredWrite(frame.peerId(), frame.lane(), ch);
        }
    }

    @Contract
    private void warnHeldCountFault(HeldFrame frame, Cause cause) {
        bestEffort(() -> log.warn("Counting a held {} frame to {} failed; the frame stays held and drains: {}",
                                  frame.lane(),
                                  frame.peerId(),
                                  cause.message()));
    }

    /// #3313: a log line or a metric is best effort and cannot change the episode model's facts, whatever it throws
    /// (memo3314 §5: "lines are best effort"). Recovery FER (degrade forward): the line or the metric is lost and the
    /// caller's next step still runs; the loss is not logged, since the logger is what may have failed.
    @Contract
    private static void bestEffort(Runnable step) {
        var _ = Result.lift(step::run);
    }

    /// One pass of a stream's drain: on the holding caller's thread for the first held frame, then once per retry
    /// interval on the scheduler until the backlog retires. A REMOVED peer or a closed stream ends it at once and
    /// discards what is held (a closed stream never turns writable again, and its entry must not outlive it). Otherwise
    /// the pass writes held frames head first while the stream takes them, then discards the head frames held for
    /// [#heldFrameBudgetNanos] or longer, the per-frame budget of the retry this replaced. So a held frame waits at most
    /// one budget (plus one interval), and a stream holds at most the frames sent to it within that time, however slowly
    /// the peer drains: progress on older frames never extends a newer frame's wait, nor the reverse.
    ///
    /// A throw out of the pass (a counter, a log call, the stream's own writability check) would leave the backlog with no
    /// drainer: nothing reschedules it, later frames are held behind it for good and the pressure count never returns to
    /// zero. Recovery is FER (degrade forward): the backlog is abandoned through [#abandonBacklog], so every held frame
    /// is counted lost once and leaves the pressure count, and the fault is logged once; the callers were told `Sent`
    /// and the layer above's retransmit owns the frames, as for any lost frame. The next write starts a fresh backlog.
    @Contract
    private void drainTick(LaneBacklog<HeldFrame> backlog, QuicStreamChannel ch, NodeId peerId) {
        Result.lift(() -> drainPass(backlog, ch, peerId)).onFailure(cause -> abandonAfterDrainFault(backlog,
                                                                                                    ch,
                                                                                                    peerId,
                                                                                                    cause));
    }

    @Contract
    private void abandonAfterDrainFault(LaneBacklog<HeldFrame> backlog,
                                        QuicStreamChannel ch,
                                        NodeId peerId,
                                        Cause fault) {
        // #3313: abandon first, then the line, best effort: a throwing logger must not strand the backlog undrained.
        abandonBacklog(backlog,
                       ch,
                       Causes.cause("drain pass to " + peerId + " failed: " + fault.message()));
        bestEffort(() -> log.warn("Drain pass for peer {} failed — backlog abandoned, held frames counted lost: {}",
                                  peerId,
                                  fault.message()));
    }

    @Contract
    private void drainPass(LaneBacklog<HeldFrame> backlog, QuicStreamChannel ch, NodeId peerId) {
        if (isPeerRemoved(peerId)) {
            abandonBacklog(backlog, ch, Causes.cause("stream dropped: peer " + peerId + " is REMOVED (terminal)"));

            return;
        }

        if (!ch.isActive()) {
            abandonBacklog(backlog, ch, Causes.cause("stream to " + peerId + " closed with frames held"));

            return;
        }

        var now = System.nanoTime();
        var budget = heldFrameBudgetNanos();
        var expired = Causes.cause("frame to " + peerId + " held longer than its retry budget");
        var retired = backlog.drain(frame -> now - frame.heldAtNanos() >= budget,
                                    frame -> giveUpHeld(backlog, frame, expired),
                                    () -> ch.isActive() && ch.isWritable(),
                                    frame -> writeHeld(backlog, ch, frame));
        // #3313 T-a: no closer run here. Every frame left this pass through writeHeld or giveUpHeld, each of which settles
        // the peer's episodes once its frame left its lane's slot and emptied it; retiring removes no frame, so a run
        // here could end nothing those runs did not.
        if (retired) {
            laneBacklogs.remove(ch, backlog);
        } else {
            var _ = SharedScheduler.schedule(() -> drainTick(backlog, ch, peerId), tuning.consensusRetryInterval());
        }
    }

    /// The per-frame budget of the backpressure retry this backlog replaced: attempts x interval (default 200 x 25 ms).
    private long heldFrameBudgetNanos() {
        return tuning.consensusRetryAttempts() * tuning.consensusRetryInterval()
                                                       .nanos();
    }

    /// #3313 T-a: each abandoned frame settles the peer's episodes as it leaves ([#giveUpHeld]), so no closer run
    /// follows the abandon: it would find nothing the last frame's run did not. [LaneBacklog#discardAll] takes every
    /// frame out before the first callback, so every slot reads zero when the callbacks run.
    @Contract
    private void abandonBacklog(LaneBacklog<HeldFrame> backlog, QuicStreamChannel ch, Cause cause) {
        backlog.discardAll(frame -> giveUpHeld(backlog, frame, cause));
        laneBacklogs.remove(ch, backlog);
    }

    /// D3: a held frame, already reported `Sent`, is given up: it leaves the pressure count of its OWN lane (a DHT frame
    /// can share the CONSENSUS stream) and is counted lost, one per frame. The pressure count is released LAST: it is the
    /// observable that "the give-up finished" (#3293), so the count, the WARN and the episode settle (#3313: the frame
    /// has already left the backlog and its lane's slot) must already be done when it reaches zero. The metric and the
    /// WARN are best effort ([#bestEffort]): whatever they throw, the settle and the release still run.
    @Contract
    private void giveUpHeld(LaneBacklog<HeldFrame> backlog, HeldFrame frame, Cause cause) {
        bestEffort(() -> countGivenUp(frame, cause));
        settleIfLaneEmptied(backlog, frame);
        endRetry(frame.lane());
    }

    @Contract
    private void countGivenUp(HeldFrame frame, Cause cause) {
        quicMetrics.onDroppedAfterSent(frame.lane(), DropSite.RETRY_GAVE_UP, 1);
        warnRetryGaveUp(frame.peerId(), frame.lane(), cause);
    }

    /// A held frame leaves the backlog through the stream: it has already left its lane's slot; it settles the peer's
    /// backpressure episodes (#3313 T-a: its lane's ends here if no frame of the lane is held in any backlog and (b) is
    /// false), leaves its own lane's pressure count, and keeps the #1578 resend-once its direct write would have had
    /// (`resendVia`).
    @Contract
    private void writeHeld(LaneBacklog<HeldFrame> backlog, QuicStreamChannel ch, HeldFrame frame) {
        settleIfLaneEmptied(backlog, frame);
        endRetry(frame.lane());
        writeFrame(ch, frame.bytes(), frame.peerId(), frame.lane(), frame.resendVia());
    }

    /// #3313 T-a: a held frame left `backlog` (written, given up or abandoned). Runs the closer only when that frame
    /// emptied its OWN lane's slot in this backlog: while the slot is above zero, (a) is true and the lane's next frame
    /// to leave runs it. Not a stored decision: the slot is read at this instant. Cannot throw ([#settle]), so the
    /// caller's pressure-count release always follows.
    @Contract
    private void settleIfLaneEmptied(LaneBacklog<HeldFrame> backlog, HeldFrame frame) {
        if (backlog.heldOf(laneIndexOf(frame.lane())) == 0) {
            settle(frame.peerId());
        }
    }

    /// Runs inside a drain pass, under the backlog lock, after the frame left the held queue. A throw escaping here
    /// would end the drain with frames still held, and every later frame on the stream would be held behind them for
    /// good. Recovery is FER (degrade forward): the one frame is counted lost as a failed write (D4) and the drain goes on
    /// with the next; the caller was told `Sent` and the layer above's retransmit owns it, as for any failed write.
    @Contract
    private void writeFrame(QuicStreamChannel ch,
                            byte[] bytes,
                            NodeId peerId,
                            StreamType streamType,
                            Option<QuicPeerConnection> resendVia) {
        quicMetrics.onMessageSent();
        quicMetrics.onBytesSent(bytes.length);
        Result.lift(() -> trackedWrite(ch, streamType, bytes))
              .onSuccess(future -> future.addListener(result -> onLaneWriteResult(result,
                                                                                  ch,
                                                                                  bytes,
                                                                                  peerId,
                                                                                  streamType,
                                                                                  resendVia)))
              .onFailure(cause -> heldWriteThrew(peerId, streamType, cause));
    }

    @Contract
    private void heldWriteThrew(NodeId peerId, StreamType streamType, Cause cause) {
        quicMetrics.onWriteFailure();
        quicMetrics.onDroppedAfterSent(streamType, DropSite.WRITE_FAILED, 1);
        log.error("Failed to write a held frame to peer {} on stream {}: {}", peerId, streamType, cause.message());
    }

    /// Runs under the peer's episode monitor ([#episodeMonitor]). Counts the write into the lane's open episode, or opens
    /// one with its entry WARN, and records `ch` as the stream the lane's latest counted write found unwritable
    /// (condition (b)). True when this write opened the episode, i.e. its entry WARN was just logged. A held frame is
    /// counted through [#countHeld]; a refused write through [#countRefusedWrite].
    ///
    /// #3313: backpressure is a state of a LIVE stream. A write that finds its stream gone (closed, inactive) neither
    /// opens nor counts an episode: its refusal is already counted by the drop metrics, and an episode opened there would
    /// be ended by the closer at once ((b) is false for an inactive stream), logging an entry WARN and a summary per write.
    /// A stream dying between this read and the count opens one episode that the next closer run ends: one pair of lines
    /// per death, not per write.
    private boolean countBackpressuredWrite(NodeId peerId, StreamType streamType, QuicStreamChannel ch) {
        return ch.isActive() && countOnLiveStream(peerId, streamType, ch);
    }

    private boolean countOnLiveStream(NodeId peerId, StreamType streamType, QuicStreamChannel ch) {
        var lane = new BackpressureLane(peerId, streamType);
        var counted = option(backpressureEpisodes.get(lane)).or(() -> openBackpressureEpisode(lane, ch)).countedOn(ch);

        backpressureEpisodes.put(lane, counted);
        var writes = counted.writes().get();

        bestEffort(() -> log.debug("Backpressure on peer {} lane {}: write {} of this episode",
                                   peerId,
                                   streamType,
                                   writes));

        return writes == 1;
    }

    /// #3313 T-f: a refused write holds no frame, so no frame exit would run the closer for it. It counts and then runs
    /// the closer once, in ONE critical section of the peer's monitor, so the closer reads the stream's writability after
    /// the count: a stream that turned writable between the refusal's writability read and the count ends the episode
    /// here, and one that turns writable later delivers its writability event (T-c), whose closer run waits for this
    /// monitor and then sees the episode.
    private boolean countRefusedWrite(NodeId peerId, StreamType streamType, QuicStreamChannel ch) {
        synchronized (episodeMonitor(peerId)) {
            var opened = countBackpressuredWrite(peerId, streamType, ch);

            settleUnderMonitor(peerId, false);

            return opened;
        }
    }

    /// The entry WARN is best effort (#3313 C2): whatever it throws, the episode record is still built and counted.
    private BackpressureEpisode openBackpressureEpisode(BackpressureLane lane, QuicStreamChannel ch) {
        bestEffort(() -> log.warn("Backpressure on peer {} lane {} (isWritable=false): entered; further writes are counted until it clears",
                                  lane.peerId(),
                                  lane.streamType()));

        return BackpressureEpisode.backpressureEpisode(System.nanoTime(), new AtomicLong(), ch);
    }

    /// The slot of a held frame in its [LaneBacklog]: its OWN lane (a DHT frame can be held on the CONSENSUS stream).
    private static int slotOf(HeldFrame frame) {
        return laneIndexOf(frame.lane());
    }

    /// The [LaneBacklog#heldOf] slot of a lane.
    private static int laneIndexOf(StreamType lane) {
        return lane.ordinal();
    }

    private Object episodeMonitor(NodeId peerId) {
        return episodeMonitors[Math.floorMod(peerId.hashCode(), EPISODE_MONITOR_STRIPES)];
    }

    /// #3313 T-c, T-d: runs the closer for `peerId` under its episode monitor.
    @Contract
    private void settle(NodeId peerId) {
        synchronized (episodeMonitor(peerId)) {
            settleUnderMonitor(peerId, false);
        }
    }

    /// #3313 T-e: the peer's bound channel closed or the peer departed, so every stream of its episodes is gone and (b)
    /// is false without reading a stream (a departed peer the transport holds no state for is not REMOVED, and a stream
    /// of the closed connection may not report inactive yet when the close listener runs). An episode whose lane still holds a frame
    /// stays open until the drain gives that frame up (it finds the stream closed or the peer REMOVED) and settles.
    @Contract
    private void settlePeerGone(NodeId peerId) {
        synchronized (episodeMonitor(peerId)) {
            settleUnderMonitor(peerId, true);
        }
    }

    /// #3313 — the one closer. Runs under `peerId`'s episode monitor. Re-evaluates every open episode of the peer and
    /// ends each for which (b) the stream of its latest counted write is not both active and unwritable (a REMOVED or
    /// gone peer makes (b) false without reading the stream) and (a) no frame of its (peer, lane) is held in any backlog
    /// of the peer ([#holdsFrameOf]), each with one INFO summary. (b) is read first, so (a) is read only for an episode
    /// whose stream no longer refuses. Run by exactly five triggers: a held frame leaving its backlog, written, given up
    /// or abandoned, when it emptied its lane's slot there (T-a, [#settleIfLaneEmptied]); a lane stream's writability
    /// event (T-c) and inactive event (T-d), both through [#onLaneStreamEvent]; the peer's channel close or departure
    /// (T-e, [#settlePeerGone]); and a refused write after it counted (T-f, [#countRefusedWrite]). A successful write is
    /// not one: a writable stream delivers its writability event.
    ///
    /// Mutual exclusion with opening: every count of the peer runs under the same monitor, so no count joins while this
    /// reads, and the writability of the stream is read inside the same critical section as the count it is judged
    /// against. (a) is read lock-free from the backlogs' slots, which change with their queues, before any callback
    /// sees the frame: nothing under the monitor takes a backlog lock. An evaluation that reads a slot just before a
    /// concurrent admit can end the episode; a frame that found its stream unwritable then reopens it (one cleared and
    /// one entered line), a frame held only behind others on a writable stream does not (as before #3313).
    ///
    /// The summary is logged under the monitor and before `remove`: the open-count read ([#openBackpressureEpisodesForTests],
    /// the map's size) sees the entry until `remove` returns. The summary is best effort: a throwing logger loses the
    /// line, never the `remove`. No line is logged under a map bin lock: the map is never written through `compute`.
    ///
    /// A throw while evaluating ONE episode (its stream's writability check) is contained to that episode, recovery FER
    /// (degrade forward): one best-effort WARN, that episode stays open for the closer's next trigger, and the peer's
    /// other episodes are still settled. Nothing here throws to the caller, so a T-a caller's pressure-count release
    /// always follows (#3293).
    @Contract
    private void settleUnderMonitor(NodeId peerId, boolean peerGone) {
        var removed = peerGone || isPeerRemoved(peerId);

        Stream.of(StreamType.values()).forEach(streamType -> settleLane(new BackpressureLane(peerId, streamType),
                                                                        removed));
    }

    @Contract
    private void settleLane(BackpressureLane lane, boolean removed) {
        Result.lift(() -> endIfSettled(lane, removed)).onFailure(cause -> warnLeftOpen(lane, cause));
    }

    private Unit endIfSettled(BackpressureLane lane, boolean removed) {
        return option(backpressureEpisodes.get(lane)).filter(open -> isSettled(lane, open, removed))
                     .map(open -> endEpisode(lane, open))
                     .or(unit());
    }

    private boolean isSettled(BackpressureLane lane, BackpressureEpisode open, boolean removed) {
        return (removed || !isActiveAndUnwritable(open.latestUnwritable())) && !holdsFrameOf(lane);
    }

    /// Condition (a): some backlog of the lane's peer holds a frame of the lane. One lock-free slot read per live
    /// backlog ([#laneBacklogs] is keyed by stream, not by peer). A backlog is published before its first frame joins it
    /// and removed only once empty, so the weakly consistent iteration finds every backlog that holds a frame, except
    /// one published after the iteration started, whose frame's own count keeps or reopens the episode.
    private boolean holdsFrameOf(BackpressureLane lane) {
        var slot = laneIndexOf(lane.streamType());

        return laneBacklogs.values()
                           .stream()
                           .anyMatch(backlog -> backlog.peer()
                                                       .equals(lane.peerId()) && backlog.heldOf(slot) > 0);
    }

    private static boolean isActiveAndUnwritable(QuicStreamChannel stream) {
        return stream.isActive() && !stream.isWritable();
    }

    private Unit endEpisode(BackpressureLane lane, BackpressureEpisode open) {
        bestEffort(() -> log.info("Backpressure on peer {} lane {} cleared: {} write(s) found it unwritable over {} ms",
                                  lane.peerId(),
                                  lane.streamType(),
                                  open.writes().get(),
                                  TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - open.startedNanos())));
        var _ = backpressureEpisodes.remove(lane);

        return unit();
    }

    @Contract
    private void warnLeftOpen(BackpressureLane lane, Cause cause) {
        bestEffort(() -> log.warn("Backpressure on peer {} lane {} left open: ending it failed: {}",
                                  lane.peerId(),
                                  lane.streamType(),
                                  cause.message()));
    }

    /// #3313 T-c and T-d — a lane stream's writability event and its inactive event, wired at every handler construction
    /// through [PeerOpenedLaneRouter#dataHandler] (the server and client get it as their
    /// [QuicLaneDataHandler.BackpressureSettler]). It runs the closer for the stream's peer: the end of an episode whose
    /// stream turned writable or died must not wait for a write (netty-quic fires no writability event when a stream
    /// closes, so a stream dying while its connection lives reaches the closer only through its inactive event).
    @Contract
    void onLaneStreamEvent(NodeId peerId, QuicStreamChannel stream) {
        settle(peerId);
        writabilityEventObserver.accept(stream);
    }

    /// The settler the server and client are built with: what a lane stream's writability and inactive events run.
    /// Package-private so a test can drive the events through the same settler a production construction receives.
    QuicLaneDataHandler.BackpressureSettler backpressureSettler() {
        return this::onLaneStreamEvent;
    }

    /// Package-private test seam: the number of open backpressure episodes, so tests can show an entry is gone.
    int openBackpressureEpisodesForTests() {
        return backpressureEpisodes.size();
    }

    /// Package-private test seam (#2583 P0): the entries of both loss-WARN gates (refusal and retry give-up), so tests
    /// can show a departed peer leaves none behind.
    int lossWarnGateEntriesForTests() {
        return lastRefusalWarnNanos.size() + lastGiveUpWarnNanos.size();
    }

    /// Package-private test seam — drives `writeIfWritable` directly so regression tests can
    /// assert the per-stream backpressure branch (CONSENSUS retry vs. fast-fail refusal)
    /// without standing up a full QUIC handshake.
    WriteOutcome writeIfWritableForTest(QuicStreamChannel ch, byte[] bytes, NodeId peerId, StreamType streamType) {
        return writeIfWritable(ch, bytes, peerId, streamType, Option.none(), Option.none());
    }

    /// Package-private test seam (#3168) -- as [#writeIfWritableForTest(QuicStreamChannel, byte\[\], NodeId, StreamType)],
    /// with the connection a failed write may be re-sent on (#1578).
    WriteOutcome writeIfWritableForTest(QuicStreamChannel ch,
                                        byte[] bytes,
                                        NodeId peerId,
                                        StreamType streamType,
                                        QuicPeerConnection resendVia) {
        return writeIfWritable(ch, bytes, peerId, streamType, Option.some(resendVia), Option.none());
    }

    /// Package-private test seam (#3168) -- how many lane streams have a [LaneBacklog] entry.
    int laneBacklogCountForTests() {
        return laneBacklogs.size();
    }

    /// Package-private test seam (#3168) -- how many frames are held for `ch` (0 when it has no backlog).
    int heldFrameCountForTests(QuicStreamChannel ch) {
        return option(laneBacklogs.get(ch)).map(LaneBacklog::size)
                     .or(0);
    }

    /// Package-private test seam — drives the lane-resolution + lazy-open + BACKSTOP write path
    /// (`writeToStream`) directly so the stream-zombie regression tests can assert the PRIMARY
    /// lazy-open heal and the BACKSTOP eviction-once-per-grace-window guard without standing up a
    /// full QUIC handshake. The supplied `connection` carries its own (test-installed) `LaneOpener`.
    WriteOutcome writeToStreamForTests(NodeId peerId, Message.Wired message, QuicPeerConnection connection) {
        return writeToStream(peerId, message, connection);
    }

    /// Package-private test seam — exposes the single async-write attempt so tests can assert
    /// it fails cleanly (a `Cause`, never a throw) on a backpressured/inactive channel. Defaults
    /// to the CONSENSUS lane so existing regression tests are unchanged; drives the generalized
    /// `rawBackpressuredWrite`.
    Promise<Unit> rawConsensusWriteForTest(QuicStreamChannel ch, byte[] bytes, NodeId peerId) {
        return rawBackpressuredWrite(ch, bytes, peerId, StreamType.CONSENSUS);
    }

    /// Package-private test seam (#2583 P0) -- offers `message` to `state` as a dispatch would, the D5 site.
    WriteOutcome offerOutboundForTest(PeerState state, Message.Wired message) {
        return dispatchToPeer(state, message);
    }

    /// Package-private test seam (#2583 P0) -- reports a lane-open completion that found no stream, the D7 and D8 sites.
    @Contract
    void laneOpenFailedForTest(NodeId peerId, StreamType lane, QuicPeerConnection connection, List<byte[]> pending) {
        laneOpenFailed(peerId, lane, connection, pending);
    }

    /// Package-private test seam (#2583 P0) -- hands a write future's result to the write-result handler, the D4 site.
    @Contract
    void handleWriteResultForTest(Future<? super Void> future, NodeId peerId, StreamType streamType) {
        handleWriteResult(future, peerId, streamType);
    }

    /// A refused send is counted every time ([QuicTransportMetrics#refusedCount]); the WARN is limited to one per
    /// (peer, lane) per [#LOSS_WARN_INTERVAL_NANOS], since a refusal storm is exactly when the log should stay readable.
    /// A refusal of a frame whose caller was already told `Sent` (`afterSent` present) is not a refused send: its caller
    /// never sees it, and the caller counts it as a loss at that site, so it moves only the loss counter (#2583 P0, F2).
    /// A refusal that opened its lane's backpressure episode (`episodeOpened`) has already logged the episode's entry
    /// WARN: it still takes the refusal window, silently, so the first refusal on a lane logs one WARN, not two.
    private WriteOutcome refuseBackpressured(NodeId peerId,
                                             StreamType streamType,
                                             Option<DropSite> afterSent,
                                             boolean episodeOpened) {
        quicMetrics.onBackpressureDrop();
        afterSent.onEmpty(() -> quicMetrics.onRefused(streamType));
        if (admitLossWarn(lastRefusalWarnNanos, peerId, streamType) && !episodeOpened) {
            log.warn("Channel to peer {} not writable on stream {} — refusing message (backpressure); further refusals on this lane are counted, not logged, for {} s",
                     peerId,
                     streamType,
                     TimeUnit.NANOSECONDS.toSeconds(LOSS_WARN_INTERVAL_NANOS));
        }

        return new WriteOutcome.BackpressureRefused(peerId);
    }

    /// [#admitWarn] for a peer that may have departed. A refusal or retry give-up for a REMOVED peer logs nothing and leaves
    /// no gate entry: departure forgets the gates AFTER the transition to REMOVED, and this re-checks REMOVED after
    /// admitting, so whichever of the two runs second removes the entry (the #2580 episode pattern). Without it every
    /// departed incarnation would leave an entry behind for the life of the process.
    private boolean admitLossWarn(Map<BackpressureLane, Long> gate, NodeId peerId, StreamType lane) {
        var admitted = admitWarn(gate, peerId, lane);

        if (isPeerRemoved(peerId)) {
            gate.remove(new BackpressureLane(peerId, lane));

            return false;
        }

        return admitted;
    }

    /// True for the first caller per (peer, lane) per [#LOSS_WARN_INTERVAL_NANOS]; atomic, so a burst of racing
    /// callers is admitted once.
    private static boolean admitWarn(Map<BackpressureLane, Long> gate, NodeId peerId, StreamType lane) {
        var now = System.nanoTime();

        return gate.merge(new BackpressureLane(peerId, lane),
                          now,
                          (last, candidate) -> candidate - last >= LOSS_WARN_INTERVAL_NANOS
                                               ? candidate
                                               : last) == now;
    }

    private void forgetLossWarnGates(NodeId peerId) {
        refutedDials.remove(peerId);
        lastRefusalWarnNanos.keySet().removeIf(lane -> lane.peerId()
                                                           .equals(peerId));
        lastGiveUpWarnNanos.keySet().removeIf(lane -> lane.peerId()
                                                          .equals(peerId));
    }

    /// In-flight CONSENSUS backpressure retries on this node (#2583 P0). DHT retries are not counted.
    public int consensusRetriesInFlight() {
        return consensusRetriesInFlight.get();
    }

    @Contract
    private void beginRetry(StreamType streamType) {
        if (streamType == StreamType.CONSENSUS) {
            consensusRetriesInFlight.incrementAndGet();
        }
    }

    /// A held frame left the backlog, written or discarded: one per frame, by the frame's own lane, so the in-flight
    /// count cannot leak.
    @Contract
    private void endRetry(StreamType streamType) {
        if (streamType == StreamType.CONSENSUS) {
            consensusRetriesInFlight.decrementAndGet();
        }
    }

    /// D3: the retries ran out on frames already reported `Sent`; the caller counted them. The WARN is limited to one per
    /// (peer, lane) per [#LOSS_WARN_INTERVAL_NANOS].
    @Contract
    private void warnRetryGaveUp(NodeId peerId, StreamType streamType, Cause cause) {
        if (admitLossWarn(lastGiveUpWarnNanos, peerId, streamType)) {
            log.warn("{} send to {} gave up after retries and is lost after Sent — relying on retransmit: {}",
                     streamType,
                     peerId,
                     cause.message());
        }
    }

    /// A peer driven to terminal REMOVED by `departurePermanent` (restart disabled — a dead
    /// NodeId never returns as a new process under the same id) must not be written to or retried. Distinct from
    /// EVICTED (transient live-flap), which keeps buffering via `offerOutbound` and drains on
    /// reconnect — only REMOVED short-circuits here.
    private boolean isPeerRemoved(NodeId peerId) {
        var state = peers.get(peerId);

        return state != null && state.phase() == PeerState.Phase.REMOVED;
    }

    /// One write attempt against the captured lane stream. Re-validated every attempt:
    /// if the channel went inactive or is still backpressured this fails (a `Cause`, never a
    /// throw) and the enclosing Retry either reschedules or gives up. A peer disconnecting
    /// mid-retry therefore fails cleanly, but nothing re-buffers the frame: when the retries run
    /// out the only action is a DEBUG line, the frame was already reported `Sent`, and recovery
    /// is the layer above's (Rabia retransmit, the DHT quorum collector, caller deadlines).
    /// This is the atomic unit the Retry re-invokes, so it performs NO retry itself.
    private Promise<Unit> rawBackpressuredWrite(QuicStreamChannel ch,
                                                byte[] bytes,
                                                NodeId peerId,
                                                StreamType streamType) {
        if (isPeerRemoved(peerId)) {
            // Causes.terminal, not text: "(terminal)" spelled into a message no policy reads was measured
            // at 4,160 scheduled retries of this exact cause. The classification must live where Retry
            // looks — Cause.isTerminal() — so the enclosing Retry stops on the FIRST removed-peer verdict,
            // including a peer that transitions to REMOVED mid-retry.
            return Causes.terminal(streamType + " stream dropped: peer " + peerId + " is REMOVED (terminal)").promise();
        }

        if (ch.isActive() && ch.isWritable()) {
            writeFrame(ch, bytes, peerId, streamType, Option.none());

            return Promise.success(unit());
        }

        return Causes.cause(streamType + " stream backpressured or inactive for " + peerId).promise();
    }

    /// #1578 — a write that failed because its stream was retired under it is re-sent ONCE on the
    /// stream its lane resolves to now. The write resolved its stream before a winning stream was
    /// registered for the lane, and ran on the event loop after the retired stream was finished
    /// ([QuicPeerConnection#registerStream]); reporting that as a plain write failure would lose a
    /// message the connection can still carry. Only a stream that differs from the failed one and is
    /// live qualifies, so a genuinely dead connection still takes the ordinary failure path — and so
    /// does a failed resend, which is never resent again.
    private void onLaneWriteResult(Future<? super Void> future,
                                   QuicStreamChannel failed,
                                   byte[] bytes,
                                   NodeId peerId,
                                   StreamType streamType,
                                   Option<QuicPeerConnection> resendVia) {
        if (future.isSuccess()) {
            return;
        }

        resendVia.flatMap(connection -> laneStream(connection, streamType))
                 .filter(current -> current != failed && current.isActive())
                 .onPresent(current -> resendOnKeptStream(current, bytes, peerId, streamType))
                 .onEmpty(() -> handleWriteResult(future, peerId, streamType));
    }

    private static Option<QuicStreamChannel> laneStream(QuicPeerConnection connection, StreamType lane) {
        return connection.stream(lane)
                         .fold(() -> connection.stream(StreamType.CONSENSUS),
                               Option::some);
    }

    /// Writes straight to `current`, past its [LaneBacklog], on purpose (#3168): the frame was resolved to another stream
    /// (a retired one, or a replaced connection's lane), so it has no send-order relation to the frames `current` holds,
    /// and [LaneBacklog] promises no order across streams. In the #1578 race it resolved its stream before `current` took
    /// the lane, so it is older than every frame `current` holds: writing it now puts it ahead of them, which is its
    /// order, where holding it behind them would invert it. Resent once: a failure here takes the ordinary failure path.
    private void resendOnKeptStream(QuicStreamChannel current, byte[] bytes, NodeId peerId, StreamType streamType) {
        quicMetrics.onRetiredStreamResend();
        log.debug("Write to peer {} on a retired {} stream or connection failed — resending once on the stream the lane resolves to now",
                  peerId,
                  streamType);
        trackedWrite(current, streamType, bytes).addListener(future -> handleWriteResult(future, peerId, streamType));
    }

    private void handleWriteResult(Future<? super Void> future, NodeId peerId, StreamType streamType) {
        if (!future.isSuccess()) {
            quicMetrics.onWriteFailure();
            quicMetrics.onDroppedAfterSent(streamType, DropSite.WRITE_FAILED, 1);
            log.error("Failed to write to peer {} on stream {}", peerId, streamType, future.cause());
            handleWriteFailure(peerId);
        }
    }

    private void handleWriteFailure(NodeId peerId) {
        // Write failure is advisory — the QUIC channel-close handler owns authoritative
        // peer removal (processViewChange(REMOVE) emits the TransportObservation hint
        // toward SWIM; topology mutation is the membership layer's responsibility, not ours).
        // Clearing peer state
        // here races with handshake completion from the reverse direction and prematurely
        // drops the peer from Rabia's membership view.
        log.debug("Write to {} failed; deferring removal to QUIC channel lifecycle", peerId);
    }

    @SuppressWarnings("JBCT-PAT-01")  // Evict transition + channel close
    private void evictStaleConnection(NodeId peerId, QuicPeerConnection connection) {
        var state = peers.get(peerId);

        if (state == null) {
            return;
        }

        var evicted = state.evictIfBound(connection, System.nanoTime());

        if (evicted.isEmpty()) {
            log.debug("Node {} stale link already replaced — nothing to evict", peerId);
            Option.option(connection).filter(QuicPeerConnection::isActive).onPresent(this::closeDroppedConnection);

            return;
        }

        quicMetrics.onConnectionClosed();
        evicted.onPresent(this::closeDroppedConnection);
        // Close the per-peer ephemeral UDP socket. Without this, every reconnect leaks
        // one datagram channel because the client previously held a single volatile field
        // and overwrote it on each `bind(0)`. Only the socket this link runs over (#3033): the socket of a
        // concurrent own dial of the same peer is not this link's. See QuicClusterClient#closeDatagramChannelOf.
        var clientRef = client;

        if (clientRef != null) {
            clientRef.closeDatagramChannelOf(peerId, connection);
        }

        log.warn("Node {} evicted stale (inactive) link — peer remains in topology, offline buffer preserved for reconnect",
                 peerId);
        // #1578: the identity check is `state.evictIfBound(connection)` above — the evicted
        // connection IS `connection`. (It used to read "matches by phase", which it did, and a
        // stale captured reference then evicted the connection that replaced it.)
        // #1442: wrapped at the boundary rather than null-checked in place. Behaviour is
        // unchanged — every caller passes a live connection, and the documented guard is the
        // `isActive()` one (see the comment at the channel-close call site).
        Option.option(connection).filter(QuicPeerConnection::isActive).onPresent(QuicPeerConnection::close);
    }

    /// Event-driven eviction: when the QUIC channel genuinely closes, evict the peer so the
    /// reconciler re-dials — instead of waiting for the next outbound write to notice
    /// `!isActive()` (which never comes on an idle follower<->follower link). Identity-guarded
    /// in `onChannelClosed`: only evicts if the closed connection is STILL the bound one, so an
    /// adopt-newer supersede (which binds a different object) does not evict the live replacement.
    @Contract
    private void registerCloseListener(NodeId peerId, QuicPeerConnection connection) {
        connection.connection().closeFuture().addListener(_ -> onChannelClosed(peerId, connection));
    }

    private void onChannelClosed(NodeId peerId, QuicPeerConnection closed) {
        var state = peers.get(peerId);

        if (state == null) {
            settlePeerGone(peerId);

            return;
        }
        // Reference equality on the wrapper: adopt-newer (`attachOverConnected`) binds a
        // DIFFERENT QuicPeerConnection, so a superseded close yields `current != closed` →
        // no evict. After evict/supersede/departurePermanent the peer is EVICTED/REMOVED or
        // rebound → `activeConnection()` empty or `current != closed` → no-op. No eviction
        // loop, no double-close (`evictStaleConnection` guards its own `.close()` on `isActive()`).
        if (state.activeConnection().map(current -> current == closed).or(false)) {
            settlePeerGone(peerId);
            log.info("QUIC channel to {} closed — evicting (event-driven) so the reconciler re-dials", peerId);
            evictStaleConnection(peerId, closed);
        }
    }

    /// Per-peer reconnect backoff state. Mutable, guarded by the enclosing
    /// `ConcurrentHashMap.compute` callback.
    private static final class ReconnectBackoff {
        long nextAttemptMs;
        long currentDelayMs;

        ReconnectBackoff(long nextAttemptMs, long currentDelayMs) {
            this.nextAttemptMs = nextAttemptMs;
            this.currentDelayMs = currentDelayMs;
        }
    }

    /// Returns true if the eviction-driven reconnect for `peerId` is allowed at the
    /// current wall-clock instant. Doubles `currentDelayMs` (capped) and applies a
    /// random jitter factor in `[BACKOFF_JITTER_MIN, BACKOFF_JITTER_MAX]` for the next
    /// scheduled attempt. Single-threaded per key via `compute`.
    /// Package-private — tests assert backoff doubling under a deterministic clock.
    @SuppressWarnings("JBCT-PAT-01")  // Backoff state mutation under compute()
    boolean backoffAllowsReconnect(NodeId peerId) {
        var nowMs = wallClockMs.getAsLong();
        var allowed = new boolean[]{false};

        reconnectBackoff.compute(peerId,
                                 (_, prior) -> {
                                     if (prior == null) {
                                         allowed[0] = true;

                                         return new ReconnectBackoff(nowMs + jittered(BACKOFF_INITIAL_MS),
                                                                     BACKOFF_INITIAL_MS);
                                     }

                                     if (nowMs < prior.nextAttemptMs) {
                                         allowed[0] = false;

                                         return prior;
                                     }

                                     allowed[0] = true;
                                     var nextDelay = Math.min(prior.currentDelayMs * 2, BACKOFF_CAP_MS);

                                     prior.currentDelayMs = nextDelay;
                                     prior.nextAttemptMs = nowMs + jittered(nextDelay);

                                     return prior;
                                 });
        if (!allowed[0]) {
            log.debug("Reconnect for peer {} suppressed by backoff", peerId);
        }

        return allowed[0];
    }

    private long jittered(long delayMs) {
        var factor = BACKOFF_JITTER_MIN + (BACKOFF_JITTER_MAX - BACKOFF_JITTER_MIN) * ThreadLocalRandom.current().nextDouble();

        return Math.max(1L, (long)(delayMs * factor));
    }

    /// Fixed-rate entry of the reconciler: defers the tick by a random offset below `RECONCILE_TICK_JITTER_MS`.
    /// The deferred tick re-checks `isRunning`, so a tick pending at `stop()` is a no-op.
    @Contract
    void scheduleJitteredReconcileTick() {
        var _ = SharedScheduler.schedule(this::reconcileMissingPeersTick,
                                         TimeSpan.timeSpan(reconcileTickOffsetMs.getAsLong()).millis());
    }

    /// Test seam — replaces the random tick offset with a fixed one.
    @Contract
    void overrideReconcileTickOffsetForTests(LongSupplier offsetMs) {
        this.reconcileTickOffsetMs = offsetMs;
    }

    /// Random offset in `[0, RECONCILE_TICK_JITTER_MS)`; package-private so a test can bound its spread.
    static long drawReconcileTickOffsetMs() {
        return ThreadLocalRandom.current().nextLong(RECONCILE_TICK_JITTER_MS);
    }

    /// Periodic missing-peer reconciler tick. For every configured non-passive peer that is
    /// not currently CONNECTED, dispatches `connectPeer(...)` (subject to per-peer jittered
    /// exponential backoff) so the asymmetric-handshake hole — node A handshakes with B/C/D
    /// but permanently misses E — self-heals without operator intervention. When all
    /// configured peers are connected this is a no-op.
    ///
    /// Skips peers in CONNECTING phase (a dial is already in flight; existing dedup at
    /// `connectPeer` would no-op anyway, but we save the topology lookup). Skips peers in
    /// REMOVED phase (authoritatively departed; resurrecting them is the responsibility of
    /// the topology / cluster-formation layer, not the transport reconciler).
    ///
    /// Package-private to allow tests to drive ticks deterministically without scheduling.
    @SuppressWarnings("JBCT-PAT-01")  // Periodic tick: walk topology, gate per-peer, dispatch dial
    @Contract
    void reconcileMissingPeersTick() {
        if (!isRunning.get()) {
            return;
        }

        Result.lift(this::reconcileMissingPeersUnsafe).onFailure(cause -> log.warn("Missing-peer reconciler tick failed: {}",
                                                                                   cause.message()));
    }

    /// Liveness sweep: a CONNECTED [PeerState] whose underlying connection reports
    /// `!isActive()` is a zombie — nothing writes to a follower<->follower link periodically
    /// (ping is leader-only, pongs go only to the leader, Rabia is round-driven), so the
    /// write-path evictor (`writeToStream`) never fires for it. Demote it to EVICTED here so
    /// the reconciler below re-dials it the SAME tick (the sweep runs before `connectedPeers()`
    /// is computed). Complements the adopt-newer handshake path, which handles the
    /// `isActive()`-lies-true orphan from the acceptor side.
    ///
    /// SECOND eviction trigger (Flavor-2 zombie): a CONNECTED peer whose `isActive()` LIES true but
    /// whose link has received NO inbound frame on ANY lane for longer than the liveness TTL
    /// (`pingInterval * LIVENESS_TTL_PING_INTERVAL_FACTOR`). This catches the partition-orphaned /
    /// blackholed link where the channel never learns its peer died (QUIC MAX_IDLE_TIMEOUT disabled).
    /// The TTL relies on the transport's own CONTROL-lane keepalive cadence ([#sendKeepalivesUnsafe],
    /// every `pingInterval`) — a quiet-but-healthy link refreshes its receipt clock long before the
    /// TTL, so healthy idle links STAY CONNECTED (no background evict/re-dial cycle).
    @SuppressWarnings("JBCT-PAT-01")  // Liveness sweep: iterate peers, evict inactive CONNECTED links
    private void sweepStaleConnectedLinks() {
        peers.forEach(this::sweepPeer);
    }

    private void sweepPeer(NodeId peerId, PeerState state) {
        state.activeConnection()
             .filter(conn -> isZombieLink(state, conn))
             .onPresent(conn -> evictInactiveLink(peerId, conn));
    }

    /// A CONNECTED link is a zombie when its channel is no longer active OR it is silent past
    /// the liveness TTL despite `isActive()` reporting true. "Silent" is receipt-evidence-based
    /// (Wave 5): the inbound clock is refreshed ONLY by actual inbound frames ([PeerState#markInbound]),
    /// never by our own dial success — so the sweep measures time-since-receipt, not
    /// time-since-attach. The phase age supplies the attach grace: a freshly-attached link
    /// (including a LATE attach after the per-attempt dial timeout) gets exactly one TTL window
    /// to produce its first inbound frame (the keepalive arrives within ~`pingInterval` on a
    /// healthy link) before it can be evicted.
    private boolean isZombieLink(PeerState state, QuicPeerConnection conn) {
        return ! conn.isActive() || isSilentPastTtl(state);
    }

    private boolean isSilentPastTtl(PeerState state) {
        var now = System.nanoTime();
        var ttl = livenessTtlNanos();

        return state.inboundAgeNanos(now) > ttl && state.phaseAgeNanos(now) > ttl;
    }

    /// Package-private test seam: the [PeerState] the production path would create for `peerId`, so a test can
    /// observe the receipt floor the network wires into it.
    PeerState peerStateForTests(NodeId peerId) {
        return getOrCreatePeer(peerId);
    }

    /// Receipt floor handed to each [PeerState]: three keepalive intervals, so a healthy idle link is
    /// never judged silent by the cross-direction supersede rule (`PeerState` raises it to its 3s minimum).
    private long receiptFloorNanos() {
        return topologyManager.pingInterval()
                              .nanos() * RECEIPT_FLOOR_PING_INTERVAL_FACTOR;
    }

    /// Liveness TTL in nanos: `pingInterval * LIVENESS_TTL_PING_INTERVAL_FACTOR`. See the field doc
    /// for the transport-keepalive-cadence dependency.
    private long livenessTtlNanos() {
        return topologyManager.pingInterval()
                              .nanos() * LIVENESS_TTL_PING_INTERVAL_FACTOR;
    }

    private void evictInactiveLink(NodeId peerId, QuicPeerConnection conn) {
        log.warn("Liveness sweep: peer {} CONNECTED but link is a zombie (inactive or silent past TTL) — evicting for re-dial",
                 peerId);
        evictStaleConnection(peerId, conn);
    }

    @SuppressWarnings("JBCT-PAT-01")  // Iterate, gate, dispatch
    private Unit reconcileMissingPeersUnsafe() {
        sweepStaleConnectedLinks();
        var connected = connectedPeers();
        var nowMs = wallClockMs.getAsLong();
        // ADD-only Wave 2: when the FSM-published desired-connection set is wired, reconcile
        // against it (gate-free — the set already encodes membership+health). Otherwise run the
        // legacy topology-driven path with both SWIM gates, byte-identical to the prior behaviour.
        return desiredConnections.get()
                                 .fold(() -> reconcileAgainstTopology(connected, nowMs),
                                       desired -> reconcileAgainstDesired(desired, connected, nowMs));
    }

    @SuppressWarnings("JBCT-PAT-01")  // Iterate, gate, dispatch
    private Unit reconcileAgainstTopology(Set<NodeId> connected, long nowMs) {
        for (var peerId : topologyManager.topology()) {
            if (peerId.equals(self.id())) {
                continue;
            }

            if (connected.contains(peerId)) {
                // Restored: clear the missing-since marker so a future drop restarts the
                // grace window. Without this, a peer that briefly disconnected (e.g. SWIM
                // false positive) would inherit a long stale missing-since on its next
                // drop and the higher-id reconciler would fire immediately.
                firstObservedMissingMs.remove(peerId);
                continue;
            }
            // Track when this peer was first observed missing. Subsequent ticks (re-runs
            // of this method while the peer is still missing) preserve the original
            // timestamp via putIfAbsent semantics — the grace window is anchored to the
            // first observation, not the most recent.
            firstObservedMissingMs.putIfAbsent(peerId, nowMs);
            // ConnectionDirection: lower-id initiates first; higher-id waits for inbound.
            // RC1 chaos-recovery fix: when the peer has been observed missing for longer
            // than RECONCILE_BACKOFF_CAP_MS (60s), the lower-id side has provably failed
            // to initiate (its backoff is capped at 60s, so by now it has tried many
            // times). Let the higher-id side also attempt. PeerState.beginConnecting
            // dedup keeps per-side concurrency safe; the 60s grace window is long enough
            // that the cold-boot dual-Hello race (the original reason for asymmetric dial)
            // is no longer relevant — both sides discover each other in <1s on cold boot,
            // so reaching 60s missing means a real partition was attempted-and-failed.
            // Fix B: thread the force-dial decision through to connectPeer. Without it the
            // 1-arg reconcileDialPeer called connectPeer(peer, false), so connectPeer's
            // unconditional shouldInitiate guard silently dropped the higher-id grace-elapsed
            // dial — the topology path logged "will force-dial once grace elapses" forever
            // (the FSM-desired path at considerDesiredPeerForReconcile already threads it;
            // this restores the 2026-06-09 grace-bypass intent on the topology path too).
            var shouldInitiate = connectionInitiator.test(self.id(), peerId);
            var graceElapsed = higherIdGracePeriodElapsed(peerId, nowMs);

            if (!shouldInitiate && !graceElapsed) {
                // #491 m3(i): eagerly materialise an INIT PeerState for a MEMBER peer we are not yet
                // dialing, so outbound to it BUFFERS (offline buffer, drained on attach) instead of
                // hard-dropping on a null state. Gated on swimMembershipAllows — a departed peer stays
                // null and still hard-drops. No dial here; the higher-id side keeps waiting for inbound
                // (an INIT peer is not EVICTED, so it does not trip the grace bypass).
                if (swimMembershipAllows(peerId)) {
                    var _ = getOrCreatePeer(peerId);
                }

                continue;
            }

            considerPeerForReconcile(peerId, nowMs, !shouldInitiate && graceElapsed);
        }

        return unit();
    }

    /// FSM-wired reconciler body (Wave 2). Reconciles actual connections against the FSM's
    /// desired core-member set. The set already encodes membership+health (MEMBER+SUSPECT
    /// core members, DEAD/worker excluded), so this path DROPS the legacy SWIM
    /// membership/health gates. Single-dialer ordering, higher-id grace, and per-peer
    /// reconcile backoff stay mechanical and apply unchanged.
    @SuppressWarnings("JBCT-PAT-01")  // Iterate desired set, gate, dispatch
    private Unit reconcileAgainstDesired(Collection<NodeInfo> desired, Set<NodeId> connected, long nowMs) {
        refutedDials.keySet().retainAll(desired.stream().map(NodeInfo::id).collect(Collectors.toSet()));
        for (var nodeInfo : desired) {
            var peerId = nodeInfo.id();

            if (peerId.equals(self.id())) {
                continue;
            }

            if (connected.contains(peerId)) {
                firstObservedMissingMs.remove(peerId);
                continue;
            }

            firstObservedMissingMs.putIfAbsent(peerId, nowMs);
            // Higher-id node normally waits for inbound. Once the grace window elapses, it MUST
            // be allowed to force-dial (FIX 3) — otherwise an inc-0 / churned peer whose lower-id
            // counterpart never initiates stays in INIT forever.
            var shouldInitiate = connectionInitiator.test(self.id(), peerId);
            var graceElapsed = higherIdGracePeriodElapsed(peerId, nowMs);

            if (!shouldInitiate && !graceElapsed) {
                // #491 m3(i): the FSM desired-set is authoritative, so eagerly materialise an INIT
                // PeerState for a peer we are not yet dialing — outbound BUFFERS instead of hard-dropping
                // on a null state. No dial here; the higher-id side keeps waiting for inbound (an INIT
                // peer is not EVICTED, so it does not trip the grace bypass).
                var _ = getOrCreatePeer(peerId);

                continue;
            }

            considerDesiredPeerForReconcile(nodeInfo, nowMs, !shouldInitiate && graceElapsed);
        }

        return unit();
    }

    private boolean higherIdGracePeriodElapsed(NodeId peerId, long nowMs) {
        // #491: the 60s higher-id grace exists ONLY to avoid the cold-boot dual-Hello race for a
        // NEVER-connected peer. A peer that has EVER reached CONNECTED and is now EVICTED is a LOST link
        // to a known-live member — there is no dual-Hello race to avoid — so it bypasses the grace and is
        // force-dialed on the next reconcile tick (gated by the `beginConnecting` single-in-flight dedup).
        // Without this, an asymmetrically-evicted live member had no connection for up to 60s (the #491
        // stream catch-up stall); the strict lower-id-first ordering still governs the never-connected case.
        if (previouslyConnectedNowEvicted(peerId)) {
            return true;
        }

        var firstMissed = firstObservedMissingMs.get(peerId);

        return firstMissed != null && (nowMs - firstMissed) >= RECONCILE_BACKOFF_CAP_MS;
    }

    /// #491: a peer whose PeerState is EVICTED but which has EVER reached CONNECTED — a lost link to a
    /// member that already completed its Hello handshake (not a hung cold-boot `CONNECTING→EVICTED` dial).
    private boolean previouslyConnectedNowEvicted(NodeId peerId) {
        return Option.option(peers.get(peerId))
                     .map(state -> state.phase() == PeerState.Phase.EVICTED && state.hasEverConnected())
                     .or(false);
    }

    /// Staleness escape hatch for the in-flight-dial dedup guard. A peer is normally skipped while
    /// CONNECTING (a dial is genuinely in flight). But a `client.connect(...)` that hangs with no
    /// success/failure callback wedges the peer in CONNECTING forever, and the dedup short-circuit
    /// then silently skips it on every tick. When the peer has been CONNECTING longer than
    /// `helloTimeout * CONNECTING_STALENESS_HELLO_TIMEOUT_FACTOR`, treat the in-flight dial as dead:
    /// force CONNECTING → EVICTED so a fresh re-dial proceeds THIS tick. Returns `true` only on a
    /// real eviction (i.e. the caller should fall through and re-dial); `false` means the dial is
    /// still within the protection window (genuinely in flight) and the dedup guard must hold.
    private boolean evictStaleConnecting(NodeId peerId, PeerState state) {
        var stalenessNanos = topologyManager.helloTimeout().nanos() * CONNECTING_STALENESS_HELLO_TIMEOUT_FACTOR;

        if (state.phaseAgeNanos(System.nanoTime()) < stalenessNanos) {
            return false;
        }

        if (!state.evictStaleConnecting(System.nanoTime())) {
            return false;
        }

        log.warn("Missing-peer reconciler: peer {} pinned in CONNECTING beyond staleness window ({}ms) — "
                + "force-evicting hung dial for re-dial",
                 peerId,
                 stalenessNanos / 1_000_000L);
        var clientRef = client;

        if (clientRef != null) {
            clientRef.closeDatagramChannel(peerId);
        }

        return true;
    }

    private void considerPeerForReconcile(NodeId peerId, long nowMs, boolean forceInitiate) {
        if (bootTokens.isRetired(peerId)) {
            log.debug("Missing-peer reconciler skips retired identity {} (boot-token conflict)", peerId);

            return;
        }

        var existing = peers.get(peerId);
        // CONNECTING means a dial is already in flight — the reconciler must NOT fire (see commit
        // 2e7b85dd1 dedup). REMOVED is normally terminal, but a REMOVED peer that SWIM has
        // RE-ADMITTED to the authoritative membership is a transient-partition survivor (below).
        if (existing != null) {
            var phase = existing.phase();

            if (phase == PeerState.Phase.CONNECTING) {
                if (!evictStaleConnecting(peerId, existing)) {
                    return;
                }
                // Hung dial force-evicted (CONNECTING → EVICTED): fall through so a fresh
                // re-dial is dispatched THIS tick instead of waiting another tick.
            }

            if (phase == PeerState.Phase.REMOVED) {
                // Incarnation-gated resurrection: a REMOVED peer that SWIM has RE-ADMITTED to the
                // authoritative membership (back in coreNodes() — only after a strictly-higher
                // incarnation superseded the tombstone, SwimProtocol.supersedeOrRefuse) is a
                // transient-partition survivor, not a permanent departure. Reset REMOVED->INIT so
                // it becomes dial-eligible; a REMOVED peer still ABSENT from coreNodes() is a
                // genuine departure and stays REMOVED (left for auto-heal). The SWIM probe-ack
                // remains the sole ALIVE authority — this is not resurrection-to-ALIVE.
                // Unit note: PeerState phase timestamps are System.nanoTime() (see attach/evict
                // callers); nowMs here is wall-clock millis from wallClockMs — readmit takes nanos.
                if (!swimMembershipAllows(peerId)) {
                    return;
                }

                if (existing.readmit(System.nanoTime())) {
                    resetReconnectBackoff(peerId);
                    log.info("Missing-peer reconciler: re-admitting REMOVED peer {} — back in SWIM authoritative membership (incarnation supersede); REMOVED->INIT",
                             peerId);
                }
            }
        }

        var state = existing == null
                    ? getOrCreatePeer(peerId)
                    : existing;

        if (!reconcileBackoffAllows(state, nowMs)) {
            log.trace("Missing-peer reconciler suppressed by per-peer backoff for {}", peerId);

            return;
        }

        if (!swimHealthAllows(peerId)) {
            log.debug("Missing-peer reconciler suppressed by SWIM health gate for {} — peer is FAULTY or UNKNOWN",
                      peerId);

            return;
        }

        if (!swimMembershipAllows(peerId)) {
            log.debug("Missing-peer reconciler suppressed for {} — peer is absent from the SWIM-fed authoritative membership (departed); left for auto-heal",
                      peerId);

            return;
        }

        topologyManager.get(peerId)
                       .onPresent(peer -> reconcileDialPeer(peer, forceInitiate))
                       .onEmpty(() -> log.debug("Missing-peer reconciler: no NodeInfo for {} — topology lookup empty",
                                                peerId));
    }

    /// Gate-free counterpart of [considerPeerForReconcile] for the FSM-wired path. The peer's
    /// presence in the FSM desired-set IS the membership authority, so this performs NO
    /// `swimMembershipAllows` and NO `swimHealthAllows` check. A REMOVED desired peer is
    /// readmitted unconditionally (presence in the desired-set is the incarnation-fenced
    /// re-admit authority). Per-peer reconcile backoff and the CONNECTING-in-flight skip are
    /// retained. Dials via `reconcileDialPeer` with the FSM-carried `NodeInfo` (no topology lookup).
    private void considerDesiredPeerForReconcile(NodeInfo nodeInfo, long nowMs, boolean forceInitiate) {
        var peerId = nodeInfo.id();
        var existing = peers.get(peerId);

        if (existing != null) {
            var phase = existing.phase();

            if (phase == PeerState.Phase.CONNECTING) {
                if (!evictStaleConnecting(peerId, existing)) {
                    return;
                }
                // Hung dial force-evicted (CONNECTING → EVICTED): fall through so a fresh
                // re-dial is dispatched THIS tick instead of waiting another tick.
            }

            if (phase == PeerState.Phase.REMOVED) {
                if (existing.readmit(System.nanoTime())) {
                    resetReconnectBackoff(peerId);
                    log.info("Missing-peer reconciler: re-admitting REMOVED peer {} — present in FSM desired-set; REMOVED->INIT",
                             peerId);
                }
            }
        }

        var state = existing == null
                    ? getOrCreatePeer(peerId)
                    : existing;

        if (!reconcileBackoffAllows(state, nowMs)) {
            log.trace("Missing-peer reconciler suppressed by per-peer backoff for {}", peerId);

            return;
        }

        reconcileDialPeer(nodeInfo, forceInitiate);
    }

    /// Per-peer reconcile backoff, capped at 60 s for a peer SWIM does not see alive and at the initial 5 s
    /// while the raw-SWIM liveness gate reports it HEALTHY or SUSPECTED (an unwired gate reads as not alive).
    /// Re-read at every tick, so the cap follows the gate: a peer reported alive after a long outage dials on
    /// the next tick instead of waiting out the attempt time earned at the 60 s cap.
    private boolean reconcileBackoffAllows(PeerState state, long nowMs) {
        return swimLivenessAllows(state.peerId())
               ? state.reconcileBackoffAllowsWhileAlive(nowMs, RECONCILE_BACKOFF_INITIAL_MS, RECONCILE_ALIVE_SPACING_MS)
               : state.reconcileBackoffAllows(nowMs,
                                              RECONCILE_BACKOFF_INITIAL_MS,
                                              RECONCILE_BACKOFF_CAP_MS,
                                              this::reconcileJitter);
    }

    /// Default jitter for the missing-peer reconciler. Light bands (0.8x–1.2x) — peers
    /// don't need wide jitter at the 5-60s tempo; correlated retries are tolerable.
    private long reconcileJitter(long delayMs) {
        return JitterUtil.applyJitter(delayMs, JitterUtil.LIGHT_MIN_FACTOR, JitterUtil.LIGHT_MAX_FACTOR);
    }

    /// Returns `true` when the SWIM health gate is absent (default — allow all) or when
    /// the gate predicate says the peer is reconnect-eligible (HEALTHY or SUSPECTED).
    /// Returns `false` only when the gate is present and explicitly rejects the peer.
    private boolean swimHealthAllows(NodeId peerId) {
        return swimHealthGate.map(gate -> gate.apply(peerId))
                             .or(true);
    }

    /// Membership v2 §5.4 dial gate: re-dial a peer ONLY when it is still part of the
    /// SWIM-fed authoritative membership (`TopologyManager.coreNodes()`, which is backed by
    /// the membership snapshot when present and falls back to the locally-seeded core set
    /// otherwise). A configured core peer that SWIM has observed-then-departed leaves the
    /// snapshot's `coreMemberIds`, so it is absent from `coreNodes()` and this gate returns
    /// `false` — the reconciler stops re-dialing the dead peer (the forever-redial wedge)
    /// and leaves it for the leader's auto-heal to provision a replacement.
    ///
    /// Cold-start safety: before SWIM discovers peers, the snapshot is absent and
    /// `coreNodes()` returns the locally-seeded configured core set, which INCLUDES every
    /// configured seed — so a not-yet-discovered configured peer is allowed and formation
    /// proceeds. The gate only ever blocks a peer that the authoritative membership has
    /// positively dropped; it never gates on "must already be QUIC-connected."
    /// Inbound tombstone-readmit authority (Fix A + P3 hardening). A REMOVED peer presenting a
    /// completed authenticated Hello is readmitted when ANY of three authorities holds: (1) the
    /// FSM has re-admitted it to the authoritative membership ([#swimMembershipAllows], the
    /// dial-path authority — incarnation supersede) OR (2) raw-SWIM observes it recently ALIVE
    /// ([#swimLivenessAllows]) OR (3) BOTH (1) and (2) are false but the tombstone is OLDER than
    /// the drain grace-terminate window ([#readmitAllowedByTombstoneGrace]). (2) covers the
    /// lowest-id node that nobody dials; (3) is the both-sources-dead unwedge for a false-DEAD
    /// survivor whose SWIM/FSM evidence is itself unrecoverable. A deliberately-removed node is
    /// NOT SWIM-alive AND halts within the grace window (cannot handshake after), so neither (2)
    /// nor (3) re-admits it — preserving the anti-resurrection guarantee for intentional departures.
    private boolean inboundReadmitAllowed(NodeId peerId, PeerState state) {
        return swimMembershipAllows(peerId) || swimLivenessAllows(peerId) || readmitAllowedByTombstoneGrace(state);
    }

    /// P3 tombstone-grace authority: accept an authenticated Hello from a both-corroboration-dead
    /// REMOVED peer ONLY when the tombstone is at least [ReadmitGrace#FLOOR] old. Without it a false-DEAD
    /// survivor whose corroboration evidence is itself unrecoverable (the S06 case: a docker IP reshuffle
    /// destroyed SWIM alive-evidence, and gossip joins deliberately do not heal) stays tombstoned forever. A
    /// deliberately-drained node halts within the drain grace window and cannot complete a Hello
    /// after it, so an authenticated Hello past the floor is a false-DEAD survivor — the Hello
    /// itself is the proof-of-life. Below the floor the DENY stands (covers the deliberate-drain
    /// window). Age is measured from the REMOVED transition recorded in `PeerState.phaseChangedAtNanos`.
    private boolean readmitAllowedByTombstoneGrace(PeerState state) {
        return tombstonePastGraceFloor(state.phaseAgeNanos(System.nanoTime()));
    }

    /// Pure age predicate for the P3 tombstone-grace readmit (extracted for deterministic unit
    /// testing). `true` when the tombstone age is at least the grace floor. Package-private so the
    /// QuicClusterNetwork test can assert the boundary without a wall-clock.
    static boolean tombstonePastGraceFloor(long tombstoneAgeNanos) {
        return tombstoneAgeNanos >= ReadmitGrace.FLOOR.nanos();
    }

    /// Clear the per-tombstone rejection counter on readmit and return the count it held (for the
    /// readmit log). A fresh tombstone gets a fresh count.
    private long clearTombstoneRejectionCount(NodeId peerId) {
        var prev = tombstoneRejectionCount.remove(peerId);

        return prev == null
               ? 0L
               : prev.get();
    }

    /// Log the inbound readmit. The both-sources-dead grace path (P3) logs at WARN with the
    /// tombstone age and the rejection count it overcame — a false-DEAD survivor unwedged after
    /// the drain window is an anomaly operators should see. The corroborated fast paths log at INFO.
    @Contract
    private void logReadmit(NodeId peerId, PeerState state, long rejections) {
        var fsmMembership = swimMembershipAllows(peerId);
        var swimAlive = swimLivenessAllows(peerId);

        if (!fsmMembership && !swimAlive) {
            log.warn("Accepting inbound from re-admitted peer {} — REMOVED->INIT via authenticated Hello past "
                    + "tombstone grace (tombstoneAgeMs={} >= graceMs={}, rejections-since-tombstone={}): "
                    + "both corroboration sources dead — treating authenticated Hello as proof-of-life",
                     peerId,
                     state.phaseAgeNanos(System.nanoTime()) / 1_000_000L,
                     ReadmitGrace.FLOOR.millis(),
                     rejections);

            return;
        }

        log.info("Accepting inbound from re-admitted peer {} — REMOVED->INIT (proof-of-life: "
                + "fsmMembership={} swimAlive={})",
                 peerId,
                 fsmMembership,
                 swimAlive);
    }

    private boolean swimMembershipAllows(NodeId peerId) {
        return topologyManager.coreNodes()
                              .contains(peerId);
    }

    /// Returns `true` when the raw-SWIM liveness gate is present AND reports the peer recently
    /// ALIVE (HEALTHY or SUSPECTED). Returns `false` when the gate is absent (unwired — inbound
    /// readmit then relies on the FSM-membership authority alone) or when raw-SWIM does not see
    /// the peer alive (a deliberately-removed or genuinely-partitioned node). Unlike
    /// [#swimHealthAllows] (default-allow when unwired), this defaults to DENY: proof-of-life must
    /// be POSITIVELY asserted to overturn a tombstone.
    private boolean swimLivenessAllows(NodeId peerId) {
        return swimLivenessGate.map(gate -> gate.apply(peerId))
                               .or(false);
    }

    @Contract
    private void reconcileDialPeer(NodeInfo peer, boolean forceInitiate) {
        log.atLevel(dialLevel(peer.id()))
           .log("Missing-peer reconciler: re-dialing configured peer {} (phase={}, forceInitiate={})",
                peer.id(),
                Option.option(peers.get(peer.id())).map(PeerState::phase).map(Object::toString).or("ABSENT"),
                forceInitiate);
        connectPeer(peer, forceInitiate);
    }

    /// Reset the per-peer reconnect backoff. Called on successful peer attach so a
    /// peer that flaps once does not pay the doubled delay forever.
    @Contract
    void resetReconnectBackoff(NodeId peerId) {
        reconnectBackoff.remove(peerId);
        // Connection restored: clear the missing-since marker so a future drop restarts
        // the higher-id-grace window. See firstObservedMissingMs documentation.
        firstObservedMissingMs.remove(peerId);
    }

    /// Test/diagnostic — inject a deterministic clock to validate backoff windows
    /// without sleeping. Defaults to `System::currentTimeMillis`.
    @Contract
    void overrideWallClockForTests(LongSupplier clock) {
        this.wallClockMs = clock == null
                           ? System::currentTimeMillis
                           : clock;
    }

    /// Package-private test seam — the current `PeerState.Phase` for a peer, or empty when no
    /// PeerState exists yet (ABSENT). Lets deferred-resolution tests assert a peer is neither pinned
    /// in CONNECTING nor marked REMOVED after an unresolvable dial.
    Option<PeerState.Phase> peerPhaseForTests(NodeId peerId) {
        return Option.option(peers.get(peerId)).map(PeerState::phase);
    }

    /// Package-private test seam (#1749) — the reconciler-clock time of the last dial the per-peer backoff allowed for a
    /// peer (0 when none). Set synchronously on the tick's thread, before the dial's CONNECTING begins on the resolver
    /// thread, so a test reads the dial DECISION instead of timing the dial.
    long reconcileLastAttemptMsForTests(NodeId peerId) {
        return Option.option(peers.get(peerId))
                     .map(PeerState::reconcileLastAttemptMs)
                     .or(0L);
    }

    /// Package-private test seam (#3033) — the dial client, so a test can run a dial that is not attached by this network.
    QuicClusterClient clientForTests() {
        return client;
    }

    /// Package-private test seam (#3635) — told, on every `startOnPort` or rotation rebuild that gets past its first guard,
    /// which server and client it holds (a rotation builds a server and keeps the client it found). A failed start releases
    /// and clears both fields, so a test cannot read them afterwards; this is how it still reaches the event-loop groups
    /// the failed start owned.
    void builtObserverForTests(BiConsumer<QuicClusterServer, QuicClusterClient> observer) {
        builtObserver = observer;
    }

    /// Package-private test seam (#3635) — run by a rotation rebuild after its first `closed` check and before it assigns
    /// `server`/`client`: the window a racing stop() can land in. A test runs stop() here to reach the re-check.
    @Contract
    void beforeRebuildForTests(Runnable hook) {
        beforeRebuild = hook;
    }

    /// Package-private test seam (#3635) — wraps the release a re-check performs after finding the network stopped (see
    /// [#releaseAndReportStopped]): the release still runs, and a test makes the wrapped promise fail to reach the path of
    /// a failed release.
    @Contract
    void releaseTapForTests(UnaryOperator<Promise<Unit>> tap) {
        releaseTap = tap;
    }

    /// Package-private test seam (#1578) — the connection a peer is currently bound to, or empty when
    /// it has none. Lets the lane tests write on, and inspect, the lanes of the connection that
    /// survived a simultaneous dial.
    Option<QuicPeerConnection> activeConnectionForTests(NodeId peerId) {
        return Option.option(peers.get(peerId)).flatMap(PeerState::activeConnection);
    }

    /// What [#attachObserverForTests] is told: where the connection came from (`inbound Hello` or `dial attempt #n`,
    /// as in the dial journal) and what the attach decided. Reported after the displaced incumbent was closed; for
    /// DUPLICATE and REJECTED the new connection's own close follows in the same call. A dial that found the peer
    /// already CONNECTED over the inbound link never produces a connection: it is reported as `dial skipped`, with no
    /// result, so a test can tell its own dial will not be decided.
    record AttachObservation(NodeId peerId, String origin, Option<PeerState.AttachResult> result) {}

    /// Package-private test hook (transport overhaul N33) — observe every attach decision. Lets a test tell that
    /// this end's own dial of a simultaneous pair has been decided, which is not visible in the peer's phase: the
    /// inbound link has already made it CONNECTED. A null observer restores the no-op.
    @Contract
    void attachObserverForTests(Consumer<AttachObservation> observer) {
        this.attachObserver = observer == null
                              ? ignored -> {}
                              : observer;
    }

    /// Package-private test hook (#3313) — observe every lane stream's writability event. A null observer restores the
    /// no-op.
    @Contract
    void writabilityEventObserverForTests(Consumer<QuicStreamChannel> observer) {
        this.writabilityEventObserver = observer == null
                                        ? ignored -> {}
                                        : observer;
    }

    /// Package-private test hook (#3313) — run on the holding thread just before a held frame's backpressure episode is
    /// counted. A null hook restores the no-op.
    @Contract
    void beforeHeldEpisodeCountForTests(Consumer<StreamType> hook) {
        this.beforeHeldEpisodeCount = hook == null
                                      ? ignored -> {}
                                      : hook;
    }

    /// Package-private test hook (#2971) — observe every view read for a view-carrying observation, on the reading
    /// thread, before the observation is built. A null observer restores the no-op.
    @Contract
    void viewReadObserverForTests(Consumer<List<NodeId>> observer) {
        this.viewReadObserver = observer == null
                                ? ignored -> {}
                                : observer;
    }

    /// Package-private test seam (#1578) — dial `peer` through the production dial path, optionally
    /// as the non-designated initiator, so a test can force BOTH ends of a pair to dial at once.
    @Contract
    void dialForTests(NodeInfo peer, boolean forceInitiate) {
        connectPeer(peer, forceInitiate);
    }

    /// Package-private test seam (#1461) — whether the reconciler or the keepalive is scheduled.
    boolean periodicTasksScheduledForTests() {
        return reconcilerTask.isScheduled() || keepaliveTask.isScheduled();
    }

    /// Package-private test seam — the resolve-success continuation, so a test can run it after stop() (#1366).
    @Contract
    void dialResolvedForTests(NodeInfo peer, InetAddress inetAddress, int port) {
        dialResolved(peer, inetAddress, port);
    }

    /// Package-private test seam — the #1578 abandon an attach performs, invoked directly, so a test can aim it at
    /// an attempt in a chosen stage (e.g. past its QUIC handshake, Hello unanswered).
    void abandonPendingDialForTests(NodeId peerId) {
        abandonPendingDial(peerId);
    }

    /// Package-private test seam — binds `connection` to a `state` that has none and runs the reattach flush
    /// (`drainOfflineBufferInto`) without a QUIC handshake, so the #1996 tests can assert which buffered frames are delivered and
    /// which are dropped.
    @Contract
    void drainOfflineBufferForTests(PeerState state, QuicPeerConnection connection) {
        if (state.activeConnection().isEmpty()) {
            var _ = state.attach(connection,
                                 System.nanoTime(),
                                 () -> {},
                                 PeerState.LinkUse.AFTER_BUFFER);
        }

        drainOfflineBufferInto(state, connection);
    }

    /// Package-private test seam — one round of the keepalive tick on a network that was never started.
    @Contract
    void sendKeepalivesForTests() {
        var _ = sendKeepalivesUnsafe();
    }

    /// Package-private test seam — the write of a frame the drain has already taken out of the buffer, for a connection that
    /// died in between.
    @Contract
    void writeHeldFrameForTests(NodeId peerId, Message.Wired message, QuicPeerConnection connection) {
        writeHeldFrame(peerId, new PeerState.Buffered(message, capExpiry()), connection);
    }

    /// Package-private test seam — the offline-buffer occupancy of a peer's PeerState (0 when the peer has
    /// no state). Lets the #491 unicast-buffering tests assert a message landed in the offline buffer
    /// (the exact `Queued` path `broadcast` uses) rather than being hard-dropped.
    int offlineBufferSizeForTests(NodeId peerId) {
        return Option.option(peers.get(peerId))
                     .map(PeerState::offlineBufferSize)
                     .or(0);
    }

    /// Package-private test seam — drives the inbound funnel `onMessageReceived` directly so tests
    /// can assert the blackhole-suppresses-liveness-refresh path (a blackholed inbound must NOT
    /// refresh the per-peer liveness clock) without standing up a live QUIC handshake.
    @Contract
    void onMessageReceivedForTests(NodeId sender, Object message) {
        onMessageReceived(sender, message);
    }

    @Override
    public Option<Map<String, String>> peerHelloLabels(NodeId nodeId) {
        return Option.option(helloLabels.get(nodeId));
    }

    /// Package-private test seam — drives the inbound-connection funnel `onPeerConnected` directly
    /// (Fix A) so tests can assert the tombstone-readmit decision (REMOVED peer + proof-of-life →
    /// readmit + attach; without proof-of-life → REJECTED) without standing up a live QUIC
    /// handshake. The supplied `connection` is a test double (e.g. a mocked QuicChannel via
    /// QuicPeerConnection.quicPeerConnection); `peerAddress`/`peerLabels` are the Hello-carried
    /// identity the real funnel receives.
    @Contract
    void onPeerConnectedForTests(QuicPeerConnection connection,
                                 NodeAddress peerAddress,
                                 Map<String, String> peerLabels) {
        onInboundHello(connection, peerAddress, peerLabels, Option.none());
    }

    /// Package-private test seam — per-peer count of inbound rejections since the most recent
    /// tombstone (Fix D.1). Zero when no rejection has been recorded for the peer.
    long tombstoneRejectionCountForTests(NodeId peerId) {
        return Option.option(tombstoneRejectionCount.get(peerId))
                     .map(AtomicLong::get)
                     .or(0L);
    }

    /// Seeds a pre-built `PeerState` directly into the connection table, bypassing the QUIC
    /// handshake. Used only by transport-level tests that need a CONNECTED/EVICTED peer to
    /// exercise the REMOVE-emission idempotency paths in `disconnect`/`departurePermanent`
    /// without standing up a live datagram channel. The caller drives the supplied state to
    /// the desired phase (via `attach`/`evict`) BEFORE injection (setup transitions stay on
    /// the no-op listener); seeding rewires the state onto the live journal+emission
    /// chokepoint so subsequent transitions emit exactly like handshake-created peers.
    @Contract
    PeerState seedPeerForTests(NodeId peerId, PeerState peerState) {
        peerState.replaceTransitionListener(this::onPeerTransition);
        peers.put(peerId, peerState);

        return peerState;
    }

    /// Package-private test seam — nanoseconds since the last inbound frame for a peer, or empty
    /// when no PeerState exists. Lets keepalive tests assert the receipt clock is refreshed by
    /// real end-to-end keepalive traffic.
    Option<Long> peerInboundAgeForTests(NodeId peerId) {
        return Option.option(peers.get(peerId)).map(state -> state.inboundAgeNanos(System.nanoTime()));
    }

    /// Package-private test seam — registers the event-driven QUIC close listener on a seeded
    /// connection without driving a live handshake. Lets transport-level tests fire the
    /// channel's `closeFuture` and assert the bound-vs-superseded eviction identity guard.
    @Contract
    void registerCloseListenerForTests(NodeId peerId, QuicPeerConnection connection) {
        registerCloseListener(peerId, connection);
    }

    /// Test hook: the set of peer NodeIds a `broadcast` would actually target,
    /// after applying the mandatory membership-view filter as `broadcastPayload`. Lets
    /// transport-level tests assert the #68 fix (an evicted-but-cached peer absent from the
    /// membership view is never targeted) without standing up live QUIC datagram channels.
    Set<NodeId> broadcastTargetsForTests() {
        var membershipView = broadcastMembership.get();

        return peers.values()
                    .stream()
                    .filter(state -> isBroadcastEligible(state, membershipView))
                    .map(PeerState::peerId)
                    .collect(Collectors.toSet());
    }

    // --- Internal: view change ---
    /// QUIC is pure transport — peer-link state, peerLinks table, hello handshakes, message
    /// routing. Membership decisions are owned by the aether `MembershipDeltaProjector`
    /// (canonical publisher of `MembershipDecision`, fed by the `MembershipFsm` delta edge). Cluster-state notifications
    /// (`ClusterStateNotification`) are owned by `RabiaEngine`/`ConsensusBridge`.
    ///
    /// This method is the **canonical source of `TransportObservation` for the QUIC
    /// transport** (`ObservationSource.QUIC`). Each emission is a *local* observation —
    /// fast, partial-view, may flap. Cluster-canonical decisions about membership are
    /// emitted by the `MembershipDeltaProjector` as `MembershipDecision`.
    /// Subscribers must choose the appropriate stream:
    ///   - fast bootstrap-time reactions (e.g. `LeaderManager`) → `TransportObservation`
    ///   - canonical cluster-truth reactions (e.g. workload reassignment) → `MembershipDecision`
    ///
    /// R5 (spec §4.1): transport must NOT mutate topology. Emissions are advisory; the
    /// observer treats them as hints and does not derive membership from them.
    ///
    /// Mapping:
    ///   - ADD       → `TransportObservation.PeerJoined`
    ///   - REMOVE    → `TransportObservation.PeerDisconnected` (also routes through
    ///                 `reportPeerRemoval`)
    ///   - RECONNECT → `TransportObservation.PeerReconnected` (previously suppressed;
    ///                 now surfaced as a typed event so subscribers can invalidate
    ///                 disconnect-driven cleanup if appropriate)
    @SuppressWarnings("JBCT-PAT-01")  // Switch expression with side effects
    private void processViewChange(ViewChangeOperation operation, NodeId peerId) {
        processViewChange(operation, peerId, false);
    }

    /// `deathPathInitiated` (Wave 9 Fix B) flags a REMOVE this node issued *because of* a death
    /// verdict (`departurePermanent` / authoritative-remove). Threaded into `reportPeerRemoval`
    /// so the liveness-gone co-confirmation tap can skip it — a verdict must not co-confirm the
    /// death it caused. Organic closes (transient evict, peer-initiated channel close) pass
    /// `false` and remain independent death evidence. Default `false` for ADD/RECONNECT
    /// and the 2-arg overload above.
    private void processViewChange(ViewChangeOperation operation, NodeId peerId, boolean deathPathInitiated) {
        // Self should never appear in view changes — guard against cascading self-removal
        if (peerId.equals(self.id())) {
            log.warn("Ignoring view change {} for self node {}", operation, peerId);

            return;
        }
        // #2971: taken before any currentView() read below — see `observationSequence`.
        var sequence = observationSequence.incrementAndGet();
        var activePeerCount = activeConnectedCount();
        var quorumSize = topologyManager.quorumSize();
        var clusterSize = topologyManager.clusterSize();

        log.info("processViewChange: op={}, peer={}, activePeerCount={}, clusterSize={}, quorumSize={}",
                 operation,
                 peerId,
                 activePeerCount,
                 clusterSize,
                 quorumSize);
        var observation = switch (operation) {
            case ADD -> {
                // Cold-boot leader election needs synchronous `PeerJoined` to populate
                // `LeaderElectionContext.currentTopology` BEFORE the snapshot exists
                // (snapshot is only published after Rabia commits, which require an
                // elected leader, which requires currentTopology to be non-empty —
                // chicken/egg). The `MembershipDeltaProjector` augments
                // this for runtime edges via `MembershipDecision`; cluster bootstrap
                // relies on the synchronous transport emit.
                peerStateListener.onPeerJoined(peerId);
                // Connectivity observation feeds ReachabilityAggregator via the
                // PeerObservationBuffer drain path. Symmetric to REMOVE below.
                reportPeerConnection(peerId);
                yield TransportObservation.peerJoined(peerId, currentView(), ObservationSource.QUIC, sequence);
            }
            case REMOVE -> {
                // Advisory QUIC-level disconnect signal, pushed into the local
                // `PeerObservationBuffer` on every node; a follower's next outbound
                // `ClusterSyncPong` relays it so the leader folds it through PeerObservationReducer
                // (ClusterSync refactor commit 2 — followers are sensor-only).
                reportPeerRemoval(peerId, deathPathInitiated);
                // Synchronous `PeerDisconnected` is load-bearing for receivers that cannot
                // wait on the membership-delta path during failure scenarios.
                // The `MembershipDeltaProjector` still fires its own
                // `MembershipDecision.NodeRemoved` on the FSM's REMOVED delta edge; subscribers
                // distinguish between the local (transport) and global (membership) facts.
                peerStateListener.onPeerLeft(peerId);
                yield TransportObservation.peerDisconnected(peerId, currentView(), ObservationSource.QUIC, sequence);
            }
            case RECONNECT -> {
                // Transparent reconnect — peer is already known to upstream consumers; no
                // duplicate `PeerJoined` is emitted. SWIM owns the HEALTHY observation
                // (canonical source). Quorum is unaffected because EVICTED peers were
                // already counted as active. Subscribers may use `PeerReconnected` to
                // invalidate disconnect-driven cleanup if appropriate.
                //
                // We intentionally do NOT emit a fresh `PeerConnectivityObservation` here:
                // the peer was already considered connected before the EVICTED→CONNECTED
                // flap, so RECONNECT is not a "freshly observed REACHABLE" signal. During
                // noisy cluster B startup after a destructive predecessor suite, repeated
                // EVICTED→CONNECTED flaps would otherwise emit per-flap CONNECTED
                // observations that buffer for the full TTL and dominate the snapshot,
                // outvoting real UNREACHABLE quorum (12-network regression).
                peerStateListener.onPeerReconnected(peerId);
                log.debug("processViewChange RECONNECT for {} — emitting PeerReconnected (no connectivity observation)",
                          peerId);
                yield TransportObservation.peerReconnected(peerId, currentView(), ObservationSource.QUIC, sequence);
            }
        };

        log.info("Routing transport observation: {}", observation);
        router.route(observation);
    }

    private int activeConnectedCount() {
        // Count CONNECTED and EVICTED peers as still active for quorum purposes. EVICTED is a
        // transient local-view state (stale QUIC link awaiting reconnect); the peer remains in
        // topology and its offline buffer is preserved. Only REMOVED (authoritative departure
        // via DisconnectNode) drops the peer from the quorum count. Without this, a brief QUIC
        // flap on any peer pushes `activeConnectedCount` below quorum and routes a spurious
        // `ClusterStateNotification.PASSIVE`, which calls `LeaderManager.stop()` and clears
        // `currentLeader` — then SWIM FAULTY on the (real) dead leader fires too late for the
        // "follower detects dead leader" re-election path, because `currentLeader` is already
        // empty and the narrow match fails.
        return (int) peers.values()
                          .stream()
                          .filter(p -> p.phase() == PeerState.Phase.CONNECTED || p.phase() == PeerState.Phase.EVICTED)
                          .count();
    }

    private void reportPeerRemoval(NodeId peerId, boolean deathPathInitiated) {
        // Leader and follower alike emit a connectivity transition via the reporter: on the
        // leader the local adapter folds the observation directly into ReachabilityAggregator
        // (Step 4 of the topology-observation refactor — eliminates the 5s self-fold tick latency
        // on leader-side QUIC drops); on a follower the reporter buffers it for the next outbound
        // ClusterSyncPong → leader. The leader-only `QuicDisconnectListener` arm that used to
        // precede this was removed in #691 — its sole consumer went with the HealthSignal bus.
        // `deathPathInitiated` (Wave 9 Fix B) is forwarded to the connectivity reporter, whose
        // aether-side adapter gates the FSM liveness-gone tap on it (organic close = death
        // evidence; death-path close = the verdict's own side effect, must not self-co-confirm).
        var epoch = observedEpochSupplier;

        connectivityReporter.onPeerDisconnected(peerId, epoch.term(), epoch.counter(), deathPathInitiated);
    }

    private void reportPeerConnection(NodeId peerId) {
        // Symmetric to reportPeerRemoval but reports CONNECTED transitions. Both leader
        // and follower route this signal through the connectivity reporter; AetherNode's
        // adapter pushes it into the local PeerObservationBuffer (drained at each
        // cluster-sync tick into the outbound ClusterSyncPong on followers) and feeds the
        // NTT membership tracker's connect hint. SWIM, fed by these QUIC hints, is the
        // single liveness signal — the former leader-side reachability fold is removed
        // (P3, membership unification).
        var epoch = observedEpochSupplier;

        connectivityReporter.onPeerConnected(peerId, epoch.term(), epoch.counter());
    }

    /// #3047: the sequence is taken before the view is read, as in `processViewChange`, so the returned view orders
    /// against the observations exactly like one of them.
    @Override
    public Option<TransportView> sequencedView() {
        var sequence = observationSequence.incrementAndGet();

        return Option.some(TransportView.transportView(currentView(), sequence));
    }

    private List<NodeId> currentView() {
        var view = Stream.concat(Stream.of(self.id()),
                                 peers.values()
                                      .stream()
                                      .filter(p -> p.phase() == PeerState.Phase.CONNECTED)
                                      .map(PeerState::peerId))
                         .sorted()
                         .toList();

        viewReadObserver.accept(view);

        return view;
    }

    // --- Internal: shutdown ---
    private Promise<Unit> closePeerConnections() {
        var promises = new ArrayList<Promise<Unit>>();
        var now = System.nanoTime();

        for (var state : peers.values()) {
            state.authoritativeRemove(now).onPresent(conn -> promises.add(conn.close()));
        }

        peers.clear();
        helloLabels.clear();
        reconnectBackoff.clear();
        refutedDials.clear();
        if (promises.isEmpty()) {
            return Promise.unitPromise();
        }

        return Promise.allOf(promises).mapToUnit();
    }

    @SuppressWarnings("JBCT-PAT-01")  // Sequential shutdown of server then client
    private Promise<Unit> stopServerAndClient(Unit ignored) {
        var serverInstance = server;
        var clientInstance = client;

        server = null;
        client = null;
        var stopServer = serverInstance != null
                         ? serverInstance.stop()
                         : Promise.unitPromise();
        var stopClient = clientInstance != null
                         ? clientInstance.close()
                         : Promise.unitPromise();

        return Promise.all(stopServer, stopClient).map((_, _) -> unit());
    }
}
