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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongUnaryOperator;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NoOfflineBuffering;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.Message;
import org.pragmatica.messaging.StreamType;

import static org.pragmatica.lang.Option.option;


/// Per-peer connection lifecycle state machine for [QuicClusterNetwork].
///
/// Collapses previously-parallel structures — `peerLinks`, `connectingInProgress`,
/// `connectionEstablishedAt`, and transient-reconnect buffering — into a
/// single authoritative phase + context per peer. All transitions are per-peer synchronized.
///
/// ## Phases
///
/// ```
///   INIT ─────► CONNECTING ─────► CONNECTED ────► EVICTED ────► REMOVED
///    ▲              │                 │               │             ▲
///    │              └───fail──────────┤               │             │
///    │                                └──auth remove──┴─────────────┘
///    └──────────────── attach (reconnect from EVICTED) ◄────────────┘
/// ```
///
/// Events and their transitions:
///
///   - `beginConnecting()` — INIT or EVICTED → CONNECTING. Idempotent (no-op if already CONNECTING/CONNECTED).
///   - `attach(conn)` — CONNECTING → CONNECTED. Returns accepted=true; caller drains offline buffer.
///     Returns false when in REMOVED (caller closes the new connection) or when a live CONNECTED
///     link already exists (duplicate — caller closes the new connection).
///   - `evict()` — CONNECTED → EVICTED. Offline buffer preserved for reconnect drain.
///   - `authoritativeRemove()` — any non-REMOVED → REMOVED. Clears buffer and connection unconditionally.
///     Terminal AND idempotent at the transition level: a repeated call on an already-REMOVED peer is a
///     pure no-op that records NO transition (Wave 5 — the duplicate `authoritative-remove`
///     REMOVED→REMOVED journal entries are structurally impossible). `attach` from REMOVED returns
///     REJECTED and `beginConnecting` from REMOVED returns false, so a same-NodeId peer never re-enters
///     the live phases. Driven by `departurePermanent` (the leader's co-confirmed-death verdict /
///     DECOMMISSIONED / SWIM `DepartedObserved`) and shutdown. EVICTED is reached on REMOVED only
///     through this path — there is no TTL-based EVICTED → REMOVED expiry.
///
/// ## Single emission source (Wave 5)
///
/// Every phase mutation produces EXACTLY ONE [PeerTransitionRecord] delivered to the
/// transition listener. The listener is the single chokepoint feeding BOTH the Wave-1
/// transition journal AND the typed transport emissions (`QuicClusterNetwork.emitPeerTransition`
/// maps connected-set transitions onto `processViewChange`). Records are queued under the
/// per-peer monitor and **flushed outside it** (mutation order preserved by the queue), so a
/// listener that routes messages — and may re-enter this or another peer's monitor — can never
/// form a cross-peer lock chain.
///
/// ## Reconnect provenance (Wave 5, C3)
///
/// `announcedUpstream` tracks whether upstream consumers have ever been told about this peer
/// (it reached CONNECTED at least once since creation or the last `readmit`). `attach` yields
/// RECONNECTED — suppressing the duplicate `PeerJoined` — for ANY re-attach of an announced peer,
/// including the previously-leaky EVICTED → `beginConnecting` → CONNECTING → attach re-dial path
/// (which used to return ACCEPTED and re-emit ADD: the #245 in-code loop). Conversely, a peer
/// that was evicted out of CONNECTING (dial failure / per-attempt timeout) without ever connecting
/// yields ACCEPTED on its eventual attach, so upstream receives the ADD it never got. `readmit`
/// resets the flag: upstream saw the REMOVE, so the next attach is a fresh ADD.
///
/// ## Offline buffer
///
/// Distinct from Netty writability backpressure (which owns a separate per-stream queue on
/// the `QuicStreamChannel`). Holds serialized broadcast/send payloads while the peer is
/// CONNECTING or EVICTED. Bounded by [OFFLINE_BUFFER_MAX]; overflow drops the oldest entry
/// (consensus messages are idempotent — the stall detector re-broadcasts stuck rounds). Also bounded in TIME: every
/// entry carries an [Expiry] (the caller's deadline, or the cluster-wide cap) and a drain drops what has passed it (#1996).
///
/// Drained by [drainOfflineBuffer] right after `attach` completes. Cleared by `authoritativeRemove`.
public final class PeerState {
    public static final int OFFLINE_BUFFER_MAX = 10_000;

    /// The instant after which a buffered request frame must not be delivered (#1996): the moment its caller gives up.
    /// Absolute `System.nanoTime` of the sending node, never put on the wire — the buffer is sender-side, so the
    /// clock is the one that measured the caller's timeout. A frame is expired AT its instant, not after it: the
    /// caller's timer fires at that same instant, so a frame flushed exactly then has an answer nobody collects.
    public record Expiry(boolean bounded, long atNanos) {
        /// No expiry: the frame is held until the buffer's size bound evicts it. The transport never offers this (#1996: every
        /// frame it buffers expires at its caller's deadline or the cluster cap); it exists for the PeerState-level API and its tests.
        public static final Expiry NEVER = new Expiry(false, 0L);

        public static Expiry after(TimeSpan lifetime, long nowNanos) {
            return new Expiry(true, nowNanos + lifetime.nanos());
        }

        public boolean passed(long nowNanos) {
            return bounded && nowNanos - atNanos >= 0;
        }
    }

    /// One buffered frame and the instant its caller stops waiting for it.
    public record Buffered(Message.Wired message, Expiry expiry) {}

    /// Where a flush is with one frame: `WAITING` for its turn, still unsent; `WRITING`, which proves nothing. A
    /// frame withdrawn while being written is in [#withdrawnInWrite].
    private enum FlushStage {
        WAITING,
        WRITING
    }

    /// What [#drainOfflineBuffer] found at flush time: frames still worth delivering, and frames whose caller had
    /// already given up, which the caller of the drain must report rather than deliver (#1996).
    public record Drained(List<Buffered> live, List<Message.Wired> expired) {
        public static final Drained EMPTY = new Drained(List.of(), List.of());
    }

    /// Transition-record cause constants. Stable machine-readable identifiers consumed by the
    /// Wave-1 journal AND matched by `QuicClusterNetwork.emitPeerTransition` to map each
    /// transition onto exactly one typed transport emission.
    static final String CAUSE_BEGIN_CONNECTING = "begin-connecting";
    static final String CAUSE_ATTACH_ACCEPTED = "attach-accepted";
    static final String CAUSE_ATTACH_RECONNECTED = "attach-reconnected";
    static final String CAUSE_ATTACH_SUPERSEDE = "attach-supersede";
    static final String CAUSE_ATTACH_STALE_REPLACE = "attach-stale-replace";
    static final String CAUSE_EVICT = "evict";
    static final String CAUSE_EVICT_STALE_CONNECTING = "evict-stale-connecting";
    static final String CAUSE_AUTHORITATIVE_REMOVE = "authoritative-remove";
    static final String CAUSE_READMIT = "readmit";
    /// Legacy rule only (a pair where either link has no [LinkRank]). Minimum age of a still-`isActive()` CONNECTED
    /// incumbent before a fresh inbound handshake is allowed to supersede it (adopt-newer). 3s comfortably separates a sub-millisecond
    /// dual-dial race during formation (kept as DUPLICATE) from a post-partition reconnect
    /// (adopted) where `isActive()` lies indefinitely on a partition-orphaned link.
    private static final long SUPERSEDE_MIN_AGE_NANOS = TimeUnit.SECONDS.toNanos(3);
    /// Legacy rule only. A lower-id link that arrives within this long of the incumbent's attach is the dual-dial race
    /// of formation, and BOTH ends must converge on the lower-id link (#1390) whatever traffic the
    /// incumbent already carried: receipts are not symmetric across the two ends, so the receipt floor
    /// must not apply inside the race. Beyond it the incumbent is an established link. A guess sized
    /// well above a loopback/LAN handshake and below the ~2s a ghost-dialed link lives (cloud run 1).
    private static final long CONVERGENCE_WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(500);

    public enum Phase {
        INIT,
        CONNECTING,
        CONNECTED,
        EVICTED,
        REMOVED
    }

    /// Outcome of [offerOutbound]. Captured atomically inside the per-peer monitor so the
    /// connection reference in [SendNow] is the same one the phase check saw.
    public sealed interface OfferOutcome {
        /// Peer is CONNECTED — caller should serialize and write the message to `connection()`.
        record SendNow(QuicPeerConnection connection) implements OfferOutcome {}

        /// Message was queued into the offline buffer. `evictedLane` is present when the buffer
        /// was at capacity and the oldest entry was dropped to make room: it is the lane of that dropped entry.
        record Queued(Option<StreamType> evictedLane) implements OfferOutcome {
            public boolean oldestEvicted() {
                return evictedLane.isPresent();
            }
        }

        /// Peer is REMOVED — message dropped.
        record Dropped() implements OfferOutcome {}

        /// The peer has no live connection and the message is [NoOfflineBuffering]: it was NOT buffered and
        /// is dropped, so it can never be delivered after a reconnect.
        record NotBuffered() implements OfferOutcome {}
    }

    public enum AttachResult {
        /// First-time connection accepted; the peer was never announced upstream (or was
        /// readmitted after a REMOVE), so the caller's transition emission carries a fresh
        /// `nodeAdded` view-change. Caller should drain the offline buffer.
        ACCEPTED,
        /// Reconnection accepted for a peer upstream already knows about (it was CONNECTED at
        /// least once since creation / the last readmit): EVICTED → CONNECTED, the re-dial
        /// CONNECTING → CONNECTED after an eviction, a stale (already-dead) CONNECTED link
        /// replacement, or an adopt-newer supersede of an aged incumbent. The caller MUST NOT
        /// emit a duplicate `nodeAdded` view-change — the transition emission maps this to
        /// RECONNECT. Closes the flap-loop where eviction-then-handshake fires
        /// `processViewChange(ADD)` against a peer that never left the topology. When the result
        /// arrives via [AttachOutcome], its `superseded` may carry an OLD connection the caller
        /// must close.
        RECONNECTED,
        /// Peer already has a live CONNECTED link too young to safely supersede. Caller should
        /// close the new connection.
        DUPLICATE,
        /// Peer is REMOVED. Caller should close the new connection.
        REJECTED
    }

    /// Outcome of [attach]: the [AttachResult] plus, when a still-`isActive()` incumbent
    /// connection was displaced by a fresh handshake (the adopt-newer path), the `superseded`
    /// OLD connection the caller MUST close. Empty `superseded` for every other branch.
    public record AttachOutcome(AttachResult result, Option<QuicPeerConnection> superseded) {}

    private final NodeId peerId;
    /// Wave-1/Wave-5 transition chokepoint: invoked with one [PeerTransitionRecord] per phase
    /// mutation (and per CONNECTED→CONNECTED connection-replacement in [#attachOverConnected]).
    /// Invoked OUTSIDE the per-peer monitor (records queue under the monitor, flush after it is
    /// released, in mutation order), so implementations may journal AND route typed transport
    /// emissions without risking a cross-peer lock chain. Mutable (volatile) so
    /// `QuicClusterNetwork.seedPeerForTests` can rewire test-built states onto the live chokepoint.
    private volatile Consumer<PeerTransitionRecord> transitionListener;
    /// Records produced under the monitor, awaiting the out-of-monitor flush. Guarded by `this`.
    private final Deque<PeerTransitionRecord> pendingTransitions = new ArrayDeque<>();
    private Phase phase = Phase.INIT;
    private QuicPeerConnection connection;
    private long phaseChangedAtNanos;
    /// Wave-5 reconnect provenance: true once the peer has reached CONNECTED (upstream has been
    /// told about it via ADD/RECONNECT); reset by [#readmit] (upstream saw the REMOVE). Guarded by `this`.
    private boolean announcedUpstream;
    private final Deque<Buffered> offlineBuffer = new ArrayDeque<>();
    /// Frames a flush took out of [#offlineBuffer] and has not finished writing (#4766). Keyed by the entry, not by the
    /// message: one message instance may be buffered twice. Guarded by `this`.
    private final Map<Buffered, FlushStage> flushing = new IdentityHashMap<>();
    /// The entries of [#flushing] withdrawn while they were being written. A flush writes one frame at a time, so this
    /// holds at most one entry per running flush and [#reofferFlushed] need not search the whole flush. Guarded by `this`.
    private final Set<Buffered> withdrawnInWrite = Collections.newSetFromMap(new IdentityHashMap<>());
    /// Wall-clock-free (`System.nanoTime`) instant of the most recent inbound frame observed on
    /// this peer's link, across ALL lanes (transport keepalives, ClusterSync pongs, consensus).
    /// RECEIPT EVIDENCE ONLY (Wave 5): refreshed EXCLUSIVELY by [#markInbound] — the single
    /// inbound funnel (`QuicClusterNetwork.onMessageReceived`, post-blackhole-guard). A dial
    /// success / attach (including an attach from EVICTED — a completion after an eviction) never
    /// refreshes it: our OWN outbound handshake completing is not evidence the peer is sending
    /// to us. The CONNECTED-zombie liveness TTL sweep (`QuicClusterNetwork.sweepPeer`) pairs this
    /// receipt clock with the phase age: a link is silent-zombie only when BOTH exceed the TTL,
    /// so a fresh attach gets exactly one TTL window of grace to produce its first inbound frame.
    /// Blackholed inbound is intentionally NOT counted (the chaos substrate keeps the link
    /// CONNECTED yet silent), so the sweep still trips.
    private long lastInboundAtNanos;
    /// True once [#markInbound] has ever fired: distinguishes "never heard from this peer" from a
    /// receipt at nanoTime zero, so the cross-direction supersede floor protects only an incumbent
    /// with positive receipt evidence. Guarded by `this`.
    private boolean inboundObserved;
    /// Wall-clock instant (ms) at which the missing-peer reconciler is next allowed to
    /// attempt a re-dial of this peer. Zero means no reconciler attempt has been made yet
    /// (any reconciler tick may dispatch immediately). Used by `QuicClusterNetwork`'s
    /// periodic reconciler to back off unreachable peers without piling up redundant
    /// dial attempts. Distinct from `ReconnectBackoff` (eviction-driven) which paces
    /// rapid heartbeat-loop reconnects on a freshly evicted CONNECTED link.
    private long reconcileNextAttemptMs;
    /// Wall-clock instant (ms) of the last reconciler attempt this peer was allowed, by either backoff
    /// evaluation. The SWIM-alive evaluation measures its spacing from it; after `resetReconcileBackoff` the
    /// stored attempt time of zero governs, so it needs no reset of its own.
    private long reconcileLastAttemptMs;
    /// Current reconcile-backoff window in ms; doubled on every reconciler dispatch
    /// for this peer up to a configured cap, reset by `resetReconcileBackoff` on a
    /// successful attach.
    private long reconcileCurrentDelayMs;
    /// The greatest link generation this process has dialed or seen on a link that reached [#attach] for this
    /// peer (see [LinkRank]). Raised under the monitor by [#nextDialGeneration] and by every ranked attach, so a
    /// dial never reuses a number either end has seen. Guarded by `this`.
    private long highestGeneration;
    /// How recently the peer must have been heard from for an established incumbent to survive a fresh
    /// handshake of either direction. At least [SUPERSEDE_MIN_AGE_NANOS], and the network raises it to
    /// three keepalive intervals so a healthy idle link is never mistaken for a silent one.
    private final long receiptFloorNanos;

    private PeerState(NodeId peerId,
                      long nowNanos,
                      Consumer<PeerTransitionRecord> transitionListener,
                      long receiptFloorNanos) {
        this.peerId = peerId;
        this.phaseChangedAtNanos = nowNanos;
        this.transitionListener = transitionListener;
        this.receiptFloorNanos = Math.max(SUPERSEDE_MIN_AGE_NANOS, receiptFloorNanos);
    }

    public static PeerState peerState(NodeId peerId, long nowNanos) {
        return new PeerState(peerId,
                             nowNanos,
                             ignored -> {},
                             SUPERSEDE_MIN_AGE_NANOS);
    }

    /// Factory with the transition-chokepoint listener (Wave 1 journal + Wave 5 emission).
    /// The listener receives one [PeerTransitionRecord] per phase mutation, invoked OUTSIDE
    /// the per-peer monitor in mutation order.
    public static PeerState peerState(NodeId peerId, long nowNanos, Consumer<PeerTransitionRecord> transitionListener) {
        return new PeerState(peerId, nowNanos, transitionListener, SUPERSEDE_MIN_AGE_NANOS);
    }

    /// [#peerState(NodeId, long, Consumer)] with a receipt floor (see [#receiptFloorNanos]); values below
    /// the 3s default are raised to it.
    public static PeerState peerState(NodeId peerId,
                                      long nowNanos,
                                      Consumer<PeerTransitionRecord> transitionListener,
                                      long receiptFloorNanos) {
        return new PeerState(peerId, nowNanos, transitionListener, receiptFloorNanos);
    }

    /// Rewire the transition listener. Used by `QuicClusterNetwork.seedPeerForTests` so states
    /// built directly by tests (no-op listener) join the live journal+emission chokepoint once
    /// seeded into the connection table. Subsequent transitions flow to the new listener;
    /// transitions performed before the swap are not replayed.
    @Contract
    void replaceTransitionListener(Consumer<PeerTransitionRecord> listener) {
        this.transitionListener = listener;
    }

    public NodeId peerId() {
        return peerId;
    }

    public synchronized Phase phase() {
        return phase;
    }

    /// #491: has this peer EVER reached CONNECTED (completed the Hello handshake) since creation or the
    /// last readmit? Backed by `announcedUpstream`, which is set only on `attach` (CONNECTED) and reset on
    /// `readmit`. The missing-peer reconciler uses this to distinguish a LOST link to a known-live member
    /// (was CONNECTED, now EVICTED — no cold-boot dual-Hello race, so the higher-id grace does not apply)
    /// from a never-connected cold-boot peer.
    public synchronized boolean hasEverConnected() {
        return announcedUpstream;
    }

    /// Returns the live connection if the peer is CONNECTED. Empty otherwise.
    public synchronized Option<QuicPeerConnection> activeConnection() {
        return phase == Phase.CONNECTED
               ? option(connection)
               : Option.empty();
    }

    /// Returns nanoseconds since the most recent phase transition.
    /// Used by the protection window check in `handleDisconnect` and as the attach-grace
    /// floor of the liveness TTL sweep (a fresh CONNECTED link gets one TTL window to
    /// produce its first inbound frame before the receipt clock alone can evict it).
    public synchronized long phaseAgeNanos(long nowNanos) {
        return nowNanos - phaseChangedAtNanos;
    }

    /// Record that an inbound frame was just observed on this peer's link (any lane). The ONLY
    /// refresher of the receipt-evidence liveness clock (Wave 5). Called from the single inbound
    /// funnel (`QuicClusterNetwork.onMessageReceived`) AFTER the blackhole early-return, so a
    /// blackholed (silently-dropping) link is never refreshed and the sweep can trip.
    @Contract
    public synchronized void markInbound(long nowNanos) {
        this.lastInboundAtNanos = nowNanos;
        this.inboundObserved = true;
    }

    /// Nanoseconds since the most recent inbound frame (= now − lastInboundAtNanos). Used by the
    /// liveness TTL sweep to detect a CONNECTED zombie whose `isActive()` lies true but whose link
    /// has gone silent past the keepalive-cadence TTL. Before the first [#markInbound] this is
    /// "age since the nanoTime epoch" — effectively infinite — which is why the sweep pairs it
    /// with [#phaseAgeNanos] as the attach-grace floor.
    public synchronized long inboundAgeNanos(long nowNanos) {
        return nowNanos - lastInboundAtNanos;
    }

    /// Transitions INIT or EVICTED → CONNECTING. Idempotent from CONNECTING/CONNECTED.
    /// Returns true when the caller should initiate the actual dial.
    public boolean beginConnecting(long nowNanos) {
        var initiate = beginConnectingInternal(nowNanos);

        flushTransitions();

        return initiate;
    }

    private synchronized boolean beginConnectingInternal(long nowNanos) {
        return switch (phase) {
            case INIT, EVICTED -> {
                changePhase(Phase.CONNECTING, nowNanos, CAUSE_BEGIN_CONNECTING);
                yield true;
            }
            case CONNECTING, CONNECTED, REMOVED -> false;
        };
    }

    /// Transitions CONNECTING (or INIT/EVICTED — accepted inbound before explicit connect) → CONNECTED.
    /// Returns ACCEPTED on a first-time success (peer never announced upstream), RECONNECTED when the
    /// peer was previously CONNECTED (any re-attach path: EVICTED → CONNECTED, the re-dial
    /// CONNECTING → CONNECTED after an eviction, replacing a stale CONNECTED link, or superseding an
    /// aged-but-active incumbent — the adopt-newer path, whose [AttachOutcome.superseded] carries the
    /// displaced OLD connection), DUPLICATE if a live, too-young link already exists, REJECTED if
    /// REMOVED. Never refreshes the receipt-evidence liveness clock (see [#markInbound]).
    public AttachOutcome attach(QuicPeerConnection newConnection, long nowNanos) {
        return attach(newConnection,
                      nowNanos,
                      () -> {});
    }

    /// As [#attach(QuicPeerConnection, long)], with `onBound` run once the connection is bound (ACCEPTED or RECONNECTED) and
    /// before the transition is announced. #4716: the acceptor writes its Hello there, so nothing the announcement sends on the
    /// link precedes the Hello, and a link that is not kept gets none. `onBound` runs outside the per-peer monitor and must
    /// not wait.
    AttachOutcome attach(QuicPeerConnection newConnection, long nowNanos, Runnable onBound) {
        var outcome = attachInternal(newConnection, nowNanos);

        if (outcome.result() == AttachResult.ACCEPTED || outcome.result() == AttachResult.RECONNECTED) {
            onBound.run();
        }

        flushTransitions();

        return outcome;
    }

    private synchronized AttachOutcome attachInternal(QuicPeerConnection newConnection, long nowNanos) {
        newConnection.linkRank().onPresent(rank -> raiseHighestGeneration(rank.generation()));

        return switch (phase) {
            case REMOVED -> new AttachOutcome(AttachResult.REJECTED, Option.empty());
            case CONNECTED -> attachOverConnected(newConnection, nowNanos);
            case INIT, CONNECTING, EVICTED -> attachFresh(newConnection, nowNanos);
        };
    }

    /// Non-CONNECTED attach: bind the connection and decide ACCEPTED vs RECONNECTED by upstream
    /// provenance, not by the phase the attach arrived in. An announced peer re-attaching from
    /// EVICTED *or* from a re-dial CONNECTING yields RECONNECTED (no duplicate ADD); a peer that
    /// was never announced (fresh, or dial-failed before ever connecting, or readmitted) yields
    /// ACCEPTED so upstream receives its (first) ADD.
    private AttachOutcome attachFresh(QuicPeerConnection newConnection, long nowNanos) {
        var reconnect = announcedUpstream;

        this.connection = newConnection;
        this.announcedUpstream = true;
        changePhase(Phase.CONNECTED,
                    nowNanos,
                    reconnect
                    ? CAUSE_ATTACH_RECONNECTED
                    : CAUSE_ATTACH_ACCEPTED);

        return new AttachOutcome(reconnect
                                 ? AttachResult.RECONNECTED
                                 : AttachResult.ACCEPTED,
                                 Option.empty());
    }

    /// The generation for the next dial to this peer: one greater than every generation dialed or attached for
    /// the pair in this process, so two dials of one dialer never share a generation and a redial outranks the
    /// link it replaces. Returns 0 (no generation: the dial carries no rank and is arbitrated by the legacy
    /// rule) once the counter has reached [LinkRank#MAX_GENERATION], which only a peer claiming an enormous
    /// generation can cause.
    public synchronized long nextDialGeneration() {
        if (highestGeneration >= LinkRank.MAX_GENERATION) {
            return 0L;
        }

        highestGeneration++;

        return highestGeneration;
    }

    private void raiseHighestGeneration(long generation) {
        highestGeneration = Math.max(highestGeneration, generation);
    }

    /// CONNECTED-branch of [attach]. An incumbent that is null or reports `!isActive()` is a
    /// stale link and is transparently replaced (RECONNECTED, no superseded). An incumbent that
    /// still reports `isActive()` is arbitrated against the new link by [#isIncumbentKept]: DUPLICATE
    /// keeps it, otherwise the fresh handshake displaces it and the OLD connection is handed back for
    /// the caller to close. A completed Hello handshake proves the peer is dialable NOW, whereas
    /// `isActive()` can lie indefinitely on a partition-orphaned link (QUIC idle timeout disabled) — but
    /// it is still OUR outbound evidence, so the receipt clock is NOT refreshed; the restarted phase age
    /// supplies the fresh link's TTL grace.
    private AttachOutcome attachOverConnected(QuicPeerConnection newConnection, long nowNanos) {
        if (connection != null && connection.isActive()) {
            if (isIncumbentKept(newConnection, nowNanos)) {
                return new AttachOutcome(AttachResult.DUPLICATE, Option.empty());
            }

            var superseded = connection;

            this.connection = newConnection;
            this.phaseChangedAtNanos = nowNanos;
            notifyTransition(Phase.CONNECTED, Phase.CONNECTED, CAUSE_ATTACH_SUPERSEDE);

            return new AttachOutcome(AttachResult.RECONNECTED, option(superseded));
        }
        // Stale CONNECTED link replaced — peer is already known upstream.
        this.connection = newConnection;
        this.phaseChangedAtNanos = nowNanos;
        notifyTransition(Phase.CONNECTED, Phase.CONNECTED, CAUSE_ATTACH_STALE_REPLACE);

        return new AttachOutcome(AttachResult.RECONNECTED, Option.empty());
    }

    /// Whether an active incumbent survives a fresh attach (true = DUPLICATE). When BOTH links carry a
    /// [LinkRank] the answer is the rank order — the greater generation, then the lower dialer id — which both
    /// ends of the pair compute identically from the same two attributes of each link, reading no clock (#2138).
    /// Otherwise (a link from a dialer that sent no generation) the legacy rule decides; see
    /// [#isLegacyIncumbentKept].
    private boolean isIncumbentKept(QuicPeerConnection challenger, long nowNanos) {
        return Option.all(connection.linkRank(),
                          challenger.linkRank())
                     .map(PeerState::survivesIncoming)
                     .or(() -> isLegacyIncumbentKept(legacyDirectionOrder(challenger),
                                                     nowNanos));
    }

    private static boolean survivesIncoming(LinkRank incumbent, LinkRank incoming) {
        return ! incoming.survivesOver(incumbent);
    }

    private int legacyDirectionOrder(QuicPeerConnection challenger) {
        return Option.all(connection.initiator(),
                          challenger.initiator())
                     .map(NodeId::compareTo)
                     .or(0);
    }

    /// The pre-#2138 rule, kept for a pair where either link has no rank (a mixed-version peer). Each end applies it
    /// to its OWN clocks, so the two ends can disagree — that window is exactly what [LinkRank] closes for ranked
    /// links. A same-direction link within [SUPERSEDE_MIN_AGE_NANOS] of the incumbent's phase start is a dual-dial
    /// race. Across directions both ends prefer the link dialed by the LOWER id (#1390). A lower-id incumbent
    /// survives while it is younger than [#receiptFloorNanos] or while its peer was heard within that floor; an
    /// older receipt-silent one is superseded — a completed Hello from the verified peer proves it abandoned the old
    /// link, and answering every redial with DUPLICATE until this end's own liveness sweep evicts it is the M5
    /// outage. A higher-id incumbent yields to the lower-id link inside [CONVERGENCE_WINDOW_NANOS] and survives
    /// beyond it only while heard from. A stray handshake (a dial aimed at a recycled address) cannot tear down a
    /// heard-from link.
    private boolean isLegacyIncumbentKept(int directionOrder, long nowNanos) {
        return switch (Integer.signum(directionOrder)) {
            case -1 -> phaseAgeNanos(nowNanos) <= receiptFloorNanos || isHeardFromRecently(nowNanos);
            case 0 -> phaseAgeNanos(nowNanos) <= SUPERSEDE_MIN_AGE_NANOS;
            default -> !isInsideRaceWindow(nowNanos) && isHeardFromRecently(nowNanos);
        };
    }

    private boolean isInsideRaceWindow(long nowNanos) {
        return phaseAgeNanos(nowNanos) <= CONVERGENCE_WINDOW_NANOS;
    }

    private boolean isHeardFromRecently(long nowNanos) {
        return inboundObserved && inboundAgeNanos(nowNanos) <= receiptFloorNanos;
    }

    /// Transitions CONNECTED → EVICTED. Preserves offline buffer for reconnect drain.
    /// Returns the evicted connection for the caller to close. Empty if no-op.
    public Option<QuicPeerConnection> evict(long nowNanos) {
        var evicted = evictInternal(nowNanos);

        flushTransitions();

        return evicted;
    }

    /// #1578 — [#evict], but only while `expected` is still the bound connection. A caller that
    /// learned a connection is dead from a reference it captured earlier (a write, a failed lane
    /// open) must not evict whatever is bound NOW: after a duplicate dial is resolved, that is the
    /// surviving connection, and evicting it tears down the pair the resolution just kept.
    public Option<QuicPeerConnection> evictIfBound(QuicPeerConnection expected, long nowNanos) {
        var evicted = evictIfBoundInternal(expected, nowNanos);

        flushTransitions();

        return evicted;
    }

    private synchronized Option<QuicPeerConnection> evictIfBoundInternal(QuicPeerConnection expected, long nowNanos) {
        return connection == expected
               ? evictInternal(nowNanos)
               : Option.empty();
    }

    private synchronized Option<QuicPeerConnection> evictInternal(long nowNanos) {
        if (phase != Phase.CONNECTED) {
            return Option.empty();
        }

        var evicted = connection;

        this.connection = null;
        changePhase(Phase.EVICTED, nowNanos, CAUSE_EVICT);

        return option(evicted);
    }

    /// Transitions CONNECTING → EVICTED for a dial that neither completed nor failed (a hung
    /// `client.connect(...)` that never invoked `completePeerConnection` nor `onConnectFailed`).
    /// Without this, such a peer is pinned in CONNECTING forever and the reconciler's in-flight
    /// dedup (`considerPeerForReconcile`'s `CONNECTING → return`) silently skips it on every tick,
    /// so it is never re-dialed and never counted as CONNECTED. Returns `true` only on a real
    /// CONNECTING → EVICTED transition so the caller emits diagnostics / re-dials exactly once.
    /// No-op (returns `false`) from any other phase — distinct from [#evict], which only handles
    /// the CONNECTED → EVICTED stale-link path. EVICTED is dial-eligible via [#beginConnecting].
    /// A dial whose socket is still open when this eviction happens may complete afterwards and attach
    /// normally ([#attach] from EVICTED) — provenance decides ACCEPTED vs RECONNECTED. The network's
    /// per-attempt timeout closes the evicted attempt's socket, so a timed-out attempt never does (#1578).
    public boolean evictStaleConnecting(long nowNanos) {
        var evicted = evictStaleConnectingInternal(nowNanos);

        flushTransitions();

        return evicted;
    }

    private synchronized boolean evictStaleConnectingInternal(long nowNanos) {
        if (phase != Phase.CONNECTING) {
            return false;
        }

        this.connection = null;
        changePhase(Phase.EVICTED, nowNanos, CAUSE_EVICT_STALE_CONNECTING);

        return true;
    }

    /// Authoritative removal — any non-REMOVED → REMOVED. Caller owns contract that this peer is
    /// truly gone (`departurePermanent`: co-confirmed-death verdict / DECOMMISSIONED / SWIM
    /// DepartedObserved, shutdown). Clears offline buffer and drops any held connection. Returns
    /// the dropped connection for the caller to close. Idempotent: a repeated call on an
    /// already-REMOVED peer returns empty and records NO transition (no REMOVED→REMOVED
    /// duplicate in the journal, no duplicate REMOVE emission).
    public Option<QuicPeerConnection> authoritativeRemove(long nowNanos) {
        var dropped = authoritativeRemoveInternal(nowNanos);

        flushTransitions();

        return dropped;
    }

    private synchronized Option<QuicPeerConnection> authoritativeRemoveInternal(long nowNanos) {
        if (phase == Phase.REMOVED) {
            return Option.empty();
        }

        var dropped = connection;

        this.connection = null;
        offlineBuffer.clear();
        changePhase(Phase.REMOVED, nowNanos, CAUSE_AUTHORITATIVE_REMOVE);

        return option(dropped);
    }

    /// Re-admission of a REMOVED peer: REMOVED -> INIT. Called when the membership view has the NodeId
    /// again (back in `coreNodes()` — possible only after a strictly-higher incarnation superseded the
    /// tombstone, per `SwimProtocol.supersedeOrRefuse`), and on an inbound authenticated Hello that raw SWIM
    /// or the membership view corroborates or whose tombstone is at least 30 s old (see
    /// `QuicClusterNetwork.inboundReadmitAllowed`). Restores the peer to a dial-eligible / attach-eligible
    /// state so a transient-partition survivor reconnects; the SWIM probe-ack remains the sole ALIVE
    /// authority, so re-admission here is NOT resurrection-to-ALIVE. A different process presenting the
    /// NodeId (a different non-zero boot token) is refused by the boot-token gate, which then retires the NodeId;
    /// only the same process can come back this way. No-op (returns
    /// false) when the peer is not REMOVED. Offline buffer stays cleared (authoritativeRemove cleared
    /// it). Resets the upstream-announce provenance: the REMOVE was emitted, so the next attach is a
    /// fresh ACCEPTED/ADD, not a RECONNECT.
    public boolean readmit(long nowNanos) {
        var readmitted = readmitInternal(nowNanos);

        flushTransitions();

        return readmitted;
    }

    private synchronized boolean readmitInternal(long nowNanos) {
        if (phase != Phase.REMOVED) {
            return false;
        }

        this.announcedUpstream = false;
        changePhase(Phase.INIT, nowNanos, CAUSE_READMIT);

        return true;
    }

    /// Offer an outbound message. Returns `SendNow(conn)` when the caller must serialize and
    /// write it to the captured live connection; `Queued` when the message was buffered (held
    /// as-is, serialized lazily at the single write/drain site, retaining its lane); `Dropped`
    /// when the peer is REMOVED.
    public synchronized OfferOutcome offerOutbound(Message.Wired message) {
        return offerOutbound(message, Expiry.NEVER);
    }

    /// As [#offerOutbound(Message.Wired)], for a request frame whose caller stops waiting at `expiry`: a frame held
    /// past that instant is dropped by [#drainOfflineBuffer] instead of delivered (#1996).
    public synchronized OfferOutcome offerOutbound(Message.Wired message, Expiry expiry) {
        return switch (phase) {
            case CONNECTED -> new OfferOutcome.SendNow(connection);
            case REMOVED -> new OfferOutcome.Dropped();
            case INIT, CONNECTING, EVICTED -> message instanceof NoOfflineBuffering
                                              ? new OfferOutcome.NotBuffered()
                                              : buffered(message, expiry);
        };
    }

    /// Take back a frame still held unsent, matched by instance: from the buffer, or from a flush that has not reached
    /// it. `true` means it is never written, for a message sent once. A frame whose write has begun answers `false`, and is not buffered again
    /// should that write find its link dead ([#reofferFlushed]).
    public synchronized boolean withdraw(Message.Wired message) {
        var buffered = offlineBuffer.removeIf(entry -> entry.message() == message);

        return withdrawFlushing(message) || buffered;
    }

    /// The emptiness check matters: the table of an [IdentityHashMap] never shrinks, and a search walks all of it.
    private boolean withdrawFlushing(Message.Wired message) {
        if (flushing.isEmpty()) {
            return false;
        }

        var waiting = flushing.entrySet()
                              .removeIf(entry -> entry.getKey()
                                                      .message() == message && entry.getValue() == FlushStage.WAITING);

        flushing.keySet().stream().filter(entry -> entry.message() == message).forEach(withdrawnInWrite::add);

        return waiting;
    }

    /// The flush is about to write `entry`: `false` when it was withdrawn meanwhile and must not be written.
    public synchronized boolean claimFlushed(Buffered entry) {
        return flushing.replace(entry, FlushStage.WAITING, FlushStage.WRITING);
    }

    /// The flush is done with `entry`, whatever became of it.
    @Contract
    public synchronized void settleFlushed(Buffered entry) {
        flushing.remove(entry);
        withdrawnInWrite.remove(entry);
    }

    /// As [#offerOutbound(Message.Wired, Expiry)], for a frame whose flush found its link dead: one withdrawn since the
    /// flush claimed it is dropped.
    public synchronized OfferOutcome reofferFlushed(Message.Wired message, Expiry expiry) {
        return withdrawnInWrite.stream()
                               .anyMatch(entry -> entry.message() == message)
               ? new OfferOutcome.Dropped()
               : offerOutbound(message, expiry);
    }

    /// Called only from [#offerOutbound], under the per-peer monitor.
    private OfferOutcome buffered(Message.Wired message, Expiry expiry) {
        var evictedLane = evictOldestIfFull();

        offlineBuffer.offerLast(new Buffered(message, expiry));

        return new OfferOutcome.Queued(evictedLane);
    }

    /// Called only from [#buffered], under the per-peer monitor: drops the oldest entry of a full buffer and names its lane.
    private Option<StreamType> evictOldestIfFull() {
        return offlineBuffer.size() >= OFFLINE_BUFFER_MAX
               ? Option.some(offlineBuffer.pollFirst().message().streamType())
               : Option.none();
    }

    /// Drain the offline buffer. Intended to be called right after `attach` returns ACCEPTED.
    /// `live` is a snapshot of the frames to re-send (each on its own lane at drain time); `expired` holds the frames
    /// whose caller had given up by `nowNanos` — never delivered, so the caller of the drain can report them (#1996).
    /// The internal deque is left empty. A live frame is written only after [#claimFlushed] and ends with
    /// [#settleFlushed], so that [#withdraw] still reaches it.
    public synchronized Drained drainOfflineBuffer(long nowNanos) {
        if (offlineBuffer.isEmpty()) {
            return Drained.EMPTY;
        }

        var live = new ArrayList<Buffered>(offlineBuffer.size());
        var expired = new ArrayList<Message.Wired>();

        for (var entry : offlineBuffer) {
            if (entry.expiry().passed(nowNanos)) {
                expired.add(entry.message());
            } else {
                live.add(entry);
            }
        }

        offlineBuffer.clear();
        live.forEach(entry -> flushing.put(entry, FlushStage.WAITING));

        return new Drained(live, expired);
    }

    /// Size of the offline buffer. Used for diagnostics and metrics.
    public synchronized int offlineBufferSize() {
        return offlineBuffer.size();
    }

    /// Test seam: what a flush still keeps, zero once it is over (#4766).
    synchronized int unsettledFlushSize() {
        return flushing.size() + withdrawnInWrite.size();
    }

    /// Returns true when the periodic missing-peer reconciler is allowed to dispatch a
    /// re-dial for this peer at the supplied wall-clock instant. On allow, advances the
    /// internal backoff state: doubles the current delay (capped at `capMs`), seeds the
    /// next-attempt timestamp at `nowMs + jitterFn(nextDelay)`, and stores it. On disallow
    /// the state is unchanged. Per-peer monitor protects against concurrent reconciler
    /// ticks racing the same peer.
    ///
    /// `initialMs` and `capMs` are passed in by the caller to keep this class free of
    /// configuration coupling. `jitterFn` is invoked exactly once on the *new* delay
    /// (doubled, capped) so the deferred-attempt timestamp reflects the chosen jitter.
    public synchronized boolean reconcileBackoffAllows(long nowMs,
                                                       long initialMs,
                                                       long capMs,
                                                       LongUnaryOperator jitterFn) {
        if (nowMs < reconcileNextAttemptMs) {
            return false;
        }

        var nextDelay = reconcileCurrentDelayMs == 0L
                        ? initialMs
                        : Math.min(reconcileCurrentDelayMs * 2L, capMs);

        reconcileCurrentDelayMs = nextDelay;
        reconcileNextAttemptMs = nowMs + Math.max(1L, jitterFn.applyAsLong(nextDelay));
        reconcileLastAttemptMs = nowMs;

        return true;
    }

    /// The same gate as [#reconcileBackoffAllows] while the peer is reported alive on the SWIM path
    /// (a separate UDP socket), where a blocked QUIC link is worth one dial per tick: the backoff is
    /// evaluated with its cap equal to its initial value. The attempt time earned at the higher cap does not
    /// hold the dial back: the next attempt is due `jitterFn(spacingMs)` after the last allowed one (or at the
    /// stored attempt time, if that is earlier), and an allowed attempt leaves the delay at `initialMs`.
    /// There is no jitter here: the gate is only evaluated on a reconciler tick, so a jittered threshold below
    /// one tick cannot move a dial instant. The caller picks a spacing below the smallest gap between two ticks,
    /// so every tick may dial; de-synchronisation across nodes comes from the tick offset.
    public synchronized boolean reconcileBackoffAllowsWhileAlive(long nowMs, long initialMs, long spacingMs) {
        if (nowMs < Math.min(reconcileNextAttemptMs, reconcileLastAttemptMs + spacingMs)) {
            return false;
        }

        reconcileCurrentDelayMs = initialMs;
        reconcileNextAttemptMs = nowMs + spacingMs;
        reconcileLastAttemptMs = nowMs;

        return true;
    }

    /// Reset the reconcile backoff. Called when a peer attaches successfully so a peer
    /// that was stuck does not pay the doubled delay forever after recovery.
    @Contract
    public synchronized void resetReconcileBackoff() {
        reconcileCurrentDelayMs = 0L;
        reconcileNextAttemptMs = 0L;
    }

    /// Current reconcile-backoff delay in ms; intended for tests/diagnostics.
    public synchronized long reconcileCurrentDelayMs() {
        return reconcileCurrentDelayMs;
    }

    /// Time (ms, the reconciler's clock) of the last dial the backoff allowed, 0 if none; intended for tests/diagnostics.
    public synchronized long reconcileLastAttemptMs() {
        return reconcileLastAttemptMs;
    }

    private void changePhase(Phase next, long nowNanos, String cause) {
        var from = this.phase;

        this.phase = next;
        this.phaseChangedAtNanos = nowNanos;
        notifyTransition(from, next, cause);
    }

    /// Queue one [PeerTransitionRecord] for this mutation (single record per mutation). Called
    /// while holding the per-peer monitor; delivery happens in [#flushTransitions] after the
    /// monitor is released.
    private void notifyTransition(Phase from, Phase to, String cause) {
        pendingTransitions.offerLast(new PeerTransitionRecord(peerId, from, to, cause, System.currentTimeMillis()));
    }

    /// Deliver queued transition records to the listener OUTSIDE the per-peer monitor.
    /// The queue preserves mutation order even when a racing thread flushes records another
    /// thread enqueued; each record is delivered exactly once.
    private void flushTransitions() {
        List<PeerTransitionRecord> toEmit;

        synchronized (this) {
            if (pendingTransitions.isEmpty()) {
                return;
            }

            toEmit = List.copyOf(pendingTransitions);
            pendingTransitions.clear();
        }

        toEmit.forEach(transitionListener::accept);
    }
}
