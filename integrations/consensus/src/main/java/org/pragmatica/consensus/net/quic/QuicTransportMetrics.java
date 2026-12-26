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

import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.IntSupplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.lang.Contract;
import org.pragmatica.messaging.StreamType;


/// Thread-safe QUIC transport metrics using atomic counters.
///
/// Tracks connection lifecycle, handshakes, and message throughput
/// for the QUIC cluster network. Counters use [LongAdder] for
/// high-throughput, low-contention accumulation.
public final class QuicTransportMetrics {
    /// #3154: exported family names; the lane (and site) is a key suffix in [#snapshot] and a tag on Prometheus.
    public static final String REFUSED_METRIC = "quic_refused_total";
    public static final String DROPPED_AFTER_SENT_METRIC = "quic_dropped_after_sent_total";

    private final AtomicInteger activeConnections = new AtomicInteger(0);
    private final LongAdder handshakeTotal = new LongAdder();
    private final LongAdder handshakeFailures = new LongAdder();
    /// #1489: every failed dial, whatever the stage. `handshakeFailures` counts only TLS handshake failures.
    private final LongAdder dialFailures = new LongAdder();
    /// #1578: dials abandoned before their QUIC handshake because the peer went CONNECTED over another link.
    private final LongAdder dialsAbandoned = new LongAdder();
    /// #4801: frames that reached the dialer's CONTROL lane before it had admitted the acceptor, and were dropped.
    private final LongAdder framesDuringAdmission = new LongAdder();
    private final LongAdder messagesSent = new LongAdder();
    private final LongAdder messagesReceived = new LongAdder();
    private final LongAdder writeFailures = new LongAdder();
    private final LongAdder backpressureDrops = new LongAdder();
    private final LongAdder offlineExpired = new LongAdder();
    private final LongAdder backpressureQueued = new LongAdder();
    private final LongAdder backpressureRetries = new LongAdder();
    /// Frames held in the peers' offline buffers right now, read from the buffers themselves at every snapshot.
    /// Not a counter kept beside them: the buffers have three exits (flush on connect, oldest evicted when full,
    /// clear on peer removal), and a counter would drift with any exit it missed (D-W1C-06).
    private volatile IntSupplier backpressureQueueDepth = () -> 0;
    /// Count of lazy lane (re)opens triggered by a write that found a CONNECTED peer with a missing
    /// data lane (the QUIC reconnect stream-zombie). One increment per write that took the lazy-open
    /// PRIMARY heal path, regardless of whether the open later succeeds.
    private final LongAdder streamZombieLazyOpens = new LongAdder();
    /// Count of stream-zombie BACKSTOP evictions: a write found a CONNECTED peer with no usable
    /// stream AND the lazy open could not heal it, so the connection was evicted for a clean re-dial.
    private final LongAdder streamZombieEvictions = new LongAdder();
    /// #718: count of writes that joined a lazy lane open ALREADY in flight instead of starting their
    /// own. This is the deduplication's yield, and reading it against [#streamZombieLazyOpens] is how
    /// the fix is observed in a live cluster: before #718 every one of these was its own stream, and
    /// past the 64-stream credit every one became a `STREAM_LIMIT_ERROR`.
    private final LongAdder streamZombieLazyOpenCoalesced = new LongAdder();
    /// #718: count of pending messages DROPPED because the per-(peer, lane) queue was already at
    /// `QuicPeerConnection.PENDING_LANE_WRITES_MAX` when another message arrived during the open
    /// window. Counted rather than warned — the log line is DEBUG, because an unbounded WARN on a hot
    /// send path is the defect #718 exists to remove. A persistently non-zero value here means the
    /// bound is too small for the offered load, not that the dedup is misbehaving.
    private final LongAdder streamZombieLazyOpenDrops = new LongAdder();
    /// #1578: writes re-sent once on the stream their lane resolves to now, because the stream or
    /// connection they were written to was retired under them — the lane moved to the stream
    /// `QuicPeerConnection.registerStream` kept, or a duplicate dial replaced the connection. Non-zero
    /// is expected around a lane-ownership change or a dual dial; each one is a message that would
    /// otherwise have been lost with only a write-failure line to show for it.
    private final LongAdder retiredStreamResends = new LongAdder();
    /// #487: count of sends DROPPED to a peer with no PeerState (dead or never-connected). Counts EVERY
    /// drop, not just the rate-limited WARNs, so ops see true drop volume (the invisibility of this class
    /// hid the #467/#457 self-send drops for months).
    private final LongAdder dropToUnknownPeer = new LongAdder();
    /// #726: PAYLOAD bytes handed to the channel on send — the serialized frame passed to
    /// `writeAndFlush`, before QUIC adds framing, TLS encryption overhead, or retransmits. Not a
    /// wire-byte or bandwidth figure; do not treat it as one.
    private final LongAdder bytesSent = new LongAdder();
    /// #726: PAYLOAD bytes decoded from the buffer on receive — the frame read out of the QUIC
    /// stream lane after the pipeline has already stripped QUIC/TLS overhead. Symmetric with
    /// [#bytesSent] on the same honesty boundary.
    private final LongAdder bytesReceived = new LongAdder();
    /// #964: inbound messages DROPPED because their type tag names no codec on this node — the
    /// signature of a peer running a codec version this node does not have. Counted separately from
    /// every other decode failure because the two call for opposite operator actions: this one means
    /// "finish the rolling upgrade", a decode failure on a KNOWN tag means "a frame or a codec is
    /// broken". Before this counter the two shared one log line and neither had a number at all.
    private final LongAdder unknownTypeTagDrops = new LongAdder();
    /// Inbound messages dropped because their connection peer or claimed sender is a NodeId retired by
    /// a boot-token conflict (terminal removal) — non-zero means a refused process is still sending.
    private final LongAdder bootTokenDrops = new LongAdder();
    /// #1535: inbound wired messages refused after being counted as received, one counter per refusal
    /// predicate so an operator can tell which gate is dropping traffic: a claimed origin that is not the
    /// authenticated peer, the installed inbound message policy, and the test-only fault filter.
    private final LongAdder unboundDrops = new LongAdder();
    private final LongAdder policyDrops = new LongAdder();
    private final LongAdder faultFilterDrops = new LongAdder();
    /// #1727: connections closed at once because a fresh handshake superseded them, and the lane streams
    /// (unflushed or recently written) that close put at risk of discarding writes. Decides whether a
    /// drain-before-close is worth building.
    private final LongAdder supersededCloses = new LongAdder();
    private final LongAdder supersededLaneStreamsAtRisk = new LongAdder();
    /// #2030: how the drain of a dual-dial loser ended — every lane flushed, or the bound passed first.
    private final LongAdder loserDrainsFlushed = new LongAdder();
    private final LongAdder loserDrainsBoundHit = new LongAdder();
    /// #2583 P0: frames reported `Sent` (accepted locally) that this node then dropped, one counter per (lane, site) --
    /// `droppedAfterSent.<lane>.<site>`, sites D1-D9 of [DropSite]. Kept apart from [#backpressureDrops] and
    /// [#writeFailures], which a refusal (a frame NOT reported Sent) also moves. [#snapshot] exports every (lane, site)
    /// under [#droppedAfterSentExportKey], 0 included, so its key set stays fixed (#3154).
    private final Map<String, LongAdder> droppedAfterSent = new ConcurrentHashMap<>();
    /// #2583 P0: sends refused with `BackpressureRefused` (never written), per lane. Counts every refusal, including
    /// the ones whose WARN the rate limit suppressed.
    private final Map<StreamType, LongAdder> refusedByLane = new ConcurrentHashMap<>();

    /// The post-`Sent` loss sites of the #2583 inventory. `token` is the `<site>` part of the counter name.
    public enum DropSite {
        /// D1: a frame drained from the offline buffer on reattach whose write was refused or failed to encode.
        DRAIN("drain"),
        /// D2: a message pending on a lazily opened lane whose write was refused.
        PENDING_LANE_WRITE("pendingLaneWrite"),
        /// D3: a CONSENSUS/DHT backpressure retry that gave up.
        RETRY_GAVE_UP("retryGaveUp"),
        /// D4: a write future that completed as a failure.
        WRITE_FAILED("writeFailed"),
        /// D5: the offline buffer evicted its oldest frame to make room.
        OFFLINE_OLDEST("offlineOldest"),
        /// D6: the lane-open pending queue evicted its oldest message to make room.
        LANE_OPEN_OLDEST("laneOpenOldest"),
        /// D7: a lane open failed on a replaced connection and the bound connection had no live stream.
        REPLACED_CONNECTION("replacedConnection"),
        /// D8: a lane open failed on the bound connection; the backstop evicts it and the pending messages are never written.
        BACKSTOP_EVICTION("backstopEviction"),
        /// D9: a backpressure retry entered for a peer already REMOVED.
        REMOVED_AT_RETRY("removedAtRetry");
        private final String token;
        DropSite(String token) {
            this.token = token;
        }
        public String token() {
            return token;
        }
    }

    private QuicTransportMetrics() {}

    public static QuicTransportMetrics quicTransportMetrics() {
        return new QuicTransportMetrics();
    }

    /// Names where `quic_backpressure_queue_depth` is read from, at every snapshot. Until a network binds its offline
    /// buffers the gauge reads zero. Bound after construction, not passed to the factory, so a test that substitutes
    /// the metrics object through the factory still gets the real gauge.
    @Contract
    public void bindBackpressureQueueDepth(IntSupplier source) {
        backpressureQueueDepth = source;
    }

    // --- Recording methods ---
    @Contract
    public void onConnectionEstablished() {
        activeConnections.incrementAndGet();
        handshakeTotal.increment();
    }

    @Contract
    public void onConnectionClosed() {
        activeConnections.decrementAndGet();
    }

    /// #1489: a QUIC connect that failed in its TLS handshake ([QuicTransportError.HandshakeFailed]) only.
    @Contract
    public void onHandshakeFailure() {
        handshakeFailures.increment();
    }

    /// #1489: any failed dial — unreachable, refused, timed out, identity or boot-token rejection, TLS.
    @Contract
    public void onDialFailure() {
        dialFailures.increment();
    }

    @Contract
    public void onFrameDuringAdmission() {
        framesDuringAdmission.increment();
    }

    @Contract
    public void onDialAbandoned() {
        dialsAbandoned.increment();
    }

    @Contract
    public void onMessageSent() {
        messagesSent.increment();
    }

    @Contract
    public void onMessageReceived() {
        messagesReceived.increment();
    }

    @Contract
    public void onWriteFailure() {
        writeFailures.increment();
    }

    /// #2583 P0: records `frames` frames, already reported `Sent`, dropped at `site` on `lane`. Zero frames (a site that
    /// discarded an empty batch) records nothing, so no counter exists until a frame was lost there.
    @Contract
    public void onDroppedAfterSent(StreamType lane, DropSite site, long frames) {
        if (frames > 0) {
            droppedAfterSent.computeIfAbsent(droppedAfterSentKey(lane, site), _ -> new LongAdder()).add(frames);
        }
    }

    /// #2583 P0: records one send refused with `BackpressureRefused` on `lane`.
    @Contract
    public void onRefused(StreamType lane) {
        refusedByLane.computeIfAbsent(lane, _ -> new LongAdder()).increment();
    }

    @Contract
    public void onBackpressureDrop() {
        backpressureDrops.increment();
    }

    /// Records request frames dropped at the offline-buffer flush because their caller had already given up (#1996).
    @Contract
    public void onOfflineExpired(long frames) {
        offlineExpired.add(frames);
    }

    /// Records that a CONSENSUS send hit the write high-watermark and was handed to the
    /// async retry path (instead of being silently dropped). One increment per backpressured
    /// CONSENSUS send that enters retry — not per retry attempt.
    @Contract
    public void onBackpressureRetry() {
        backpressureRetries.increment();
    }

    @Contract
    public void onBackpressureQueued() {
        backpressureQueued.increment();
    }

    /// Records that a write found a CONNECTED peer with a missing data lane and took the lazy-open
    /// heal path (the stream-zombie PRIMARY fix).
    @Contract
    public void onStreamZombieLazyOpen() {
        streamZombieLazyOpens.increment();
    }

    /// Records a stream-zombie BACKSTOP eviction: a CONNECTED peer with no usable stream that the
    /// lazy open could not heal, evicted for a clean re-dial.
    @Contract
    public void onStreamZombieEviction() {
        streamZombieEvictions.increment();
    }

    /// #718: records a write that joined a lazy lane open already in flight rather than opening a
    /// second stream for the same lane.
    @Contract
    public void onStreamZombieLazyOpenCoalesced() {
        streamZombieLazyOpenCoalesced.increment();
    }

    /// #718: records a pending message dropped because the per-(peer, lane) queue was full while the
    /// lane open was in flight. Drop-oldest, mirroring the offline buffer.
    @Contract
    public void onStreamZombieLazyOpenDrop() {
        streamZombieLazyOpenDrops.increment();
    }

    /// #1578: records a write re-sent on the stream its lane resolves to now, after its own stream or
    /// connection was retired.
    @Contract
    public void onRetiredStreamResend() {
        retiredStreamResends.increment();
    }

    /// #487: records a send DROPPED to a peer with no PeerState. Every drop is counted, whether or not
    /// the accompanying WARN was rate-limited.
    @Contract
    public void onDropToUnknownPeer() {
        dropToUnknownPeer.increment();
    }

    /// #726: records PAYLOAD bytes handed to the channel on send, at the lane boundary — before
    /// QUIC framing, TLS overhead, or retransmits. Never call the resulting counter "bandwidth".
    @Contract
    public void onBytesSent(long byteCount) {
        bytesSent.add(byteCount);
    }

    /// #726: records PAYLOAD bytes decoded from the buffer on receive, at the lane boundary —
    /// after the pipeline has already stripped QUIC/TLS overhead. Never call the resulting
    /// counter "bandwidth".
    @Contract
    public void onBytesReceived(long byteCount) {
        bytesReceived.add(byteCount);
    }

    /// #1727: a superseded connection was closed at once with `lanesAtRisk` lane streams holding unflushed or
    /// recent writes.
    @Contract
    public void onSupersededClose(int lanesAtRisk) {
        supersededCloses.increment();
        supersededLaneStreamsAtRisk.add(lanesAtRisk);
    }

    /// #2030: a drained loser closed; `flushed` is true when every lane had closed, false when the bound passed first.
    @Contract
    public void onLoserDrainEnded(boolean flushed) {
        (flushed
         ? loserDrainsFlushed
         : loserDrainsBoundHit).increment();
    }

    public long loserDrainsFlushedCount() {
        return loserDrainsFlushed.sum();
    }

    public long loserDrainsBoundHitCount() {
        return loserDrainsBoundHit.sum();
    }

    public long supersededCloseCount() {
        return supersededCloses.sum();
    }

    public long supersededLaneStreamsAtRiskCount() {
        return supersededLaneStreamsAtRisk.sum();
    }

    /// #964: records an inbound message dropped because its type tag names no codec here.
    @Contract
    public void onUnknownTypeTagDrop() {
        unknownTypeTagDrops.increment();
    }

    /// Records an inbound message dropped because it came from a retired (boot-token) identity.
    @Contract
    public void onBootTokenDrop() {
        bootTokenDrops.increment();
    }

    /// #1535: records an inbound message whose claimed origin is not the authenticated peer; returns the total.
    public long onUnboundDrop() {
        unboundDrops.increment();

        return unboundDrops.sum();
    }

    /// #1535: records an inbound message refused by the installed inbound message policy; returns the total.
    public long onPolicyDrop() {
        policyDrops.increment();

        return policyDrops.sum();
    }

    /// #1535: records an inbound message dropped by the fault filter; returns the total.
    public long onFaultFilterDrop() {
        faultFilterDrops.increment();

        return faultFilterDrops.sum();
    }

    // --- Snapshot ---
    /// Returns a snapshot of all QUIC transport metrics as a map
    /// suitable for JSON serialization and Prometheus exposition.
    @SuppressWarnings("JBCT-PAT-01")  // Metrics snapshot assembly
    public Map<String, Number> snapshot() {
        var metrics = new java.util.HashMap<String, Number>();

        metrics.put("quic_active_connections", activeConnections.get());
        metrics.put("quic_handshake_total", handshakeTotal.sum());
        metrics.put("quic_handshake_failures_total", handshakeFailures.sum());
        metrics.put("quic_dial_failures_total", dialFailures.sum());
        metrics.put("quic_dial_abandoned_total", dialsAbandoned.sum());
        metrics.put("quic_frames_during_admission_total", framesDuringAdmission.sum());
        metrics.put("quic_messages_sent_total", messagesSent.sum());
        metrics.put("quic_messages_received_total", messagesReceived.sum());
        metrics.put("quic_write_failures_total", writeFailures.sum());
        metrics.put("quic_backpressure_drops_total", backpressureDrops.sum());
        metrics.put("quic_offline_expired_total", offlineExpired.sum());
        metrics.put("quic_backpressure_queued_total", backpressureQueued.sum());
        metrics.put("quic_backpressure_retries_total", backpressureRetries.sum());
        metrics.put("quic_backpressure_queue_depth", backpressureQueueDepth.getAsInt());
        metrics.put("quic_stream_zombie_lazy_opens_total", streamZombieLazyOpens.sum());
        metrics.put("quic_stream_zombie_evictions_total", streamZombieEvictions.sum());
        // #718: the dedup's yield and its overflow. Coalesced writes would each have been a separate
        // stream before the fix; drops mean the pending bound was reached inside one open window.
        metrics.put("quic_stream_zombie_lazy_open_coalesced_total", streamZombieLazyOpenCoalesced.sum());
        metrics.put("quic_stream_zombie_lazy_open_drops_total", streamZombieLazyOpenDrops.sum());
        metrics.put("quic_drop_to_unknown_peer_total", dropToUnknownPeer.sum());
        // #726: payload bytes at the lane boundary (no QUIC framing/TLS overhead/retransmits) —
        // not a wire-byte or bandwidth figure.
        metrics.put("quic_bytes_sent_total", bytesSent.sum());
        metrics.put("quic_bytes_received_total", bytesReceived.sum());
        // #964: messages dropped for an unknown type tag — non-zero means mixed codec versions.
        metrics.put("quic_unknown_type_tag_drops_total", unknownTypeTagDrops.sum());
        metrics.put("quic_boot_token_drops_total", bootTokenDrops.sum());
        // #1535: refusals after the received count, one per predicate.
        metrics.put("quic_inbound_unbound_drops_total", unboundDrops.sum());
        metrics.put("quic_inbound_policy_drops_total", policyDrops.sum());
        metrics.put("quic_inbound_fault_filter_drops_total", faultFilterDrops.sum());
        // #1727: superseded closes and the lane streams they put at risk (unflushed or written in the last 2 s).
        metrics.put("quic_superseded_closes_total", supersededCloses.sum());
        metrics.put("quic_superseded_lane_streams_at_risk_total", supersededLaneStreamsAtRisk.sum());
        metrics.put("quic_loser_drains_flushed_total", loserDrainsFlushed.sum());
        metrics.put("quic_loser_drains_bound_hit_total", loserDrainsBoundHit.sum());
        metrics.putAll(refusedByLaneExport());
        metrics.putAll(droppedAfterSentExport());

        return Map.copyOf(metrics);
    }

    /// #3154: the [#snapshot] key of the sends refused on `lane`: `quic_refused_total.<lane>`.
    public static String refusedExportKey(StreamType lane) {
        return REFUSED_METRIC + "." + lane;
    }

    /// #3154: the [#snapshot] key of the frames dropped after `Sent`: `quic_dropped_after_sent_total.<lane>.<site>`.
    public static String droppedAfterSentExportKey(StreamType lane, DropSite site) {
        return DROPPED_AFTER_SENT_METRIC + "." + lane + "." + site.token();
    }

    /// Every lane, including the ones that refused nothing: a missing key would read as "not measured".
    private Map<String, Long> refusedByLaneExport() {
        return Stream.of(StreamType.values()).collect(Collectors.toMap(QuicTransportMetrics::refusedExportKey,
                                                                       this::refusedCount));
    }

    /// Every (lane, site), including the ones that dropped nothing.
    private Map<String, Long> droppedAfterSentExport() {
        return Stream.of(StreamType.values())
                     .flatMap(this::droppedAfterSentExport)
                     .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private Stream<Map.Entry<String, Long>> droppedAfterSentExport(StreamType lane) {
        return Stream.of(DropSite.values()).map(site -> Map.entry(droppedAfterSentExportKey(lane, site),
                                                                  droppedAfterSentCount(lane, site)));
    }

    public int activeConnectionCount() {
        return activeConnections.get();
    }

    public long handshakeTotalCount() {
        return handshakeTotal.sum();
    }

    public long handshakeFailureCount() {
        return handshakeFailures.sum();
    }

    public long dialFailureCount() {
        return dialFailures.sum();
    }

    public long framesDuringAdmissionCount() {
        return framesDuringAdmission.sum();
    }

    public long dialAbandonedCount() {
        return dialsAbandoned.sum();
    }

    public long messagesSentCount() {
        return messagesSent.sum();
    }

    public long messagesReceivedCount() {
        return messagesReceived.sum();
    }

    public long writeFailureCount() {
        return writeFailures.sum();
    }

    public long offlineExpiredCount() {
        return offlineExpired.sum();
    }

    public long backpressureDropCount() {
        return backpressureDrops.sum();
    }

    public long backpressureQueuedCount() {
        return backpressureQueued.sum();
    }

    public long backpressureRetryCount() {
        return backpressureRetries.sum();
    }

    public int backpressureQueueDepth() {
        return backpressureQueueDepth.getAsInt();
    }

    public long streamZombieLazyOpenCount() {
        return streamZombieLazyOpens.sum();
    }

    public long streamZombieEvictionCount() {
        return streamZombieEvictions.sum();
    }

    /// #718: writes that joined a lazy lane open already in flight, cumulative.
    public long streamZombieLazyOpenCoalescedCount() {
        return streamZombieLazyOpenCoalesced.sum();
    }

    /// #718: pending messages dropped on per-(peer, lane) queue overflow during an open, cumulative.
    public long streamZombieLazyOpenDropCount() {
        return streamZombieLazyOpenDrops.sum();
    }

    /// #1578: writes re-sent on the kept stream after their own stream was retired, cumulative.
    public long retiredStreamResendCount() {
        return retiredStreamResends.sum();
    }

    public long dropToUnknownPeerCount() {
        return dropToUnknownPeer.sum();
    }

    /// #726: PAYLOAD bytes handed to the channel on send, cumulative. See [#onBytesSent] for the
    /// exact boundary this counts at.
    public long bytesSentCount() {
        return bytesSent.sum();
    }

    /// #726: PAYLOAD bytes decoded from the buffer on receive, cumulative. See [#onBytesReceived]
    /// for the exact boundary this counts at.
    public long bytesReceivedCount() {
        return bytesReceived.sum();
    }

    /// #964: inbound messages dropped for a type tag with no codec on this node, cumulative.
    public long unknownTypeTagDropCount() {
        return unknownTypeTagDrops.sum();
    }

    /// Inbound messages dropped from retired (boot-token) identities, cumulative.
    public long bootTokenDropCount() {
        return bootTokenDrops.sum();
    }

    /// #2583 P0: frames dropped after `Sent` at `site` on `lane`, cumulative.
    public long droppedAfterSentCount(StreamType lane, DropSite site) {
        var counter = droppedAfterSent.get(droppedAfterSentKey(lane, site));

        return counter == null
               ? 0L
               : counter.sum();
    }

    /// #2583 P0: every non-zero `droppedAfterSent.<lane>.<site>` counter, by name: an unmodifiable view sorted by name.
    public Map<String, Long> droppedAfterSentSnapshot() {
        var snapshot = new TreeMap<String, Long>();

        droppedAfterSent.forEach((key, counter) -> snapshot.put(key, counter.sum()));

        return Collections.unmodifiableSortedMap(snapshot);
    }

    /// #2583 P0: sends refused with `BackpressureRefused` on `lane`, cumulative.
    public long refusedCount(StreamType lane) {
        var counter = refusedByLane.get(lane);

        return counter == null
               ? 0L
               : counter.sum();
    }

    private static String droppedAfterSentKey(StreamType lane, DropSite site) {
        return "droppedAfterSent." + lane + "." + site.token();
    }
}
