// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import org.pragmatica.aether.deployment.membership.committed.Input;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.CommunityKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentApplyKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DirectiveReceiptKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.FsmWarningKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.GovernorAnnouncementKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeDepartureKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.QuorumHeartbeatKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.RingStateKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SchemaVersionKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.VersionRoutingKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CommunityValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DirectiveReceiptValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.FsmWarningValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.GovernorAnnouncementValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.QuorumHeartbeatValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.RingStateValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaVersionValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.VersionRoutingValue;


/// The Active transition table (spec 3.3, C1 to C23): one arm per input, delegating to the family that owns it.
///
/// A KV notification is first **indexed** (so every handler sees the committed fact) and then **reacted to**: the
/// family decides what follows. Inputs that only change a fact the reconcile reads (a judgment, an outcome) are
/// indexed and queue a reconcile (C22).
public sealed interface Handlers {
    static ClusterModel handle(ClusterModel m, Ctx ctx, ClusterInput input) {
        return switch (input) {
            case ClusterInput.KvPut put -> onPut(m, ctx, put.key(), put.value());
            case ClusterInput.KvRemove remove -> onRemove(m, ctx, remove.key());
            case ClusterInput.LeaderObserved leader -> Lifecycle.onLeader(m, ctx, leader.value());
            case ClusterInput.WitnessStale _ -> Lifecycle.onWitnessStale(m);
            case ClusterInput.SeamsRefreshed seams -> Lifecycle.onSeams(m, ctx, seams.seams());
            // #3884: a core's join is an input edge (the joined set and the admission changed): the pass it requests is licensed here, not by the
            // pass's own evaluation of the join (Directory#assignCore).
            case ClusterInput.NodeJoined join -> Reconcile.request(Joins.onJoin(m,
                                                                                ctx,
                                                                                join.node(),
                                                                                join.admission(),
                                                                                false),
                                                                   ctx);
            // #4509: the sample the answer carries is applied first, so the core is joined under the views that were current when it answered.
            case ClusterInput.CoreAnswered answer -> Liveness.onAnswer(Lifecycle.onSeams(m, ctx, answer.seams()),
                                                                       ctx,
                                                                       answer.node(),
                                                                       answer.token());
            case ClusterInput.WorkerJoin join -> Joins.onWorkerJoin(m, ctx, join);
            case ClusterInput.NodeRemoved gone -> DepartureFlow.onDeparture(m,
                                                                            ctx,
                                                                            gone.node(),
                                                                            DepartureCause.NODE_REMOVED);
            case ClusterInput.WorkerLeave gone -> DepartureFlow.onDeparture(m,
                                                                            ctx,
                                                                            gone.node(),
                                                                            DepartureCause.WORKER_LEAVE);
            // C-W1-GENESIS (#4268): a newly known boot token may be the last one genesis gate (d) waits for.
            case ClusterInput.ProcessKnown known -> MembershipSlice.attemptGenesis(Joins.onProcessKnown(m,
                                                                                                        ctx,
                                                                                                        known.node(),
                                                                                                        known.token()),
                                                                                   ctx);
            case ClusterInput.NodeDraining draining -> Drains.onDraining(m, ctx, draining.node());
            // Lane L5a: the node-originated membership inputs reach the step. Lane L7c (C-L5A-1): a node's NodeReadyMessage produces
            // NodeReady; nothing produces AdmitBootOffer until lane L7e2.
            case ClusterInput.NodeReady ready -> MembershipSlice.onInput(m,
                                                                         ctx,
                                                                         Input.NodeReady.nodeReady(ready.from(),
                                                                                                   ready.boot(),
                                                                                                   ready.ep()));
            case ClusterInput.AdmitBootOffer offer -> MembershipSlice.onInput(m,
                                                                              ctx,
                                                                              Input.AdmitStatic.admitStatic(offer.node(),
                                                                                                            offer.boot(),
                                                                                                            offer.ring()));
            case ClusterInput.SuspicionReported report -> Suspicions.onReport(m, ctx, report);
            case ClusterInput.Reconcile _ -> Reconcile.run(m, ctx);
            case ClusterInput.Flush _ -> Outbox.flush(m, ctx, Lifecycle.isSuspended(m, ctx));
            case ClusterInput.Timer timer -> Lifecycle.onTimer(m, ctx, timer.timer());
            case ClusterInput.WriteSettled settled -> Outbox.settle(m, ctx, settled);
            case ClusterInput.Activate _ -> m;
            case ClusterInput.Deactivate _ -> m;
            case ClusterInput.Rebuild _ -> m;
        };
    }

    // -- committed puts --------------------------------------------------------------------------------------------
    private static ClusterModel onPut(ClusterModel m, Ctx ctx, AetherKey key, AetherValue value) {
        return switch (key) {
            case AppBlueprintKey k when value instanceof AppBlueprintValue v -> Blueprints.onBlueprintPut(m,
                                                                                                          ctx,
                                                                                                          k.blueprintId(),
                                                                                                          v);
            case SliceTargetKey k when value instanceof SliceTargetValue v -> Blueprints.onTargetPut(m, ctx, k, v);
            case VersionRoutingKey k when value instanceof VersionRoutingValue v -> Blueprints.onRoutingPut(m, ctx, k, v);
            case SliceObservedKey k when value instanceof SliceObservedValue v -> Slices.onObservedPut(m,
                                                                                                       ctx,
                                                                                                       SlicePair.slicePair(k.nodeId(),
                                                                                                                           k.artifact()),
                                                                                                       v);
            case SliceDesiredKey k when value instanceof SliceDesiredValue v -> Slices.onDesiredPut(m,
                                                                                                    ctx,
                                                                                                    SlicePair.slicePair(k.nodeId(),
                                                                                                                        k.artifact()),
                                                                                                    v);
            case ActivationDirectiveKey k when value instanceof ActivationDirectiveValue v -> Directory.onDirectivePut(m,
                                                                                                                       ctx,
                                                                                                                       k.nodeId(),
                                                                                                                       v);
            case GovernorAnnouncementKey k when value instanceof GovernorAnnouncementValue v -> Directory.onAnnouncementPut(m,
                                                                                                                            ctx,
                                                                                                                            k.communityId(),
                                                                                                                            v);
            case CommunityKey k when value instanceof CommunityValue v -> Directory.onCommunityPut(m,
                                                                                                   ctx,
                                                                                                   k.communityId(),
                                                                                                   v);
            case NodeDepartureKey k when value instanceof NodeDepartureValue v -> DepartureFlow.onRecordPut(m,
                                                                                                            ctx,
                                                                                                            k.nodeId(),
                                                                                                            v);
            case SchemaVersionKey k when value instanceof SchemaVersionValue v -> Schemas.onPut(m,
                                                                                                ctx,
                                                                                                k.datasourceName(),
                                                                                                v);
            case DeploymentApplyKey k when value instanceof DeploymentApplyValue v -> Reconcile.request(Indexer.indexApply(m,
                                                                                                                           k.blueprintId(),
                                                                                                                           v),
                                                                                                        ctx);
            case DeploymentOutcomeKey k when value instanceof DeploymentOutcomeValue v -> Reconcile.request(Indexer.indexOutcome(m,
                                                                                                                                 k.blueprintId(),
                                                                                                                                 v),
                                                                                                            ctx);
            case DirectiveReceiptKey k when value instanceof DirectiveReceiptValue v -> Reconcile.request(Indexer.indexReceipt(m,
                                                                                                                               k.nodeId(),
                                                                                                                               v),
                                                                                                          ctx);
            case FsmWarningKey k when value instanceof FsmWarningValue v -> Warnings.onPut(m, ctx, k, v);
            // Lane L5a: a committed membership record updates the slice. Lane L7c (C-L5A-1): an ADMITTED one arms its join_timeout.
            // One that says the node departed is also its removal here.
            // Lane L6b (C-L6B-1): the settled row may change the commanded set, so the leader sends the DrainCommands it now projects.
            case NodeRecordKey k when value instanceof NodeRecordValue v -> DrainCommands.send(Lifecycle.armJoinTimeout(DepartureFlow.onNodeRecordPut(m,
                                                                                                                                                      ctx,
                                                                                                                                                      k.nodeId(),
                                                                                                                                                      v),
                                                                                                                        ctx,
                                                                                                                        k.nodeId()),
                                                                                               ctx);
            // Lane L5b2: a committed per-ring state (A-6) updates the slice, like the node record; a cleared fence may command
            // the ring's head again (lane L6b).
            case RingStateKey k when value instanceof RingStateValue v -> DrainCommands.send(Indexer.indexRingState(m,
                                                                                                                    k,
                                                                                                                    v),
                                                                                             ctx);
            // Lane L9: a committed quorum heartbeat (A-3) updates the slice; the next heartbeat's CAS expects it.
            case QuorumHeartbeatKey _ when value instanceof QuorumHeartbeatValue v -> Indexer.indexHeartbeat(m, v);
            default -> Judgments.onPut(m, ctx, key, value);
        };
    }

    // -- committed removes -----------------------------------------------------------------------------------------
    private static ClusterModel onRemove(ClusterModel m, Ctx ctx, AetherKey key) {
        return switch (key) {
            case AppBlueprintKey k -> Blueprints.onBlueprintRemove(m, ctx, k.blueprintId());
            case SliceTargetKey k -> Blueprints.onTargetRemove(m, ctx, k);
            case VersionRoutingKey k -> Blueprints.onRoutingRemove(m, ctx, k);
            case SliceObservedKey k -> Slices.onObservedRemove(m,
                                                               ctx,
                                                               SlicePair.slicePair(k.nodeId(), k.artifact()));
            case SliceDesiredKey k -> Slices.onDesiredRemove(m,
                                                             ctx,
                                                             SlicePair.slicePair(k.nodeId(), k.artifact()));
            case ActivationDirectiveKey k -> Directory.onDirectiveRemove(m, ctx, k.nodeId());
            case GovernorAnnouncementKey k -> Directory.onAnnouncementRemove(m, ctx, k.communityId());
            case CommunityKey k -> Backstop.onCommunityRemove(m, ctx, k.communityId());
            case NodeDepartureKey k -> DepartureFlow.onRecordRemove(m, ctx, k.nodeId());
            case SchemaVersionKey k -> Schemas.onRemove(m, ctx, k.datasourceName());
            case DeploymentApplyKey k -> Indexer.removeApply(m, k.blueprintId());
            case DeploymentOutcomeKey k -> Indexer.removeOutcome(m, k.blueprintId());
            case DirectiveReceiptKey k -> Reconcile.request(Indexer.removeReceipt(m, k.nodeId()),
                                                            ctx);
            case NodeRecordKey k -> Indexer.removeNodeRecord(m, k.nodeId());
            case RingStateKey k -> Indexer.removeRingState(m, k);
            case QuorumHeartbeatKey _ -> Indexer.removeHeartbeat(m);
            default -> Judgments.onRemove(m, ctx, key);
        };
    }

    record unused() implements Handlers {}
}
