// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import org.pragmatica.aether.config.cluster.NodeRole;
import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AutoHealStateValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.UnconfirmedTerminationValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.config.toml.TomlDocument;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.aether.deployment.membership.fsm.WorkerJoinDecision;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.Time;
import org.pragmatica.messaging.MessageReceiver;


@SuppressWarnings("JBCT-RET-01")
public interface ClusterTopologyManager extends TopologyManager {
    NodeReconcilerState reconcilerState();
    /// Set the desired node count for one (source, role) — RFC-0017 C1.
    ///
    /// Replaces `setDesiredSize(int)`, which took a bare cluster-wide core count and so could not
    /// say which source a change applied to. The caller always knows both (`DiffAction.ScaleUp`
    /// carries `sourceName` and `role`), so the information existed and was being discarded.
    Promise<Unit> setDesiredCount(SourceName sourceName, NodeRole role, int count);
    int desiredSize();
    int configuredSize();
    void onNodeReady(NodeId nodeId);
    void onMembershipDecision(MembershipDecision decision);
    void onClusterConfigChanged();

    /// RFC-0017 stage 5 — reconcile ACTUAL worker/spot cloud inventory toward the desired
    /// per-(source, role) topology in cluster state. Leader-gated and serialized by the
    /// implementation; a no-op everywhere else. Poked on every `ClusterConfigKey` commit and on
    /// leader activation. Default no-op so test fakes and non-provisioning implementations are
    /// untouched.
    default void reconcileWorkerTopology() {}

    /// #689 — the non-core join channel (#728), delivered so the leader can compare the role it
    /// PROVISIONED a node with against the role the node ADVERTISES. Workers never appear in
    /// `MembershipDecision`, so without this a core-intended replacement that boots labelled
    /// `worker` would be invisible to the comparison. Default no-op so test fakes are untouched.
    default void onWorkerJoin(WorkerJoinDecision decision) {}

    /// #689 — every provisioned node whose LAST observed join advertised a role other than the one it
    /// was provisioned with (including none), leader-scoped: intents live with the leader that minted
    /// the node id, so a new leader reports none — absence of intent is not a mismatch. The intent is
    /// retained for the id until the node is decommissioned, so every rejoin under that id is
    /// re-compared: a still-mislabelled restart re-reports, a correctly relabelled one clears the
    /// entry. A departed node's entry stays listed until decommission or leader change. The
    /// classification is explicit; absent or unrecognized role labels are reported as UNKNOWN.
    default List<RoleMismatch> roleMismatches() {
        return List.of();
    }

    /// One provisioned node whose advertised role label disagrees with its provisioning intent.
    /// `advertisedRole` is the role the membership FSM holds for the node (`MemberDescriptor.role`,
    /// `""` when no label ever arrived); `classifiedAs` is what `MemberDescriptor.isCoreRole` made of it.
    record RoleMismatch(NodeId nodeId, String intendedRole, String advertisedRole, String classifiedAs) {}

    /// #1050 (verify-1057-r2 S1) — raw SWIM declared `nodeId` FAULTY: positive death evidence, delivered by the
    /// SWIM observation listener at the FAULTY edge. A departed-node reap that ran out of liveness re-checks while
    /// SWIM still reported the node SUSPECTED (the suspicion window is LHM-scaled and can outlast the whole re-check
    /// budget) is re-armed by this evidence; nothing else is. Default no-op so test fakes and non-provisioning
    /// implementations are untouched.
    default void onSwimFaulty(NodeId nodeId) {}

    void onClusterPhaseChanged(ClusterPhase newPhase);
    void activate();
    void deactivate();

    /// The tenure of this node's current activation: a positive value that changes on every activation, or 0 while the
    /// manager is not active. One read of one published value: there is no window in which the value lags. The
    /// drain-ledger consumers compare it to decide whether a drain entry belongs to the activation that issued it.
    /// Default 0, so implementations that never activate (test fakes) are untouched.
    default long drainTenure() {
        return 0;
    }

    TopologyObserver observer();

    record CircuitBreakerState(int consecutiveFailures, int trippedAt, long nextAllowedMs, boolean tripped) {}

    /// The aggregate of the per-source breakers: the worst failure count, the latest window, tripped when any source is.
    CircuitBreakerState circuitBreakerState();

    /// One breaker per source binding (spec §8.3): a source whose provisions keep failing opens only its own. Holds the sources that have
    /// recorded a failure since their breaker was last closed; a failure counted before any source was resolved shows as `(unresolved)`
    /// and gates nothing. The default answers none, for implementations that keep no breaker.
    default Map<String, CircuitBreakerState> circuitBreakerStates() {
        return Map.of();
    }

    /// #336 observability — the most recent provisioning failure (`cause` client text + the epoch-millis
    /// instant it was recorded), or empty when no provisioning failure has been recorded yet.
    record LastProvisionFailure(String cause, long atEpochMs) {}

    Option<LastProvisionFailure> lastProvisionFailure();
    int resetCircuitBreaker(String reason);

    /// The operator reset of one source's breaker, or of every breaker when `source` is empty. Returns the failure count it cleared (the
    /// sum over sources when none is named). The default ignores the source and resets everything, for implementations with one breaker.
    default int resetCircuitBreaker(String reason, Option<SourceName> source) {
        return resetCircuitBreaker(reason);
    }

    /// Whether the committed cluster configuration declares `source` (a `[source.*]` table, or a source of its desired topology), as this
    /// node has applied it. The reset route refuses an undeclared source rather than silently resetting nothing.
    boolean declaresSource(SourceName source);
    /// #685 — the operator's auto-heal disable/enable is a durable cluster fact stored in consensus
    /// KV (`AetherKey.AutoHealStateKey`), never a leader's in-memory mood: a read reflects the log
    /// applied LOCALLY, so the flag becomes visible on a node when that node applies the committed
    /// Put — bounded by consensus latency, not zero; a node behind on apply answers the previous
    /// value until then. Absent key means enabled (the pre-#685 default).
    boolean isAutoHealEnabled();
    /// Spec §8.4 — whether `asker` may NOT act on `subject` on its own now because the operator disabled auto-heal: a worker source/role,
    /// a community, or the core surplus ([#coreSubject], #3324). `pending` is the asker's answer to "is there a change to this subject
    /// that I would make on the cluster's own initiative" (a deficit, a surplus, a victim). The subject is HELD while the union of its
    /// askers' latest answers is non-empty and its committed scaling value equals the one recorded at disable time; it closes only when
    /// every asker of it has answered "nothing pending" (#3358), when auto-heal is enabled, or when a value is committed after the disable. The
    /// last is judged for every held subject on each ask, not only the asked one, so a subject whose source, role or community left the
    /// configuration (nobody asks for it any more) is released by the next ask for any subject.
    /// A hold is raised once as an operator warning on the closed-to-open edge of that union and announced as resumed on the open-to-closed
    /// edge. The answer returned is the asker's own: held only when it has something pending. Every asker asks on every pass it evaluates,
    /// true or false. Abstract, not defaulted: an implementation that answered "never held" by default would silently lift the gate.
    boolean scalingHeld(String subject, ScalingAsker asker, boolean pending);

    /// #3358 — the closed set of parties that ask [#scalingHeld]. Two askers of one subject decide two different things (the reconciler's
    /// drain room and the retirement's victim for `core`), so a subject stays held while either has a change pending.
    enum ScalingAsker {
        /// [org.pragmatica.aether.deployment.membership.ntt.LeaderReconciler]'s core surplus drain: subject `core`.
        RECONCILER,
        /// The voter-excluded core retirement: subject `core`.
        RETIREMENT,
        /// The worker reconcile pass of one source/role: subject `worker <source>/<role>`.
        WORKER_DELTA,
        /// The community placement reconciler beginning an operation: subject `community <id>`.
        COMMUNITY
    }

    /// #3324 — the subject the auto-heal hold of the core surplus drain is asked and raised for; its scaling value is the committed core count.
    static String coreSubject() {
        return "core";
    }

    /// Whether a node of `role` from the source named `sourceName` is CLOUD-backed in the committed configuration. Cloud node ids carry no
    /// cluster (the server name `<cluster>-<nodeId>` does), Docker ids do: the id shape of a replacement follows the source of the node
    /// being replaced, never the cluster as a whole. A blank or unknown source name falls back to the first cloud source declaring `role`.
    /// False without a parsed configuration.
    default boolean nodeIsCloudBacked(NodeRole role, String sourceName) {
        return false;
    }

    /// Whether the committed configuration backs the CORE role with a CLOUD source (the case of a core replacement, which has no worker source).
    default boolean coresAreCloudBacked() {
        return nodeIsCloudBacked(NodeRole.CORE, "");
    }

    /// #685 — writes the durable KV record via the existing `commandApplier` channel and returns the
    /// PRIOR state once the write is applied. Same visibility caveat as [#isAutoHealEnabled]: other
    /// nodes (including a newly-elected leader) observe the change only after they apply the
    /// committed Put, not synchronously with this call's resolution.
    Promise<Boolean> setAutoHealEnabled(boolean enabled, String reason);

    /// Membership v2 / E2 — provision a replacement for a departed peer under the
    /// leader-supplied identity `newNodeId`.
    ///
    /// `newNodeId` is the placeholder identity the `LeaderReconciler` minted for this missing
    /// slot and tracks in its in-flight provisioning map. The provisioned node MUST boot under
    /// exactly this id: it is threaded into the `ProvisionContext.nodeId()` so the provider
    /// boundary injects it as the node's `AETHER_NODE_ID` (and, for Docker, the container name),
    /// and the node adopts it as `self`. Making the minted id the node's real identity is what
    /// lets membership presence (`newNodeId` appearing in `currentMembers()`) act as the
    /// authoritative provision-fulfillment signal back at the reconciler.
    ///
    /// Idempotent: if a replacement is observable via the current slot/membership state, the
    /// call is a no-op success. The new peer is provisioned with `clusterMembers` seeded as
    /// PEERS by the provider boundary. Returns a `Promise<ProvisionDisposition>` that resolves on
    /// the provision-request acceptance, NOT on the new node becoming present.
    ///
    /// The disposition distinguishes a real boot ([`ProvisionDisposition.Dispatched`] — a VM is
    /// coming) from a NO-BOOT deferral ([`ProvisionDisposition.Deferred`] — circuit-open or
    /// no-healthy-peers, nothing is coming). The `LeaderReconciler` uses this to decide whether to
    /// keep its in-flight placeholder: keeping a placeholder for a deferral would mask the deficit
    /// and wedge auto-heal. A genuine boot FAILURE stays in the `Promise` failure channel (so the
    /// existing breaker `onFailure(recordProvisioningFailure)` and the reconciler's placeholder
    /// removal keep working).
    ///
    /// At Phase 1 this delegates to the existing slot-reconcile path
    /// (`NodeLifecycleManager.provisionNode(ProvisionSpec)`). The `failedPeer` argument is
    /// observability-only at this layer.
    ///
    /// `intendedRole` (cluster-topology-overhaul spec, Wave 2 / W4) is the role the provisioned
    /// node is MEANT to carry, stamped explicitly end-to-end (ProvisionContext role → provider
    /// `AETHER_ROLE` env + `aether.role` label → the node's self-asserted SWIM role label →
    /// `MemberDescriptor.role`), never inherited from the provisioning host's environment or
    /// hardcoded provider-side. Auto-heal replacements pass `NodeRole.CORE`; the
    /// worker-topology reconcile pass (RFC-0017 stage 5) passes `WORKER`/`SPOT`.
    Promise<ProvisionDisposition> provisionReplacement(NodeId newNodeId,
                                                       Option<NodeId> failedPeer,
                                                       Set<NodeId> clusterMembers,
                                                       NodeRole intendedRole);

    /// The source a node WITHOUT a source label is addressed by at the provider (its retirement, its listing): the sole source of the committed
    /// config declaring the role, else a typed [ReplacementSourceUnresolved] (or [ReplacementConfigUnparseable]). Abstract on purpose: an
    /// implementation that knows no config must say so itself, because the answer is committed into the replacement record for good.
    org.pragmatica.lang.Result<org.pragmatica.aether.environment.SourceName> sourceOfSourcelessNode(NodeRole intendedRole);

    /// The source-explicit form: the replacement is stamped with `sourceName`, the source the node it replaces came from
    /// (#1543 worker replacement). Implementations that do not distinguish sources ignore it.
    default Promise<ProvisionDisposition> provisionReplacement(NodeId newNodeId,
                                                               Option<NodeId> failedPeer,
                                                               Set<NodeId> clusterMembers,
                                                               NodeRole intendedRole,
                                                               org.pragmatica.aether.environment.SourceName sourceName) {
        return provisionReplacement(newNodeId, failedPeer, clusterMembers, intendedRole);
    }

    /// Membership v2 / E2 — drain a specific node. Targets either the operator/scale-down
    /// flow or the overprovision-drain path. `reason` is observability-only at this layer except for
    /// [`DrainReason#isSurplusTrim`], which makes the grace-terminate backstop re-check before reaping
    /// (#1050).
    /// Returns a `Promise<Unit>` resolving once the drain has been initiated (the target node
    /// observes the `DRAIN` command on the leader↔node heartbeat and self-drains per spec §8).
    ///
    /// Drain is delivered as a heartbeat command (spec §7.5.4) and is heartbeat-reported /
    /// leader-cached — there is no KV drain record and no node-state KV write on this path.
    boolean usesExplicitCommunities();
    void installCommunityPlacement(CommunityPlacementReconciler reconciler);

    /// The community placement reconciler installed on this manager, if any. Read-only, for the boot test that pins the node's wiring.
    default org.pragmatica.lang.Option<CommunityPlacementReconciler> installedCommunityPlacement() {
        return org.pragmatica.lang.Option.none();
    }

    default org.pragmatica.lang.Unit setHierarchyStateWriter(HierarchyStateWriter writer) {
        return org.pragmatica.lang.Unit.unit();
    }

    /// Verified genesis voter IDs, independent of current discovery peers or desired capacity.
    default org.pragmatica.lang.Unit setGenesisVoters(java.util.function.Supplier<java.util.List<NodeId>> supplier) {
        return org.pragmatica.lang.Unit.unit();
    }

    /// Core retirement requires a durable successor installation certificate. `none()` means the node is
    /// retirable now; otherwise the reason it is not. A refused reap is logged with that reason and retried (#1804).
    default org.pragmatica.lang.Unit setRetirementRefusal(Function<NodeId, Option<String>> refusal) {
        return org.pragmatica.lang.Unit.unit();
    }

    default org.pragmatica.lang.Unit setOrderedDrains(OrderedDrains drains) {
        return org.pragmatica.lang.Unit.unit();
    }

    /// #4761: the drains the leader has ordered. No automatic deletion of a node's machine goes ahead while its drain may
    /// still be running.
    interface OrderedDrains {
        /// Ordered to drain, no report of its end yet, and the drain's time limit has not passed.
        boolean mayStillRun(NodeId node);
        /// The machine is gone or the node joined again: a later holder of the id starts without this order.
        void forget(NodeId node);
        /// The committed record says that the node left with its drain unfinished: without a time of its own for the command, the time limit
        /// starts now, once.
        void leftUnfinished(NodeId node);

        OrderedDrains NONE = new OrderedDrains() {
            @Override
            public boolean mayStillRun(NodeId node) {
                return false;
            }

            @Override
            public void forget(NodeId node) {}

            @Override
            public void leftUnfinished(NodeId node) {}
        };
    }

    /// E4 (#3413): where the manager reads the committed drain ledger. Unset, no ledger is read and E4 reads nothing.
    default org.pragmatica.lang.Unit setDrainLedgerReader(Supplier<Option<DrainLedger>> reader) {
        return org.pragmatica.lang.Unit.unit();
    }

    /// E4 (#3413): where the manager submits a ledger input. Unset, a submit fails with a cause (never a silent no-op).
    default org.pragmatica.lang.Unit setDrainLedgerSubmit(Function<DrainLedgerTransitions.Input, Promise<org.pragmatica.lang.Unit>> submit) {
        return org.pragmatica.lang.Unit.unit();
    }

    /// E4 (#3413): the liveness bound to the leader's token source, which E4's refusal asks. Unset, E4 grants nothing.
    default org.pragmatica.lang.Unit setProcessLiveness(MembershipLiveness.ProcessLiveness processLiveness) {
        return org.pragmatica.lang.Unit.unit();
    }

    /// #2062 (owner ruling 28992d91b): an OPERATOR clears ONE mark, by node id, after verifying at the provider and terminating the instance by hand.
    /// `attestedInstance` is the provider instance id the operator terminated (or `unknown`). Before it clears, the manager asks the node's source provider
    /// two ways: for the node's LABELLED instances (so a wrong or `unknown` id does not hide a listed instance) and by id (so an instance the provider shows
    /// without the node's labels is not missed): the instance the node's capacity reservation records, also when the operator attests `unknown` (#2146), and,
    /// when that one is gone or none is recorded, the instance the operator names. Any of them showing an instance that is not terminated, or a read
    /// failing (a not-found for the id is an answer), REFUSES the clear (fail closed) unless `force`, which overrides them and is recorded in the event
    /// with the provider state seen. An EXTERNAL node has no provider of ours to ask: refused unless `force`. Also refused, with nothing cleared: no mark, a
    /// node that shows life, a mark that changed since it was read, a manager that is not the active leader. A clear writes the exact mark it read, so a mark
    /// of a later incarnation survives it, and closes the open warning cluster-wide. The mark delete is the LAST durable step: the capacity return and, when
    /// forced, the identity retirement run before it (both idempotent), so a clear that stops earlier leaves the mark for a retry. It stops with
    /// [UnconfirmedClearRefusal.TenureReplaced] when the tenure it began under is replaced before the delete (nothing cleared, or capacity returned and
    /// identity retired as `done` says; the mark stays, retry under the new leader) and with [UnconfirmedClearRefusal.StepFailed] when one of those effects
    /// fails. When the tenure is replaced AFTER the delete committed the answer is success: every durable effect is done.
    /// Limit: an unforced clear can leave the directive and the departure record of the node; a forced clear removes them. Default: not the active leader.
    default Promise<Unit> clearUnconfirmed(NodeId node, String operator, String attestedInstance, boolean force) {
        return new UnconfirmedClearRefusal.NotActive().promise();
    }

    default Promise<Unit> clearUnconfirmed(NodeId node, String operator, String attestedInstance) {
        return clearUnconfirmed(node, operator, attestedInstance, false);
    }

    /// An OPERATOR deletes the machine of a node that is no longer part of the cluster. Refused, with the provider not asked, for a member, for a node that shows
    /// life and for a node with an open drain; the same check runs again right before the provider call, so a node that comes back in between keeps its
    /// machine. The reservation is committed DELETING first, and from then on the node is not admitted under it. Repeatable: a repeat goes on from the
    /// committed DELETING, also under another leader, and closes the reservation of a machine that is already gone. Default: not the active leader.
    default Promise<MachineDeletion> deleteMachine(NodeId node, String operator) {
        return MachineDeleteRefusal.General.NOT_ACTIVE.promise();
    }

    /// Where [#deleteMachine] left the machine: DELETED - the provider shows it gone and the reservation is closed; DELETING - the delete was asked, and the
    /// provider does not show the machine gone yet.
    enum MachineDeletion {
        DELETED,
        DELETING
    }

    /// Why [#deleteMachine] did not ask the provider.
    sealed interface MachineDeleteRefusal extends org.pragmatica.lang.Cause {
        enum General implements MachineDeleteRefusal {
            NOT_ACTIVE("This node is not the active leader; repeat the command");
            private final String message;
            General(String message) {
                this.message = message;
            }
            @Override
            public String message() {
                return message;
            }
        }

        /// No capacity reservation is held for the node: there is no machine on record.
        record NotReserved(NodeId node) implements MachineDeleteRefusal {
            public static NotReserved notReserved(NodeId node) {
                return new NotReserved(node);
            }

            @Override
            public String message() {
                return "Node " + node.id() + " has no machine on record";
            }
        }

        record Refused(NodeId node, Reason reason) implements MachineDeleteRefusal {
            public static Refused refused(NodeId node, Reason reason) {
                return new Refused(node, reason);
            }

            @Override
            public String message() {
                return "The machine of node " + node.id() + " is not deleted: " + reason.text;
            }
        }

        enum Reason {
            MEMBER("the node is a member of the cluster, or may not be retired yet"),
            LIVE("the node shows life"),
            DRAIN_OPEN("the node has an open drain"),
            /// The reservation of such a node ends without a delete: the leader returns it when the node leaves the membership.
            NOT_PROVISIONED("the cluster did not create it. Remove it where it was started; its place becomes free when the node has left"),
            CHANGED("its record changed meanwhile; check the node and repeat the command");
            private final String text;
            Reason(String text) {
                this.text = text;
            }
        }
    }

    /// Why [#clearUnconfirmed] cleared nothing, or stopped before its mark delete.
    sealed interface UnconfirmedClearRefusal extends org.pragmatica.lang.Cause {
        record NotActive() implements UnconfirmedClearRefusal {
            @Override
            public String message() {
                return "Only the active leader clears an unconfirmed-termination mark";
            }
        }

        record NotMarked(NodeId node) implements UnconfirmedClearRefusal {
            @Override
            public String message() {
                return "Node " + node.id() + " has no unconfirmed-termination mark";
            }
        }

        record NodeLive(NodeId node) implements UnconfirmedClearRefusal {
            @Override
            public String message() {
                return "Node " + node.id()
                     + " shows life in the membership; a live node is never cleared, and its instance must not be terminated";
            }
        }

        /// The provider still lists an instance of the node that is not terminated: clearing would hide a paid orphan.
        record InstanceStillListed(NodeId node, String instance, String state) implements UnconfirmedClearRefusal {
            @Override
            public String message() {
                return "The provider still lists instance " + instance
                     + " of " + node.id()
                     + " (" + state
                     + "); terminate it first, or clear with force if you accept that it stays running";
            }
        }

        /// An EXTERNAL node (the operator started it): there is no provider of ours to ask, so the clear cannot be checked.
        record ExternalNodeUnchecked(NodeId node) implements UnconfirmedClearRefusal {
            @Override
            public String message() {
                return "External node " + node.id()
                     + ": no provider to check this external node; use --force after confirming it is gone";
            }
        }

        /// The provider could not be asked: the clear fails closed.
        record ProviderUnreachable(NodeId node, String cause) implements UnconfirmedClearRefusal {
            @Override
            public String message() {
                return "The provider could not be asked about the instance of " + node.id()
                     + " (" + cause
                     + "); nothing was cleared, retry, or clear with force if you verified it yourself";
            }
        }

        /// The leader's conditional-commit fence refused the delete ([HierarchyStateWriter.Refusal#CONFLICT]): nothing was cleared. Either the mark
        /// was replaced since it was read, or this node's applied view lagged; the clear is not retried automatically, because a retry could meet
        /// a later incarnation's mark.
        record Conflicted(NodeId node) implements UnconfirmedClearRefusal {
            @Override
            public String message() {
                return "The leader's conditional commit refused the clear of the unconfirmed-termination mark of " + node.id()
                     + " (the mark changed since it was read, or this node's view lagged); nothing was cleared; read the mark again before retrying";
            }
        }

        /// The tenure the clear began under was replaced while one of its steps was in flight, BEFORE its mark delete: the mark stays, and `done` says
        /// which of the clear's idempotent durable effects (the capacity return, the forced identity retirement) already ran. The new leader adopts the
        /// mark; retry the clear there, the effects already done are no-ops. After the mark delete committed nothing is refused: the clear answers success.
        record TenureReplaced(NodeId node, String done) implements UnconfirmedClearRefusal {
            @Override
            public String message() {
                return "The clear of the unconfirmed-termination mark of " + node.id()
                     + " was abandoned: the tenure was replaced; " + done
                     + "; the mark stays: retry the clear under the new leader";
            }
        }

        /// A durable effect of the clear that precedes its mark delete (the capacity return, the forced identity retirement) failed: the clear stopped and
        /// `done` says what had already run. The mark stays unless a concurrent background re-check confirmed the node gone meanwhile (that closes the mark, and
        /// is correct: C-CTM4138-1.am4); the retry then answers [NotMarked] (404). Otherwise retry the clear; the effects already done are no-ops.
        record StepFailed(NodeId node, String done, org.pragmatica.lang.Cause origin) implements UnconfirmedClearRefusal, org.pragmatica.lang.Cause.Wrapped {
            @Override
            public String message() {
                return "The clear of the unconfirmed-termination mark of " + node.id()
                     + " stopped before deleting the mark (" + origin.message()
                     + "); " + done
                     + "; the mark stays unless a concurrent re-check has confirmed the node gone (a retry then answers not found): retry the clear";
            }
        }

        record Changed(NodeId node) implements UnconfirmedClearRefusal {
            @Override
            public String message() {
                return "The unconfirmed-termination mark of " + node.id()
                     + " changed or the clear was not confirmed committed; read the mark again before retrying";
            }
        }
    }

    /// E5 (#3413, owner question Q5): an OPERATOR ends the running drain of `node` by stating that the drain's own process runs nowhere. Any open
    /// entry of `node`, started or not, is ended as ATTESTED. Refused, with nothing submitted: a manager that is not the active leader, a node with no
    /// open entry, and a node whose entry's process is shown live ([MembershipLiveness.ProcessLiveness#processLive], the one predicate E4's grant
    /// reads) or whose liveness cannot be asked; the check is made at entry and again immediately before the submit, and only ever refuses. The
    /// refusal is scoped to the entry's process, so a node that restarted under a leader that recorded another process for it is attested without
    /// stopping it. The cluster cannot check the statement: the audit warning records who made it. Default: not the active leader.
    default Promise<Unit> attestDrain(NodeId node, String operator) {
        return new DrainAttestRefusal.NotActive().promise();
    }

    /// Why [#attestDrain] ended nothing.
    sealed interface DrainAttestRefusal extends Cause {
        record NotActive() implements DrainAttestRefusal {
            @Override
            public String message() {
                return "Only the active leader ends a drain on an operator's statement";
            }
        }

        /// A seam the statement needs is not wired on this node. This is never a statement about the drain: an unset reader says nothing about whether a
        /// drain is open, an unset liveness says nothing about the process.
        record SeamUnwired(String seam) implements DrainAttestRefusal {
            @Override
            public String message() {
                return "The drain ledger is not available on this node: the " + seam
                     + " is not wired, so no statement about a drain can be judged";
            }
        }

        record NotHeld(NodeId node) implements DrainAttestRefusal {
            @Override
            public String message() {
                return "Node " + node.id() + " has no open drain entry";
            }
        }

        /// The open entry was replaced (another attempt or another process) between the first check and the submit: the statement was about the earlier one.
        record Changed(NodeId node) implements DrainAttestRefusal {
            @Override
            public String message() {
                return "The open drain of " + node.id()
                     + " changed while the statement was checked; nothing was ended; read the drain again before retrying";
            }
        }

        /// The entry's own process is shown live, or the leader cannot tell which process the node runs (unknown token, no liveness wired): the statement cannot be accepted now.
        record ProcessLive(NodeId node) implements DrainAttestRefusal {
            @Override
            public String message() {
                return "The process of the open drain of " + node.id()
                     + " is shown live, or the cluster cannot tell which process the node runs (for example right after a leader change); nothing was ended;"
                     + " retry once the node is stopped or the cluster has recorded a different process for it";
            }
        }
    }

    /// #3439: the choke point's two plain refusals, named once: [#drainRefusal] answers with them and [#isDrainRefusal] recognises them.
    Cause RETIREMENT_AWAITS_VOTER_HANDOFF = Causes.cause("Node retirement awaits certified voter handoff");
    Cause PAIRED_IN_NODE_REPLACEMENT = Causes.cause("Node is paired in an in-flight node replacement");

    Set<String> PLAIN_DRAIN_REFUSALS = Set.of(RETIREMENT_AWAITS_VOTER_HANDOFF.message(),
                                              PAIRED_IN_NODE_REPLACEMENT.message());

    /// #3439: whether `cause` is one of the drain choke point's refusals (the table [#drainRefusal] answers from), as opposed to a drain that
    /// failed for another reason (a consensus put, a join outcome). Refusals are plain causes, so they are recognised by their message.
    static boolean isDrainRefusal(Cause cause) {
        return cause instanceof LeaderCannotDrainItself || PLAIN_DRAIN_REFUSALS.contains(cause.message());
    }

    /// #3626: why [#drainNode] queued nothing for `node`: it is the node the topology manager runs on, which carries the DRAIN
    /// commands while it leads. The owner ruling of 2026-11-18 stands: a typed refusal now, a leadership hand-off before the
    /// drain later. The operator route's `LeaderCannotBeDrained` states the same rule for its own channel. A leader that is
    /// still a voter is refused by the voter-handoff refusal first, so this cause names the case where leadership moves by
    /// itself (the leader applies the voter configuration that excludes it) and the remedy only for when it does not.
    record LeaderCannotDrainItself(NodeId node) implements org.pragmatica.lang.Cause {
        @Override
        public String message() {
            return "Node " + node.id()
                 + " is the node carrying the drain commands (the leader) and never queues a drain of itself;"
                 + " it gives up leadership when it applies the voter configuration that excludes it, and the next leader drains it;"
                 + " if leadership does not move, stop its process from outside the cluster so another leader is elected";
        }
    }

    /// #2062: where the persisted "termination not confirmed" marks are read from (the replicated store), so that a new leader inherits every
    /// open mark. Default: none.
    default org.pragmatica.lang.Unit setUnconfirmedMarks(java.util.function.Supplier<java.util.Map<NodeId, org.pragmatica.aether.slice.kvstore.AetherValue.UnconfirmedTerminationValue>> reader) {
        return org.pragmatica.lang.Unit.unit();
    }

    /// C-4186-R3.am1: a mark key was deleted in the committed store (the node's `ValueRemove` route). Drops what the active tenure ADOPTED from that mark. Default: nothing.
    @Contract
    @MessageReceiver
    default void onUnconfirmedMarkRemove(ValueRemove<AetherKey.UnconfirmedTerminationKey, UnconfirmedTerminationValue> valueRemove) {}

    /// The replicated marks this manager reads (readable so that the node's wiring can be pinned).
    default java.util.Map<NodeId, org.pragmatica.aether.slice.kvstore.AetherValue.UnconfirmedTerminationValue> unconfirmedMarks() {
        return java.util.Map.of();
    }

    /// The current wait for a complete inventory (the last reason and when), empty once an admission has got past it.
    default Option<LastProvisionFailure> inventoryWait() {
        return Option.none();
    }

    /// How many provisions have waited for a complete inventory (not counted toward the provisioning circuit).
    default long inventoryWaits() {
        return 0L;
    }

    /// The sink the unconfirmed-termination events go to (readable so that the node's wiring can be pinned).
    default org.pragmatica.utility.warning.OperatorWarningSink operatorWarningSink() {
        return org.pragmatica.utility.warning.OperatorWarningSink.logOnly();
    }

    /// Phase-3 design 12 item 4b, B18/B19: what a confirmed reap and an operator `--force` clear do to the node's directive and departure
    /// record. The node binds them per deployment engine; default: nothing (LEGACY deletes the directive at `NodeRemoved`).
    default org.pragmatica.lang.Unit setTerminationRetirements(TerminationRetirement onConfirmedReap,
                                                               TerminationRetirement onForcedClear) {
        return org.pragmatica.lang.Unit.unit();
    }

    /// #2062: where the unconfirmed-termination operator events go (default: nowhere, the log line stands).
    default org.pragmatica.lang.Unit setOperatorWarningSink(org.pragmatica.utility.warning.OperatorWarningSink sink) {
        return org.pragmatica.lang.Unit.unit();
    }

    /// #2062: the node was retired by `replacement`: its admission marker becomes a retirement tombstone, so its identity, if it rejoins, is refused. Default: nothing.
    default org.pragmatica.lang.Unit supersedeAdmission(NodeId node, NodeId replacement) {
        return org.pragmatica.lang.Unit.unit();
    }

    /// #2062: the node is gone for good (retired by a replacement): its admission marker is deleted ([NodeLifecycleManager#forgetAdmission]). Default: nothing.
    default org.pragmatica.lang.Unit forgetAdmission(NodeId node) {
        return org.pragmatica.lang.Unit.unit();
    }

    /// What the leader knows of the instance behind a dropped in-flight replacement (#1111).
    enum DroppedInstance {
        /// The provider has listed the instance: an empty listing later means it is gone.
        LISTED,
        /// A create returned an instance, but no listing has shown it: an empty listing proves nothing yet (listings lag creation).
        CREATED,
        /// The create FAILED, so the instance may never have existed: only repeated successful empty listings confirm it absent.
        MAYBE
    }

    /// #1111: the leader dropped the in-flight auto-heal replacement minted as `node` (the per-source ceiling, a FAILED or repeatedly absent
    /// listing, or a failed create) without it joining. Whatever the provider holds under that identity is looked up by its node-id label and
    /// terminated through the confirmed reap, with a WARN naming the source, node and instance id; a failed termination ends in the same
    /// unconfirmed mark and event as a retirement. A [DroppedInstance#MAYBE] drop whose instance is confirmed absent ends quietly. A node that
    /// shows life is never terminated. Default: nothing.
    default org.pragmatica.lang.Unit reapDroppedReplacement(NodeId node, String reason, DroppedInstance knowledge) {
        return org.pragmatica.lang.Unit.unit();
    }

    /// #1543: the committed replacement pairings, read by worker surplus selection.
    default org.pragmatica.lang.Unit setNodeReplacements(NodeReplacementIndex index) {
        return org.pragmatica.lang.Unit.unit();
    }

    Promise<Unit> provisionPlacementNode(org.pragmatica.aether.slice.kvstore.AetherValue.CommunityPlacementOperationValue operation);

    /// #3439: the ONE answer to "may `targetNodeId` be drained now, for `reason`". [#drainNode] refuses exactly when this is present, and the
    /// reconciler's surplus selection asks it before it picks a victim, so a node the choke point would refuse is never selected. Default:
    /// nothing is refused (a manager that drains nothing).
    default Option<Cause> drainRefusal(NodeId targetNodeId, DrainReason reason) {
        return Option.none();
    }

    Promise<Unit> drainNode(NodeId targetNodeId, DrainReason reason);

    /// #1543: terminate the provider instance of a retired node and CONFIRM it is gone. Succeeds only when a provider listing shows no
    /// instance of `node` that is provisioning, running or in a state the provider cannot state; every other outcome is a failure
    /// carrying why (the refusal, the provider error, the instance still listed). A failed listing is a failure, never "gone".
    ///
    /// An EMPTY listing proves absence only for an instance the provider has listed before (`seenBefore`, see [#instanceListed]) or
    /// one this call listed and terminated: providers' listings lag creation and omit what they cannot attribute (an unlabelled
    /// VM), so an instance never listed stays unconfirmed, with a failure that names the node. Idempotent: a repeat finds the
    /// listing empty after the terminate it already did only if it saw the instance, so a new leader that never saw it re-asks.
    /// Honours the retirement refusal of [#drainNode] (a voter is not reaped). Reusable by any retirement path.
    default Promise<Unit> reapRetired(NodeId node,
                                      org.pragmatica.aether.environment.SourceName source,
                                      boolean seenBefore) {
        return org.pragmatica.lang.utils.Causes.cause("reap of " + node.id()
                                                     + ": this topology manager cannot confirm termination")
                                               .promise();
    }

    /// #1543: whether the provider lists at least one instance (in any status) of `node`: the observation that lets a later empty
    /// listing count as "gone". A failed listing is a failure.
    default Promise<Boolean> instanceListed(NodeId node, org.pragmatica.aether.environment.SourceName source) {
        return org.pragmatica.lang.utils.Causes.cause("listing of " + node.id()
                                                     + ": this topology manager cannot list instances")
                                               .promise();
    }

    /// #1049 — what the compute provider reports about the instance behind the auto-heal replacement
    /// minted as `nodeId`: [ReplacementInstanceState#PRESENT] while it provisions or runs,
    /// [ReplacementInstanceState#FAILED] once every listed instance is stopping or terminated,
    /// [ReplacementInstanceState#ABSENT] when the provider lists none, and
    /// [ReplacementInstanceState#UNKNOWN] when it cannot answer or reports only statuses it cannot state
    /// (and none provisioning or running). The returned `Promise` does not fail:
    /// an unanswerable query IS the `UNKNOWN` answer, so the caller never has to guess what a failure
    /// meant. One provider listing per call — the caller owns the cadence.
    Promise<ReplacementInstanceState> replacementInstanceState(NodeId nodeId);
    /// #1049 — the hard ceiling on how long an auto-heal replacement of `intendedRole` may stay in-flight
    /// while its provider still reports it existing or booting (or cannot report at all). #2811: it is the
    /// `replacement_ceiling` of the source the replacement of `departed` resolves to (the resolution `provisionReplacement`
    /// uses), read whether or not that source still declares the role, the ten-minute
    /// `SourceProfile.DEFAULT_REPLACEMENT_CEILING` where it declares none or is not in the configuration. When that source cannot be
    /// resolved the answer is the LONGEST ceiling over every source declaring the role, so no replacement of a declaring source is
    /// abandoned before that source's ceiling. The leader asks it for the bound while a create is in flight and for an inherited entry;
    /// a dispatched entry keeps the ceiling its [ProvisionDisposition.Dispatched] carries, read in the same call that dispatched it.
    TimeSpan replacementCeiling(NodeRole intendedRole, Option<NodeId> departed);
    /// Membership v2 / E2 — reconcile current cluster membership against configured size
    /// (spec §7.4). Derives action from the SWIM-converged member count plus the KV
    /// configured count: shortfall → `provisionReplacement` per missing slot; surplus →
    /// `drainNode` per excess peer. Called from the periodic tick, NTT
    /// `TopologyUnhealthy` events, configured-size changes, and leader-activation.
    /// Idempotent — no-op when state already matches target.
    Promise<Unit> reconcile();

    /// Test/legacy factory overload.
    static ClusterTopologyManager clusterTopologyManager(TopologyObserver observer,
                                                         NodeLifecycleManager lifecycleManager,
                                                         AutoHealConfig config,
                                                         DeploymentMap deploymentMap,
                                                         GenerationSnapshotSource snapshotSource,
                                                         Supplier<Option<ClusterConfigValue>> clusterConfigReader,
                                                         Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> commandApplier,
                                                         Supplier<ClusterPhase> phaseSupplier) {
        return ClusterTopologyManagerRecord.clusterTopologyManagerRecord(observer,
                                                                         lifecycleManager,
                                                                         config,
                                                                         deploymentMap,
                                                                         snapshotSource,
                                                                         clusterConfigReader,
                                                                         commandApplier,
                                                                         phaseSupplier,
                                                                         Time::millis);
    }

    /// Membership v2 / B5b production factory. Wires the leader's DRAIN command channel:
    /// `drainSink` enqueues a drain target into the `DrainCommandRegistry` (so the leader's
    /// cluster-sync ping carries the target in its global `drainNodes` set, and the target self-drains via its
    /// `DrainProcedure`); `drainCommandClear` removes the target when the CTM grace-terminate
    /// backstop fires, whether or not it reaps (#1050). `AetherNode` wires the sink as `DrainSink.synchronous` over
    /// `DrainCommandRegistry::requestDrain` and the FSM's drain event, and the clear to `DrainCommandRegistry::clearDrain`.
    ///
    /// #685 review round 1 NOTE 4 — `autoHealStateReader` is REQUIRED here, not defaulted: a
    /// production wiring site that omitted it would silently get permanently-enabled auto-heal with
    /// no compile error. Only the 8-param overload above (no plausible production use — it also lacks
    /// drain-command wiring) defaults it, explicitly, at its own call site.
    static ClusterTopologyManager clusterTopologyManager(TopologyObserver observer,
                                                         NodeLifecycleManager lifecycleManager,
                                                         AutoHealConfig config,
                                                         DeploymentMap deploymentMap,
                                                         GenerationSnapshotSource snapshotSource,
                                                         Supplier<Option<ClusterConfigValue>> clusterConfigReader,
                                                         Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> commandApplier,
                                                         Supplier<ClusterPhase> phaseSupplier,
                                                         DrainSink drainSink,
                                                         Consumer<NodeId> drainCommandClear,
                                                         Supplier<Option<AutoHealStateValue>> autoHealStateReader,
                                                         MembershipLiveness liveness) {
        return ClusterTopologyManagerRecord.clusterTopologyManagerRecord(observer,
                                                                         lifecycleManager,
                                                                         config,
                                                                         deploymentMap,
                                                                         snapshotSource,
                                                                         clusterConfigReader,
                                                                         commandApplier,
                                                                         phaseSupplier,
                                                                         Time::millis,
                                                                         drainSink,
                                                                         drainCommandClear,
                                                                         autoHealStateReader,
                                                                         liveness);
    }

    /// #336 production factory — additionally wires the leader's OWN RESOLVED config as
    /// `resolvedLocalConfig`. The leader runs with its per-node overlay RESOLVED to literals (the CLI
    /// rendered it from the resolved config at bootstrap); the CTM render path substitutes a
    /// replacement's leaked `${env:...}` / `${secrets:...}` placeholders (inherited from the
    /// deliberately-unresolved persisted KV TOML) with the leader's literals at the same TOML path,
    /// so a CTM-provisioned scale-up / auto-heal node boots with resolved credentials instead of
    /// crashing on placeholders and never joining. `resolvedLocalConfig` returns [Option#none] for
    /// non-cloud / forge / tests, in which case the composed overlay passes through unchanged
    /// (prior behavior). `AetherNode` supplies a memoized supplier that parses the node's own config
    /// file once via `TomlParser.parseFile`.
    ///
    /// `autoHealStateReader` (#685) is the durable KV read for the operator's auto-heal
    /// enable/disable flag — a direct local lookup against `AetherKey.AutoHealStateKey.SINGLETON`,
    /// never a separately-maintained cache. `AetherNode` wires it to the production `KVStore`.
    ///
    /// `liveness` (#1050 / #1062) is the membership and liveness evidence consulted before every irreversible
    /// reap — the drain-grace backstop, the departed-node reap and the activation replay
    /// ([MembershipLiveness]). REQUIRED for the same fail-open reason as `autoHealStateReader`.
    static ClusterTopologyManager clusterTopologyManager(TopologyObserver observer,
                                                         NodeLifecycleManager lifecycleManager,
                                                         AutoHealConfig config,
                                                         DeploymentMap deploymentMap,
                                                         GenerationSnapshotSource snapshotSource,
                                                         Supplier<Option<ClusterConfigValue>> clusterConfigReader,
                                                         Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> commandApplier,
                                                         Supplier<ClusterPhase> phaseSupplier,
                                                         DrainSink drainSink,
                                                         Consumer<NodeId> drainCommandClear,
                                                         Supplier<Option<TomlDocument>> resolvedLocalConfig,
                                                         Supplier<Option<AutoHealStateValue>> autoHealStateReader,
                                                         MembershipLiveness liveness) {
        return ClusterTopologyManagerRecord.clusterTopologyManagerRecord(observer,
                                                                         lifecycleManager,
                                                                         config,
                                                                         deploymentMap,
                                                                         snapshotSource,
                                                                         clusterConfigReader,
                                                                         commandApplier,
                                                                         phaseSupplier,
                                                                         Time::millis,
                                                                         drainSink,
                                                                         drainCommandClear,
                                                                         resolvedLocalConfig,
                                                                         autoHealStateReader,
                                                                         liveness);
    }
}
