// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.loadbalancer;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.pragmatica.aether.environment.LoadBalancerProvider;
import org.pragmatica.aether.environment.RouteChange;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue.RouteEntry;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.consensus.topology.MembershipDecision.NodeDecommissioned;
import org.pragmatica.consensus.topology.MembershipDecision.NodeRemoved;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.messaging.MessageReceiver;
import org.pragmatica.utility.react.ReactExecutor;
import org.pragmatica.utility.warning.OperatorWarningSink;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.aether.environment.LoadBalancerState.loadBalancerState;
import static org.pragmatica.aether.environment.RouteChange.routeChange;


@SuppressWarnings("JBCT-RET-01")
public interface LoadBalancerManager {
    Promise<Unit> activate();
    Promise<Unit> deactivate();
    boolean isActive();
    /// Binds this node's warning sink, which is built after the manager. Until then a warning is only logged.
    Unit operatorWarnings(OperatorWarningSink sink);

    @MessageReceiver
    void onMembershipDecision(MembershipDecision decision);

    org.pragmatica.lang.Unit onNodeDeparture(NodeId node);

    @MessageReceiver
    void onNodeRoutesPut(ValuePut<NodeRoutesKey, NodeRoutesValue> valuePut);

    @MessageReceiver
    void onNodeRoutesRemove(ValueRemove<NodeRoutesKey, NodeRoutesValue> valueRemove);

    sealed interface LoadBalancerManagerState {
        default void onMembershipDecision(MembershipDecision decision) {}

        default org.pragmatica.lang.Unit onNodeDeparture(NodeId node) {
            return org.pragmatica.lang.Unit.unit();
        }

        default void onNodeRoutesPut(ValuePut<NodeRoutesKey, NodeRoutesValue> valuePut) {}

        default void onNodeRoutesRemove(ValueRemove<NodeRoutesKey, NodeRoutesValue> valueRemove) {}

        /// The state is replaced: its calls to the balancer end with it.
        default Unit close() {
            return Unit.unit();
        }

        record Dormant() implements LoadBalancerManagerState {}

        /// `sender` calls the provider; everything here only keeps the state it sends (#4548). `servedNodes` are the nodes that served a
        /// route in this tenure and have not departed, with or without a known address.
        record Active(TopologyManager topologyManager,
                      KVStore<AetherKey, AetherValue> kvStore,
                      Set<NodeId> servedNodes,
                      Map<NodeId, String> nodeAddresses,
                      Map<NodeRoutesKey, Set<String>> contributions,
                      AtomicBoolean activated,
                      ConcurrentLinkedDeque<PendingRouteEvent> pendingEvents,
                      ReentrantLock activationLock,
                      BalancerStateSender sender) implements LoadBalancerManagerState {
            private static final Logger log = LoggerFactory.getLogger(Active.class);

            private static final Cause NO_KNOWN_ADDRESS = Causes.cause("no serving node has a known address, an empty state is not sent");

            static Active active(LoadBalancerProvider provider,
                                 TopologyManager topologyManager,
                                 KVStore<AetherKey, AetherValue> kvStore,
                                 ReactExecutor react,
                                 OwnerLifetime lifetime,
                                 Supplier<OperatorWarningSink> warnings) {
                var servedNodes = ConcurrentHashMap.<NodeId> newKeySet();
                var nodeAddresses = new ConcurrentHashMap<NodeId, String>();
                var contributions = new ConcurrentHashMap<NodeRoutesKey, Set<String>>();
                var leftOut = new AtomicReference<>(Set.<NodeId> of());
                var sender = BalancerStateSender.balancerStateSender(react,
                                                                     lifetime,
                                                                     warnings,
                                                                     () -> sendWantedState(provider,
                                                                                           topologyManager,
                                                                                           servedNodes,
                                                                                           nodeAddresses,
                                                                                           contributions,
                                                                                           leftOut));

                return new Active(topologyManager,
                                  kvStore,
                                  servedNodes,
                                  nodeAddresses,
                                  contributions,
                                  new AtomicBoolean(false),
                                  new ConcurrentLinkedDeque<>(),
                                  new ReentrantLock(),
                                  sender);
            }

            @Override
            public Unit close() {
                return sender.close();
            }

            @Override
            public void onMembershipDecision(MembershipDecision decision) {
                switch (decision) {
                    case NodeRemoved(NodeId removedNode, _, _, _) -> onNodeDeparture(removedNode);
                    case NodeDecommissioned(NodeId decommissioned, _, _, _) -> onNodeDeparture(decommissioned);
                    default -> {}
                }
            }

            @Override
            public void onNodeRoutesPut(ValuePut<NodeRoutesKey, NodeRoutesValue> valuePut) {
                activationLock.lock();
                try {
                    if (activated.get()) {
                        trackServingNodes();
                        if (applyPut(valuePut)) {
                            sender.stateChanged();
                        }
                    } else {
                        pendingEvents.add(new PendingRouteEvent.Put(valuePut));
                    }
                } finally {
                    activationLock.unlock();
                }
            }

            @Override
            public void onNodeRoutesRemove(ValueRemove<NodeRoutesKey, NodeRoutesValue> valueRemove) {
                activationLock.lock();
                try {
                    if (activated.get()) {
                        trackServingNodes();
                        if (applyRemove(valueRemove)) {
                            sender.stateChanged();
                        }
                    } else {
                        pendingEvents.add(new PendingRouteEvent.Remove(valueRemove));
                    }
                } finally {
                    activationLock.unlock();
                }
            }

            /// #1314: a put REPLACES its key's contribution, so a route the new value omits is subtracted. `true` when either value
            /// names a route: a repeated put counts, a node whose address was unknown may resolve now.
            private boolean applyPut(ValuePut<NodeRoutesKey, NodeRoutesValue> valuePut) {
                var identities = routeIdentitiesOf(valuePut.cause().value());
                var prior = Option.option(contributions.put(valuePut.cause().key(),
                                                            identities));

                trackServingNodes();

                return ! identities.isEmpty() || prior.filter(Active::namesRoutes)
                                                      .isPresent();
            }

            /// #1314: only the removed key's contribution goes. The node keeps every route it still serves from
            /// another artifact, and stays in the balancer until it departs. `true` when the key named a route.
            private boolean applyRemove(ValueRemove<NodeRoutesKey, NodeRoutesValue> valueRemove) {
                return Option.option(contributions.remove(valueRemove.cause().key()))
                             .filter(Active::namesRoutes)
                             .isPresent();
            }

            void reconcile() {
                activationLock.lock();
                try {
                    var snapshot = new HashMap<NodeRoutesKey, Set<String>>();

                    kvStore.forEach(NodeRoutesKey.class,
                                    NodeRoutesValue.class,
                                    (key, value) -> snapshot.put(key, routeIdentitiesOf(value)));
                    contributions.clear();
                    contributions.putAll(snapshot);
                    replayPendingEvents();
                    trackServingNodes();
                    activated.set(true);
                    log.info("Reconciling load balancer: {} nodes", nodeAddresses.size());
                    sender.stateChanged();
                } finally {
                    activationLock.unlock();
                }
            }

            private void replayPendingEvents() {
                PendingRouteEvent event;

                while ((event = pendingEvents.poll()) != null) {
                    dispatchPending(event);
                }
            }

            private void dispatchPending(PendingRouteEvent event) {
                switch (event) {
                    case PendingRouteEvent.Put put -> applyPut(put.put());
                    case PendingRouteEvent.Remove remove -> applyRemove(remove.remove());
                }
            }

            /// Keeps the nodes that serve now and their addresses, for the time when they serve nothing or the topology forgets them. Under
            /// `activationLock`, as the departure is: a departed node is not tracked again from an older look at `contributions`.
            private void trackServingNodes() {
                var serving = servingNodes(contributions);

                servedNodes.addAll(serving);
                resolveAddresses(topologyManager, serving, nodeAddresses);
            }

            private static void resolveAddresses(TopologyManager topologyManager,
                                                 Set<NodeId> nodes,
                                                 Map<NodeId, String> addresses) {
                nodes.forEach(node -> hostOf(topologyManager, node).onPresent(host -> addresses.put(node, host)));
            }

            private static Option<String> hostOf(TopologyManager topologyManager, NodeId node) {
                return topologyManager.get(node)
                                      .map(NodeInfo::address)
                                      .map(address -> address.host());
            }

            private static Set<NodeId> servingNodes(Map<NodeRoutesKey, Set<String>> contributions) {
                return contributions.entrySet()
                                    .stream()
                                    .filter(entry -> namesRoutes(entry.getValue()))
                                    .map(entry -> entry.getKey()
                                                       .nodeId())
                                    .collect(Collectors.toSet());
            }

            private static boolean namesRoutes(Set<String> identities) {
                return ! identities.isEmpty();
            }

            /// The state wanted now: every node that served a route in this tenure and has not departed, so a publish that leaves no
            /// instance for a moment does not empty the balancer. Addresses are looked up at every call. Such a node without a known
            /// address is left out; an empty state is then not sent, and the refusal makes the sender repeat the call.
            ///
            /// It reads without `activationLock`: a change that overlaps the read is followed by its own [BalancerStateSender#stateChanged],
            /// which sends once more. For the same reason it writes no address back.
            private static Promise<Unit> sendWantedState(LoadBalancerProvider provider,
                                                         TopologyManager topologyManager,
                                                         Set<NodeId> servedNodes,
                                                         Map<NodeId, String> nodeAddresses,
                                                         Map<NodeRoutesKey, Set<String>> contributions,
                                                         AtomicReference<Set<NodeId>> leftOut) {
                var addresses = new HashMap<>(nodeAddresses);
                var unknown = new HashSet<>(servedNodes);

                resolveAddresses(topologyManager, unknown, addresses);
                unknown.removeAll(addresses.keySet());
                warnWhenChanged(leftOut.getAndSet(unknown), unknown);
                if (addresses.isEmpty() && !unknown.isEmpty()) {
                    return NO_KNOWN_ADDRESS.promise();
                }

                return Result.allOf(wantedRoutes(addresses, contributions))
                             .flatMap(routes -> loadBalancerState(Set.copyOf(addresses.values()),
                                                                  routes))
                             .async()
                             .flatMap(provider::reconcile);
            }

            private static void warnWhenChanged(Set<NodeId> before, Set<NodeId> unknown) {
                if (!unknown.isEmpty() && !unknown.equals(before)) {
                    log.warn("Serving nodes left out of the load balancer, their address is not known: {}", unknown);
                }
            }

            private static List<Result<RouteChange>> wantedRoutes(Map<NodeId, String> nodeAddresses,
                                                                  Map<NodeRoutesKey, Set<String>> contributions) {
                var ipsByRoute = new HashMap<String, Set<String>>();

                contributions.forEach((key, identities) -> Option.option(nodeAddresses.get(key.nodeId())).onPresent(ip -> addServing(ipsByRoute,
                                                                                                                                     identities,
                                                                                                                                     ip)));

                return ipsByRoute.entrySet()
                                 .stream()
                                 .map(entry -> wantedRoute(entry.getKey(),
                                                           entry.getValue()))
                                 .toList();
            }

            private static void addServing(Map<String, Set<String>> ipsByRoute, Set<String> identities, String ip) {
                identities.forEach(identity -> ipsByRoute.computeIfAbsent(identity,
                                                                          _ -> new HashSet<>())
                                                         .add(ip));
            }

            private static Result<RouteChange> wantedRoute(String routeIdentity, Set<String> nodeIps) {
                var parts = routeIdentity.split(":", 2);

                return routeChange(parts[0], parts[1], nodeIps);
            }

            @Override
            public org.pragmatica.lang.Unit onNodeDeparture(NodeId departedNode) {
                activationLock.lock();
                try {
                    contributions.keySet().removeIf(key -> key.nodeId()
                                                              .equals(departedNode));
                    nodeAddresses.remove(departedNode);
                    if (servedNodes.remove(departedNode)) {
                        log.info("Node {} departed, the load balancer gets the state without it", departedNode);
                        sender.stateChanged();
                    }
                } finally {
                    activationLock.unlock();
                }

                return org.pragmatica.lang.Unit.unit();
            }

            private static Set<String> routeIdentitiesOf(NodeRoutesValue value) {
                return value.routes()
                            .stream()
                            .filter(RouteEntry::isRoutable)
                            .map(route -> route.httpMethod() + ":" + route.pathPrefix())
                            .collect(Collectors.toUnmodifiableSet());
            }
        }

        sealed interface PendingRouteEvent {
            record Put(ValuePut<NodeRoutesKey, NodeRoutesValue> put) implements PendingRouteEvent {}

            record Remove(ValueRemove<NodeRoutesKey, NodeRoutesValue> remove) implements PendingRouteEvent {}
        }
    }

    static LoadBalancerManager loadBalancerManager(NodeId self,
                                                   KVStore<AetherKey, AetherValue> kvStore,
                                                   TopologyManager topologyManager,
                                                   LoadBalancerProvider provider,
                                                   int appHttpPort) {
        return loadBalancerManager(self,
                                   kvStore,
                                   topologyManager,
                                   provider,
                                   appHttpPort,
                                   ReactExecutor.inline("LoadBalancerManager"));
    }

    /// `react` is the manager's react executor (D1-react, §3.5.1 rows 53/54): a node passes its gated executor; the
    /// overload above runs reactions inline, ungated, as before D1-react.
    static LoadBalancerManager loadBalancerManager(NodeId self,
                                                   KVStore<AetherKey, AetherValue> kvStore,
                                                   TopologyManager topologyManager,
                                                   LoadBalancerProvider provider,
                                                   int appHttpPort,
                                                   ReactExecutor react) {
        return loadBalancerManager(self,
                                   kvStore,
                                   topologyManager,
                                   provider,
                                   appHttpPort,
                                   react,
                                   OwnerLifetime::ownerLifetime);
    }

    /// `lifetimes` gives each activation the lifetime its call bounds and repeats are scheduled on; a test passes one over a fake seam.
    static LoadBalancerManager loadBalancerManager(NodeId self,
                                                   KVStore<AetherKey, AetherValue> kvStore,
                                                   TopologyManager topologyManager,
                                                   LoadBalancerProvider provider,
                                                   int appHttpPort,
                                                   ReactExecutor react,
                                                   Supplier<OwnerLifetime> lifetimes) {
        record loadBalancerManager(NodeId self,
                                   KVStore<AetherKey, AetherValue> kvStore,
                                   TopologyManager topologyManager,
                                   LoadBalancerProvider provider,
                                   int appHttpPort,
                                   ReactExecutor react,
                                   Supplier<OwnerLifetime> lifetimes,
                                   AtomicReference<OperatorWarningSink> warnings,
                                   AtomicReference<LoadBalancerManagerState> state) implements LoadBalancerManager {
            private static final Logger log = LoggerFactory.getLogger(loadBalancerManager.class);

            @Override
            public Promise<Unit> activate() {
                log.info("Node {} became leader, activating load balancer manager", self);
                var activeState = LoadBalancerManagerState.Active.active(provider,
                                                                         topologyManager,
                                                                         kvStore,
                                                                         react,
                                                                         lifetimes.get(),
                                                                         warnings::get);

                state.getAndSet(activeState).close();
                activeState.reconcile();

                return Promise.unitPromise();
            }

            @Override
            public Promise<Unit> deactivate() {
                log.info("Node {} is not leader, deactivating load balancer manager", self);
                state.getAndSet(new LoadBalancerManagerState.Dormant()).close();

                return Promise.unitPromise();
            }

            @Override
            public Unit operatorWarnings(OperatorWarningSink sink) {
                warnings.set(sink);

                return Unit.unit();
            }

            @Override
            public boolean isActive() {
                return state.get() instanceof LoadBalancerManagerState.Active;
            }

            @Override
            public void onMembershipDecision(MembershipDecision decision) {
                state.get().onMembershipDecision(decision);
            }

            @Override
            public org.pragmatica.lang.Unit onNodeDeparture(NodeId node) {
                state.get().onNodeDeparture(node);

                return org.pragmatica.lang.Unit.unit();
            }

            @Override
            public void onNodeRoutesPut(ValuePut<NodeRoutesKey, NodeRoutesValue> valuePut) {
                state.get().onNodeRoutesPut(valuePut);
            }

            @Override
            public void onNodeRoutesRemove(ValueRemove<NodeRoutesKey, NodeRoutesValue> valueRemove) {
                state.get().onNodeRoutesRemove(valueRemove);
            }
        }

        return new loadBalancerManager(self,
                                       kvStore,
                                       topologyManager,
                                       provider,
                                       appHttpPort,
                                       react,
                                       lifetimes,
                                       new AtomicReference<>(OperatorWarningSink.logOnly()),
                                       new AtomicReference<>(new LoadBalancerManagerState.Dormant()));
    }
}
