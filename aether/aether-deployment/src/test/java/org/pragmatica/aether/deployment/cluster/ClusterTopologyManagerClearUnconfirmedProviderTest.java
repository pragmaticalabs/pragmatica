// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.environment.ComputeProvider;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.ProvisionRequest;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.UnconfirmedTerminationKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.UnconfirmedTerminationValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.MembershipView;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.awaitility.Awaitility.await;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #3413 P8e: the operator's UNFORCED clear of an unconfirmed-termination mark, on the provider answer the mapped providers now give for a missing instance.
/// The clear reads the node's labelled listing and then the attested instance by id. A by-id read the provider answers with `InstanceNotFound` (Hetzner,
/// GCP, Azure: P8b; AWS: P8c) is an answer, "not found", so with the labelled listing readable and empty and the node not demonstrably live the clear
/// proceeds; any other failure of the by-id read still refuses it as `ProviderUnreachable`, and a demonstrably live node is still refused as `NodeLive`.
/// The real [NodeLifecycleManager] sits between the CTM and a stub [ComputeProvider]; aether-deployment has no provider module to run a mapped provider
/// itself, so the stub answers the cause those providers emit (HetznerComputeProviderTest `instanceStatus_notFound404_mapsToInstanceNotFound`,
/// AwsComputeProviderTest `instanceStatus_emptyDescribeResponse_mapsToInstanceNotFound`).
class ClusterTopologyManagerClearUnconfirmedProviderTest {
    private static final NodeId SELF = nodeId("node-self").unwrap();
    private static final NodeId RETIRED = nodeId("core-old").unwrap();

    private static final NodeInfo INFO_SELF = NodeInfo.nodeInfo(SELF,
                                                                NodeAddress.nodeAddress("localhost", 5000).unwrap());

    private static final String ATTESTED = "i-gone";

    private static final String SENTINEL = "/srv/secret/SENTINEL-4109";

    private static final UnconfirmedTerminationValue MARK = new UnconfirmedTerminationValue("test mark", false, false);

    private static final UnconfirmedTerminationKey MARK_KEY = new UnconfirmedTerminationKey(RETIRED);

    private KVStore<AetherKey, AetherValue> kvStore;
    private Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> commandApplier;
    private final List<OperatorWarning> events = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        kvStore = new KVStore<AetherKey, AetherValue>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
        kvStore.process(kvStore.createBatch((List) List.of(new KVCommand.Put<>(LeaderKey.INSTANCE,
                                                                               new LeaderValue(SELF, 1)))));
        var leader = new LeaderValue(SELF, 1);
        // a plain put of a leader-authorized value is refused: the mark is seeded the way a leader commits it, a transaction creating it
        kvStore.process(kvStore.createBatch((List) List.of(new KVCommand.LeaderTransaction<>(MARK_KEY,
                                                                                             UUID.randomUUID().toString(),
                                                                                             leader,
                                                                                             List.of(),
                                                                                             List.of(new KVCommand.Mutation<>(MARK_KEY,
                                                                                                                              Option.none(),
                                                                                                                              Option.some(MARK)))))));
        commandApplier = commands -> Promise.success(kvStore.<Object> process(kvStore.createBatch(commands)));
        assertThat(kvStore.get(MARK_KEY).isPresent()).as("fixture: the mark is seeded").isTrue();
    }

    /// The case P8b-c enable: the attested id is gone at the provider, the labelled listing is readable and empty, and nothing shows the node alive.
    @Test
    void clearUnconfirmed_whenTheAttestedIdAnswersInstanceNotFound_andTheListingIsEmpty_proceedsWithoutForce() {
        var ctm = newCtm(notFoundProvider(), MembershipLiveness.UNWIRED);
        var outcome = ctm.clearUnconfirmed(RETIRED, "alice", ATTESTED, false).await();

        assertThat(outcome.isSuccess()).as("an unforced clear on a not-found answer proceeds").isTrue();
        assertThat(kvStore.get(MARK_KEY).isEmpty()).as("the mark is deleted").isTrue();
    }

    /// Control: a by-id read that fails for any other reason is not an answer; the unforced clear is refused and the mark survives.
    @Test
    void clearUnconfirmed_whenTheByIdReadFailsOtherwise_isRefusedAsProviderUnreachable() {
        var ctm = newCtm(failingProvider(), MembershipLiveness.UNWIRED);
        var outcome = ctm.clearUnconfirmed(RETIRED, "alice", ATTESTED, false).await();

        outcome.onSuccess(_ -> org.junit.jupiter.api.Assertions.fail("an unreadable by-id answer must not clear"))
               .onFailure(cause -> {
                              assertThat(cause).isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.ProviderUnreachable.class);
                              assertThat(cause.message()).contains(ATTESTED);
                          });
        assertThat(kvStore.get(MARK_KEY).isPresent()).as("the mark survives the refusal").isTrue();
    }

    /// Control: the node-scoped refusal is stronger than the provider read; a demonstrably live node is never cleared, whatever the provider answers.
    @Test
    void clearUnconfirmed_whenTheNodeIsDemonstrablyLive_isRefusedAsNodeLive_evenOnNotFound() {
        var ctm = newCtm(notFoundProvider(), liveNode());
        var outcome = ctm.clearUnconfirmed(RETIRED, "alice", ATTESTED, false).await();

        outcome.onSuccess(_ -> org.junit.jupiter.api.Assertions.fail("a live node must not be cleared"))
               .onFailure(cause -> assertThat(cause).isEqualTo(new ClusterTopologyManager.UnconfirmedClearRefusal.NodeLive(RETIRED)));
        assertThat(kvStore.get(MARK_KEY).isPresent()).as("the mark survives the refusal").isTrue();
    }

    /// #4109: a forced clear records what the provider reads showed, and the listing's failure is in it as client text only.
    @Test
    void clearUnconfirmed_forcedWhenTheListingFails_theClearedEventCarriesClientTextOnly() {
        var provider = new StubProvider(notFound(), Option.some(failureNamingAPath()));

        assertThat(forcedClearEvent(provider)).doesNotContain(SENTINEL)
                                              .contains("provider unreachable: Instance listing failed; by id " + ATTESTED + ": not found");
    }

    /// #4109: the same for the forced clear's by-id read.
    @Test
    void clearUnconfirmed_forcedWhenTheByIdReadFails_theClearedEventCarriesClientTextOnly() {
        var provider = new StubProvider(failureNamingAPath(), Option.none());

        assertThat(forcedClearEvent(provider)).doesNotContain(SENTINEL)
                                              .contains("by id " + ATTESTED + ": unreachable: Instance listing failed");
    }

    private String forcedClearEvent(ComputeProvider provider) {
        var ctm = newCtm(provider, MembershipLiveness.UNWIRED);

        assertThat(ctm.clearUnconfirmed(RETIRED, "alice", ATTESTED, true).await().isSuccess()).as("a forced clear proceeds").isTrue();
        await().atMost(Duration.ofSeconds(10))
               .until(() -> cleared().isPresent());

        return cleared().unwrap().message();
    }

    private Option<OperatorWarning> cleared() {
        return Option.from(events.stream()
                                 .filter(event -> event.code() == OperatorWarningCode.INSTANCE_TERMINATION_CLEARED)
                                 .findFirst());
    }

    private static EnvironmentError failureNamingAPath() {
        return EnvironmentError.listInstancesFailed(new IllegalStateException(SENTINEL));
    }

    private static EnvironmentError notFound() {
        return EnvironmentError.instanceNotFound(InstanceId.instanceId(ATTESTED).unwrap());
    }

    private static ComputeProvider notFoundProvider() {
        return new StubProvider(notFound(), Option.none());
    }

    private static ComputeProvider failingProvider() {
        return new StubProvider(EnvironmentError.provisionFailed(new IllegalStateException("by-id read failed")), Option.none());
    }

    /// SWIM reports the retired node healthy: [MembershipLiveness#demonstrablyLive] is true for it.
    private static MembershipLiveness liveNode() {
        return MembershipLiveness.membershipLiveness(Set::of,
                                                     Set::of,
                                                     _ -> true,
                                                     _ -> false,
                                                     Set::of,
                                                     () -> 0,
                                                     _ -> Option.none());
    }

    private ClusterTopologyManager newCtm(ComputeProvider provider, MembershipLiveness liveness) {
        var config = new TopologyConfig(SELF, 5, timeSpan(60).seconds(), timeSpan(1).seconds(), List.of(INFO_SELF));
        var snapshotSource = new StubSnapshotSource();
        var observerRouter = quietRouter();
        var observer = TopologyObserver.topologyObserver(config, observerRouter, snapshotSource, TopologyObserver.NEVER_DECOMMISSIONED, observerRouter).unwrap();
        var autoHeal = AutoHealConfig.autoHealConfig(timeSpan(1).millis(),
                                                     AutoHealConfig.DEFAULT_PROVISIONING_TIMEOUT)
                                     .unwrap();
        var manager = ClusterTopologyManager.clusterTopologyManager(observer,
                                                                    NodeLifecycleManager.nodeLifecycleManager(Option.some(provider)),
                                                                    autoHeal,
                                                                    DeploymentMap.deploymentMap(),
                                                                    snapshotSource,
                                                                    Option::none,
                                                                    commandApplier,
                                                                    () -> ClusterPhase.NORMAL,
                                                                    DrainSink.synchronous(_ -> {},
                                                                                          _ -> {}),
                                                                    _ -> {},
                                                                    Option::none,
                                                                    Option::none,
                                                                    liveness);

        manager.setHierarchyStateWriter(HierarchyStateWriter.hierarchyStateWriter(() -> Option.some(new LeaderValue(SELF,
                                                                                                                    1)),
                                                                                  kvStore::get,
                                                                                  commandApplier));
        manager.setUnconfirmedMarks(() -> Map.of(RETIRED, MARK));
        manager.setOperatorWarningSink(OperatorWarningSink.handingOffTo(events::add));
        manager.activate();

        return manager;
    }

    private static MessageRouter.MutableRouter quietRouter() {
        var router = MessageRouter.mutable();

        router.addRoute(NetworkServiceMessage.ListConnectedNodes.class,
                        _ -> {});

        return router;
    }

    private static final class StubSnapshotSource implements GenerationSnapshotSource {
        @Override
        public Option<MembershipView> currentMembershipView() {
            return Option.none();
        }

        @Override
        public long observedRabiaTerm() {
            return 0L;
        }
    }

    /// A provider whose listing is empty unless `listingFailure` is set, and whose by-id read always answers `byIdFailure`.
    private record StubProvider(EnvironmentError byIdFailure, Option<EnvironmentError> listingFailure) implements ComputeProvider {
        @Override
        public Promise<InstanceInfo> createFrom(ProvisionRequest request) {
            return EnvironmentError.operationNotSupported("createFrom").promise();
        }

        @Override
        public Promise<Unit> terminate(InstanceId instanceId) {
            return EnvironmentError.operationNotSupported("terminate").promise();
        }

        @Override
        public Promise<List<InstanceInfo>> listInstances() {
            return listingFailure.fold(() -> Promise.success(List.of()), EnvironmentError::promise);
        }

        @Override
        public Promise<InstanceInfo> instanceStatus(InstanceId instanceId) {
            return byIdFailure.promise();
        }
    }

    private static Serializer stubSerializer() {
        return new Serializer() {
            @Override
            public <T> void write(ByteBuf byteBuf, T object) {}
        };
    }

    private static Deserializer stubDeserializer() {
        return new Deserializer() {
            @NullReturn
            @Override
            public <T> T read(ByteBuf byteBuf) {
                return null;
            }
        };
    }
}
