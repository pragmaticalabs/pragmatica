// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.pragmatica.aether.deployment.membership.committed.NodeReadyMessage;
import org.pragmatica.aether.deployment.membership.committed.RingId;
import org.pragmatica.aether.deployment.membership.committed.SuspicionReportMessage;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;


/// Everything that can enter the cluster FSM's mailbox (spec 1.2). An input is never handled on the delivering
/// thread; it is delivered to [ClusterFsm#step] by the single consumer of the mailbox (R-3.1.1).
///
/// KV notifications are two inputs, [KvPut] and [KvRemove], dispatched by the key's type: that is CI-2 to CI-12
/// (blueprint, target, routing, observed, desired, directive, schema, community, announcement, placement,
/// departure record, judgment, apply, outcome). The leader key has its own input, [LeaderObserved] (CI-16).
public sealed interface ClusterInput {
    /// CI-1: this node became the leader.
    record Activate() implements ClusterInput {}

    /// CI-1: this node stopped being the leader (or is stopping).
    record Deactivate() implements ClusterInput {}

    /// The first mailbox item after an activation (R-3.1.6, C1): the committed mirror, read once.
    record Rebuild(Snapshot snapshot) implements ClusterInput {}

    /// CI-2..CI-12: a committed put, as notified.
    record KvPut(AetherKey key, AetherValue value) implements ClusterInput {}

    /// CI-2..CI-12: a committed remove, as notified.
    record KvRemove(AetherKey key) implements ClusterInput {}

    /// CI-16: the committed `LeaderValue`.
    record LeaderObserved(LeaderValue value) implements ClusterInput {}

    /// CI-8: membership admitted a core (`NodeJoined`).
    record NodeJoined(NodeId node, Admission admission) implements ClusterInput {}

    /// CI-7: membership admitted a worker (`WorkerJoinDecision`). `source` is the membership `source` label read at enqueue time from the descriptor
    /// the seam poller samples (#3172): a seam sample taken behind the join can be coalesced past it, so placement must not rely on the snapshot alone.
    record WorkerJoin(NodeId node, Admission admission, Option<String> source) implements ClusterInput {
        /// A join with no source observed at enqueue: placement reads the seam snapshot only.
        public WorkerJoin(NodeId node, Admission admission) {
            this(node, admission, Option.none());
        }
    }

    /// CI-8: a core left (`NodeRemoved`).
    record NodeRemoved(NodeId node) implements ClusterInput {}

    /// CI-9: a worker left (`WorkerLeaveDecision`), `commanded` when it died in a commanded drain it had acknowledged (#3374).
    record WorkerLeave(NodeId node, boolean commanded) implements ClusterInput {
        /// A worker declared Dead.
        public WorkerLeave(NodeId node) {
            this(node, false);
        }

        /// The cause the departure is recorded with: the committed record is what tells a later leader the two apart.
        DepartureCause cause() {
            return commanded
                   ? DepartureCause.SELF_SHUTDOWN
                   : DepartureCause.WORKER_LEAVE;
        }
    }

    /// CI-15b: the seam reports a token for `node` that it reported as unknown before.
    record ProcessKnown(NodeId node, long token) implements ClusterInput {}

    /// CI-15d (#4509): core `node` answered this leader's ping with a pong carrying its own boot `token`. The evidence is the core's own answer to
    /// this leader; a transport link is not evidence. `incarnation` is the activation the answer was fed in, and a stale one is dropped (R-3.1.3).
    /// `seams` is the sample taken at the answer. It is a field and not an input of its own, because a later sample replaces a queued one: the views the
    /// core is joined under cannot be lost or overtaken.
    record CoreAnswered(NodeId node, long token, long incarnation, Seams seams) implements ClusterInput {}

    /// CI-10: a DRAINING pong report.
    record NodeDraining(NodeId node) implements ClusterInput {}

    /// Lane L5a: a node's `NodeReady` message `[from, boot, ep]`, the membership step's `ADMITTED -> ACTIVE` input. Lane L7c
    /// (ruling C-L5A-1): the node's `NodeReadySender` sends it as a [NodeReadyMessage], and the leader's route delivers it here.
    record NodeReady(NodeId from, long boot, long ep) implements ClusterInput {
        /// The input a received `message` delivers: the reporting node is the message's authenticated sender.
        public static NodeReady nodeReady(NodeReadyMessage message) {
            return new NodeReady(message.sender(), message.boot(), message.ep());
        }
    }

    /// Lane L5a: a static seed offers its boot token for `ring` (`AdmitBootOffer`, membership spec 7.2.1 row `∅ -> ADMITTED`), the
    /// membership step's `AdmitStatic` input. Nothing in production constructs it until lane L7 (ruling C-L5A-1).
    record AdmitBootOffer(NodeId node, long boot, RingId ring) implements ClusterInput {}

    /// One suspicion report as it reached the leader: `voter`'s whole set of cores it holds failed, empty when it holds none; `seq` orders the
    /// reports of one voter. `voter` is the message's authenticated sender.
    record SuspicionReported(NodeId voter, long seq, Set<NodeId> suspected) implements ClusterInput {
        public SuspicionReported {
            suspected = Set.copyOf(suspected);
        }

        public static SuspicionReported suspicionReported(NodeId voter, long seq, Set<NodeId> suspected) {
            return new SuspicionReported(voter, seq, suspected);
        }

        /// The input a report on the wire becomes, under the sender the transport authenticated.
        public static SuspicionReported suspicionReported(SuspicionReportMessage message) {
            return new SuspicionReported(message.sender(), message.seq(), message.suspected());
        }
    }

    /// CI-15, CI-15c: a fresh sample of the read seams; delivered on every tick and whenever a seam changes.
    record SeamsRefreshed(Seams seams) implements ClusterInput {}

    /// The internal coalesced reconcile pass (R-3.1.5, R-3.3.8). Queued by the FSM itself through
    /// `ClusterEffect.Enqueue`.
    record Reconcile() implements ClusterInput {}

    /// The end of a mailbox drain (R-5.7.4): the FSM turns the intents of the drain into transactions. Queued by the
    /// FSM itself, at the tail of the mailbox.
    record Flush() implements ClusterInput {}

    /// CI-13: a timer fired. Carries the incarnation it was scheduled in; a stale one is dropped (R-3.1.3).
    record Timer(TimerId timer, long incarnation) implements ClusterInput {}

    /// CI-14: the outcome of a `Submit`.
    record WriteSettled(String correlationId, long incarnation, Settlement settlement) implements ClusterInput {}

    /// R-5.7.1 (a): the interpreter's self-check found the committed `LeaderValue` does not name this node.
    record WitnessStale() implements ClusterInput {}

    /// The committed mirror read by `Rebuild`: every entry the FSM indexes, the read seams and the admissions
    /// membership knows, the committed leader, and local membership's current DEAD set (C17r).
    record Snapshot(List<KvPut> entries,
                    Seams seams,
                    Map<NodeId, Admission> admissions,
                    Option<LeaderValue> leader,
                    DeadSet dead) {
        public Snapshot {
            entries = List.copyOf(entries);
            admissions = Map.copyOf(admissions);
        }

        public static Snapshot snapshot(List<KvPut> entries,
                                        Seams seams,
                                        Map<NodeId, Admission> admissions,
                                        Option<LeaderValue> leader,
                                        DeadSet dead) {
            return new Snapshot(entries, seams, admissions, leader, dead);
        }
    }

    /// C17r (#2937): local membership's current DEAD set when `Rebuild` is read, a verdict membership reached and has not
    /// re-admitted, split by class: a core's removal input is `NodeRemoved`, a worker's `WorkerLeave`.
    record DeadSet(Set<NodeId> cores, Set<NodeId> workers) {
        public static final DeadSet NONE = new DeadSet(Set.of(), Set.of());

        public DeadSet {
            cores = Set.copyOf(cores);
            workers = Set.copyOf(workers);
        }

        public static DeadSet deadSet(Set<NodeId> cores, Set<NodeId> workers) {
            return new DeadSet(cores, workers);
        }
    }

    /// How a `Submit` ended (CI-14).
    sealed interface Settlement {
        /// The transaction was accepted.
        record Accepted() implements Settlement {}

        /// The applier refused it. `leader` and `values` are the re-read of the committed mirror for the keys the
        /// transaction touched (R-5.7.2).
        record Refused(Option<LeaderValue> leader, Map<AetherKey, Option<AetherValue>> values) implements Settlement {
            public Refused {
                values = Map.copyOf(values);
            }
        }

        /// The submission failed, or its result could not be attributed.
        record Failed(String reason) implements Settlement {}
    }
}
