// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.entity;

import org.pragmatica.aether.dht.CommittedPartitionOwnerSource;
import org.pragmatica.aether.dht.CommittedPartitionOwnerSource.CommittedOwner;
import org.pragmatica.aether.dht.EntityPartitionArc;
import org.pragmatica.aether.slice.fence.OwnershipDomain.StreamPartition;
import org.pragmatica.aether.slice.fence.OwnershipEpochHighWater;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;


/// The owner-side `LINEARIZABLE` serve pipeline for a [DurableEntity] read (#345 item 1e-b) — the
/// entity-module analog of the stream's `LinearizableOwnerServe`, built over the SAME shared ownership
/// substrate (the `StreamPartitionOwnershipValue` record family via [CommittedPartitionOwnerSource], the
/// [OwnershipEpochHighWater] fence, and the [EntityPartitionArc] key→arc mapping) but entity-shaped: it
/// serves the `Option<S>` state for a single key and rejects with [EntityError] causes.
///
/// The pipeline for a key: resolve the key's `(keyspace, partition)` arc → read the arc's COMMITTED owner
/// → if a REMOTE node is the committed owner, reject [EntityError.NotCurrentOwner] (no entity
/// read-forward transport exists in 1e-b — forwarding is a follow-up) → if SELF is the committed owner,
/// fast-fail on the pre-round epoch fence, run the no-op round, re-check the POST-round epoch fence (the
/// decision point, current because the round has applied every ownership change committed before it),
/// then serve the local value. An arc with NO committed owner does NOT degrade: nobody can prove it owns
/// the arc, so no local copy is fenced and the read is rejected with the transient
/// [EntityError.OwnershipNotYetCommitted] (#3924 owner ruling, the same absence that already refuses the
/// write). A BARRIER-free configuration does not degrade either: the round cannot be ordered, so the
/// requested guarantee cannot be met and the read is rejected with
/// [EntityError.LinearizableUnavailable] rather than served locally under the stronger name
/// (#345 I1 owner ruling — a missing barrier costs freshness on a read the caller explicitly asked to be
/// fresh). A fence-free ([Option#none]) epoch configuration passes the epoch guard; it is unreachable in
/// production, where [DurableEntityFactory] always supplies the high-water. Every rejection is a typed
/// [EntityError] so the caller re-resolves the owner and retries; nothing blocks the thread.
///
/// Unlike the stream pipeline, there is no replica catch-up gate — the in-memory entity has no replica
/// registry; the catch-up gate is stream-replication-specific and arrives with the entity's quorum
/// replication sub-slice (#277).
final class LinearizableEntityServe<K, S> {
    /// The key-scoped local read the pipeline serves once the owner-side guards pass — the entity's
    /// [ReadConsistency#BOUNDED_STALE] read for the key.
    @FunctionalInterface
    interface LocalReader<K, S> {
        Promise<Option<S>> read(K key);
    }

    private final NodeId selfNodeId;
    private final EntityPartitionArc arc;
    private final CommittedPartitionOwnerSource committedOwnerSource;
    private final Option<OwnershipEpochHighWater> epochHighWater;
    private final Option<EntityLinearizableBarrier> barrier;
    private final LocalReader<K, S> localReader;

    private LinearizableEntityServe(NodeId selfNodeId,
                                    EntityPartitionArc arc,
                                    CommittedPartitionOwnerSource committedOwnerSource,
                                    Option<OwnershipEpochHighWater> epochHighWater,
                                    Option<EntityLinearizableBarrier> barrier,
                                    LocalReader<K, S> localReader) {
        this.selfNodeId = selfNodeId;
        this.arc = arc;
        this.committedOwnerSource = committedOwnerSource;
        this.epochHighWater = epochHighWater;
        this.barrier = barrier;
        this.localReader = localReader;
    }

    static <K, S> LinearizableEntityServe<K, S> linearizableEntityServe(NodeId selfNodeId,
                                                                        EntityPartitionArc arc,
                                                                        CommittedPartitionOwnerSource committedOwnerSource,
                                                                        Option<OwnershipEpochHighWater> epochHighWater,
                                                                        Option<EntityLinearizableBarrier> barrier,
                                                                        LocalReader<K, S> localReader) {
        return new LinearizableEntityServe<>(selfNodeId, arc, committedOwnerSource, epochHighWater, barrier, localReader);
    }

    /// Resolve the key's committed owner and route: no committed record rejects (nobody can prove ownership);
    /// a remote committed owner rejects; a self committed owner runs the owner-side guards + round.
    Promise<Option<S>> serve(K key) {
        var domain = arc.arcOf(String.valueOf(key));

        return committedOwnerSource.committedOwner(domain.stream(),
                                                   domain.partition())
                                   .fold(() -> ownershipNotYetCommitted(key, domain),
                                         committed -> serveForCommitted(committed, key, domain));
    }

    private Promise<Option<S>> serveForCommitted(CommittedOwner committed, K key, StreamPartition domain) {
        return committed.owner()
                        .equals(selfNodeId)
               ? serveAsOwner(committed, key, domain)
               : notCurrentOwner(key, committed.owner());
    }

    /// Self IS the committed owner: fast-fail on the pre-round epoch fence (a deposed owner whose
    /// high-water has already advanced locally is rejected without a round), else run the no-op round and
    /// re-decide against the post-round fence.
    private Promise<Option<S>> serveAsOwner(CommittedOwner committed, K key, StreamPartition domain) {
        return guardOwnerEpoch(committed, key, domain).fold(Cause::promise, _ -> roundThenServe(committed, key, domain));
    }

    /// Issue the no-op round and only then re-decide. With NO barrier the round cannot be ordered, so the
    /// requested guarantee is unmeetable and the read is refused — never quietly downgraded to the local
    /// read, which would answer a `LINEARIZABLE` request with `BOUNDED_STALE` data.
    private Promise<Option<S>> roundThenServe(CommittedOwner committed, K key, StreamPartition domain) {
        return barrier.fold(() -> linearizableUnavailable(key),
                            round -> awaitRoundThenServe(round, committed, key, domain));
    }

    private Promise<Option<S>> awaitRoundThenServe(EntityLinearizableBarrier round,
                                                   CommittedOwner committed,
                                                   K key,
                                                   StreamPartition domain) {
        return round.awaitRound(domain.stream(),
                                domain.partition())
                    .flatMap(_ -> postRoundServe(committed, key, domain));
    }

    /// The decision point: after the round has applied locally the epoch fence is current, so a deposed
    /// owner whose deposal committed during the round is rejected here.
    private Promise<Option<S>> postRoundServe(CommittedOwner committed, K key, StreamPartition domain) {
        return guardOwnerEpoch(committed, key, domain).fold(Cause::promise, _ -> localReader.read(key));
    }

    /// Owner-side epoch fence: reject when the committed `ownerEpoch` is STRICTLY older than the
    /// `(keyspace, partition)` arc high-water — self is a deposed owner whose committed record is now
    /// stale. A fence-free ([Option#none]) configuration always passes.
    private Result<Unit> guardOwnerEpoch(CommittedOwner committed, K key, StreamPartition domain) {
        return epochHighWater.fold(Result::unitResult,
                                   highWater -> rejectIfStaleEpoch(highWater, committed, key, domain));
    }

    private static Result<Unit> rejectIfStaleEpoch(OwnershipEpochHighWater highWater,
                                                   CommittedOwner committed,
                                                   Object key,
                                                   StreamPartition domain) {
        return highWater.isStale(domain, committed.ownerEpoch())
               ? staleEpochRead(key,
                                committed.ownerEpoch(),
                                highWater.highWater(domain).or(committed.ownerEpoch()))
               : Result.unitResult();
    }

    private static Result<Unit> staleEpochRead(Object key, Epoch committed, Epoch highWater) {
        return new EntityError.StaleEpochRead(String.valueOf(key), epochText(committed), epochText(highWater)).result();
    }

    private static <S> Promise<Option<S>> ownershipNotYetCommitted(Object key, StreamPartition domain) {
        return new EntityError.OwnershipNotYetCommitted(String.valueOf(key), domain.stream(), domain.partition()).promise();
    }

    private static <S> Promise<Option<S>> notCurrentOwner(Object key, NodeId owner) {
        return new EntityError.NotCurrentOwner(String.valueOf(key), owner.id()).promise();
    }

    private static <S> Promise<Option<S>> linearizableUnavailable(Object key) {
        return new EntityError.LinearizableUnavailable(String.valueOf(key)).promise();
    }

    private static String epochText(Epoch epoch) {
        return epoch.toString();
    }
}
