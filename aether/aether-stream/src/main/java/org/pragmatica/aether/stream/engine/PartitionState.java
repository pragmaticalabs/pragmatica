// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue;
import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.lang.Option;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// The five states of one partition replica (streams spec 5.1). [PartitionEngine] holds the transitions; nothing in production creates
/// a state yet.
///
/// **Storage identity.** Every replica is named by its [StorageId], never by a node address. Which node currently serves a [StorageId] is
/// looked up when an effect is executed, and a lookup that finds none means "unreachable now". It is not a state, an event or an ISR change:
/// only committed metadata ([PartitionEvent.MetaCommitted]) removes a replica from an ISR or appoints an owner.
public sealed interface PartitionState {
    StreamUid uid();
    int partition();

    /// Entry state on boot and after any owner-epoch change: refuses client reads, appends and replica acks. `meta` is none until the
    /// partition's committed metadata was applied here, which says nothing about who owns it.
    record Unproven(StreamUid uid, int partition, Option<PartitionMetaValue> meta) implements PartitionState {
        public static Unproven unproven(StreamUid uid, int partition, Option<PartitionMetaValue> meta) {
            return new Unproven(uid, partition, meta);
        }
    }

    /// A replica that copies the log of the owner `meta` names, under the epoch of `meta`, the metadata this copy last APPLIED.
    ///
    /// `leaderHighWatermark` is the highest record the owner is known to have published in this epoch, -1 while nothing was heard from it.
    /// `openFetch` is the first offset of the one fetch still to be answered; an answer to any other request is dropped. `quietSinceMs` is when the
    /// copy last made progress or asked for something, which is what a retry is timed from.
    record Follower(StreamUid uid,
                    int partition,
                    PartitionMetaValue meta,
                    LocalLog log,
                    SyncPhase sync,
                    long leaderHighWatermark,
                    Option<Long> openFetch,
                    long quietSinceMs) implements PartitionState {
        public static Follower follower(StreamUid uid,
                                        int partition,
                                        PartitionMetaValue meta,
                                        LocalLog log,
                                        SyncPhase sync,
                                        long leaderHighWatermark,
                                        Option<Long> openFetch,
                                        long quietSinceMs) {
            return new Follower(uid, partition, meta, log, sync, leaderHighWatermark, openFetch, quietSinceMs);
        }

        public OwnerEpoch epoch() {
            return meta.epoch();
        }

        public StorageId owner() {
            return meta.owner();
        }

        Follower withMeta(PartitionMetaValue applied) {
            return follower(uid, partition, applied, log, sync, leaderHighWatermark, openFetch, quietSinceMs);
        }

        Follower withLog(LocalLog next) {
            return follower(uid, partition, meta, next, sync, leaderHighWatermark, openFetch, quietSinceMs);
        }

        Follower withSync(SyncPhase next) {
            return follower(uid, partition, meta, log, next, leaderHighWatermark, openFetch, quietSinceMs);
        }

        /// The owner named `highWatermark`. A late message never moves it back.
        Follower heard(long highWatermark) {
            return follower(uid,
                            partition,
                            meta,
                            log,
                            sync,
                            Math.max(leaderHighWatermark, highWatermark),
                            openFetch,
                            quietSinceMs);
        }

        Follower quietSince(long nowMs) {
            return follower(uid, partition, meta, log, sync, leaderHighWatermark, openFetch, nowMs);
        }

        Follower fetching(long fromOffset, long nowMs) {
            return follower(uid, partition, meta, log, sync, leaderHighWatermark, some(fromOffset), nowMs);
        }

        Follower withoutFetch() {
            return follower(uid, partition, meta, log, sync, leaderHighWatermark, none(), quietSinceMs);
        }
    }

    /// The appointed owner of `targetEpoch` before its epoch start is committed. `isr` is the committed in-sync set; `probes` holds the
    /// replies received so far, so a member missing from it has not answered, which does not remove it from `isr`.
    record Promoting(StreamUid uid,
                     int partition,
                     OwnerEpoch targetEpoch,
                     PromotionStage stage,
                     Set<StorageId> isr,
                     Map<StorageId, ProbeReply> probes) implements PartitionState {
        public Promoting {
            isr = Set.copyOf(isr);
            probes = Map.copyOf(probes);
        }

        public static Promoting promoting(StreamUid uid,
                                          int partition,
                                          OwnerEpoch targetEpoch,
                                          PromotionStage stage,
                                          Set<StorageId> isr,
                                          Map<StorageId, ProbeReply> probes) {
            return new Promoting(uid, partition, targetEpoch, stage, isr, probes);
        }
    }

    /// The owner whose epoch start is committed. `meta` is the metadata this owner last APPLIED: its epoch, in-sync set, `cf` and placement are
    /// read from it, so they always belong to one revision.
    ///
    /// **Offsets are inclusive.** `highOffset` is the last record in the local log, `durableOffset` the last one known durable here, and
    /// `highWatermark` the last one published; each is -1 while there is none, so an empty log reads -1. The storage reports exclusive bounds (the
    /// next offset to assign, the first offset not known durable, 0 for an empty log). Whoever builds a state or an event from them passes the
    /// bound minus one: a bound passed as it is names a record that is not durable, and it would be published.
    ///
    /// The log is durable to its end when the ownership begins, `durableOffset == highOffset`: a sync started under an earlier epoch is not
    /// counted, so nothing would report such a record durable.
    ///
    /// `fencedAt` is the highest epoch a probe fenced this replica at, none when no probe came.
    ///
    /// `finishBases` holds, for each replica being added, the revision its last proposed finish was built on; none while no finish was proposed.
    /// That finish can commit only while this revision is the applied one.
    record Owner(StreamUid uid,
                 int partition,
                 PartitionMetaValue meta,
                 Map<StorageId, ReplicaProgress> followers,
                 long highOffset,
                 long durableOffset,
                 long highWatermark,
                 long leaseExpiresAtMs,
                 Option<OwnerEpoch> fencedAt,
                 AckTracker acks,
                 Map<StorageId, Long> finishBases) implements PartitionState {
        public Owner {
            followers = Map.copyOf(followers);
            finishBases = Map.copyOf(finishBases);
        }

        public static Owner owner(StreamUid uid,
                                  int partition,
                                  PartitionMetaValue meta,
                                  Map<StorageId, ReplicaProgress> followers,
                                  long highOffset,
                                  long durableOffset,
                                  long highWatermark,
                                  long leaseExpiresAtMs,
                                  Option<OwnerEpoch> fencedAt,
                                  AckTracker acks,
                                  Map<StorageId, Long> finishBases) {
            return new Owner(uid,
                             partition,
                             meta,
                             followers,
                             highOffset,
                             durableOffset,
                             highWatermark,
                             leaseExpiresAtMs,
                             fencedAt,
                             acks,
                             finishBases);
        }

        public OwnerEpoch epoch() {
            return meta.epoch();
        }

        /// The records up to `newHighOffset` were appended and parked in `nextAcks`.
        Owner appended(long newHighOffset, AckTracker nextAcks) {
            return owner(uid,
                         partition,
                         meta,
                         followers,
                         newHighOffset,
                         durableOffset,
                         highWatermark,
                         leaseExpiresAtMs,
                         fencedAt,
                         nextAcks,
                         finishBases);
        }

        Owner withMeta(PartitionMetaValue applied) {
            return owner(uid,
                         partition,
                         applied,
                         followers,
                         highOffset,
                         durableOffset,
                         highWatermark,
                         leaseExpiresAtMs,
                         fencedAt,
                         acks,
                         finishBases);
        }

        Owner withFollowers(Map<StorageId, ReplicaProgress> progress) {
            return owner(uid,
                         partition,
                         meta,
                         progress,
                         highOffset,
                         durableOffset,
                         highWatermark,
                         leaseExpiresAtMs,
                         fencedAt,
                         acks,
                         finishBases);
        }

        Owner withLease(long expiresAtMs) {
            return owner(uid,
                         partition,
                         meta,
                         followers,
                         highOffset,
                         durableOffset,
                         highWatermark,
                         expiresAtMs,
                         fencedAt,
                         acks,
                         finishBases);
        }

        Owner withDurableOffset(long offset) {
            return owner(uid,
                         partition,
                         meta,
                         followers,
                         highOffset,
                         offset,
                         highWatermark,
                         leaseExpiresAtMs,
                         fencedAt,
                         acks,
                         finishBases);
        }

        Owner acknowledged(Map<StorageId, ReplicaProgress> progress, AckTracker nextAcks) {
            return owner(uid,
                         partition,
                         meta,
                         progress,
                         highOffset,
                         durableOffset,
                         highWatermark,
                         leaseExpiresAtMs,
                         fencedAt,
                         nextAcks,
                         finishBases);
        }

        /// The last action of every step. A replica that is no longer being added leaves `finishBases` here.
        Owner resolved(long newHighWatermark, AckTracker nextAcks) {
            var bases = new HashMap<>(finishBases);

            bases.keySet().retainAll(nextAcks.pendingFrom().keySet());

            return owner(uid,
                         partition,
                         meta,
                         followers,
                         highOffset,
                         durableOffset,
                         newHighWatermark,
                         leaseExpiresAtMs,
                         fencedAt,
                         nextAcks,
                         bases);
        }

        /// A finish of the expand of `candidate` is proposed, built on the applied revision.
        Owner finishing(StorageId candidate) {
            var bases = new HashMap<>(finishBases);

            bases.put(candidate, meta.revision());

            return owner(uid,
                         partition,
                         meta,
                         followers,
                         highOffset,
                         durableOffset,
                         highWatermark,
                         leaseExpiresAtMs,
                         fencedAt,
                         acks,
                         bases);
        }

        /// The replicas in the first phase of an ISR expand. Derived from the tracker, so the set and the offset each of them must reach
        /// cannot disagree.
        public Set<StorageId> pendingIsrAdditions() {
            return acks.pendingFrom()
                       .keySet();
        }
    }

    /// Terminal: the stream was tombstoned, or this replica was removed by committed metadata.
    record Closed(StreamUid uid, int partition) implements PartitionState {
        public static Closed closed(StreamUid uid, int partition) {
            return new Closed(uid, partition);
        }
    }

    /// How far a follower's copy is.
    sealed interface SyncPhase {
        /// The applied metadata does not hold the start of its own epoch yet, so which records of the log are foreign is not known. Stores, fetches
        /// and acks nothing.
        record Aligning() implements SyncPhase {
            public static Aligning aligning() {
                return new Aligning();
            }
        }

        /// Fetching up to `targetOffset`; serves no read and sends no ack.
        record CatchingUp(long targetOffset) implements SyncPhase {
            public static CatchingUp catchingUp(long targetOffset) {
                return new CatchingUp(targetOffset);
            }
        }

        record InSync() implements SyncPhase {
            public static InSync inSync() {
                return new InSync();
            }
        }

        /// The copy is damaged or holds less than it acknowledged. It was reported, and stores, fetches and acks nothing any more. It keeps its
        /// log and stays lost, also after metadata without it was applied: its discard is not built yet.
        record Lost() implements SyncPhase {
            public static Lost lost() {
                return new Lost();
            }
        }
    }
}
