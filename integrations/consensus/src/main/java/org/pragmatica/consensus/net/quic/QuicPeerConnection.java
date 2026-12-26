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
import java.util.Deque;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.StreamType;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.handler.codec.quic.DefaultQuicStreamFrame;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicStreamChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.option;


/// Wraps a QUIC connection to a single peer with named streams.
///
/// Long-lived streams (consensus, KV store) are opened once and reused.
/// Short-lived streams (HTTP forward, DHT relay) are opened per exchange.
public final class QuicPeerConnection {
    /// Lazily (re)opens a missing long-lived lane stream on this live connection. Installed by the
    /// transport endpoint that built the connection (dialer/acceptor): it creates a fresh
    /// bidirectional stream, writes the lane preamble, installs the framing + data handler, registers
    /// the stream via [#registerStream], and calls back with the registered stream (or empty on
    /// failure). This restores the dial-path "all lanes present" invariant on the ACCEPTOR path,
    /// where [#registerPeerConnection] publishes the peer CONNECTED with ONLY the CONTROL lane and
    /// the data lanes register asynchronously as the dialer's preamble frames arrive — a write that
    /// races that window otherwise fails "No stream available" on a perfectly healthy link.
    @FunctionalInterface
    public interface LaneOpener {
        /// Open `lane` on the connection and invoke `onResult` with the registered stream (some) or
        /// empty when the open failed / the connection is dead. Asynchronous: `onResult` runs on the
        /// connection's event loop once the stream is created. No-op opener (the default) reports empty.
        @Contract
        void open(StreamType lane, Consumer<Option<QuicStreamChannel>> onResult);

        /// No-op opener: reports empty for every lane. Used for connections built by unit fixtures
        /// that never drive real streams, so lazy-open degrades to the BACKSTOP eviction path.
        static LaneOpener noop() {
            return (lane, onResult) -> onResult.accept(Option.empty());
        }
    }

    /// #718 — admission decision for a lazy lane (re)open: does THIS caller own the single in-flight
    /// open for the lane, or did it join one already running?
    ///
    /// Three outcomes were needed, not two, and that is the whole point of the type. The pre-#718 code
    /// expressed the open's result as `Option<QuicStreamChannel>`, where empty means "unhealable —
    /// evict the connection" (the BACKSTOP). A suppressed duplicate is NOT that: it is a healthy
    /// coalesce onto a healing lane, and reporting it as empty would fire the BACKSTOP eviction on
    /// every deduplicated message — converting a volume defect into a connection-churn defect.
    public sealed interface LaneOpenAdmission {
        /// No open was in flight for this lane: the caller owns it and must drive
        /// [QuicPeerConnection#openLane], then hand the opened stream every message that
        /// [QuicPeerConnection#completeLaneOpen] returns.
        record Started() implements LaneOpenAdmission {}

        /// An open for this lane was already in flight; the offered message joined its pending queue
        /// and will be written when that open completes. `oldestDropped` is true when the queue was at
        /// [QuicPeerConnection#PENDING_LANE_WRITES_MAX] and the oldest pending message was dropped to
        /// make room — the same drop-oldest policy, and the same reporting shape, as
        /// `PeerState.OfferOutcome.Queued`.
        record Coalesced(boolean oldestDropped) implements LaneOpenAdmission {}
    }

    /// #718 — bound on messages retained per (peer, lane) while one lane open is in flight.
    ///
    /// The coalescing window is a single lane-open round trip on an ALREADY-LIVE QUIC connection
    /// (create stream, write preamble) — sub-millisecond locally, one RTT at worst — so this bound is
    /// only ever reached by a genuine burst. 64 is chosen to mirror
    /// `initialMaxStreamsBidirectional(64)`, the very credit this dedup exists to stop exhausting:
    /// the connection retains at most as many queued messages per lane as it has streams in total.
    /// That tie is a deliberate aesthetic choice, not a derived figure.
    ///
    /// Worst-case retention is 64 x the largest framed message (a ~64KB DHT block response) per
    /// (peer, lane) — and only for a lane that is mid-open, which is the only way into this path.
    /// Overflow drops the OLDEST, which is strictly better than the behaviour it replaces: before
    /// #718 every one of these messages opened its own stream, and past the 64-stream credit they
    /// failed with `STREAM_LIMIT_ERROR` — losing the message AND burning the credit.
    static final int PENDING_LANE_WRITES_MAX = 64;

    private final NodeId peerId;
    private final Option<NodeId> initiator;
    /// The generation the dialer chose for this link (0 = none: a legacy dialer, or a link built without one).
    private final long generation;
    private final QuicChannel connection;
    private final QuicStreamChannel[] longLivedStreams;
    private final int consensusWatermarkLowBytes;
    private final int consensusWatermarkHighBytes;
    private volatile LaneOpener laneOpener = LaneOpener.noop();
    /// #2981 step 6: the labels the peer presented in its Hello. Set by the dialer after it verified the Hello
    /// response; empty on a link built without one (the acceptor passes inbound labels to the attach path itself).
    private volatile Map<String, String> helloLabels = Map.of();
    private volatile QuicActivityKick activityKick;
    /// #4801: run once, by the first message frame that arrives on this connection. Present only on an accepted link whose
    /// dialer has not sent one yet.
    private final AtomicReference<Option<Runnable>> onPeerFrame = new AtomicReference<>(Option.none());
    /// #4801: run once, when a lane may take frames again. Present only while the drain of the offline buffer is stopped.
    private final AtomicReference<Option<Runnable>> onLaneReady = new AtomicReference<>(Option.none());
    /// #1727 — per lane: writes handed to the stream and not yet accepted by quiche, and when the lane was
    /// last written. Read at supersede time to count what the immediate close would discard.
    private final AtomicIntegerArray pendingLaneWrites = new AtomicIntegerArray(StreamType.values().length);
    private final AtomicLongArray lastLaneWriteNanos = new AtomicLongArray(StreamType.values().length);
    /// #718 — lanes with a lazy open IN FLIGHT, each mapped to the messages waiting on it. A present
    /// key IS the in-flight marker; [#completeLaneOpen] removing it IS the release. Guarded by this
    /// instance's monitor.
    ///
    /// The marker lives on the CONNECTION, not in a `(peerId, lane)` map on the transport, and the
    /// lifetime is the reason: an eviction and re-dial builds a FRESH `QuicPeerConnection`, so a
    /// marker leaked by a callback that never fires dies with the connection that owned it. Keyed by
    /// peer id instead, the same leak would suppress lane healing for that peer permanently.
    private final Map<StreamType, Deque<byte[]>> inFlightLaneOpens = new EnumMap<>(StreamType.class);

    private QuicPeerConnection(NodeId peerId,
                               Option<NodeId> initiator,
                               long generation,
                               QuicChannel connection,
                               int consensusWatermarkLowBytes,
                               int consensusWatermarkHighBytes) {
        this.peerId = peerId;
        this.initiator = initiator;
        this.generation = generation;
        this.connection = connection;
        this.longLivedStreams = new QuicStreamChannel[StreamType.values().length];
        this.consensusWatermarkLowBytes = consensusWatermarkLowBytes;
        this.consensusWatermarkHighBytes = consensusWatermarkHighBytes;
    }

    /// Create a new peer connection wrapping a QUIC channel, using the default CONSENSUS
    /// stream write-buffer watermarks ([QuicTransportTuning] defaults).
    public static QuicPeerConnection quicPeerConnection(NodeId peerId, QuicChannel connection) {
        return new QuicPeerConnection(peerId,
                                      Option.none(),
                                      0L,
                                      connection,
                                      QuicTransportTuning.DEFAULT_WATERMARK_LOW_BYTES,
                                      QuicTransportTuning.DEFAULT_WATERMARK_HIGH_BYTES);
    }

    /// Create a new peer connection wrapping a QUIC channel with explicit CONSENSUS stream
    /// write-buffer watermarks. Used when the enclosing transport carries non-default tuning.
    public static QuicPeerConnection quicPeerConnection(NodeId peerId,
                                                        QuicChannel connection,
                                                        int consensusWatermarkLowBytes,
                                                        int consensusWatermarkHighBytes) {
        return new QuicPeerConnection(peerId,
                                      Option.none(),
                                      0L,
                                      connection,
                                      consensusWatermarkLowBytes,
                                      consensusWatermarkHighBytes);
    }

    /// The verified Hello endpoint identifies the dialer at both ends of the same connection.
    public static QuicPeerConnection quicPeerConnection(NodeId peerId, NodeId initiator, QuicChannel connection) {
        return quicPeerConnection(peerId, initiator, 0L, connection);
    }

    /// As above, for a link whose dialer chose `generation` (see [LinkRank]). A generation outside
    /// `[1, LinkRank.MAX_GENERATION]` leaves the link without a rank.
    public static QuicPeerConnection quicPeerConnection(NodeId peerId,
                                                        NodeId initiator,
                                                        long generation,
                                                        QuicChannel connection) {
        return new QuicPeerConnection(peerId,
                                      Option.some(initiator),
                                      generation,
                                      connection,
                                      QuicTransportTuning.DEFAULT_WATERMARK_LOW_BYTES,
                                      QuicTransportTuning.DEFAULT_WATERMARK_HIGH_BYTES);
    }

    public Option<NodeId> initiator() {
        return initiator;
    }

    /// The rank of this link in an arbitration against another link of the same pair; empty when the link has
    /// no dialer or no valid generation, in which case [PeerState] falls back to the legacy rule.
    Option<LinkRank> linkRank() {
        return LinkRank.linkRank(initiator, generation);
    }

    public NodeId peerId() {
        return peerId;
    }

    public QuicChannel connection() {
        return connection;
    }

    /// Record the labels the peer presented in its Hello (immutable copy).
    @Contract
    public void helloLabels(Map<String, String> labels) {
        this.helloLabels = Map.copyOf(labels);
    }

    /// The labels the peer presented in its Hello; empty when none were recorded.
    public Map<String, String> helloLabels() {
        return helloLabels;
    }

    /// Install the lazy lane-opener. Called by the transport endpoint that built this connection
    /// (dialer/acceptor) right after construction, so a write that finds a missing data lane can
    /// (re)open it on the live channel instead of failing. A `null` opener resets to the no-op.
    @Contract
    public void laneOpener(LaneOpener opener) {
        this.laneOpener = opener == null
                          ? LaneOpener.noop()
                          : opener;
    }

    /// #4801: `action` runs when the first message frame arrives on this connection. Installed before the link is bound.
    @Contract
    void onFirstPeerFrame(Runnable action) {
        onPeerFrame.set(Option.some(action));
    }

    /// A message frame arrived on this connection, so the peer took the link. Called before the frame is decoded.
    @Contract
    void peerFrameArrived() {
        runOnce(onPeerFrame);
    }

    boolean awaitsPeerFrame() {
        return onPeerFrame.get()
                          .isPresent();
    }

    /// #4801: `action` runs when a lane becomes writable, opens or ends.
    @Contract
    void onNextLaneReady(Runnable action) {
        onLaneReady.set(Option.some(action));
    }

    @Contract
    void laneReady() {
        runOnce(onLaneReady);
    }

    /// The emptiness check keeps the per-frame path free of an atomic write.
    @Contract
    private static void runOnce(AtomicReference<Option<Runnable>> slot) {
        if (slot.get().isPresent()) {
            slot.getAndSet(Option.none()).onPresent(Runnable::run);
        }
    }

    /// #4801: whether a write to `lane` is taken now rather than refused or queued. A lane without a stream takes nothing: the
    /// drain opens it first ([#beginLaneOpen(StreamType)]).
    synchronized boolean takesFrame(StreamType lane) {
        return ! inFlightLaneOpens.containsKey(lane) && usableStream(lane).map(QuicStreamChannel::isWritable)
                                                                    .or(false);
    }

    /// The stream a write to `lane` goes to: its own, or CONSENSUS while it has none.
    private Option<QuicStreamChannel> usableStream(StreamType lane) {
        return stream(lane).fold(() -> stream(StreamType.CONSENSUS), Option::some);
    }

    /// #1727 (M2) — install the activity kick: after a lane data write ([#noteLaneWrite]) a CONTROL-lane
    /// frame is written every 100 ms until 5 s pass with no data write. `frame` is the already-encoded
    /// KeepAlive; `suppressed` silences it (fault-injection blackhole). A connection whose channel has no
    /// event loop (unit fixtures) gets no kick.
    @Contract
    public void activityKick(byte[] frame, BooleanSupplier suppressed) {
        activityKick(frame, suppressed, QuicActivityKick.DEFAULT_INTERVAL_MS, QuicActivityKick.DEFAULT_WINDOW_MS);
    }

    @Contract
    void activityKick(byte[] frame, BooleanSupplier suppressed, long intervalMs, long windowMs) {
        if (activityKick != null) {
            return;
        }

        Option.option(connection.eventLoop()).onPresent(loop -> activityKick = new QuicActivityKick(() -> stream(StreamType.CONTROL),
                                                                                                    loop,
                                                                                                    connection::isActive,
                                                                                                    suppressed,
                                                                                                    frame,
                                                                                                    intervalMs,
                                                                                                    windowMs));
    }

    /// #1727 — a write on `lane` was handed to its stream: it is unflushed until [#laneWriteCompleted], and
    /// opens or extends the activity kick window.
    ///
    /// CONTROL is not accounted: the transport's own 1 s KeepAlive rides it, so counting it would put one lane
    /// "at risk" on every idle link (found by v-2023). CONTROL traffic is not part of the risk figure.
    @Contract
    void laneWriteStarted(StreamType lane) {
        if (lane == StreamType.CONTROL) {
            return;
        }

        pendingLaneWrites.incrementAndGet(lane.streamIndex());
        lastLaneWriteNanos.set(lane.streamIndex(), System.nanoTime());
        noteLaneWrite();
    }

    /// #1727 — the write on `lane` completed (accepted by quiche, or failed).
    @Contract
    void laneWriteCompleted(StreamType lane) {
        if (lane == StreamType.CONTROL) {
            return;
        }

        pendingLaneWrites.decrementAndGet(lane.streamIndex());
    }

    /// #1727 — lanes whose writes an immediate close of this connection would discard, as far as it is
    /// observable: lanes with unflushed writes, and lanes written within [#SUPERSEDE_RISK_WINDOW_NANOS].
    LaneWriteRisk laneWritesAtRisk(long nowNanos) {
        var unflushed = 0;
        var recent = 0;
        var atRisk = 0;

        for (var lane : StreamType.values()) {
            var index = lane.streamIndex();
            var isUnflushed = pendingLaneWrites.get(index) > 0;
            var written = lastLaneWriteNanos.get(index);
            var isRecent = written != 0 && nowNanos - written <= SUPERSEDE_RISK_WINDOW_NANOS;

            unflushed += isUnflushed
                         ? 1
                         : 0;
            recent += isRecent
                      ? 1
                      : 0;
            atRisk += isUnflushed || isRecent
                      ? 1
                      : 0;
        }

        return new LaneWriteRisk(unflushed, recent, atRisk);
    }

    /// Lanes at risk at close time: `lanesAtRisk` counts a lane once even if it is both unflushed and recent.
    record LaneWriteRisk(int unflushedLanes, int recentLanes, int lanesAtRisk) {}

    /// A guess, not a derived figure: long enough to cover a LAN round trip plus a PTO or two for a write that
    /// is still unacked, short enough that a lane idle for a while does not count. Tune from the campaign data.
    static final long SUPERSEDE_RISK_WINDOW_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(2);

    /// #1727 (M2) — a lane data write was accepted on one of this connection's streams.
    @Contract
    public void noteLaneWrite() {
        Option.option(activityKick).onPresent(QuicActivityKick::noteDataWrite);
    }

    /// Visible for tests: the kick was stopped (the connection closed).
    boolean activityKickStopped() {
        return Option.option(activityKick)
                     .map(QuicActivityKick::isStopped)
                     .or(false);
    }

    /// Visible for tests: the kick's window is open (a tick is scheduled); false once it closed by itself.
    boolean activityKickRunning() {
        return Option.option(activityKick)
                     .map(QuicActivityKick::isRunning)
                     .or(false);
    }

    /// Visible for tests: kick frames sent so far.
    long activityKicksSent() {
        return Option.option(activityKick)
                     .map(QuicActivityKick::kicksSent)
                     .or(0L);
    }

    /// Lazily (re)open a missing long-lived `lane` stream on this live connection, invoking
    /// `onResult` with the registered stream (some) or empty on failure. Delegates to the installed
    /// [LaneOpener]; the default no-op opener reports empty (no live channel to open against).
    @Contract
    public void openLane(StreamType lane, Consumer<Option<QuicStreamChannel>> onResult) {
        laneOpener.open(lane, onResult);
    }

    /// #718 — admit `bytes` to the single in-flight lazy open for `lane`, starting one if none is
    /// running. Returns [LaneOpenAdmission.Started] to exactly one caller per open cycle; that caller
    /// drives [#openLane] and must pair this with [#completeLaneOpen].
    ///
    /// Without this gate the lazy re-open fired once PER OUTBOUND MESSAGE whose lane was missing, and
    /// each one created a stream: 1,570 attempted opens in one measured 72-second run, of which the
    /// 857 that failed were *exactly* the 857 `STREAM_LIMIT_ERROR`s — equal counts, in every arm. One
    /// transiently missing lane was being converted into exhaustion of the 64-stream credit for the
    /// whole connection.
    public synchronized LaneOpenAdmission beginLaneOpen(StreamType lane, byte[] bytes) {
        var pending = inFlightLaneOpens.get(lane);

        if (pending == null) {
            inFlightLaneOpens.put(lane, freshPendingQueue(bytes));

            return new LaneOpenAdmission.Started();
        }

        var wasFull = pending.size() >= PENDING_LANE_WRITES_MAX;

        if (wasFull) {
            pending.pollFirst();
        }

        pending.offerLast(bytes);

        return new LaneOpenAdmission.Coalesced(wasFull);
    }

    /// #4801 — as [#beginLaneOpen(StreamType, byte\[\])], with no message waiting on the open: the frames stay in the offline
    /// buffer until the lane is there. False when a write to the lane already has a stream or an open is in flight.
    synchronized boolean beginLaneOpen(StreamType lane) {
        if (inFlightLaneOpens.containsKey(lane) || usableStream(lane).isPresent()) {
            return false;
        }

        inFlightLaneOpens.put(lane, new ArrayDeque<>());

        return true;
    }

    /// #718 — release the in-flight marker for `lane` and hand back every message that was waiting on
    /// it, oldest first, including the one offered by the caller that got
    /// [LaneOpenAdmission.Started]. Must be called on BOTH outcomes of the open — success and failure
    /// — or the marker leaks and the lane can never be healed again on this connection. Returns an
    /// empty list when no open was in flight, so a duplicate call is inert rather than harmful.
    public synchronized List<byte[]> completeLaneOpen(StreamType lane) {
        var pending = inFlightLaneOpens.remove(lane);

        return pending == null
               ? List.of()
               : List.copyOf(pending);
    }

    /// Visible for tests: lanes currently holding an in-flight lazy open.
    synchronized int inFlightLaneOpenCount() {
        return inFlightLaneOpens.size();
    }

    private static Deque<byte[]> freshPendingQueue(byte[] bytes) {
        var queue = new ArrayDeque<byte[]>();

        queue.offerLast(bytes);

        return queue;
    }

    /// The lane `stream` is registered under on this connection, if any. Accounting is keyed by the stream
    /// actually written, not by the message's lane: a message falls back to the CONSENSUS stream when its own
    /// lane has none.
    Option<StreamType> laneOf(QuicStreamChannel stream) {
        for (var lane : StreamType.values()) {
            if (longLivedStreams[lane.streamIndex()] == stream) {
                return Option.some(lane);
            }
        }

        return Option.none();
    }

    /// Get a long-lived stream, if already opened.
    public Option<QuicStreamChannel> stream(StreamType type) {
        return option(longLivedStreams[type.streamIndex()]);
    }

    /// Register a long-lived stream for the given type.
    ///
    /// For [StreamType#CONSENSUS] the stream's write-buffer high-watermark is raised
    /// (default 256KB low / 1MB high — see [QuicTransportTuning]) so that bursts of
    /// consensus commands fit in the write buffer before `isWritable()` flips false. This
    /// is the first line of defence against the consensus-send backpressure defect; the
    /// async retry wrap in `QuicClusterNetwork.writeIfWritable` is the safety net for the
    /// pathological case. `WriteBufferWaterMark` is a Netty `ChannelConfig` facility and is
    /// supported by the incubator `QuicStreamChannel`'s config.
    /// #718 — a re-registration that REPLACES a live stream retires the one it displaced. The
    /// overwrite was silent before: nothing can look the old stream up again, so it stayed open,
    /// unreachable, holding one of the connection's 64 bidirectional stream credits for the lifetime
    /// of the connection. That is a credit leak on the exact resource the lazy-open storm exhausts.
    ///
    /// #1578 — which stream a lane keeps is decided by [#outranks], not by arrival order. Both ends
    /// of a connection see the same streams under the same ids, so ranking by id makes both ends keep
    /// the SAME stream without negotiating; arrival order differs between the ends, and choosing by it
    /// left each end writing into a stream the other had displaced. A candidate that does not outrank
    /// the live incumbent is not installed and is retired instead.
    ///
    /// A retired stream is finished, not closed: see [#retire]. Returns the stream the lane resolves
    /// to after the call — the candidate, or the incumbent that kept the lane — so a caller holding
    /// messages for the lane writes them to the stream that will carry the lane from now on.
    public QuicStreamChannel registerStream(StreamType type, QuicStreamChannel channel) {
        if (type == StreamType.CONSENSUS) {
            channel.config()
                   .setWriteBufferWaterMark(new WriteBufferWaterMark(consensusWatermarkLowBytes,
                                                                     consensusWatermarkHighBytes));
        }

        var incumbent = longLivedStreams[type.streamIndex()];

        if (keepsLane(option(incumbent), channel)) {
            retire(type, channel, incumbent);

            return incumbent;
        }

        longLivedStreams[type.streamIndex()] = channel;
        retire(type, incumbent, channel);

        return channel;
    }

    private static boolean keepsLane(Option<QuicStreamChannel> incumbent, QuicStreamChannel candidate) {
        return incumbent.filter(current -> current != candidate
                                           && current.isActive()
                                           && !outranks(candidate, current))
                        .isPresent();
    }

    /// #1578 — the lane-ownership rule, identical at both ends. A stream opened by the DIALER (the
    /// QUIC client: stream-id bit 0 clear, RFC 9000 §2.1) outranks one opened by the acceptor, and
    /// between two streams opened by the same side the newer (higher id) wins. The acceptor's lazily
    /// opened lane is therefore a stand-in, kept only until a dialer-opened stream for the lane
    /// exists. Equal ids never occur for two distinct live streams of one connection; the candidate
    /// wins a tie so a re-registration keeps its pre-#1578 replace semantics.
    static boolean outranks(QuicStreamChannel candidate, QuicStreamChannel incumbent) {
        var candidateByDialer = openedByDialer(candidate);

        return candidateByDialer == openedByDialer(incumbent)
               ? candidate.streamId() >= incumbent.streamId()
               : candidateByDialer;
    }

    private static boolean openedByDialer(QuicStreamChannel stream) {
        return (stream.streamId() & 0x1L) == 0;
    }

    /// Retires a stream that no longer carries `type`. Only the side that OPENED the stream finishes
    /// it, and it finishes gracefully: a FIN queued behind every write already on the stream, so
    /// those writes are delivered before the stream ends — `close()` would discard them. The other
    /// side keeps reading until that FIN arrives and the stream closes on its own, returning the
    /// credit. A side never finishes a stream the other side opened, because under [#outranks] the
    /// other side may still be writing into it until it learns of the winner. An already-dead stream,
    /// or re-registering the lane's own stream, is a no-op.
    @Contract
    private void retire(StreamType type, QuicStreamChannel retired, QuicStreamChannel kept) {
        if (retired == null || retired == kept || !retired.isActive() || !retired.isLocalCreated()) {
            return;
        }

        log.debug("Finishing superseded {} stream {} for peer {} — {} carries the lane",
                  type,
                  retired.streamId(),
                  peerId,
                  kept.streamId());
        var _ = retired.writeAndFlush(laneEndFrame());
    }

    /// #1727 (M1) — the frame that ends a lane: a zero-length frame (the 4-byte length prefix, zero
    /// payload) carrying the FIN. A bare FIN is not safe: quiche drops a FIN that first arrives on a
    /// retransmission of data the receiver has already read, so the FIN is never surfaced and the
    /// handover stalls. Here the FIN rides on bytes that are new to every copy of the stream, and the
    /// receiver ends the lane on the frame itself ([QuicLaneDataHandler]) without depending on the FIN.
    /// The prefix is written raw: a [DefaultQuicStreamFrame] bypasses the pipeline's length prepender.
    /// No other writer produces a zero-length frame — every message encodes to at least its type tag.
    static DefaultQuicStreamFrame laneEndFrame() {
        return new DefaultQuicStreamFrame(Unpooled.wrappedBuffer(new byte[LENGTH_PREFIX_BYTES]), true);
    }

    /// #1727 (M1) — the error-path finish: end the lane with the marker, THEN close. A bare close() sends a
    /// bare FIN, which the peer may never see (see [#laneEndFrame]), so it would not release its lane.
    ///
    /// An error path must never be able to hang. A stream that is dead or not writable (flow-control
    /// blocked: the marker would queue behind the blocked writes and its future would wait for credit the
    /// peer may never grant) is closed at once; otherwise the close is also scheduled as a bounded backstop,
    /// so it happens whether or not the marker write completes.
    @Contract
    static void endLaneThenClose(ChannelHandlerContext ctx) {
        endLaneThenClose(ctx, CLOSE_BACKSTOP_MS);
    }

    @Contract
    static void endLaneThenClose(ChannelHandlerContext ctx, long backstopMs) {
        var channel = ctx.channel();

        if (!channel.isActive() || !channel.isWritable()) {
            ctx.close();

            return;
        }

        var closed = new AtomicBoolean();
        Runnable closeOnce = () -> closeOnce(ctx, closed);

        ctx.writeAndFlush(laneEndFrame()).addListener(_ -> closeOnce.run());
        ctx.executor().schedule(closeOnce, backstopMs, TimeUnit.MILLISECONDS);
    }

    private static void closeOnce(ChannelHandlerContext ctx, AtomicBoolean closed) {
        if (closed.compareAndSet(false, true)) {
            ctx.close();
        }
    }

    /// #1578 — `stream` ended from the other side: its FIN arrived (the other side retired it under
    /// [#outranks] or closed it) or the stream is gone. If `type` still resolves to it, the lane is
    /// released, so the next write re-opens it or the other side's winning stream takes it instead of
    /// writes going into a stream nobody reads. This side then finishes its own half, so a stream
    /// both sides have stopped using ends and returns its credit.
    @Contract
    public void streamEnded(StreamType type, QuicStreamChannel stream) {
        if (longLivedStreams[type.streamIndex()] == stream) {
            longLivedStreams[type.streamIndex()] = null;
            log.debug("{} stream {} for peer {} ended from the other side — lane released",
                      type,
                      stream.streamId(),
                      peerId);
        }

        if (stream.isActive()) {
            var _ = stream.writeAndFlush(laneEndFrame());
        }
    }

    /// Check if the underlying QUIC connection is active.
    public boolean isActive() {
        return connection.isActive();
    }

    /// #2030 — how long [#closeAfterDrain] waits for the lane streams to finish before it closes anyway.
    static final long DRAIN_BOUND_MS = 2_000;

    /// #2030 — close the LOSER of a dual-dial race without discarding what is already written on it. The peer is alive
    /// (it dialed us at the same time), so each lane stream is finished with the end marker, which queues behind every
    /// write already on the stream, and the connection is closed once every lane stream has closed — the peer finishes
    /// its half when it reads the marker — or after [#DRAIN_BOUND_MS], whichever comes first. Nothing new is written
    /// here: the connection is already unbound, so the transport routes new frames over the surviving link. A
    /// connection with no event loop (unit fixtures) or no live stream is closed at once.
    @Contract
    void closeAfterDrain(long boundMs, Consumer<DrainEnd> onEnded) {
        var loop = connection.eventLoop();
        var open = openLaneStreams();

        Option.option(activityKick).onPresent(QuicActivityKick::stop);
        if (loop == null || open.isEmpty() || !connection.isActive()) {
            closeAsync();

            return;
        }

        var remaining = new AtomicInteger(open.size());
        var closed = new AtomicBoolean();
        Consumer<DrainEnd> endWith = end -> {
            if (closed.compareAndSet(false, true)) {
                closeAsync();
                onEnded.accept(end);
            }
        };

        if (!scheduleBound(loop, () -> endWith.accept(DrainEnd.BOUND_HIT), boundMs)) {
            // The loop is terminating (the group is shutting down mid-supersede): nothing can run the drain, and Netty
            // is closing the channel anyway. Close here rather than let the rejection escape into the arbitration.
            closeAsync();

            return;
        }

        open.forEach(stream -> finishLane(stream, remaining, () -> endWith.accept(DrainEnd.FLUSHED)));
    }

    /// How a drain ended: every lane stream had closed, or the bound passed first.
    enum DrainEnd {
        FLUSHED,
        BOUND_HIT
    }

    /// Whether the bound timer could be armed; false when the event loop no longer accepts tasks.
    @Contract
    @SuppressWarnings("JBCT-EX-03")  // Netty boundary: a terminated loop rejects with an exception
    private static boolean scheduleBound(io.netty.channel.EventLoop loop, Runnable bound, long boundMs) {
        try {
            loop.schedule(bound, boundMs, TimeUnit.MILLISECONDS);

            return true;
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return false;
        }
    }

    private void finishLane(QuicStreamChannel stream, AtomicInteger remaining, Runnable closeOnce) {
        stream.closeFuture().addListener(_ -> closeWhenLast(remaining, closeOnce));
        var _ = stream.writeAndFlush(laneEndFrame());
    }

    private static void closeWhenLast(AtomicInteger remaining, Runnable closeOnce) {
        if (remaining.decrementAndGet() == 0) {
            closeOnce.run();
        }
    }

    private List<QuicStreamChannel> openLaneStreams() {
        var open = new ArrayList<QuicStreamChannel>();

        for (var stream : longLivedStreams) {
            if (stream != null && stream.isActive()) {
                open.add(stream);
            }
        }

        return open;
    }

    @Contract
    private void closeAsync() {
        var _ = connection.close();
    }

    /// #4716: the application close code of a link the acceptor does not keep (tombstoned peer, lost arbitration). The dialer
    /// tells this refusal from every other close by the code alone.
    static final int REFUSED_CLOSE_CODE = 0x4716;

    /// #4716: close a link whose Hello was never answered, with [#REFUSED_CLOSE_CODE]. The streams are not closed first: a
    /// stream end that reached the dialer ahead of the code would fail its dial as an unidentified close.
    @Contract
    void closeRefused() {
        Option.option(activityKick).onPresent(QuicActivityKick::stop);
        var _ = connection.close(true, REFUSED_CLOSE_CODE, Unpooled.EMPTY_BUFFER);
    }

    /// Close all streams and the underlying connection.
    public Promise<Unit> close() {
        return Promise.lift(cause -> QuicTransportError.ConnectionCloseFailed.FACTORY.apply(Causes.fromThrowable(cause)),
                            this::closeSync);
    }

    @Contract
    @SuppressWarnings("JBCT-UTIL-01")
    private void closeSync() throws Exception {
        Option.option(activityKick).onPresent(QuicActivityKick::stop);
        closeLongLivedStreams();
        connection.close().sync();
    }

    private static final int LENGTH_PREFIX_BYTES = 4;
    static final long CLOSE_BACKSTOP_MS = 1_000;
    private static final Logger log = LoggerFactory.getLogger(QuicPeerConnection.class);

    private void closeLongLivedStreams() {
        for (int i = 0; i < longLivedStreams.length; i++) {
            var stream = longLivedStreams[i];

            if (stream != null && stream.isActive()) {
                stream.close();
            }

            longLivedStreams[i] = null;
        }
    }
}
