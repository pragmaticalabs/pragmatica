// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.util.function.Function;
import java.util.List;
import java.util.ArrayList;
import java.util.Collections;
import java.util.stream.LongStream;

import org.pragmatica.aether.slice.stream.PublishOutcome;
import org.pragmatica.aether.slice.stream.StreamEngineKey;
import org.pragmatica.aether.slice.StreamPublisher.StreamPublisherError;
import org.pragmatica.lang.Cause;
import org.pragmatica.aether.slice.PublishOutcomeUnknown;
import org.pragmatica.aether.stream.ForwardingReadRouter.OwnerResolver;
import org.pragmatica.aether.stream.forward.StreamForwardClient;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;


/// The ONE owner-routed stream write operation (#1263). All three write entry points delegate here —
/// the management/API publish directly, the slice {@link DefaultStreamPublisher} and
/// `StreamAccess.publish` ({@link PartitionedStreamAccess}) after encoding the event and picking its
/// partition — so owner routing, the STRONG refusal (#1262), write-forwarding with the bounded retry
/// ({@link StreamForwardRetry}), the committed-owner redirect (#1230) and the confirmation barrier are decided
/// once and cannot drift between paths. It is also the publish-side mirror of {@link StreamReadRouter}:
/// when this node is the partition's owner it appends locally and awaits the barrier; otherwise it
/// write-forwards to the HRW owner via {@link StreamForwardClient} — the SAME deterministic owner the read
/// router routes to.
///
/// The confirmation barrier is the stream's committed `confirmation_factor`, read live on every publish, never a
/// value frozen into an entry point at construction. An unknown self never forwards: with no identity to
/// compare against, "the owner is someone else" cannot be established, so the write lands locally and the
/// committed-owner admission decides.
///
/// Since #265 made non-owner nodes metadata-only, a management publish landing on an arbitrary node
/// (the harness hits any node's mgmt API) must reach the owner instead of failing
/// {@link StreamError.General#PARTITION_NOT_LOCAL} on {@code publishLocal}.
///
/// There is a deliberate FOURTH write arm that is NOT on the router: the entity-log substrate
/// ({@code StreamEntityLogSubstrate}) calls {@link StreamPartitionManager#publishLocal} directly — it is
/// owner-local by construction and builds an EVENTUAL config itself, so neither the owner routing nor the
/// #1262 consistency guard applies to it. The owner side of a forwarded publish
/// ({@code StreamForwardHandler}) is the router's counterpart on the receiving node. It reads
/// {@code confirmation_factor} TWICE (once for the pre-append floor, once for the barrier) where this router
/// reads it ONCE and feeds both from that value ({@link #publishLocal}) — and that asymmetry is
/// DELIBERATE, not drift: on the handler's lazy-materialization arm the first read is {@code 0} (the stream
/// is not yet in the owner's map; {@link StreamPartitionManager#publishForwarded} materializes it from the
/// committed config), so the barrier MUST read again after the materialization or a forwarded publish to an
/// unmaterialized owner would ack on the local fsync alone. Harmonising the handler to a single read is a
/// silent data-loss regression that no test currently reddens (#1391 is the missing pin).
public final class StreamWriteRouter {
    private final StreamPartitionManager partitionManager;
    private final Option<StreamForwardClient> forwardClient;
    private final Option<NodeId> selfNodeId;
    private final OwnerResolver ownerResolver;
    private final Option<SystemWriteGrant> systemWrites;

    private StreamWriteRouter(StreamPartitionManager partitionManager,
                              Option<StreamForwardClient> forwardClient,
                              Option<NodeId> selfNodeId,
                              OwnerResolver ownerResolver,
                              Option<SystemWriteGrant> systemWrites) {
        this.systemWrites = systemWrites;
        this.partitionManager = partitionManager;
        this.forwardClient = forwardClient;
        this.selfNodeId = selfNodeId;
        this.ownerResolver = ownerResolver;
    }

    public static StreamWriteRouter streamWriteRouter(StreamPartitionManager partitionManager,
                                                      Option<StreamForwardClient> forwardClient,
                                                      NodeId selfNodeId,
                                                      OwnerResolver ownerResolver) {
        return new StreamWriteRouter(partitionManager,
                                     forwardClient,
                                     Option.some(selfNodeId),
                                     ownerResolver,
                                     Option.none());
    }

    /// Entry-point overload for the typed publishers, whose self identity may be unknown (#1263).
    public static StreamWriteRouter streamWriteRouter(StreamPartitionManager partitionManager,
                                                      Option<StreamForwardClient> forwardClient,
                                                      Option<NodeId> selfNodeId,
                                                      OwnerResolver ownerResolver) {
        return new StreamWriteRouter(partitionManager, forwardClient, selfNodeId, ownerResolver, Option.none());
    }

    /// The router of a node's own system publisher: the only kind that may write a `system:` stream (#1338).
    static StreamWriteRouter systemWriter(StreamPartitionManager partitionManager,
                                          Option<StreamForwardClient> forwardClient,
                                          Option<NodeId> selfNodeId,
                                          OwnerResolver ownerResolver) {
        return new StreamWriteRouter(partitionManager,
                                     forwardClient,
                                     selfNodeId,
                                     ownerResolver,
                                     Option.some(SystemWriteGrant.INSTANCE));
    }

    /// The refusal for a write to `streamName` by a router holding no [SystemWriteGrant], or none. Shared so the
    /// typed publishers' consensus path, which does not pass through the router, applies the same gate.
    static Option<Cause> systemWriteRefusal(String streamName, boolean granted) {
        return granted || !StreamEngineKey.isSystemStream(streamName)
               ? Option.none()
               : Option.some(new StreamError.SystemStreamWriteRefused(streamName));
    }

    /// Minimal-runtime / test writer: no forward client, always appends locally. Mirrors
    /// {@link StreamReadRouter#localOnly}.
    public static StreamWriteRouter localOnly(StreamPartitionManager partitionManager) {
        return new StreamWriteRouter(partitionManager,
                                     Option.none(),
                                     Option.none(),
                                     (_, _) -> Option.none(),
                                     Option.none());
    }

    /// The typed publishers' owner rule (#47/#467), once: prefer the partition-aware HRW resolver (the SAME
    /// `ReplicaSetController` placement that owns the replica set), falling back to the arg-less leader
    /// resolver only when no HRW resolver is wired (legacy / minimal runtimes). [Option#none] from both keeps
    /// the fail-soft local write.
    static Option<NodeId> hrwOwner(Option<Function<Integer, Option<NodeId>>> partitionOwnerResolver,
                                   Option<Fn0<Option<NodeId>>> fallbackResolver,
                                   int partition) {
        return partitionOwnerResolver.flatMap(resolver -> resolver.apply(partition))
                                     .orElse(() -> fallbackResolver.flatMap(Fn0::apply));
    }

    /// Publish `payload` to `(streamName, partition)`, resolving to the assigned offset. Routes by
    /// AUTHORITY, never by ring presence (#1230) — a replica holds the same materialized ring the owner
    /// does: a remote HRW owner is write-forwarded; a self owner appends locally (local append + confirmation
    /// barrier — the one path every entry point gets since #1263). Falls back to a
    /// local append only when the owner is unknown or no forward client is wired (bootstrap / minimal
    /// runtime), matching the read router's soft-fail-to-local posture. The local append is admitted only
    /// for the committed owner; a refusal in the ownership-lag window redirects to that owner.
    ///
    /// **STRONG (#1262):** a stream declared `STRONG` is refused with `CONSENSUS_PATH_UNAVAILABLE` before
    /// routing — see {@link StreamPartitionManager#ensureWritableConsistency}.
    public Promise<Long> publish(String streamName, int partition, byte[] payload, long timestamp) {
        return systemWriteRefusal(streamName,
                                  systemWrites.isPresent()).<Promise<Long>> map(Cause::promise)
                                 .or(() -> admittedPublish(streamName, partition, payload, timestamp));
    }

    private Promise<Long> admittedPublish(String streamName, int partition, byte[] payload, long timestamp) {
        return partitionManager.ensureWritableConsistency(streamName)
                               .async()
                               .flatMap(_ -> routePublish(streamName, partition, payload, timestamp));
    }

    /// Batch uses the same authority routing and live confirmation factor as a single write.
    /// Every local run event is attempted before its cumulative replication barrier; if that barrier
    /// fails all its outcomes are unknown. Remote/fallback runs stop after the first failed event.
    public Promise<List<PublishOutcome>> publishBatch(String streamName,
                                                      int partition,
                                                      List<byte[]> payloads,
                                                      long timestamp) {
        if (payloads.isEmpty()) {
            return Promise.success(List.of());
        }

        var refusal = systemWriteRefusal(streamName, systemWrites.isPresent());

        if (refusal.isPresent()) {
            return Promise.success(Collections.nCopies(payloads.size(),
                                                       (PublishOutcome) new PublishOutcome.NotAttempted(refusal.unwrap())));
        }

        if (ownerResolver.resolve(streamName, partition).filter(this::isRemote).isPresent() && forwardClient.isPresent()) {
            return publishEach(streamName, partition, payloads, timestamp);
        }

        return partitionManager.ensureWritableConsistency(streamName)
                               .fold(_ -> publishEach(streamName, partition, payloads, timestamp),
                                     _ -> publishLocalBatch(streamName, partition, payloads, timestamp));
    }

    private Promise<List<PublishOutcome>> publishLocalBatch(String streamName,
                                                            int partition,
                                                            List<byte[]> payloads,
                                                            long timestamp) {
        var confirmationFactor = partitionManager.confirmationFactorFor(streamName);

        return partitionManager.publishLocalBatchAtFloor(streamName,
                                                         partition,
                                                         payloads,
                                                         timestamp,
                                                         confirmationFactor - 1,
                                                         systemWrites.isPresent())
                               .fold(cause -> recoverBatchRefusal(cause, streamName, partition, payloads, timestamp),
                                     lastOffset -> awaitMinSync(streamName, partition, lastOffset, confirmationFactor).fold(result -> Promise.success(result.fold(cause -> unknownOutcomes(payloads.size(),
                                                                                                                                                                                           cause),
                                                                                                                                                                  _ -> publishedOffsets(lastOffset,
                                                                                                                                                                                        payloads.size())))));
    }

    private Promise<List<PublishOutcome>> recoverBatchRefusal(Cause cause,
                                                              String streamName,
                                                              int partition,
                                                              List<byte[]> payloads,
                                                              long timestamp) {
        // These refusals occur before any append. Retrying as individual writes preserves redirect
        // handling and per-event oversized/drop outcomes without replaying an uncertain local run.
        return cause == StreamError.General.RUN_DOES_NOT_FIT || cause instanceof StreamError.NotOwnerAppend || cause instanceof StreamError.EventTooLarge
               ? publishEach(streamName, partition, payloads, timestamp)
               : Promise.success(unknownOutcomes(payloads.size(), cause));
    }

    private static List<PublishOutcome> publishedOffsets(long lastOffset, int count) {
        return LongStream.rangeClosed(lastOffset - count + 1, lastOffset)
                         .mapToObj(offset -> (PublishOutcome) new PublishOutcome.Published(offset))
                         .toList();
    }

    private static List<PublishOutcome> unknownOutcomes(int count, Cause cause) {
        return Collections.nCopies(count, new PublishOutcome.OutcomeUnknown(cause));
    }

    private Promise<List<PublishOutcome>> publishEach(String streamName,
                                                      int partition,
                                                      List<byte[]> payloads,
                                                      long timestamp) {
        var chain = Promise.success(List.<PublishOutcome> of());

        for (var payload : payloads) {
            chain = chain.flatMap(outcomes -> publishNext(outcomes, streamName, partition, payload, timestamp));
        }

        return chain;
    }

    private Promise<List<PublishOutcome>> publishNext(List<PublishOutcome> outcomes,
                                                      String streamName,
                                                      int partition,
                                                      byte[] payload,
                                                      long timestamp) {
        return precedingFailure(outcomes).map(cause -> Promise.success(appended(outcomes,
                                                                                new PublishOutcome.NotAttempted(cause instanceof StreamPublisherError.PrecedingEventFailed
                                                                                                                ? cause
                                                                                                                : StreamPublisherError.PrecedingEventFailed.precedingEventFailed(partition,
                                                                                                                                                                                 cause)))))
                               .or(() -> publish(streamName, partition, payload, timestamp).fold(result -> Promise.success(appended(outcomes,
                                                                                                                                    PublishOutcome.attempted(result)))));
    }

    private static Option<Cause> precedingFailure(List<PublishOutcome> outcomes) {
        if (outcomes.isEmpty()) {
            return Option.none();
        }

        return switch (outcomes.getLast()) {
            case PublishOutcome.Published _ -> Option.none();
            case PublishOutcome.OutcomeUnknown(var cause) -> Option.some(cause);
            case PublishOutcome.NotAttempted(var cause) -> Option.some(cause);
        };
    }

    private static List<PublishOutcome> appended(List<PublishOutcome> outcomes, PublishOutcome outcome) {
        var next = new ArrayList<>(outcomes);

        next.add(outcome);

        return List.copyOf(next);
    }

    private Promise<Long> routePublish(String streamName, int partition, byte[] payload, long timestamp) {
        return ownerResolver.resolve(streamName, partition)
                            .filter(this::isRemote)
                            .flatMap(owner -> forwardTo(owner, streamName, partition, payload, timestamp))
                            .or(() -> StreamForwardRetry.withPromotionRetry(() -> publishLocal(streamName,
                                                                                               partition,
                                                                                               payload,
                                                                                               timestamp)));
    }

    /// Forwardable only when known to differ from this node; a self owner, or an unknown self, never forwards,
    /// so the send-to-self QUIC drop (which hangs the forward) cannot occur.
    private boolean isRemote(NodeId owner) {
        return selfNodeId.map(self -> !owner.equals(self))
                         .or(false);
    }

    /// `confirmation_factor` is read ONCE here and feeds both the pre-append floor and the post-append barrier,
    /// so both use one value (#1361 M12). The factors of a committed stream are fixed (#3564): a raise offered while a publish
    /// is in flight moves no barrier (pinned by `StreamWritePathContractTest`).
    private Promise<Long> publishLocal(String streamName, int partition, byte[] payload, long timestamp) {
        var confirmationFactor = partitionManager.confirmationFactorFor(streamName);
        // #1230: a NotOwnerAppend refusal is redirected to the committed owner, before #1236's floor check;
        // the floor precedes the append (a refusal is not in the log); after it, an unconfirmed barrier is
        // an unknown outcome.
        return partitionManager.publishLocalAtFloor(streamName,
                                                    partition,
                                                    payload,
                                                    timestamp,
                                                    confirmationFactor - 1,
                                                    systemWrites.isPresent())
                               .fold(cause -> StreamForwardRetry.redirectNotOwner(cause,
                                                                                  owner -> forwardTo(owner,
                                                                                                     streamName,
                                                                                                     partition,
                                                                                                     payload,
                                                                                                     timestamp)),
                                     offset -> awaitMinSync(streamName, partition, offset, confirmationFactor));
    }

    private Promise<Long> awaitMinSync(String streamName, int partition, long offset, int confirmationFactor) {
        return confirmationFactor > 1
               ? partitionManager.awaitReplication(streamName, partition, offset, confirmationFactor - 1)
                                 .mapError(PublishOutcomeUnknown.FACTORY)
                                 .map(_ -> offset)
               : Promise.success(offset);
    }

    private Option<Promise<Long>> forwardTo(NodeId owner,
                                            String streamName,
                                            int partition,
                                            byte[] payload,
                                            long timestamp) {
        return forwardClient.map(client -> attemptForward(client, owner, streamName, partition, payload, timestamp));
    }

    /// Owner-forward with the shared bounded retry folded in (write-forward race fix): re-attempts ONLY
    /// when the owner reported the failure as retryable (`RemotePublishRetryable`) and attempts remain —
    /// the owner's committed-config view had not yet caught up to the config this sender just committed
    /// and forwarded — bounded so no unbounded loop; no other failure cause is ever retried. The retry
    /// policy lives once in {@link StreamForwardRetry}; since #1263 this router is its only production
    /// caller, and {@link DefaultStreamPublisher} and {@link PartitionedStreamAccess} inherit it by delegation.
    private Promise<Long> attemptForward(StreamForwardClient client,
                                         NodeId owner,
                                         String streamName,
                                         int partition,
                                         byte[] payload,
                                         long timestamp) {
        return StreamForwardRetry.withBoundedRetry(() -> client.publishRemote(owner,
                                                                              streamName,
                                                                              partition,
                                                                              payload,
                                                                              timestamp,
                                                                              systemWrites.isPresent()));
    }
}
