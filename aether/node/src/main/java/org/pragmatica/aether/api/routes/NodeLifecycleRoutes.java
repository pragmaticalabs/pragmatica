// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.pragmatica.aether.api.ManagementApiResponses.PromoteNodeRequest;
import org.pragmatica.aether.api.ManagementApiResponses.PromoteNodeResponse;
import org.pragmatica.aether.api.OperationalEvent;
import org.pragmatica.aether.api.RequestOrigin;
import org.pragmatica.aether.api.ManagementServerError;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager.DrainAttestRefusal;
import org.pragmatica.aether.deployment.cluster.FenceFailure.ActivationChanged;
import org.pragmatica.aether.deployment.cluster.FenceFailure.AttemptCancelled;
import org.pragmatica.aether.deployment.cluster.FenceFailure.CalledUnderOwnerMonitor;
import org.pragmatica.aether.deployment.cluster.FenceFailure.LeadershipNotWitnessed;
import org.pragmatica.aether.deployment.cluster.FenceFailure.NotLeader;
import org.pragmatica.aether.deployment.cluster.FenceFailure.WitnessExpired;
import org.pragmatica.aether.deployment.cluster.SliceOwnershipQuery;
import org.pragmatica.aether.deployment.cluster.SliceOwnershipQuery.DrainRefusal;
import org.pragmatica.aether.deployment.membership.fsm.MemberDescriptor;
import org.pragmatica.aether.http.handler.security.SecurityContextHolder;
import org.pragmatica.aether.http.security.AuditLog;
import org.pragmatica.aether.management.route.LeaderRefusal;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.metrics.NodeReportedState;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Refusal.BudgetNotHeld;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Refusal.FloorNotHeld;
import org.pragmatica.aether.node.assembly.DrainLedgerWriter.Failure.OpenEntryOfAnotherOrigin;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.http.HttpError;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.http.routing.QueryParameter;
import org.pragmatica.http.routing.Route;
import org.pragmatica.http.routing.RouteSource;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.http.routing.PathParameter.aString;


public final class NodeLifecycleRoutes implements RouteSource {
    private static final Logger LOG = LoggerFactory.getLogger(NodeLifecycleRoutes.class);

    /// 404 (not 500) when the target node has no reported lifecycle state. A plain `Causes.cause`
    /// is not `HttpStatusAware`, so the management error funnel (`ProblemResponses.resolveStatus`)
    /// defaults it to 500; wrapping in `HttpError.httpError(NOT_FOUND, ...)` makes the status
    /// explicit — mirroring the readiness-503 pattern (`readinessUnavailableError`) in this file.
    private static final Cause LIFECYCLE_NOT_FOUND = HttpError.httpError(HttpStatus.NOT_FOUND,
                                                                         Causes.cause("Node lifecycle not found"));

    /// Display/audit label for the operator-initiated shutdown terminal state. `NodeReportedState`
    /// has no terminal value (a halting node simply stops reporting), so the shutdown route uses
    /// this label for the audit + `NodeLifecycleChanged` event surface only.
    private static final String STOPPED_STATE = "STOPPED";
    /// The decision note of an admitted request: the budget and the slice floor are the drain ledger's own, judged in its one admission
    /// (#3413 P11a B5), so the note names that and no longer carries the counts the route used to compute.
    private static final String ADMISSION_NOTE = "admitted by the drain ledger: disruption budget and slice floor held";
    /// `MembershipFsm.memberStates()` reports `getClass().getSimpleName()`; `MembershipState.Dead` is the terminal,
    /// committed departure of an identity.
    private static final String MEMBERSHIP_DEAD = "Dead";

    private final Supplier<ManageableNode> nodeSupplier;
    /// Membership v2 (B5b) — the leader's DRAIN channel: the command sink the operator `drain` / `shutdown` routes
    /// enqueue the target into (wired to `DrainCommandRegistry::requestDrain` in `AetherNode`, so the leader's
    /// cluster-sync ping carries the target in its global `drainNodes` set, which self-drains via its `DrainProcedure`;
    /// no `LifecycleWriter` write), and its read counterpart, the commanded-but-not-yet-departed DRAIN targets
    /// (`DrainCommandRegistry::drainTargets`). The disruption-budget guard counts these in-flight drains so sequential
    /// drains cannot be admitted in lockstep into a quorum-losing cascade. Because a drain does NO lifecycle/KV write,
    /// the target stays SWIM-present until it physically halts, so live `presentMembers()` alone cannot see a
    /// previously-commanded drain. The registry is leader-owned and drains are leader-routed, so the read reflects the
    /// authoritative pending set. A null port becomes [DrainPort#none()]; the single-arg legacy factory wires an inert [DrainPort#registry] (no-op sink, empty pending set).
    private final DrainPort drainPort;
    /// #1720: the slice `minAvailable` floor guard for operator drain and shutdown, absent for legacy callers and
    /// fixtures that wire no slice ownership (they keep the budget-only admission they always had).
    private final Option<SliceFloor> sliceFloor;
    /// What this node knows of the slice-floor refusals, per target: whether one is open, in the leadership term it was learned in
    /// (#2015). The refusal event fires on the transition into open, the recovery event on the transition out of it. Each transition
    /// takes the target's entry, chains on it and leaves its own in one atomic put, so transitions of one target run one at a time
    /// in the order they were asked for, also while one of them is still reading the cluster event log. The entry of a target that has
    /// left the membership is removed once it settles closed and no departure of the target is still to be handled ([#forgetDeparted]).
    private final Map<String, Remembered> floorRefusals = new ConcurrentHashMap<>();
    /// How many departure tasks of each target have been asked for and have not run ([#onMemberDeparted]).
    private final Map<String, Integer> queuedDepartures = new ConcurrentHashMap<>();

    /// How long a read of the cluster event log may take before the target counts as unknown (#2015). No request waits for it.
    private static final TimeSpan REFUSAL_READ_BOUND = TimeSpan.timeSpan(5).seconds();

    /// `open` is empty when the event log could not be read, so the next transition reads it again.
    private record Remembered(long term, Promise<Option<Boolean>> open) {
        static Remembered remembered(long term, Promise<Option<Boolean>> open) {
            return new Remembered(term, open);
        }
    }

    /// The slice-floor guard the operator drain/shutdown routes consult (#1720), and the sink through which a
    /// FORCED breach is reported. `violations` is [SliceOwnershipQuery#minAvailableDrainViolations]: applied to
    /// `(target, remainingNodes)` it answers every hosted slice the drain would leave below its `minAvailable`.
    /// `history` answers for the refusals this node does not remember (#2015).
    public record SliceFloor(BiFunction<NodeId, Set<NodeId>, List<DrainRefusal>> violations,
                             OperatorWarningSink warnings,
                             RefusalHistory history) {
        /// A guard with no event log behind it: no refusal of an earlier leader is known, and this node counts as the leader.
        public static SliceFloor sliceFloor(BiFunction<NodeId, Set<NodeId>, List<DrainRefusal>> violations,
                                            OperatorWarningSink warnings) {
            return sliceFloor(violations, warnings, RefusalHistory.unrecorded());
        }

        public static SliceFloor sliceFloor(BiFunction<NodeId, Set<NodeId>, List<DrainRefusal>> violations,
                                            OperatorWarningSink warnings,
                                            RefusalHistory history) {
            return new SliceFloor(violations, warnings, history);
        }
    }

    /// The refusals this node did not see itself (#2015). `term` is the committed leadership term: what was learned in an earlier one
    /// is read again, because another leader may have changed it. `leading` says whether this node is the one that reports departures.
    /// `openInLog` answers whether the retained cluster event log ends, for a target, in the refusal rather than in its recovery, and
    /// fails when the log cannot be read.
    ///
    /// The guarantee this earns: one refusal event and one recovery event across a leader change, while the refusal is still in the
    /// retained log and was delivered before the new leader reads. Lost, evicted or late, the recovery is missing or the refusal is
    /// reported twice. A target that leaves the membership before the new leader has taken over keeps its refusal open.
    public record RefusalHistory(LongSupplier term, BooleanSupplier leading, Fn1<Promise<Boolean>, String> openInLog) {
        public static RefusalHistory refusalHistory(LongSupplier term,
                                                    BooleanSupplier leading,
                                                    Fn1<Promise<Boolean>, String> openInLog) {
            return new RefusalHistory(term, leading, openInLog);
        }

        public static RefusalHistory unrecorded() {
            return refusalHistory(() -> 0L, () -> true, _ -> Promise.success(false));
        }
    }

    /// The leader's DRAIN channel as one value (C6a-0): `request` asks the sink to drain a target and answers when the request
    /// committed, `pending` reads the targets with a request in flight or in the leader's `DrainCommandRegistry`, `inFlight` reads
    /// the request in flight for one target. [#registry] carries the three accessors, [#none()] is the no-op for fixtures that
    /// wire no registry.
    public sealed interface DrainPort {
        /// Asks for the drain of the target. Succeeds once the target is registered, and the leader's cluster-sync ping then
        /// carries it; fails with the cause that kept it from being queued.
        Promise<Unit> request(NodeId node);
        /// The same request for an operator who forced it past the slice floor (#1720): the ledger's admission still holds the budget and
        /// the open entries, and takes the floor as held.
        Promise<Unit> requestForced(NodeId node);
        /// The drain targets with a request in flight, and the commanded-but-not-yet-departed ones.
        Set<NodeId> pending();
        /// The request in flight for the target, if any. Its promise succeeds only if the target is then registered.
        Option<Promise<Unit>> inFlight(NodeId node);

        /// The registry-backed port without an in-flight read; a null sink answers success, a null pending supplier reads an
        /// empty set.
        static DrainPort registry(Function<NodeId, Promise<Unit>> sink, Supplier<Set<NodeId>> pending) {
            return Registry.registry(sink, null, pending, null);
        }

        /// The registry-backed port; a null sink answers success, a null pending supplier reads an empty set, a null in-flight
        /// read finds nothing in flight.
        static DrainPort registry(Function<NodeId, Promise<Unit>> sink,
                                  Supplier<Set<NodeId>> pending,
                                  Function<NodeId, Option<Promise<Unit>>> inFlight) {
            return Registry.registry(sink, null, pending, inFlight);
        }

        /// The registry-backed port whose forced request is its own sink (a null forced sink asks the plain sink).
        static DrainPort registry(Function<NodeId, Promise<Unit>> sink,
                                  Function<NodeId, Promise<Unit>> forcedSink,
                                  Supplier<Set<NodeId>> pending,
                                  Function<NodeId, Option<Promise<Unit>>> inFlight) {
            return Registry.registry(sink, forcedSink, pending, inFlight);
        }

        /// The no-op port: requests are dropped, nothing is pending.
        static DrainPort none() {
            return None.INSTANCE;
        }

        record Registry(Function<NodeId, Promise<Unit>> sink,
                        Function<NodeId, Promise<Unit>> forcedSink,
                        Supplier<Set<NodeId>> pendingSource,
                        Function<NodeId, Option<Promise<Unit>>> inFlightSource) implements DrainPort {
            /// NLR's null defaults: a null sink answers success, a null pending supplier reads an empty set, a null in-flight read
            /// finds nothing in flight.
            public Registry {
                sink = sink == null
                       ? _ -> Promise.unitPromise()
                       : sink;
                forcedSink = forcedSink == null
                             ? sink
                             : forcedSink;
                pendingSource = pendingSource == null
                                ? Set::of
                                : pendingSource;
                inFlightSource = inFlightSource == null
                                 ? _ -> Option.none()
                                 : inFlightSource;
            }

            static Registry registry(Function<NodeId, Promise<Unit>> sink,
                                     Function<NodeId, Promise<Unit>> forcedSink,
                                     Supplier<Set<NodeId>> pending,
                                     Function<NodeId, Option<Promise<Unit>>> inFlight) {
                return new Registry(sink, forcedSink, pending, inFlight);
            }

            @Override
            public Promise<Unit> request(NodeId node) {
                return sink.apply(node);
            }

            @Override
            public Promise<Unit> requestForced(NodeId node) {
                return forcedSink.apply(node);
            }

            @Override
            public Set<NodeId> pending() {
                return pendingSource.get();
            }

            @Override
            public Option<Promise<Unit>> inFlight(NodeId node) {
                return inFlightSource.apply(node);
            }
        }

        enum None implements DrainPort {
            INSTANCE;
            @Override
            public Promise<Unit> request(NodeId node) {
                return Promise.unitPromise();
            }
            @Override
            public Promise<Unit> requestForced(NodeId node) {
                return Promise.unitPromise();
            }
            @Override
            public Set<NodeId> pending() {
                return Set.of();
            }
            @Override
            public Option<Promise<Unit>> inFlight(NodeId node) {
                return Option.none();
            }
        }
    }

    /// 409: the operator drain targets the current leader (or the node handling the request, which by construction is the
    /// believed or just-elected leader). The leader has no row in the readiness view (it never pings itself) and a drain
    /// commanded on it is not carried out, so a leader is not drained: the operator moves leadership first. The product has
    /// no step-down command; stopping the leader's process from outside makes the cluster elect another leader.
    public record LeaderCannotBeDrained(String nodeId) implements HttpStatusAware {
        @Override
        public String message() {
            return "Cannot drain node " + nodeId + LeaderRefusal.DRAIN_REASON
                 + " Move leadership first: stop this node's process"
                 + " from outside the cluster (the service manager or the container runtime) so the cluster elects another"
                 + " leader, then drain this node once it is no longer the leader. `aether nodes shutdown` is refused for the leader too.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// 409: the operator shutdown targets the current leader (or the node handling the request). A shutdown is commanded
    /// through the same drain channel and half-applies on the leader exactly as a drain does, so it is refused alike.
    public record LeaderCannotBeShutDown(String nodeId) implements HttpStatusAware {
        @Override
        public String message() {
            return "Cannot shut down node " + nodeId + LeaderRefusal.SHUTDOWN_REASON
                 + " Move leadership first: stop this"
                 + " node's process from outside the cluster (the service manager or the container runtime) so the cluster elects"
                 + " another leader; this node can then be drained or shut down through the API once it is no longer the leader.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// 409: the operator drain/shutdown would leave a hosted slice below its `minAvailable` ACTIVE instances
    /// (#1720). Names every slice and its counts; `force` overrides it and is then reported as an operator
    /// warning rather than done silently.
    public record SliceFloorBreached(String nodeId, String operation, List<DrainRefusal> breaches) implements HttpStatusAware {
        @Override
        public String message() {
            return "Cannot " + operation
                 + " node " + nodeId
                 + ": it would leave " + describe(breaches)
                 + ". Re-run with force=true (CLI: --override-floor) to override, which takes the slice below its floor.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    static String describe(List<DrainRefusal> breaches) {
        return breaches.stream()
                       .map(breach -> breach.artifact()
                                            .asString()
                                     + " with " + breach.remainingActive()
                                     + " ACTIVE instance(s), below its minAvailable " + breach.minAvailable())
                       .collect(java.util.stream.Collectors.joining("; "));
    }

    private NodeLifecycleRoutes(Supplier<ManageableNode> nodeSupplier,
                                DrainPort drainPort,
                                Option<SliceFloor> sliceFloor) {
        this.sliceFloor = sliceFloor;
        this.nodeSupplier = nodeSupplier;
        this.drainPort = drainPort == null
                         ? DrainPort.none()
                         : drainPort;
    }

    public static NodeLifecycleRoutes nodeLifecycleRoutes(Supplier<ManageableNode> nodeSupplier) {
        return new NodeLifecycleRoutes(nodeSupplier, DrainPort.none(), Option.none());
    }

    /// Membership v2 (B5b) — production factory wiring the leader's DRAIN command sink + the
    /// pending-drains read accessor. `AetherNode` passes `DrainCommandRegistry::requestDrain` and
    /// `DrainCommandRegistry::drainTargets`.
    public static NodeLifecycleRoutes nodeLifecycleRoutes(Supplier<ManageableNode> nodeSupplier,
                                                          Consumer<NodeId> drainCommandSink,
                                                          Supplier<Set<NodeId>> pendingDrainsSupplier) {
        return new NodeLifecycleRoutes(nodeSupplier,
                                       DrainPort.registry(acknowledging(drainCommandSink), pendingDrainsSupplier),
                                       Option.none());
    }

    /// #1720 — production factory: as above, plus the slice `minAvailable` floor guard.
    public static NodeLifecycleRoutes nodeLifecycleRoutes(Supplier<ManageableNode> nodeSupplier,
                                                          Consumer<NodeId> drainCommandSink,
                                                          Supplier<Set<NodeId>> pendingDrainsSupplier,
                                                          SliceFloor sliceFloor) {
        return withDrainPort(nodeSupplier,
                             DrainPort.registry(acknowledging(drainCommandSink), pendingDrainsSupplier),
                             sliceFloor);
    }

    /// The legacy `Consumer` sink as a port sink: the request is answered once the consumer returned.
    private static Function<NodeId, Promise<Unit>> acknowledging(Consumer<NodeId> sink) {
        return node -> acknowledge(sink, node);
    }

    private static Promise<Unit> acknowledge(Consumer<NodeId> sink, NodeId node) {
        sink.accept(node);

        return Promise.unitPromise();
    }

    /// C6a-0 — the port-taking factory: the leader's drain channel as one [DrainPort] in place of the sink / supplier
    /// pair, plus the slice `minAvailable` floor guard. A null port is the no-op [DrainPort#none()].
    public static NodeLifecycleRoutes withDrainPort(Supplier<ManageableNode> nodeSupplier,
                                                    DrainPort drainPort,
                                                    SliceFloor sliceFloor) {
        return new NodeLifecycleRoutes(nodeSupplier, drainPort, Option.some(sliceFloor));
    }

    /// `version` (#1543 part C) is the software version the node advertises in its `version` label; empty when
    /// this observer has no label for it (a peer known only from steady-state gossip, or a node that predates the label).
    record LifecycleEntry(String nodeId, String state, long updatedAt, String version) {}

    record TransitionResult(boolean success, String nodeId, String state, String message) {}

    /// E5 (#3413, Q5): the operator's statement that the drain's own process of the node runs nowhere. `confirmGone` must be `true`: the route is
    /// the statement, and a body without it is refused.
    public record AttestRequest(Boolean confirmGone) {}

    public record AttestResponse(String node, String operator) {}

    record InFlightResponse(int count) {}

    /// Package-private accessor for unit tests of the per-node lifecycle GET (#1868).
    Promise<LifecycleEntry> getNodeLifecycleForTest(String nodeIdStr) {
        return getNodeLifecycle(nodeIdStr);
    }

    /// Package-private accessor for unit tests that exercise the drain admission path (notably the
    /// disruption-budget guard) without standing up the HTTP routing layer. Production callers go
    /// through the `routes()` stream.
    Promise<TransitionResult> drainNodeForTest(String nodeIdStr) {
        return drainNode(nodeIdStr, false);
    }

    Promise<TransitionResult> drainNodeForTest(String nodeIdStr, boolean force) {
        return drainNode(nodeIdStr, force);
    }

    /// Package-private: the synchronous admission, for the concurrent-admission test (#1720).
    Result<Promise<TransitionResult>> admitForTest(NodeId node, boolean drain, boolean force) {
        return admitOperatorDrain(node, drain, force, RequestOrigin.current());
    }

    @Override
    public Stream<Route<?>> routes() {
        return Stream.of(ManagementRoutes.<List<LifecycleEntry>> route(ManagementRoute.NODE_LIFECYCLE_LIST)
                                         .withQuery(QueryParameter.aString("state"))
                                         .to(this::getAllLifecycleStates)
                                         .asJson(),
                         ManagementRoutes.<LifecycleEntry> route(ManagementRoute.NODE_LIFECYCLE_GET)
                                         .withPath(aString())
                                         .to(this::getNodeLifecycle)
                                         .asJson(),
                         ManagementRoutes.<TransitionResult> route(ManagementRoute.NODE_DRAIN)
                                         .withPath(aString())
                                         .withQuery(QueryParameter.aBoolean("force"))
                                         .to((nodeId, force) -> drainNode(nodeId,
                                                                          force.or(false)))
                                         .asJson(),
                         ManagementRoutes.<TransitionResult> route(ManagementRoute.NODE_SHUTDOWN)
                                         .withPath(aString())
                                         .withQuery(QueryParameter.aBoolean("force"))
                                         .to((nodeId, force) -> shutdownNode(nodeId,
                                                                             force.or(false)))
                                         .asJson(),
                         ManagementRoutes.<PromoteNodeResponse> route(ManagementRoute.NODE_PROMOTE)
                                         .withPath(aString())
                                         .withBody(PromoteNodeRequest.class)
                                         .toJson(this::promoteNode),
                         ManagementRoutes.<AttestResponse> route(ManagementRoute.NODE_DRAIN_ATTEST)
                                         .withPath(aString())
                                         .withBody(AttestRequest.class)
                                         .toJson(this::attestDrain),
                         ManagementRoutes.<InFlightResponse> route(ManagementRoute.NODE_INFLIGHT).toJson(this::getInFlightCount),
                         ManagementRoutes.<InFlightResponse> route(ManagementRoute.NODE_INFLIGHT_GET)
                                         .withPath(aString())
                                         .to(__ -> Promise.success(getInFlightCount()))
                                         .asJson());
    }

    private InFlightResponse getInFlightCount() {
        return new InFlightResponse(nodeSupplier.get().inFlightRequestTracker().count());
    }

    /// Membership-v2 finale: LIST reads the real node-authoritative `NodeReportedState`
    /// (SYNCING / READY / DRAINING) from the metrics-pong readiness view. Readiness-broadcast
    /// (failover-readability): the view is authoritative on the leader and a cached leader view on a
    /// follower. When this node is neither leader nor holding a fresh cached view it has NO
    /// authoritative-or-cached readiness — it responds 503 + leader hint (rather than a misleading
    /// `200 []`) so round-robin clients retry / redirect to the leader. A genuinely-empty
    /// authoritative view still returns `200 []`. `updatedAt` is 0 (the pong carries no
    /// per-transition consensus timestamp). The optional `state` filter is applied against the state
    /// name.
    private Promise<List<LifecycleEntry>> getAllLifecycleStates(Option<String> stateFilter) {
        var collector = nodeSupplier.get().metricsCollector();

        if (!collector.hasAuthoritativeReadiness()) {
            return readinessUnavailableError().promise();
        }

        return Promise.success(collectLifecycleEntries(stateFilter, collector.reportedStates()));
    }

    private List<LifecycleEntry> collectLifecycleEntries(Option<String> stateFilter,
                                                         Map<NodeId, NodeReportedState> states) {
        var normalizedFilter = stateFilter.map(RouteFilters::parseStateFilter);
        var entries = new ArrayList<LifecycleEntry>();

        states.forEach((nodeId, state) -> appendIfMatches(entries, nodeId, state, normalizedFilter));

        return entries;
    }

    private String advertisedVersion(NodeId nodeId) {
        var node = nodeSupplier.get();

        return org.pragmatica.aether.node.AdvertisedVersion.advertisedVersion(nodeId,
                                                                              node.topologyManager(),
                                                                              Option.option(node.membershipFsm()));
    }

    /// Readiness-broadcast (failover-readability): 503 carrying the current leader id + best-effort
    /// `host:port` so a client that hit a cold follower can retry against the leader. Surfaced as the
    /// canonical management-plane ProblemDetail (status from `HttpError.status()`), matching the
    /// `HttpError.httpError(...)` style the drain/budget guards in this file already use.
    private Cause readinessUnavailableError() {
        return unavailableWithLeaderHint("readiness view not available on this node");
    }

    private Cause unavailableWithLeaderHint(String reason) {
        var leader = nodeSupplier.get().leader();
        var leaderId = leader.map(NodeId::id).or("none");
        var leaderAddress = leader.flatMap(this::resolveLeaderAddress).or("");
        var detail = reason + " (leaderId=" + leaderId + ", leaderAddress=" + leaderAddress + ")";

        return HttpError.httpError(HttpStatus.SERVICE_UNAVAILABLE, Causes.cause(detail));
    }

    private Option<String> resolveLeaderAddress(NodeId leaderId) {
        return nodeSupplier.get()
                           .topologyManager()
                           .get(leaderId)
                           .map(info -> info.address()
                                            .host() + ":" + info.address()
                                                                .port());
    }

    private void appendIfMatches(List<LifecycleEntry> entries,
                                 NodeId nodeId,
                                 NodeReportedState state,
                                 Option<Set<String>> normalizedFilter) {
        var entry = new LifecycleEntry(nodeId.id(), state.name(), 0L, advertisedVersion(nodeId));

        if (normalizedFilter.map(set -> set.contains(entry.state())).or(true)) {
            entries.add(entry);
        }
    }

    /// Per-node lifecycle GET (#1868). 404 here means ONE thing: this node's MEMBERSHIP has committed the
    /// node's departure (its `MembershipFsm` state is `Dead`), or the id was never a member. It is NOT "absent
    /// from the soft readiness view": that view drops a LIVE node on a transient QUIC evict, after three missed
    /// pongs, and is empty on a freshly elected leader until the first pongs arrive. A node missing from the
    /// view but not departed answers 503 "readiness unknown" — never the verdict a drain wait reads as
    /// completion. Without an authoritative or fresh cached view at all it answers 503 + leader hint, as LIST does.
    private Promise<LifecycleEntry> getNodeLifecycle(String nodeIdStr) {
        if (!nodeSupplier.get().metricsCollector().hasAuthoritativeReadiness()) {
            return readinessUnavailableError().promise();
        }

        return RequestParse.asRequest(NodeId.nodeId(nodeIdStr))
                           .async()
                           .flatMap(this::lifecycleEntryOrVerdict);
    }

    private Promise<LifecycleEntry> lifecycleEntryOrVerdict(NodeId nodeId) {
        return readLifecycleState(nodeId).map(state -> Promise.success(new LifecycleEntry(nodeId.id(),
                                                                                          state.name(),
                                                                                          0L,
                                                                                          advertisedVersion(nodeId))))
                                 .or(() -> absentFromReadinessView(nodeId).promise());
    }

    /// The verdict for a node absent from the soft readiness view, shared by the lifecycle GET (#1868) and the drain
    /// POST (#2054): 404 only for a departed or unknown node, 503 "readiness unknown" for a tracked member.
    private Cause absentFromReadinessView(NodeId nodeId) {
        var memberState = Option.option(nodeSupplier.get().membershipFsm().memberStates().get(nodeId));
        var departedOrUnknownId = memberState.filter(state -> !MEMBERSHIP_DEAD.equals(state)).isEmpty();

        return departedOrUnknownId
               ? LIFECYCLE_NOT_FOUND
               : readinessUnknownError(nodeId);
    }

    /// Tracked and not departed, yet absent from the soft readiness view: a transient gap, not a verdict.
    private Cause readinessUnknownError(NodeId nodeId) {
        return unavailableWithLeaderHint("readiness of " + nodeId.id()
                                        + " is unknown: it is a member that has not departed");
    }

    /// Membership v2 (B5b) — operator drain. After the disruption-budget guard and the presence
    /// guard, the target is enqueued into the leader's `DrainCommandRegistry` via
    /// `drainPort`; the leader's cluster-sync ping then carries the target in its global
    /// `drainNodes` set and
    /// the target self-drains via its `DrainProcedure`. The CTM grace-terminate backstop reaps the
    /// container if it never self-exits. No `LifecycleWriter` write happens here.
    private Promise<TransitionResult> drainNode(String nodeIdStr, boolean force) {
        var origin = RequestOrigin.current();

        return settled(RequestParse.asRequest(NodeId.nodeId(nodeIdStr)).flatMap(node -> admitOperatorDrain(node,
                                                                                                           true,
                                                                                                           force,
                                                                                                           origin)));
    }

    /// The admission's own checks ran synchronously, under the monitor; what is left is the commit of the drain request.
    private static <T> Promise<T> settled(Result<Promise<T>> admission) {
        return admission.async()
                        .flatMap(promise -> promise);
    }

    /// The operator's admission: the leader and readiness checks answer here, and the request goes to the port. Everything that
    /// admission must serialise (#1720: two requests never pass against one snapshot) is the ledger writer's: its pure transition
    /// judges the disruption budget and the slice floor against the ledger's open entries, in ledger order, so this method holds no
    /// monitor. The request's refusal is the writer's answer ([#drainRefusal], [SliceFloorBreached]).
    private Result<Promise<TransitionResult>> admitOperatorDrain(NodeId node,
                                                                 boolean requireReady,
                                                                 boolean force,
                                                                 RequestOrigin origin) {
        return refuseLeader(node, requireReady).flatMap(_ -> checkDrainReadiness(node, requireReady))
                           .map(_ -> enqueueOperatorDrain(node, requireReady, force, origin));
    }

    /// #1720: the notice an admitted request owes about the slice floor, as a Runnable: nothing is raised for a request until its commit
    /// is accepted ([#enqueueOperatorDrain]), so a refused drain raises none. The floor itself is judged by the ledger's admission, not
    /// here: an unforced request owes the recovery of a refusal it had, and a FORCED one, which the ledger took as held, owes an operator
    /// warning naming every slice it takes below its `minAvailable` (so a forced breach is never silent), read here against the committed
    /// queue for the report only.
    private Runnable floorNotice(NodeId node, boolean drain, boolean force) {
        return sliceFloor.fold(() -> NodeLifecycleRoutes::noNotices,
                               floor -> noticeUnderFloor(floor, node, operationOf(drain), force));
    }

    private static String operationOf(boolean drain) {
        return drain
               ? "drain"
               : "shutdown";
    }

    @Contract
    private static void noNotices() {}

    private Runnable noticeUnderFloor(SliceFloor floor, NodeId node, String operation, boolean force) {
        var tracked = nodeSupplier.get().membershipFsm().memberStates();

        closeRefusalsOfDepartedTargets(floor, tracked);
        // A drain or shutdown of a member that has already left changes no availability, so it owes no notice: repeating
        // the request cannot alternate refusal and recovery events (#1720).
        return hasLeftMembership(tracked, node.id())
               ? NodeLifecycleRoutes::noNotices
               : forcedBreachOrRecovery(floor, node, operation, force);
    }

    private Runnable forcedBreachOrRecovery(SliceFloor floor, NodeId node, String operation, boolean force) {
        return force
               ? forcedNotice(floor, node, operation, forcedBreaches(floor, node))
               : recoveryNotice(floor, node, operation, "the floor cleared");
    }

    private Runnable forcedNotice(SliceFloor floor, NodeId node, String operation, List<DrainRefusal> breaches) {
        return breaches.isEmpty()
               ? recoveryNotice(floor, node, operation, "the floor cleared")
               : forcedBreachNotice(floor, node, operation, forcingPrincipal(), describe(breaches));
    }

    private List<DrainRefusal> forcedBreaches(SliceFloor floor, NodeId node) {
        var remaining = new HashSet<>(nodeSupplier.get().membershipFsm().countedMembers());

        remaining.removeAll(drainPort.pending());
        remaining.remove(node);

        return floor.violations()
                    .apply(node, remaining);
    }

    private Runnable recoveryNotice(SliceFloor floor, NodeId node, String operation, String how) {
        return () -> raiseFloorRecovery(floor, node.id(), operation, how);
    }

    /// The principal and the breach text are read here, in the admission: the notice runs in the commit's continuation, where the
    /// request's security context is no longer bound.
    private Runnable forcedBreachNotice(SliceFloor floor,
                                        NodeId node,
                                        String operation,
                                        String principal,
                                        String breaches) {
        return () -> raiseForcedBreach(floor, node, operation, principal, breaches);
    }

    private void raiseForcedBreach(SliceFloor floor, NodeId node, String operation, String principal, String breaches) {
        raiseFloorRecovery(floor, node.id(), operation, "forced past the floor").withResult(_ -> raiseBreachWarning(floor,
                                                                                                                    node,
                                                                                                                    operation,
                                                                                                                    principal,
                                                                                                                    breaches));
    }

    @Contract
    private static void raiseBreachWarning(SliceFloor floor,
                                           NodeId node,
                                           String operation,
                                           String principal,
                                           String breaches) {
        OperatorWarnings.raise(LOG,
                               floor.warnings(),
                               OperatorWarningCode.SLICE_FLOOR_BREACHED_BY_FORCE,
                               node.id(),
                               "Forced {} of node {} by {} breaches the slice floor: {}",
                               operation,
                               node.id(),
                               principal,
                               breaches);
    }

    /// Who made the request, for the audit trail of a forced breach and of an E5 statement: the authenticated management principal bound
    /// by the server for this request, or `unknown` when none is bound (a test, or security off).
    private static String forcingPrincipal() {
        return SecurityContextHolder.currentContext()
                                    .map(context -> context.principal()
                                                           .value())
                                    .or("unknown");
    }

    /// The recovery counterpart of the refusal event: only when this target WAS refused, by this leader or, per the event log, an
    /// earlier one, and once. This is the form a request asks for. For a target that has left and that this node holds nothing for it
    /// does nothing: the departure task reads the log for that target, or has read it and forgotten it, and a second read before the
    /// recovery landed there would raise it again. Membership is read after the entry is in place, so a departure that lands later
    /// queues its task behind it.
    private Promise<Unit> raiseFloorRecovery(SliceFloor floor, String nodeId, String operation, String how) {
        var next = Promise.<Option<Boolean>> promise();
        var entry = Remembered.remembered(floor.history().term().getAsLong(),
                                          next);
        var previous = Option.option(floorRefusals.put(nodeId, entry));

        return previous.isEmpty() && hasLeft(nodeId)
               ? leaveToDeparture(nodeId, entry)
               : follow(floor, nodeId, previous, entry, open -> admitted(floor, nodeId, operation, how, open));
    }

    /// Answering "unknown" makes a departure task already queued behind this entry read the log itself.
    private Promise<Unit> leaveToDeparture(String target, Remembered entry) {
        floorRefusals.remove(target, entry);
        entry.open().succeed(Option.none());

        return Promise.unitPromise();
    }

    /// Runs `transition` on whether a refusal of `target` is open, after the transitions of the target asked for earlier. The answer
    /// is what this node learned in the current term, else what the event log says. No request waits for the returned promise; it is
    /// there for a caller that raises something after the transition.
    private Promise<Unit> floorTransition(SliceFloor floor,
                                          String target,
                                          Fn1<Option<Boolean>, Option<Boolean>> transition) {
        var next = Promise.<Option<Boolean>> promise();
        var entry = Remembered.remembered(floor.history().term().getAsLong(),
                                          next);

        return follow(floor,
                      target,
                      Option.option(floorRefusals.put(target, entry)),
                      entry,
                      transition);
    }

    private Promise<Unit> follow(SliceFloor floor,
                                 String target,
                                 Option<Remembered> previous,
                                 Remembered entry,
                                 Fn1<Option<Boolean>, Option<Boolean>> transition) {
        return previous.filter(earlier -> earlier.term() == entry.term())
                       .map(Remembered::open)
                       .or(() -> Promise.success(Option.none()))
                       .flatMap(known -> knownOrRead(floor, target, known))
                       .map(transition)
                       .withResult(entry.open()::resolve)
                       .withSuccess(open -> forgetDeparted(target, entry, open))
                       .mapToUnit();
    }

    /// Every transition ends here, so no path leaves the closed entry of a target that had left by then. Kept: an open entry, which the
    /// next drain request closes; an unknown one (the log could not be read), so that the next drain request reads again; a newer
    /// entry, whose own transition decides; and the entry of a target whose departure is still to be handled, which the departure task
    /// settles. The FSM shows a member `Dead` before it tells anyone, so a dispatch of the member still running counts as that too. A
    /// former leader keeps an open entry it held when the target left, because it closes nothing: its first drain request after
    /// leadership returns settles that entry, on one read.
    @Contract
    private void forgetDeparted(String target, Remembered entry, Option<Boolean> open) {
        if (!dispatchInFlight(target)) {
            forgetClosed(target, entry, open);
        }
    }

    @Contract
    private void forgetClosed(String target, Remembered entry, Option<Boolean> open) {
        if (!open.or(true) && !queuedDepartures.containsKey(target) && hasLeft(target)) {
            floorRefusals.remove(target, entry);
        }
    }

    private boolean dispatchInFlight(String target) {
        return NodeId.nodeId(target)
                     .map(nodeSupplier.get().membershipFsm()::dispatchInFlight)
                     .or(false);
    }

    private boolean hasLeft(String target) {
        return hasLeftMembership(nodeSupplier.get().membershipFsm().memberStates(),
                                 target);
    }

    private Promise<Option<Boolean>> knownOrRead(SliceFloor floor, String target, Option<Boolean> known) {
        return known.fold(() -> readOpen(floor, target), _ -> Promise.success(known));
    }

    /// FER (#2015): no drain or shutdown depends on the event log. A read that fails or outlasts [#REFUSAL_READ_BOUND] leaves the
    /// target unknown: a refusal is then reported (possibly a second time), no recovery is raised, and the next transition reads again.
    private Promise<Option<Boolean>> readOpen(SliceFloor floor, String target) {
        return floor.history()
                    .openInLog()
                    .apply(target)
                    .timeout(REFUSAL_READ_BOUND)
                    .map(Option::some)
                    .onFailure(cause -> logUnreadableHistory(target, cause))
                    .recover(_ -> Option.none());
    }

    @Contract
    private static void logUnreadableHistory(String target, Cause cause) {
        LOG.warn("Cannot read from the cluster event log whether a slice-floor refusal of node {} is open, so no recovery is raised: {}",
                 target,
                 cause.message());
    }

    private static Option<Boolean> admitted(SliceFloor floor,
                                            String nodeId,
                                            String operation,
                                            String how,
                                            Option<Boolean> open) {
        if (open.or(false)) {
            OperatorWarnings.raise(LOG,
                                   floor.warnings(),
                                   OperatorWarningCode.SLICE_FLOOR_DRAIN_ADMITTED,
                                   nodeId,
                                   "Admitted {} of node {} that the slice floor had refused ({})",
                                   operation,
                                   nodeId,
                                   how);
        }

        return open.map(_ -> false);
    }

    /// #1543 E: the old node's drain in a replacement goes through the SAME admission as `POST /nodes/drain` (readiness, the
    /// core disruption budget, #1720's slice floor), and is never forced. Success means the drain command was committed and the
    /// target is registered; a refusal is the cause the operator would have received.
    ///
    /// A drain already under way is not asked for again: the reconciler repeats this call every tick (and a new leader
    /// repeats it without knowing the old one's request), and a second admission of a node that is already DRAINING is refused
    /// for want of readiness, which is not a block of any kind. "Under way" is the commanded set or the node's own reported
    /// state, so it holds across a leader change. A drain another caller has in flight is waited for through the port's
    /// `inFlight` read, never asked for again: its outcome is the commit's, so a witness that is refused, or whose gate wrote
    /// nothing, is a refusal here too.
    public Promise<Unit> admitReplacementDrain(NodeId node) {
        return reportsDraining(node)
               ? Promise.unitPromise()
               : admitUnlessPending(node);
    }

    private Promise<Unit> admitUnlessPending(NodeId node) {
        return drainPort.pending()
                        .contains(node)
               ? awaitPending(node)
               : admitReplacement(node);
    }

    /// The port named the target: a request in flight answers with its commit outcome. With none left the request ended between the
    /// two reads, so the target is read again: registered answers success, otherwise the full admission runs, with the budget and the
    /// floor. Asking the port again instead would start a request that skipped both. The joined request's refusal is the port's raw
    /// cause, answered here as the [HttpError] of [#drainRefusal(Cause)], the same one an opened request's refusal is (R-B2-1).
    private Promise<Unit> awaitPending(NodeId node) {
        return drainPort.inFlight(node)
                        .fold(() -> admitUnlessUnderWay(node),
                              promise -> promise.mapError(cause -> refusalAnswer(node, true, cause)));
    }

    private Promise<Unit> admitUnlessUnderWay(NodeId node) {
        return drainUnderWay(node)
               ? Promise.unitPromise()
               : admitReplacement(node);
    }

    private Promise<Unit> admitReplacement(NodeId node) {
        return settled(admitOperatorDrain(node,
                                          true,
                                          false,
                                          RequestOrigin.systemOrigin(RequestOrigin.SystemActor.NODE_REPLACEMENT))).map(_ -> Unit.unit());
    }

    /// Whether a drain of `node` is already commanded or reported by the node itself.
    public boolean drainUnderWay(NodeId node) {
        return drainPort.pending()
                        .contains(node) || reportsDraining(node);
    }

    private boolean reportsDraining(NodeId node) {
        return readLifecycleState(node).filter(NodeReportedState::isDraining)
                                 .isPresent();
    }

    /// Whether `cause` is the slice floor holding a drain back: the one refusal a replacement reports as "blocked".
    public static boolean isSliceFloorRefusal(org.pragmatica.lang.Cause cause) {
        return cause instanceof SliceFloorBreached;
    }

    /// The transition itself: the membership FSM confirmed `node` DEAD on this node. A target refused by the slice floor
    /// that has now left gets its recovery event, without waiting for another operator request to reach the floor
    /// check.
    ///
    /// Called from the FSM's `onTransition` listener, which the FSM runs UNDER the member's transition guard. So this method takes NO
    /// lock and does no work there: it only marks the departure as still to be handled and hands it to a virtual thread, which takes
    /// the routes monitor with nothing else held. While the mark stands the target's entry is kept, so a drain that closes the
    /// refusal before the task runs leaves the task nothing to raise a second time. That monitor serialises departure tasks with each
    /// other only; admission holds none. Ordering: the transitions of one target run one at a time, in the order they were asked for
    /// (see `floorRefusals`), and a recovery is raised only from the open state, so it follows its refusal. A refusal asked for before
    /// the departure is closed by it; one that raced it and is asked for after it stays open until the next drain request closes it
    /// ([#closeRefusalsOfDepartedTargets]). Only the leader reports a departure.
    @SuppressWarnings("JBCT-RET-01")
    public void onMemberDeparted(NodeId node) {
        queuedDepartures.merge(node.id(), 1, Integer::sum);
        Thread.ofVirtual().name("slice-floor-departure-" + node.id()).start(() -> closeRefusalOnDeparture(node));
    }

    @SuppressWarnings("JBCT-RET-01")
    private synchronized void closeRefusalOnDeparture(NodeId node) {
        // The departure was handed off asynchronously, so by the time this runs the member may have rejoined under the same
        // id (Dead is retained and a higher-incarnation healthy report re-arms it). Judge "left" NOW, under the monitor, not
        // by the edge that queued this task: a live member must not be reported as having left.
        var tracked = nodeSupplier.get().membershipFsm().memberStates();

        if (hasLeftMembership(tracked, node.id())) {
            sliceFloor.onPresent(floor -> closeDepartedOnLeader(floor, node.id()));
        }

        departureHandled(node.id());
    }

    /// Settles what was kept for this task, on every node and also when the task raised nothing.
    @Contract
    private void departureHandled(String target) {
        queuedDepartures.computeIfPresent(target,
                                          (_, queued) -> queued == 1
                                                         ? null
                                                         : queued - 1);
        Option.option(floorRefusals.get(target)).onPresent(entry -> forgetWhenSettled(target, entry));
    }

    @Contract
    private void forgetWhenSettled(String target, Remembered entry) {
        entry.open().withSuccess(open -> forgetClosed(target, entry, open));
    }

    /// Only the leader reports a departure: every node sees the edge, and a former leader still remembers what it refused (#2015).
    private void closeDepartedOnLeader(SliceFloor floor, String nodeId) {
        if (floor.history().leading().getAsBoolean()) {
            floorTransition(floor,
                            nodeId,
                            open -> admitted(floor, nodeId, "drain", "the node left the membership", open));
        }
    }

    /// A refused target that has since left the membership will never be admitted, so its refusal would stay open in
    /// the event feed for good: close it with the recovery event, naming why, and forget the target. While the log cannot be read the
    /// target is unknown, not closed: it is kept, and every drain request reads the log for it again until one read succeeds.
    private void closeRefusalsOfDepartedTargets(SliceFloor floor, Map<NodeId, String> tracked) {
        var departed = floorRefusals.keySet().stream().filter(refused -> hasLeftMembership(tracked, refused)).toList();

        departed.forEach(refused -> raiseFloorRecovery(floor, refused, "drain", "the node left the membership"));
    }

    /// Left means gone from the membership view: untracked, or DEAD. A DEPARTING member is still tracked, still there,
    /// and a shutdown re-requested against it is the same refusal again, not a recovery. [#countedMembers] would call it
    /// gone, because it excludes DEPARTING.
    private static boolean hasLeftMembership(Map<NodeId, String> tracked, String nodeId) {
        return tracked.entrySet()
                      .stream()
                      .noneMatch(entry -> entry.getKey()
                                               .id()
                                               .equals(nodeId) && !MEMBERSHIP_DEAD.equals(entry.getValue()));
    }

    /// A drain or a shutdown of the current leader, or of the node handling the request, is refused before anything else is
    /// read or dispatched. Every management request for these routes is forwarded to the node the receiver believes is the
    /// leader (`ManagementServer.tryForwardIfNotOwner`), so a target equal to the handling node is the leader or a node that
    /// was just elected and has not yet applied its own election: its `leader()` may still name the old leader. Both are
    /// decided from state this node holds, so the leader's own route and a follower's route answer alike. With no leader
    /// elected and a target other than this node, nothing matches and today's answer stands (404 when a drain target has no
    /// reported state).
    private Result<org.pragmatica.lang.Unit> refuseLeader(NodeId node, boolean drain) {
        return isLeaderOrSelf(node)
               ? refusalOfLeader(node, drain)
               : Result.success(org.pragmatica.lang.Unit.unit());
    }

    private static Result<org.pragmatica.lang.Unit> refusalOfLeader(NodeId node, boolean drain) {
        return drain
               ? new LeaderCannotBeDrained(node.id()).result()
               : new LeaderCannotBeShutDown(node.id()).result();
    }

    private boolean isLeaderOrSelf(NodeId node) {
        var current = nodeSupplier.get();

        return node.equals(current.self()) || current.leader()
                                                     .filter(node::equals)
                                                     .isPresent();
    }

    private Result<org.pragmatica.lang.Unit> checkDrainReadiness(NodeId node, boolean requireReady) {
        return requireReady
               ? readLifecycleState(node).fold(() -> absentFromReadinessView(node).result(),
                                               state -> requireReadyState(node, state))
               : Result.success(org.pragmatica.lang.Unit.unit());
    }

    private Result<org.pragmatica.lang.Unit> requireReadyState(NodeId node, NodeReportedState state) {
        return state == NodeReportedState.READY
               ? Result.success(org.pragmatica.lang.Unit.unit())
               : HttpError.httpError(HttpStatus.CONFLICT,
                                     Causes.cause("Cannot drain node " + node.id()
                                                 + " from " + state
                                                 + " (must be READY)"))
                          .result();
    }

    /// The outcome is the commit's: "initiated" is reported, audited and emitted, and the floor's notices raised, only once the
    /// port's request succeeded, and a refusal is audited as "not queued" and answered as an [HttpError] of [#refusalAnswer]. A forced
    /// request asks the port's forced channel: the ledger's admission takes the floor as held and judges the budget all the same. The
    /// notice is built here, in the admission: it reads the request's security context, which the commit's continuation no longer has.
    private Promise<TransitionResult> enqueueOperatorDrain(NodeId node,
                                                           boolean requireReady,
                                                           boolean force,
                                                           RequestOrigin origin) {
        return requestOf(node, force).map(_ -> initiatedResult(node, requireReady))
                        .onSuccess(result -> auditAndEmitLifecycleTransition(result,
                                                                             requireReady
                                                                             ? NodeReportedState.DRAINING.name()
                                                                             : STOPPED_STATE,
                                                                             origin))
                        .onSuccessRun(floorNotice(node, requireReady, force))
                        .onFailure(cause -> auditNotQueued(node, requireReady, cause))
                        .onFailure(cause -> raiseFloorRefusal(node,
                                                              operationOf(requireReady),
                                                              cause))
                        .mapError(cause -> refusalAnswer(node, requireReady, cause));
    }

    private Promise<Unit> requestOf(NodeId node, boolean force) {
        return force
               ? drainPort.requestForced(node)
               : drainPort.request(node);
    }

    /// The ledger refused the request for the slice floor, and the target has no refusal event open: raise it, once per refusal
    /// episode (the next admitted request raises the recovery).
    private void raiseFloorRefusal(NodeId node, String operation, Cause cause) {
        sliceFloor.onPresent(floor -> raiseFloorRefusalOf(floor, node, operation, cause));
    }

    private void raiseFloorRefusalOf(SliceFloor floor, NodeId node, String operation, Cause cause) {
        if (cause instanceof FloorNotHeld refused) {
            floorTransition(floor, node.id(), open -> refusedByFloor(floor, node, operation, refused, open));
        }
    }

    private static Option<Boolean> refusedByFloor(SliceFloor floor,
                                                  NodeId node,
                                                  String operation,
                                                  FloorNotHeld refused,
                                                  Option<Boolean> open) {
        if (!open.or(false)) {
            OperatorWarnings.raise(LOG,
                                   floor.warnings(),
                                   OperatorWarningCode.SLICE_FLOOR_DRAIN_REFUSED,
                                   node.id(),
                                   "Refused {} of node {}: it would breach the slice floor: {}",
                                   operation,
                                   node.id(),
                                   describe(floorBreaches(node, refused)));
        }

        return Option.some(true);
    }

    private TransitionResult initiatedResult(NodeId node, boolean requireReady) {
        return requireReady
               ? drainInitiatedResult(node.id(), ADMISSION_NOTE)
               : shutdownInitiatedResult(node.id(), ADMISSION_NOTE);
    }

    private static void auditNotQueued(NodeId node, boolean requireReady, Cause cause) {
        AuditLog.nodeLifecycleTransition(node.id(),
                                         requireReady
                                         ? NodeReportedState.DRAINING.name()
                                         : STOPPED_STATE,
                                         false,
                                         "drain not queued: " + cause.message());
    }

    /// The cause of a refused drain request as the operator's answer. The table is total: nothing was queued by any of these
    /// causes, so a retry is safe, and the default row keeps a cause this table does not name (a failed submit, for example) an
    /// explicit 503 instead of the route layer's default.
    ///
    /// | Cause | Status |
    /// |---|---|
    /// | `NotLeader`, `LeadershipNotWitnessed`, `ActivationChanged` | 503: leadership moved, retry against the current leader |
    /// | `WitnessExpired`, `ApplyTimeout` | 504: the commit did not answer in time |
    /// | `AttemptCancelled` | 409: the attempt was cancelled while its witness was in flight |
    /// | `BudgetNotHeld`, `OpenEntryOfAnotherOrigin` | 409: the ledger's admission refused the request: the disruption budget, or an open entry of another origin |
    /// | `FloorNotHeld` | 409: the ledger's admission refused the request for the slice floor ([SliceFloorBreached], see [#refusalAnswer]) |
    /// | `CalledUnderOwnerMonitor` | 500: a code defect |
    /// | any other cause | 503 |
    static HttpError drainRefusal(Cause cause) {
        return HttpError.httpError(refusalStatus(cause), cause);
    }

    /// The operator's answer to a refusal of a request for `node`: the slice floor's refusal is the [SliceFloorBreached] that names
    /// every slice and the override, any other is [#drainRefusal]'s.
    private static Cause refusalAnswer(NodeId node, boolean drain, Cause cause) {
        return cause instanceof FloorNotHeld refused
               ? new SliceFloorBreached(node.id(), operationOf(drain), floorBreaches(node, refused))
               : drainRefusal(cause);
    }

    private static List<DrainRefusal> floorBreaches(NodeId node, FloorNotHeld refused) {
        return refused.breaches()
                      .stream()
                      .map(breach -> DrainRefusal.drainRefusal(node,
                                                               breach.artifact(),
                                                               breach.remainingActive(),
                                                               breach.minAvailable()))
                      .toList();
    }

    private static HttpStatus refusalStatus(Cause cause) {
        return switch (cause) {
            case NotLeader _, LeadershipNotWitnessed _, ActivationChanged _ -> HttpStatus.SERVICE_UNAVAILABLE;
            case WitnessExpired _, ConsensusError.ApplyTimeout _ -> HttpStatus.GATEWAY_TIMEOUT;
            case AttemptCancelled _, BudgetNotHeld _, OpenEntryOfAnotherOrigin _, FloorNotHeld _ -> HttpStatus.CONFLICT;
            case CalledUnderOwnerMonitor _ -> HttpStatus.INTERNAL_SERVER_ERROR;
            default -> HttpStatus.SERVICE_UNAVAILABLE;
        };
    }

    /// `guardNote` is the admission's visible decision ([#ADMISSION_NOTE]), carried into the audited
    /// `TransitionResult.message()` (`AuditLog.nodeLifecycleTransition`) so an operator watching
    /// a drain sees the decision instead of inferring it from silence.
    private TransitionResult drainInitiatedResult(String nodeIdStr, String guardNote) {
        return new TransitionResult(true,
                                    nodeIdStr,
                                    NodeReportedState.DRAINING.name(),
                                    "Drain command enqueued; target will self-drain via heartbeat DRAIN command (" + guardNote
                                   + ")");
    }

    /// Committed activation role when assigned; absent before assignment.
    private Option<String> directiveRoleOverride(NodeId nodeId) {
        return nodeSupplier.get()
                           .kvStore()
                           .get(ActivationDirectiveKey.activationDirectiveKey(nodeId))
                           .filter(v -> v instanceof ActivationDirectiveValue)
                           .map(v -> ((ActivationDirectiveValue) v).role());
    }

    /// Membership v2 (B5b) — operator shutdown. Routed through the same DRAIN command channel as
    /// `drain` (the target self-drains then halts via its `DrainProcedure`); the CTM grace-terminate
    /// backstop reaps the container. No `LifecycleWriter` write happens here.
    private Promise<TransitionResult> shutdownNode(String nodeIdStr, boolean force) {
        var origin = RequestOrigin.current();

        return settled(RequestParse.asRequest(NodeId.nodeId(nodeIdStr)).flatMap(node -> admitOperatorDrain(node,
                                                                                                           false,
                                                                                                           force,
                                                                                                           origin)));
    }

    Promise<TransitionResult> shutdownNodeForTest(String nodeIdStr) {
        return shutdownNode(nodeIdStr, false);
    }

    Promise<TransitionResult> shutdownNodeForTest(String nodeIdStr, boolean force) {
        return shutdownNode(nodeIdStr, force);
    }

    private TransitionResult shutdownInitiatedResult(String nodeIdStr, String guardNote) {
        return new TransitionResult(true,
                                    nodeIdStr,
                                    STOPPED_STATE,
                                    "Shutdown command enqueued; target will self-drain then halt via heartbeat DRAIN command (" + guardNote
                                   + ")");
    }

    /// E5 (#3413, owner question Q5): ends the open drain of a node on the operator's statement. The cluster judges it ([ClusterTopologyManager#attestDrain]:
    /// refused while the entry's process is shown live, at entry and at commit) and records who made it. The operator is read here, on the request's own
    /// thread, where the server bound the authenticated principal.
    Promise<AttestResponse> attestDrain(String nodeIdStr, AttestRequest request) {
        var operator = forcingPrincipal();

        return statedGone(request).async()
                         .flatMap(_ -> RequestParse.asRequest(NodeId.nodeId(nodeIdStr)).async())
                         .flatMap(node -> attestOn(node, operator))
                         .mapError(NodeLifecycleRoutes::asAttestError);
    }

    /// `request` is the deserialized request body (null when absent): absent body, absent key and `false` are the same refusal.
    private static Result<Unit> statedGone(AttestRequest request) {
        return Option.option(request)
                     .flatMap(body -> Option.option(body.confirmGone()))
                     .filter(Boolean::booleanValue)
                     .toResult(ManagementServerError.InvalidRequest.literal("confirmGone must be true: the request states that the drain's own process of the node runs nowhere"))
                     .mapToUnit();
    }

    private Promise<AttestResponse> attestOn(NodeId node, String operator) {
        return nodeSupplier.get()
                           .clusterTopologyManager()
                           .fold(() -> new DrainAttestRefusal.NotActive().<AttestResponse> promise(),
                                 manager -> manager.attestDrain(node, operator)
                                                   .map(_ -> new AttestResponse(node.id(),
                                                                                operator)));
    }

    /// A refusal is a statement about the request or the cluster's state, not a server fault: 404 for no open entry, 409 for the rest. A seam the node has
    /// not wired is a condition of this node, not a statement about the drain: 503.
    static Cause asAttestError(Cause cause) {
        return switch (cause) {
            case DrainAttestRefusal.NotHeld refusal -> new ManagementServerError.NotFound(refusal);
            case DrainAttestRefusal.SeamUnwired refusal -> new ManagementServerError.ServiceUnavailable(refusal);
            case DrainAttestRefusal refusal -> new ManagementServerError.Conflict(refusal);
            default -> cause;
        };
    }

    /// Roles are immutable. This retained endpoint only acknowledges an already matching role.
    Promise<PromoteNodeResponse> promoteNode(String nodeIdStr, PromoteNodeRequest request) {
        return validatePromote(request).flatMap(role -> confirmImmutableRole(nodeIdStr, role))
                              .async();
    }

    // RET-06: `request` is the deserialized request body (null when absent); the null check IS the
    // parse-don't-validate entry validation.
    @SuppressWarnings("JBCT-RET-06")
    private static Result<String> validatePromote(PromoteNodeRequest request) {
        if (request == null || request.targetRole() == null || request.targetRole().isBlank()) {
            return PromoteError.MISSING_TARGET_ROLE.result();
        }

        var normalised = request.targetRole().trim().toUpperCase(Locale.ROOT);

        return switch (normalised) {
            case ActivationDirectiveValue.CORE, ActivationDirectiveValue.WORKER, "SPOT" -> Result.success(normalised);
            default -> PromoteError.UNSUPPORTED_TARGET_ROLE.result();
        };
    }

    private Result<PromoteNodeResponse> confirmImmutableRole(String nodeIdStr, String targetRole) {
        return RequestParse.asRequest(NodeId.nodeId(nodeIdStr))
                           .flatMap(this::readCurrentRole)
                           .flatMap(current -> matchingRoleResponse(nodeIdStr, current, targetRole));
    }

    private Result<String> readCurrentRole(NodeId nodeId) {
        return nodeSupplier.get()
                           .membershipFsm()
                           .memberDescriptor(nodeId)
                           .map(MemberDescriptor::role)
                           .filter(role -> !role.isBlank())
                           .orElse(directiveRoleOverride(nodeId))
                           .map(role -> role.toUpperCase(Locale.ROOT))
                           .filter(role -> Set.of("CORE", "WORKER", "SPOT").contains(role))
                           .toResult(HttpError.httpError(HttpStatus.NOT_FOUND, PromoteError.UNKNOWN_NODE_ROLE));
    }

    private static Result<PromoteNodeResponse> matchingRoleResponse(String nodeId, String current, String requested) {
        if (!current.equals(requested)) {
            return HttpError.httpError(HttpStatus.CONFLICT, PromoteError.IMMUTABLE_ROLE).result();
        }

        return Result.success(new PromoteNodeResponse(true,
                                                      nodeId,
                                                      current,
                                                      requested,
                                                      "Node already has immutable role " + current));
    }

    private enum PromoteError implements Cause {
        MISSING_TARGET_ROLE("targetRole field is required"),
        UNSUPPORTED_TARGET_ROLE("targetRole must be one of CORE, WORKER, SPOT"),
        UNKNOWN_NODE_ROLE("Node has no known immutable role"),
        IMMUTABLE_ROLE("Node roles are immutable; provision a new node with the required role");
        private final String message;
        PromoteError(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }

    /// Membership-v2 finale: the per-node work-state is read from the real node-authoritative
    /// `NodeReportedState` readiness view (metrics pong) — the snapshot lifecycle enum was removed.
    private Option<NodeReportedState> readLifecycleState(NodeId nodeId) {
        return Option.option(nodeSupplier.get().metricsCollector().reportedStates().get(nodeId));
    }

    private void auditAndEmitLifecycleTransition(TransitionResult result, String newState, RequestOrigin origin) {
        AuditLog.nodeLifecycleTransition(result.nodeId(), result.state(), result.success(), result.message());
        nodeSupplier.get()
                    .route(OperationalEvent.NodeLifecycleChanged.nodeLifecycleChanged(result.nodeId(),
                                                                                      newState,
                                                                                      origin));
    }
}
