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
package org.pragmatica.dht;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;


/// Error causes for distributed DHT operations.
public sealed interface DHTError extends Cause {
    DHTError NO_AVAILABLE_NODES = new NoAvailableNodes();
    DHTError OPERATION_TIMEOUT = new OperationTimeout();
    DHTError MIGRATION_IN_PROGRESS = new MigrationInProgress();

    static DHTError quorumNotReached(int required, int achieved) {
        return new QuorumNotReached(required, achieved);
    }

    /// A read could not reach an authoritative quorum because replicas it needed are still catching up after
    /// a ring change (#1777 track 2). Never "absent": the value may exist on replicas that have not yet been
    /// filled or on the holders they are filling from. Transient — a retry after catch-up is answered.
    static DHTError notCaughtUp(int required, int authoritative) {
        return new NotCaughtUp(required, authoritative);
    }

    /// Data-plane epoch-fence rejection (#345 piece 1c): a versioned put whose owner epoch is
    /// STRICTLY older than the replica's per-DHT-partition high-water — a deposed owner attempting
    /// to commit an OLD epoch over a newer one. Carries the presented epoch as its two primitive
    /// longs (term, counter) so this Apache-2.0 module stays independent of the BSL-1.1 `Epoch`
    /// type that mints it.
    ///
    /// Unlike a within-epoch HLC-version supersede (which `putVersioned` reports as a plain
    /// `false` written-flag), an epoch reject is RETURNED to the caller as a failure (spec §8:
    /// data-plane rejects are surfaced, not silent). It is the data-plane sibling of the
    /// CP-plane `org.pragmatica.cluster.state.kvstore.StaleEpoch`; the aether-level gate impl can
    /// translate to that shared vocabulary at its module boundary.
    static DHTError staleEpochWrite(long epochIncarnation, long epochTerm, long epochCounter) {
        return new StaleEpochWrite(epochIncarnation, epochTerm, epochCounter);
    }

    record StaleEpochWrite(long epochIncarnation, long epochTerm, long epochCounter) implements DHTError {
        @Override
        public String message() {
            return "Stale-epoch DHT write rejected: presented owner epoch " + epochIncarnation
                 + ":" + epochTerm
                 + ":" + epochCounter
                 + " is older than the partition high-water";
        }
    }

    /// Transport-layer refusal observed synchronously when dispatching a per-replica
    /// request. Carries the target peer id and a short reason ("backpressure",
    /// "connection dead", "no peer state") so the `QuorumCollector` can record this
    /// replica as failed immediately, without waiting the per-op timeout.
    static DHTError peerUnreachable(NodeId peerId, String reason) {
        return new PeerUnreachable(peerId, reason);
    }

    record PeerUnreachable(NodeId peerId, String reason) implements DHTError, Cause.Transient {
        @Override
        public String message() {
            return "Peer " + peerId.id() + " unreachable: " + reason;
        }
    }

    /// One replica's fence refused one write slot: the writer's owner epoch is older than that replica's
    /// high-water (#1818, the owner's fence ruling).
    static DHTError replicaFull(long usedBytes, long maxBytes) {
        return new ReplicaFull(usedBytes, maxBytes);
    }

    /// A client put refused for capacity (#2258, spec 3.2 item 7): by a replica, the put would take its live bytes of the
    /// prefix above its cap and nothing was stored; at the writer, the put missed its write quorum with at least one such
    /// refusal, whatever the other answers were. `usedBytes` and `maxBytes` are the refusing replica's live bytes and cap.
    record ReplicaFull(long usedBytes, long maxBytes) implements DHTError, Cause.Transient {
        @Override
        public String message() {
            return "DHT replica full: " + usedBytes + " of " + maxBytes + " bytes held, the put was refused";
        }
    }

    static DHTError replicaFenced(NodeId replica) {
        return new ReplicaFenced(replica);
    }

    record ReplicaFenced(NodeId replica) implements DHTError, Cause.Transient {
        @Override
        public String message() {
            return "Replica " + replica.id() + " refused the write: the writer's owner epoch is stale";
        }
    }

    /// A write that did not reach its quorum because owner-epoch fences refused it (#1818, the owner's fence
    /// ruling — the Dynamo stance). It is NOT a definite failure: replicas whose high-water lagged may have
    /// applied it, and a copy of it can still take effect on keys the new owner never rewrites (a documented
    /// residual: #1777 track 3's tombstones do not close it, owner ruling 2026-10-03 Q8). The coordinator rolls back its own accept; callers must treat the outcome as unknown and
    /// retry — a retry is stamped with the owner epoch as it stands by then.
    static DHTError writeIndeterminate(int required, int achieved, int fenced) {
        return new WriteIndeterminate(required, achieved, fenced);
    }

    record WriteIndeterminate(int required, int achieved, int fenced) implements DHTError, Cause.Transient {
        @Override
        public String message() {
            return "Write outcome indeterminate: required " + required
                 + " acks, got " + achieved
                 + ", " + fenced
                 + " refused by owner-epoch fences; it may have been applied";
        }
    }

    /// A write refused by owner-epoch fences although THIS writer's stamp was the floor (#3720): the node had not applied
    /// the committed ownership record when it stamped the put, and a replica that had applied it refused the zero epoch.
    /// That is the writer being early, not deposed: nothing here says another owner took over, and the retry is stamped
    /// with the epoch as this node has applied it by then. The outcome is as unknown as [WriteIndeterminate]'s (a replica
    /// whose high-water lagged may have accepted the zero-stamped copy; the coordinator rolled its own accept back), so a
    /// caller treats it the same way and may tell the two apart to wait for the record instead of fencing itself off.
    static DHTError ownershipNotApplied(int required, int achieved, int fenced) {
        return new OwnershipNotApplied(required, achieved, fenced);
    }

    record OwnershipNotApplied(int required, int achieved, int fenced) implements DHTError, Cause.Transient {
        @Override
        public String message() {
            return "Write refused: this node had not applied the committed DHT ownership record when it stamped the put"
                 + " (required " + required
                 + " acks, got " + achieved
                 + ", " + fenced
                 + " refused the zero owner epoch); it may have been applied; retry once the record is applied";
        }
    }

    /// One replica's refusal of a put stamped with an older replication change than it has applied (#1777, CTO ruling
    /// R1c). The write as a whole fails [ReplicationChangeStale] if quorum becomes unreachable because of it.
    static DHTError replicaOnNewerReplication(NodeId replica) {
        return new ReplicaOnNewerReplication(replica);
    }

    record ReplicaOnNewerReplication(NodeId replica) implements DHTError, Cause.Transient {
        @Override
        public String message() {
            return "Replica " + replica.id() + " refused the write: it has applied a newer replication change";
        }
    }

    /// A put that did not reach its quorum because replicas that applied a newer replication change refused it (#1777,
    /// CTO ruling R1c). Its quorum was sized under factors the cluster has left; replicas that had not applied the change
    /// yet may hold it, and the catch-up that follows the change carries those copies, so the outcome is unknown, not a
    /// failure. Retriable: the retry is stamped, and sized, under the change as this node has applied it by then.
    static DHTError replicationChangeStale(int required, int achieved, int refused) {
        return new ReplicationChangeStale(required, achieved, refused);
    }

    record ReplicationChangeStale(int required, int achieved, int refused) implements DHTError, Cause.Transient {
        @Override
        public String message() {
            return "Write refused by the replication-change fence: required " + required
                 + " acks, got " + achieved
                 + ", " + refused
                 + " replicas have applied a newer replication change; retry once this node has applied it";
        }
    }

    /// One replica's refusal of a write because it takes no writes now: it does not know the committed replication change yet
    /// (restarted, before its state restore and consensus catch-up; v1882 round 4), or it is leaving and closed its storage to
    /// writes (#3256). It stored nothing. Says nothing about the writer.
    static DHTError replicaFenceUnknown(NodeId replica) {
        return new ReplicaFenceUnknown(replica);
    }

    /// One replica's refusal of a write because that replica holds its own write to the same key, applied locally and not yet
    /// resolved (v1882 round 12): answering "superseded" would let this writer's quorum count a copy that replica may roll back.
    /// Retriable, and says nothing about the WRITER.
    static DHTError replicaWritePending(NodeId replica) {
        return new ReplicaWritePending(replica);
    }

    /// This node's storage refuses the write because it is closed to writes: the node is leaving (#3256). Nothing was stored.
    /// Retriable, and says nothing about the writer.
    static DHTError storageClosedToWrites() {
        return StorageClosedToWrites.CLOSED;
    }

    enum StorageClosedToWrites implements DHTError, Cause.Transient {
        CLOSED;
        @Override
        public String message() {
            return "Write refused: this node is leaving and its storage takes no more writes";
        }
    }

    /// This node's storage refuses the read because it is closed to reads: the node is leaving (#4457). Says nothing about the key,
    /// least of all that it is absent. Retriable: another replica answers.
    static DHTError storageClosedToReads() {
        return StorageClosedToReads.CLOSED;
    }

    enum StorageClosedToReads implements DHTError, Cause.Transient {
        CLOSED;
        @Override
        public String message() {
            return "Read refused: this node is leaving and its storage answers no more reads";
        }
    }

    record ReplicaWritePending(NodeId replica) implements DHTError, Cause.Transient {
        @Override
        public String message() {
            return "Replica " + replica.id() + " refused the write: its own write to the same key is still pending";
        }
    }

    record ReplicaFenceUnknown(NodeId replica) implements DHTError, Cause.Transient {
        @Override
        public String message() {
            return "Replica " + replica.id()
                 + " refused the write: it is leaving, or does not know the committed replication change yet";
        }
    }

    /// A write that did not reach its quorum because replicas that take no writes now refused it: they do not know the committed
    /// replication change yet, or they are leaving (#3256). Retriable; the writer is not stale.
    static DHTError replicationFenceUnknown(int required, int achieved, int refused) {
        return new ReplicationFenceUnknown(required, achieved, refused);
    }

    record ReplicationFenceUnknown(int required, int achieved, int refused) implements DHTError, Cause.Transient {
        @Override
        public String message() {
            return "Write refused: required " + required
                 + " acks, got " + achieved
                 + ", " + refused
                 + " replicas take no writes now (leaving, or not yet aware of the committed replication change); retry";
        }
    }

    record QuorumNotReached(int required, int achieved) implements DHTError, Cause.Transient {
        @Override
        public String message() {
            return "Quorum not reached: required " + required + ", achieved " + achieved;
        }
    }

    /// One replica's refusal of one read slot: it is leaving and answers no more reads, or could not read its store (#4457), or it is
    /// still catching up, so its answer is not counted (#1777 track 2). The read as a whole fails [NotCaughtUp] if quorum becomes
    /// unreachable because of it.
    static DHTError replicaCatchingUp(NodeId replica) {
        return new ReplicaCatchingUp(replica);
    }

    record ReplicaCatchingUp(NodeId replica) implements DHTError, Cause.Transient {
        @Override
        public String message() {
            return "Replica " + replica.id()
                 + " refused the read: it is leaving, could not read its store, or is still catching up";
        }
    }

    record NotCaughtUp(int required, int authoritative) implements DHTError, Cause.Transient {
        @Override
        public String message() {
            return "Replicas leaving or not caught up: required " + required
                 + " authoritative answers, got " + authoritative;
        }
    }

    /// This node has not yet read the cluster's committed replication factors (#1777 track 1), so it cannot
    /// place a key or size a quorum: a guess could read fewer replicas than the cluster writes to and answer a
    /// false "absent". Transient — the node resolves them once its consensus state is restored.
    DHTError REPLICATION_UNRESOLVED = new ReplicationUnresolved();

    record ReplicationUnresolved() implements DHTError, Cause.Transient {
        @Override
        public String message() {
            return "DHT replication factors not yet resolved from the committed cluster configuration";
        }
    }

    record NoAvailableNodes() implements DHTError, Cause.Transient {
        @Override
        public String message() {
            return "No available nodes for key";
        }
    }

    record OperationTimeout() implements DHTError, Cause.Transient {
        @Override
        public String message() {
            return "DHT operation timed out";
        }
    }

    record MigrationInProgress() implements DHTError, Cause.Transient {
        @Override
        public String message() {
            return "Operation rejected: migration in progress";
        }
    }
}
