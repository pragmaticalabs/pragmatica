// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.environment.ComputeProvider;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.ProvisionSpec;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// Transitional (#4284 P1b): extends [ProviderLifecycle] with refusing defaults of its two verbs, so every test double compiles unchanged;
/// P1c moves the provider verbs off this type and ends the extension.
public interface NodeLifecycleManager extends ProviderLifecycle {
    Promise<ActionResult> executeAction(NodeAction action);
    Promise<InstanceInfo> provisionNode(ProvisionSpec spec);
    Promise<Unit> terminateNode(NodeId nodeId);
    boolean isCloudManaged();

    /// Committed allocations of `role` that are not released, with the phase each is in. A DISPATCHED allocation is an
    /// uncertain create: its acknowledgement may have been lost, so it remains capacity. An OBSERVED one is a provider-confirmed instance.
    default Map<NodeId, AetherValue.CapacityReservationPhase> allocatedNodes(String role) {
        return Map.of();
    }

    /// [#allocatedNodes(String)] of one source (#2360). An allocation first met in a listing carries no role; it is answered for the blank
    /// role only, because it may be a core.
    default Map<NodeId, AetherValue.CapacityReservationPhase> allocatedNodes(String role, SourceName source) {
        return Map.of();
    }

    /// Where the lifecycle's operator events go (default: nowhere, the log line stands).
    default Unit setOperatorWarningSink(org.pragmatica.utility.warning.OperatorWarningSink sink) {
        return Unit.unit();
    }

    /// #4761: the ordered drains the deletion of a node's machine waits for. Default: this lifecycle asks none.
    default Unit setOrderedDrains(ClusterTopologyManager.OrderedDrains drains) {
        return Unit.unit();
    }

    /// Source inventory reconciliation: adopts what the providers list and confirms the absence of observed allocations.
    default Promise<Unit> reconcileInventory() {
        return Promise.unitPromise();
    }

    /// Retry accounting for durable no-create evidence after its placement operation consumed it.
    default Promise<Unit> reconcileRefusals() {
        return Promise.unitPromise();
    }

    /// RFC-0017 stage 5 — the worker reconciler's ACTUAL-inventory read: instances matching the
    /// upper-layer tag filter (providers translate key conventions at their boundary, see
    /// `NODE_ID_TAG`). Default refusal keeps non-provisioning fakes honest — a fake that
    /// silently returned an empty list would read as "zero workers exist" and trigger phantom
    /// provisioning.
    default Promise<List<InstanceInfo>> listInstances(Map<String, String> tagFilter) {
        return EnvironmentError.operationNotSupported("listInstances: no ComputeProvider").promise();
    }

    /// #1049 — the instances the provider lists for `nodeId` (selected by the node-id tag every provider
    /// stamps at create). Default refusal for the same reason as [#listInstances]: a fake that answered
    /// an empty list would read as "the replacement was deleted" and trigger a duplicate mint.
    default Promise<List<InstanceInfo>> instancesForNode(NodeId nodeId) {
        return EnvironmentError.operationNotSupported("instancesForNode: no ComputeProvider").promise();
    }

    default Promise<List<InstanceInfo>> listInstances(Map<String, String> filter,
                                                      SourceName source,
                                                      String expectedBinding) {
        return EnvironmentError.operationNotSupported("Bound source fleet inventory unavailable").promise();
    }

    default Promise<InstanceInfo> provisionNode(ProvisionSpec spec, String expectedBinding) {
        return EnvironmentError.operationNotSupported("Bound source provision unavailable").promise();
    }

    default Promise<Unit> terminateNode(NodeId node, SourceName source, String expectedBinding) {
        return EnvironmentError.operationNotSupported("Bound source termination unavailable").promise();
    }

    default Promise<List<InstanceInfo>> instancesForNode(NodeId node, SourceName source, String expectedBinding) {
        return EnvironmentError.operationNotSupported("Bound source inventory unavailable").promise();
    }

    /// Transitional refusal (#4284 P1b, removed by P1c): only the provider-side records serve it.
    @Override
    default Promise<List<InstanceInfo>> ownInstancesOf(NodeId node, SourceName source, String expectedBinding) {
        return EnvironmentError.operationNotSupported("Bound source instance lookup unavailable").promise();
    }

    /// Transitional refusal (#4284 P1b, removed by P1c): only the provider-side records serve it.
    @Override
    default Promise<Unit> terminateInstance(InstanceId instance, SourceName source, String expectedBinding) {
        return EnvironmentError.operationNotSupported("Bound source instance termination unavailable").promise();
    }

    /// The compute source that owns `nodeId`'s instance, when it is known without a committed reservation (a bootstrap node is placed
    /// by its membership descriptor). Used by retirement reaps that start from a node id alone (#2062).
    default Option<SourceName> sourceOf(NodeId nodeId) {
        return Option.none();
    }

    /// The source COMMITTED for `nodeId` (its placement, or the source in its membership descriptor), and nothing else: unlike [#sourceOf] it
    /// never answers a default for a node it knows nothing about, so an empty answer means unresolved. A core auto-heal replacement is made
    /// in the source of the node it replaces (#2115), and a guess there would bill the wrong provider.
    default Option<SourceName> committedSourceOf(NodeId nodeId) {
        return Option.none();
    }

    /// The provider kind of `source`, as its registry answers it: the one authority an instance a process reports is compared against.
    /// A refusal means no kind can be answered (never a default), and a caller treats it as "cannot confirm", not as a mismatch. A
    /// decorator answers it exactly as the manager it decorates does.
    default Result<String> providerKindOf(SourceName source) {
        return EnvironmentError.operationNotSupported("Source provider kind unavailable").result();
    }

    /// True when `nodeId` was admitted by an EXTERNAL admission (#1543): an operator started it, so there is no provider instance of ours
    /// to list or terminate and its capacity reservation carries no provider binding.
    default boolean externalNode(NodeId nodeId) {
        return false;
    }

    /// True when a COMMITTED capacity reservation is held for `nodeId`, whatever its origin. The operator's clear of an unconfirmed termination asks it before any
    /// provider call: with no reservation there is nothing to return and no release is asked. A lifecycle that keeps no reservation records answers true, so the
    /// release (its own idempotent no-op) is asked as before.
    default boolean holdsReservation(NodeId nodeId) {
        return true;
    }

    /// Returns the capacity an EXTERNAL node held (slot and reservation) once it has left the cluster. Idempotent; a node with no
    /// reservation succeeds. Never a provider call.
    default Promise<Unit> releaseExternal(NodeId nodeId) {
        return Promise.unitPromise();
    }

    /// A node that joins again while its EXTERNAL reservation is present is a new incarnation: its admission marker is bumped, so a [#releaseExternal] of
    /// the previous incarnation that read the marker earlier cannot commit and delete what the new incarnation holds. If that release committed first, the
    /// reservation is gone and the node is admitted again, as a new admission (an expected-absent reservation and, when counted, its slot); a node the
    /// ledger cannot count again, or whose released reservation was DRAINED or DELETING, fails with [ReadmissionRefused]. A node with no EXTERNAL reservation succeeds. Never a provider call.
    default Promise<Unit> readmitExternal(NodeId nodeId) {
        return Promise.unitPromise();
    }

    /// Deletes the admission marker of a node that is gone for good (decommissioned, or retired by a replacement): it holds the reservation the last EXTERNAL
    /// release deleted, so that a rejoin could be admitted again from it. Kept until then, deleted when the node can no longer rejoin, so that a node that never
    /// returns leaves nothing behind and a reused id cannot be admitted from a stale ticket. Idempotent; never a provider call.
    default Promise<Unit> forgetAdmission(NodeId nodeId) {
        return Promise.unitPromise();
    }

    /// The node was retired by a replacement: its admission marker becomes a retirement tombstone naming the node that replaced it, so a later join of the same
    /// identity is refused ([RetiredIdentityRejoined]) instead of being admitted again. Replaces the marker's ticket; idempotent; never a provider call.
    default Promise<Unit> supersedeAdmission(NodeId nodeId, NodeId replacement) {
        return Promise.unitPromise();
    }

    /// A superseded identity joined: it is refused and evicted, never admitted again.
    record RetiredIdentityRejoined(String node, String replacement) implements org.pragmatica.lang.Cause {
        @Override
        public String message() {
            return "node " + node + " was retired by a replacement (" + replacement + ") and its identity is superseded";
        }
    }

    /// A node joined with no capacity reservation, no ticket and no tombstone: nothing is known to restore or to refuse. The manager decides whether that is
    /// expected (a configured voter of the first formation) or an operator event.
    record NoReservationOnJoin(String node) implements org.pragmatica.lang.Cause {
        @Override
        public String message() {
            return "node " + node
                 + " joined with no capacity reservation, no admission ticket and no retirement tombstone";
        }
    }

    /// The re-admission of a node that joined again was refused (the ledger cannot count its slot, or its record is final): the node is not admitted and is to be evicted.
    record ReadmissionRefused(String message) implements org.pragmatica.lang.Cause {}

    default Result<String> sourceBinding(SourceName source) {
        return EnvironmentError.operationNotSupported("Source identity binding unavailable").result();
    }

    @Contract
    default void resetProvisionerState(Option<ClusterName> clusterName) {}

    /// Source-aware construction. Node identity resolves only through authoritative placement,
    /// while provisioning keeps the exact operation context supplied by the reconciler.
    static NodeLifecycleManager nodeLifecycleManager(SourceComputeRegistry registry,
                                                     Function<NodeId, Result<SourceName>> sourceForNode,
                                                     Option<ClusterName> clusterName,
                                                     Option<Integer> maxNodes) {
        return new SourceNodeLifecycleManager(registry, sourceForNode, clusterName, maxNodes);
    }

    default Promise<Unit> terminateNode(NodeId nodeId, SourceName source) {
        return terminateNode(nodeId);
    }

    /// The gated terminate (#4284, C-4226-R2): the provider is asked only inside the ticket's gate monitor, and only while the ticket's tenure
    /// and incarnation are still the gate's. Only the capacity boundary serves it; transitional default until P1c moves every caller onto it.
    default Promise<Unit> terminateNode(ReapTicket ticket, SourceName source) {
        return EnvironmentError.operationNotSupported("Gated termination unavailable").promise();
    }

    /// The operator's delete of the machine of `nodeId`: the reservation is committed DELETING, then the provider is asked, and an empty listing with a proof of
    /// absence closes the reservation. `allowed` is asked before that commit and once more right before the provider call; its refusal ends the delete with
    /// no provider call. Only the capacity boundary serves it.
    default Promise<Unit> deleteMachine(NodeId nodeId, Supplier<Promise<Unit>> allowed) {
        return EnvironmentError.operationNotSupported("Machine delete unavailable").promise();
    }

    default Promise<List<InstanceInfo>> instancesForNode(NodeId nodeId, SourceName source) {
        return instancesForNode(nodeId);
    }

    /// The instances the provider lists for `nodeId`, as a PURE READ (#2062: the operator clear asks before it commits, and a refused clear must leave
    /// every reservation and the ledger exactly as they were). Unlike [#instancesForNode], an empty listing releases nothing and a non-empty one
    /// observes nothing. Default: the same read, for a manager whose reads have no effects.
    default Promise<List<InstanceInfo>> readInstancesForNode(NodeId nodeId, SourceName source) {
        return instancesForNode(nodeId, source);
    }

    /// The instance the node's capacity reservation records, and the account (`binding`) the reservation was made in.
    record RecordedInstance(String id, String binding) {
        static RecordedInstance recordedInstance(String id, String binding) {
            return new RecordedInstance(id, binding);
        }
    }

    /// The instance recorded in the node's OBSERVED reservation (#2146: the operator's clear reads it, whatever id the operator attests). None without a
    /// reservation, in any other phase, or when no instance was recorded. A read of committed state, never a provider call. Default: nothing recorded.
    default Option<RecordedInstance> recordedInstance(NodeId nodeId) {
        return Option.none();
    }

    /// Returns the capacity the node's CONFIRMED reservation holds, for an operator's clear. It asks the provider again (#2146): the slot is returned only when
    /// the node's label listing is empty and the read of the instance recorded for it says not found or terminated. Without both answers it succeeds and the
    /// reservation stays, for the inventory pass to decide; a listing that fails fails the call. Idempotent; a node with no matching reservation succeeds
    /// with no provider call. Default: nothing to release.
    default Promise<Unit> releaseAfterOperatorClear(NodeId nodeId, SourceName source) {
        return Promise.unitPromise();
    }

    /// The provider's own read of ONE instance by its id (#2062: the operator clear checks the instance the operator names, as well as the node's labelled
    /// instances). A read only: no reservation is observed or released. Default refusal, for the reason [#instancesForNode] has one.
    default Promise<InstanceInfo> instanceStatus(InstanceId instanceId, SourceName source) {
        return EnvironmentError.operationNotSupported("instanceStatus: no ComputeProvider").promise();
    }

    /// [#instanceStatus(InstanceId, SourceName)] against the account `expectedBinding` names (#2146). Once a source is bound to another account, that account's
    /// "not found" says nothing about a machine of the first one. Default: the same read, for a manager with one account.
    default Promise<InstanceInfo> instanceStatus(InstanceId instanceId, SourceName source, String expectedBinding) {
        return instanceStatus(instanceId, source);
    }

    /// Cap-less construction — no fleet bound is enforced. Retained for callers that provision
    /// against a non-cloud provider (Docker/forge), where an unbounded fleet is not a cost hazard.
    static NodeLifecycleManager nodeLifecycleManager(Option<ComputeProvider> computeProvider) {
        return new NodeLifecycleManagerRecord(computeProvider, Option.empty(), Option.empty());
    }

    /// #298 — construction WITH an operator-set fleet cap. The cap is enforced only when BOTH a
    /// cluster name and a `maxNodes` value are present: the count is scoped by the cluster tag, so
    /// without a name there is no correct scope to count within. A cap configured without a cluster
    /// name is a misconfiguration and is reported at construction rather than silently ignored.
    static NodeLifecycleManager nodeLifecycleManager(Option<ComputeProvider> computeProvider,
                                                     Option<ClusterName> clusterName,
                                                     Option<Integer> maxNodes) {
        return new NodeLifecycleManagerRecord(computeProvider, clusterName, maxNodes);
    }
}

record NodeLifecycleManagerRecord(Option<ComputeProvider> computeProvider,
                                  Option<ClusterName> clusterName,
                                  Option<Integer> maxNodes) implements NodeLifecycleManager {
    private static final Logger log = LoggerFactory.getLogger(NodeLifecycleManagerRecord.class);
    // Upper-layer canonical tag key for binding a cloud instance to its assigned NodeId.
    // Each ComputeProvider translates this dotted key to its native label/tag convention
    // at the boundary: DockerComputeProvider sets `aether.node-id` as a Docker label
    // (dotted form is valid in Docker), HetznerComputeProvider translates to
    // `aether-node-id` (Hetzner labels use kebab-case per HCloud API). Do not re-introduce
    // direct hyphenated lookups here — provider translation lives inside each provider's
    // listInstances/labelsFor pair so this layer stays provider-agnostic.
    private static final String NODE_ID_TAG = "aether.node-id";
    // #298 — upper-layer canonical cluster tag, translated per-provider exactly like NODE_ID_TAG
    // (HetznerComputeProvider.labelsFor stamps `aether-cluster`). Counting on this tag is what
    // scopes the fleet cap to THIS cluster rather than everything in the cloud account.
    private static final String CLUSTER_TAG = "aether.cluster";
    // The native spelling Hetzner, AWS, Azure and GCP stamp; Docker stamps the dotted CLUSTER_TAG. A lookup by node
    // id returns instances carrying whichever the provider uses, so the ownership check reads both.
    private static final String NATIVE_CLUSTER_TAG = "aether-cluster";

    @Override
    public Promise<ActionResult> executeAction(NodeAction action) {
        return switch (action) {
            case NodeAction.StartNode startNode -> provisionNode(startNode.spec()).map(ActionResult.NodeStarted::new);
            case NodeAction.MigrateSlices _ -> EnvironmentError.operationNotSupported("migrateSlices").promise();
        };
    }

    @Override
    public Promise<InstanceInfo> provisionNode(ProvisionSpec spec) {
        return computeProvider.fold(() -> EnvironmentError.operationNotSupported("provisionNode: no ComputeProvider").promise(),
                                    provider -> capGuardedProvision(provider, spec));
    }

    /// #298 — the fleet cap gate. Every provisioning path in the system funnels through
    /// `provisionNode`: the CTM auto-heal reconciler, bootstrap, and the CLI wave reprovision. Placing
    /// the guard here (rather than on the `checkQuota` SPI the ticket named) is deliberate, and the
    /// SPI has since been deleted for the reasons that forced the choice: it had no production
    /// consumer, there was no bulk provisioning path for it to guard, and every implementation
    /// returned a status whose `sufficient` flag was unconditionally `true` — so a gate built on it
    /// could never have refused anything.
    ///
    /// With no cap configured this is a straight pass-through and costs nothing.
    private Promise<InstanceInfo> capGuardedProvision(ComputeProvider provider, ProvisionSpec spec) {
        return maxNodes.fold(() -> doProvision(provider, spec), cap -> scopedCapCheck(provider, spec, cap));
    }

    /// A cap needs a scope. Counting every instance the provider can see would over-count a shared
    /// cloud account and refuse legitimate auto-heal, so enforcement requires the cluster tag. A cap
    /// configured without a cluster name is reported loudly — it is a misconfiguration, and going
    /// quiet here would leave an operator believing a bound is in force when none is.
    private Promise<InstanceInfo> scopedCapCheck(ComputeProvider provider, ProvisionSpec spec, int cap) {
        return clusterName.fold(() -> {
                                    log.error("Fleet cap of {} is configured but this node has no cluster name — "
                                             + "the cap CANNOT be enforced and provisioning proceeds unbounded. "
                                             + "Set AETHER_CLUSTER_NAME so the cap has a scope to count within.",
                                              cap);

                                    return doProvision(provider, spec);
                                },
                                name -> countThenProvision(provider, spec, cap, name));
    }

    /// A cap read that FAILS is not permission to provision — an unreachable provider API must not
    /// silently disable the guard, which is the exact shape of a surface that looks wired and has no
    /// effect. The `listInstances` failure propagates and the provision does not happen.
    private Promise<InstanceInfo> countThenProvision(ComputeProvider provider,
                                                     ProvisionSpec spec,
                                                     int cap,
                                                     ClusterName name) {
        return provider.listInstances(Map.of(CLUSTER_TAG,
                                             name.value()))
                       .flatMap(instances -> enforceCap(provider,
                                                        spec,
                                                        cap,
                                                        instances.size(),
                                                        name));
    }

    private Promise<InstanceInfo> enforceCap(ComputeProvider provider,
                                             ProvisionSpec spec,
                                             int cap,
                                             int observed,
                                             ClusterName name) {
        if (observed >= cap) {
            log.warn("Provisioning REFUSED for cluster {}: node cap {} reached ({} already provisioned)",
                     name,
                     cap,
                     observed);

            return EnvironmentError.nodeCapExceeded(name, cap, observed).promise();
        }

        return doProvision(provider, spec);
    }

    private Promise<InstanceInfo> doProvision(ComputeProvider provider, ProvisionSpec spec) {
        log.info("Provisioning new instance: size={}, pool={}", spec.instanceSize(), spec.pool());

        return provider.provision(spec);
    }

    @Override
    public Promise<List<InstanceInfo>> listInstances(Map<String, String> tagFilter) {
        return computeProvider.fold(() -> EnvironmentError.operationNotSupported("listInstances: no ComputeProvider").promise(),
                                    provider -> provider.listInstances(tagFilter));
    }

    @Override
    public Promise<InstanceInfo> instanceStatus(InstanceId instanceId, SourceName source) {
        return computeProvider.fold(() -> EnvironmentError.operationNotSupported("instanceStatus: no ComputeProvider").promise(),
                                    provider -> provider.instanceStatus(instanceId));
    }

    @Override
    public Promise<List<InstanceInfo>> instancesForNode(NodeId nodeId) {
        return computeProvider.fold(() -> EnvironmentError.operationNotSupported("instancesForNode: no ComputeProvider").promise(),
                                    provider -> provider.listInstances(Map.of(NODE_ID_TAG,
                                                                              nodeId.id()))
                                                        .map(this::ownInstances));
    }

    @Override
    public Promise<Unit> terminateNode(NodeId nodeId) {
        return computeProvider.fold(() -> EnvironmentError.operationNotSupported("terminateNode: no ComputeProvider").promise(),
                                    provider -> lookupAndTerminate(provider, nodeId));
    }

    /// The lookup half of [#lookupAndTerminate]. Single provider: `source` and `expectedBinding` were already routed by the source-aware
    /// manager that built this one, so they select nothing here.
    @Override
    public Promise<List<InstanceInfo>> ownInstancesOf(NodeId node, SourceName source, String expectedBinding) {
        return instancesForNode(node);
    }

    /// The terminate half of [#lookupAndTerminate]: no lookup, the instance was resolved before the caller's gate. Single provider, as in
    /// [#ownInstancesOf].
    @Override
    public Promise<Unit> terminateInstance(InstanceId instance, SourceName source, String expectedBinding) {
        return computeProvider.fold(() -> EnvironmentError.operationNotSupported("terminateInstance: no ComputeProvider").promise(),
                                    provider -> terminateInstance(provider, instance));
    }

    @Override
    public boolean isCloudManaged() {
        return computeProvider.isPresent();
    }

    @Contract
    @Override
    public void resetProvisionerState(Option<ClusterName> clusterName) {
        computeProvider.onPresent(provider -> provider.resetProvisionerState(clusterName));
    }

    private Promise<Unit> lookupAndTerminate(ComputeProvider provider, NodeId nodeId) {
        return provider.listInstances(Map.of(NODE_ID_TAG,
                                             nodeId.id()))
                       .map(this::ownInstances)
                       .flatMap(instances -> terminateMatchedInstance(provider, nodeId, instances))
                       .onFailure(cause -> log.warn("Failed to look up cloud instance for node {}: {}",
                                                    nodeId,
                                                    cause.message()));
    }

    /// #1804 — node ids such as `hetzner-eu-core-1` repeat across clusters in one cloud account, and every lookup by
    /// node id (terminate, restart, instancesForNode) is by node id alone. Once this cluster's instance is gone, the only match left is another cluster's VM,
    /// and the lookup would terminate it. An instance labelled for a DIFFERENT cluster is never this cluster's node;
    /// one carrying no cluster label still matches, as before. Unscoped without a cluster name.
    private List<InstanceInfo> ownInstances(List<InstanceInfo> instances) {
        return clusterName.fold(() -> instances,
                                name -> instances.stream()
                                                 .filter(instance -> !labelledForOtherCluster(instance, name))
                                                 .toList());
    }

    private static boolean labelledForOtherCluster(InstanceInfo instance, ClusterName name) {
        return Stream.of(CLUSTER_TAG, NATIVE_CLUSTER_TAG)
                     .flatMap(key -> Option.option(instance.tags().get(key)).stream())
                     .anyMatch(label -> !label.equals(name.value()));
    }

    private Promise<Unit> terminateMatchedInstance(ComputeProvider provider,
                                                   NodeId nodeId,
                                                   List<InstanceInfo> instances) {
        if (instances.size() == 1) {
            log.info("Terminating cloud instance {} for node {}",
                     instances.getFirst().id().value(),
                     nodeId);

            return terminateInstance(provider,
                                     instances.getFirst().id());
        }

        if (instances.isEmpty()) {
            // Terminate is idempotent (#1050 R4 / S1): an instance that is already gone is the requested end
            // state, so a repeat reap, or a replay racing a departure reap, completes quietly.
            log.debug("terminate of {}: no cloud instance with tag {}={} — already gone, treated as done",
                      nodeId.id(),
                      NODE_ID_TAG,
                      nodeId.id());

            return Promise.unitPromise();
        }

        return logMismatch("terminate", nodeId, instances.size());
    }

    private static Promise<Unit> terminateInstance(ComputeProvider provider, InstanceId instanceId) {
        return provider.terminate(instanceId)
                       .onSuccess(_ -> log.info("Cloud instance {} terminated successfully",
                                                instanceId.value()));
    }

    private static Promise<Unit> logMismatch(String operation, NodeId nodeId, int count) {
        var reason = count == 0
                     ? "no cloud instance with tag " + NODE_ID_TAG + "=" + nodeId.id()
                     : "found " + count + " instances with tag " + NODE_ID_TAG + "=" + nodeId.id() + " (expected 1)";

        log.warn("{} of {} skipped: {}", operation, nodeId.id(), reason);

        return EnvironmentError.operationNotSupported(operation + ": " + reason).promise();
    }
}

/// Explicit source routing never probes other providers to locate an instance. A missing binding is
/// a typed failure, not permission to act through the local node's account.
record SourceNodeLifecycleManager(SourceComputeRegistry registry,
                                  Function<NodeId, Result<SourceName>> sourceForNode,
                                  Option<ClusterName> clusterName,
                                  Option<Integer> maxNodes) implements NodeLifecycleManager {
    @Override
    public Result<String> sourceBinding(SourceName source) {
        return registry.binding(source);
    }

    @Override
    public Result<String> providerKindOf(SourceName source) {
        return registry.providerKind(source);
    }

    @Override
    public Option<SourceName> committedSourceOf(NodeId nodeId) {
        return sourceForNode.apply(nodeId)
                            .option();
    }

    @Override
    public Option<SourceName> sourceOf(NodeId nodeId) {
        // A node with no authoritative placement or descriptor source (a bootstrap node of the local harness) is reaped in the default
        // source; the registry resolves that only for an explicitly local provider, so in a cloud it fails loudly (retried, then the
        // unconfirmed-termination event) instead of acting through an account nobody named.
        return Option.some(sourceForNode.apply(nodeId).or(SourceName.DEFAULT));
    }

    @Override
    public Promise<InstanceInfo> provisionNode(ProvisionSpec spec, String expectedBinding) {
        return forSource(spec.context().sourceName(),
                         expectedBinding).async()
                        .flatMap(manager -> manager.provisionNode(spec));
    }

    @Override
    public Promise<Unit> terminateNode(NodeId node, SourceName source, String expectedBinding) {
        return forSource(source, expectedBinding).async()
                        .flatMap(manager -> manager.terminateNode(node));
    }

    @Override
    public Promise<List<InstanceInfo>> instancesForNode(NodeId node, SourceName source, String expectedBinding) {
        return forSource(source, expectedBinding).async()
                        .flatMap(manager -> manager.instancesForNode(node));
    }

    @Override
    public Promise<List<InstanceInfo>> ownInstancesOf(NodeId node, SourceName source, String expectedBinding) {
        return forSource(source, expectedBinding).async()
                        .flatMap(manager -> manager.ownInstancesOf(node, source, expectedBinding));
    }

    /// The per-source routing then the provider terminate, both synchronous up to the provider's returned promise (`forSource(...).async()`
    /// does not hop), so the whole call runs inside the gate's monitor when the capacity boundary issues it.
    @Override
    public Promise<Unit> terminateInstance(InstanceId instance, SourceName source, String expectedBinding) {
        return forSource(source, expectedBinding).async()
                        .flatMap(manager -> manager.terminateInstance(instance, source, expectedBinding));
    }

    private Result<NodeLifecycleManager> forSource(SourceName source, String expectedBinding) {
        return registry.resolve(source, expectedBinding)
                       .map(provider -> NodeLifecycleManager.nodeLifecycleManager(Option.some(provider),
                                                                                  clusterName,
                                                                                  maxNodes));
    }

    private Result<NodeLifecycleManager> forSource(SourceName source) {
        return registry.resolve(source)
                       .map(provider -> NodeLifecycleManager.nodeLifecycleManager(Option.some(provider),
                                                                                  clusterName,
                                                                                  maxNodes));
    }

    private Result<NodeLifecycleManager> forNode(NodeId nodeId) {
        return sourceForNode.apply(nodeId)
                            .flatMap(this::forSource);
    }

    @Override
    public Promise<ActionResult> executeAction(NodeAction action) {
        return switch (action) {
            case NodeAction.StartNode start -> provisionNode(start.spec()).map(ActionResult.NodeStarted::new);
            case NodeAction.MigrateSlices _ -> EnvironmentError.operationNotSupported("migrateSlices").promise();
        };
    }

    @Override
    public Promise<InstanceInfo> provisionNode(ProvisionSpec spec) {
        return forSource(spec.context().sourceName()).async()
                        .flatMap(manager -> manager.provisionNode(spec));
    }

    @Override
    public Promise<List<InstanceInfo>> listInstances(Map<String, String> tagFilter) {
        return Option.option(tagFilter.get("aether.source"))
                     .orElse(() -> Option.option(tagFilter.get("aether-source")))
                     .fold(() -> listFleet(tagFilter),
                           source -> SourceName.sourceName(source)
                                               .async()
                                               .flatMap(name -> listSource(name, tagFilter)));
    }

    @Override
    public Promise<List<InstanceInfo>> listInstances(Map<String, String> filter,
                                                     SourceName source,
                                                     String expectedBinding) {
        return forSource(source, expectedBinding).async()
                        .flatMap(manager -> manager.listInstances(scopedFilter(source, filter)));
    }

    private Promise<List<InstanceInfo>> listSource(SourceName source, Map<String, String> tagFilter) {
        return forSource(source).async()
                        .flatMap(manager -> manager.listInstances(scopedFilter(source, tagFilter)));
    }

    private Map<String, String> scopedFilter(SourceName source, Map<String, String> tagFilter) {
        var scoped = new java.util.HashMap<>(tagFilter);
        var key = tagFilter.keySet().stream().anyMatch(name -> name.startsWith("aether-"))
                  ? "aether-source"
                  : "aether.source";

        scoped.put(key, source.value());

        return Map.copyOf(scoped);
    }

    private Promise<List<InstanceInfo>> listFleet(Map<String, String> tagFilter) {
        if (!tagFilter.containsKey("aether.cluster") && !tagFilter.containsKey("aether-cluster")) {
            return EnvironmentError.operationNotSupported("Fleet inventory requires explicit cluster scope").promise();
        }

        return registry.sources(tagFilter)
                       .async()
                       .flatMap(sources -> collectFleet(sources, tagFilter));
    }

    private Promise<List<InstanceInfo>> collectFleet(List<SourceName> sources, Map<String, String> tagFilter) {
        return Promise.allOf(sources.stream().map(source -> listSource(source, tagFilter)).toList())
                      .flatMap(results -> Result.allOf(results).async())
                      .map(listings -> listings.stream()
                                               .flatMap(List::stream)
                                               .toList());
    }

    @Override
    @org.pragmatica.lang.Contract
    public void resetProvisionerState(Option<ClusterName> clusterName) {
        registry.resetProvisionerState(clusterName);
    }

    @Override
    public Promise<List<InstanceInfo>> instancesForNode(NodeId nodeId) {
        return forNode(nodeId).async()
                      .flatMap(manager -> manager.instancesForNode(nodeId));
    }

    @Override
    public Promise<List<InstanceInfo>> instancesForNode(NodeId nodeId, SourceName source) {
        return forSource(source).async()
                        .flatMap(manager -> manager.instancesForNode(nodeId));
    }

    @Override
    public Promise<InstanceInfo> instanceStatus(InstanceId instanceId, SourceName source) {
        return forSource(source).async()
                        .flatMap(manager -> manager.instanceStatus(instanceId, source));
    }

    @Override
    public Promise<InstanceInfo> instanceStatus(InstanceId instanceId, SourceName source, String expectedBinding) {
        return forSource(source, expectedBinding).async()
                        .flatMap(manager -> manager.instanceStatus(instanceId, source));
    }

    @Override
    public Promise<Unit> terminateNode(NodeId nodeId) {
        return forNode(nodeId).async()
                      .flatMap(manager -> manager.terminateNode(nodeId));
    }

    @Override
    public Promise<Unit> terminateNode(NodeId nodeId, SourceName source) {
        return forSource(source).async()
                        .flatMap(manager -> manager.terminateNode(nodeId));
    }

    @Override
    public boolean isCloudManaged() {
        return registry.isAvailable();
    }
}
