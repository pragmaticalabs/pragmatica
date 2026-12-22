// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.config.cluster.SourceProfile;
import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.environment.ComputeProvider;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.ProvisionContext;
import org.pragmatica.aether.environment.ProvisionRequest;
import org.pragmatica.aether.environment.ProvisionSpec;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.testing.PollUntil.pollUntil;

/// #4284 P1b: the capacity boundary's gated terminate (design-4226 2.1 "the sink"), real [CapacityControlledLifecycle] over the real
/// source lifecycle manager over a [ModelComputeProvider]. The NLM-lookup row of design 2.4: the resolve listing of N is held, N joins
/// again (`bump`), the listing is released: the provider is never asked to terminate.
@Timeout(30)
class CapacityGatedTerminateTest {
    private static final NodeId CORE = new NodeId("core");
    private static final LeaderValue LEADER = new LeaderValue(CORE, 1);
    private static final SourceName EAST = SourceName.sourceName("east").unwrap();
    private static final NodeId NODE = new NodeId("first");
    private static final String EAST_TOML = """
        config_version = "1.0.0"
        [cluster]
        name = "test"
        version = "1.0.0"
        [source.east]
        type = "forge"
        [source.east.core]
        count = 3
        """;

    private final KVStore<AetherKey, AetherValue> store = new KVStore<>(MessageRouter.mutable(), new Serializer() {
        @Override public <T> void write(ByteBuf buffer, T value) {}
    }, new Deserializer() {
        @Override public <T> T read(ByteBuf buffer) { return null; }
    });
    private final AtomicLong nano = new AtomicLong(1_000_000_000L);
    private final AtomicLong epoch = new AtomicLong(1_700_000_000_000L);
    private final VirtualTime time = new VirtualTime();
    private final ModelComputeProvider model = new ModelComputeProvider(time);
    private final HoldingProvider provider = new HoldingProvider();
    private final SourceComputeRegistry registry = new SourceComputeRegistry() {
        @Override public Result<ComputeProvider> resolve(SourceName source) { return Result.success(provider); }
        @Override public Result<ComputeProvider> resolve(SourceName source, String binding) { return Result.success(provider); }
    };
    private final NodeLifecycleManager delegate = NodeLifecycleManager.nodeLifecycleManager(registry,
                                                                                            _ -> Result.success(EAST),
                                                                                            Option.none(),
                                                                                            Option.none());
    private final CapacityControlledLifecycle lifecycle = CapacityControlledLifecycle.capacityControlledLifecycle(delegate, CORE, store,
        this::apply, () -> true, () -> 5, SourceProfile.DEFAULT_REPLACEMENT_CEILING, epoch::get, nano::get, TimeSpan.timeSpan(5).seconds());
    private final IncarnationGate gate = IncarnationGate.incarnationGate(nano::get, (_, _) -> {}, OperatorWarningSink::logOnly);

    /// The model provider with one switch: when `holding` is armed, the next tag-filtered listing (one-shot) is parked until [#release()].
    private final class HoldingProvider implements ComputeProvider {
        final AtomicBoolean holding = new AtomicBoolean();
        final AtomicReference<Map<String, String>> heldFilter = new AtomicReference<>();
        final AtomicReference<Runnable> release = new AtomicReference<>(() -> {});
        final List<InstanceId> terminated = new CopyOnWriteArrayList<>();

        @Override public Promise<InstanceInfo> createFrom(ProvisionRequest request) { return model.createFrom(request); }
        @Override public Promise<List<InstanceInfo>> listInstances() { return model.listInstances(); }
        @Override public Promise<InstanceInfo> instanceStatus(InstanceId instanceId) { return model.instanceStatus(instanceId); }

        @Override public Promise<Unit> terminate(InstanceId instanceId) {
            terminated.add(instanceId);
            return model.terminate(instanceId);
        }

        @Override public Promise<List<InstanceInfo>> listInstances(Map<String, String> tagFilter) {
            return holding.getAndSet(false) ? held(tagFilter) : model.listInstances(tagFilter);
        }

        private Promise<List<InstanceInfo>> held(Map<String, String> tagFilter) {
            var parked = Promise.<List<InstanceInfo>>promise();

            heldFilter.set(tagFilter);
            release.set(() -> model.listInstances(tagFilter).onResult(parked::resolve));
            return parked;
        }
    }

    private Promise<List<Object>> apply(List<KVCommand<AetherKey>> commands) {
        return Promise.success(store.process(store.createBatch(commands)));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void seed(KVCommand command) { store.process(store.createBatch(List.of(command))); }

    /// An initialized fleet with one OBSERVED reservation of `NODE` on `east`.
    private void terminable() {
        seed(new KVCommand.Put<>(LeaderKey.INSTANCE, LEADER));
        seed(new KVCommand.Put<>(AetherKey.ClusterConfigKey.CURRENT,
            new AetherValue.ClusterConfigValue(Option.some(EAST_TOML), "test", "1.0.0", List.of(), 3, 3, "forge", 1, 0)));
        seed(new KVCommand.LeaderTransaction<>(AetherKey.CapacityLedgerKey.INSTANCE, UUID.randomUUID().toString(), LEADER, List.of(), List.of(
            new KVCommand.Mutation<AetherKey, AetherValue>(AetherKey.CapacityLedgerKey.INSTANCE, Option.none(),
                Option.some(new AetherValue.CapacityLedgerValue(1, 1, true))))));
        var key = new AetherKey.CapacityReservationKey(NODE);
        seed(new KVCommand.LeaderTransaction<>(key, UUID.randomUUID().toString(), LEADER, List.of(), List.of(
            new KVCommand.Mutation<AetherKey, AetherValue>(key, Option.none(), Option.some(
                new AetherValue.CapacityReservationValue("east", "binding", "worker", AetherValue.CapacityReservationPhase.OBSERVED))))));
    }

    /// A visible server carrying the node-id tag of `NODE`: the create applies after 400 ms and is listed 750 ms later.
    private void server() {
        var context = ProvisionContext.forBootstrap(ClusterName.clusterName("test-cluster").unwrap(), "core", EAST, NODE.id());
        var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "cx23", "core", context).unwrap();

        model.createFrom(ProvisionRequest.resolve(spec, model.providerDefaults()).unwrap());
        time.advance(2_000);
    }

    /// Design 2.4 "NLM lookup": the listing of N is held, N joins again, the listing is released: no provider terminate.
    @Test
    void joinWhileTheResolveListingIsHeld_neverTerminates() {
        terminable();
        server();
        var ticket = gate.decide(NODE, Option.none());

        provider.holding.set(true);
        var result = lifecycle.terminateNode(ticket, EAST);

        pollUntil(provider.heldFilter::get, filter -> filter != null, Duration.ofSeconds(5));
        assertThat(provider.heldFilter.get()).as("positive control: the held call is the listing of N")
                                             .isEqualTo(Map.of(ModelComputeProvider.NODE_ID_TAG, NODE.id()));

        gate.bump(NODE);
        provider.release.get().run();
        var outcome = result.await();

        assertThat(provider.terminated).as("I-T: a bump between the lookup and the provider call refuses the call").isEmpty();
        assertThat(model.serversNamed(NODE.id())).hasSize(1);
        assertThat(outcome.isFailure()).isTrue();
        outcome.onFailure(cause -> assertThat(cause).isInstanceOf(IncarnationGate.Refusal.Rejoined.class));
    }

    /// Control of the row above: without the join, the same held listing resolves to the instance and the provider terminates it.
    @Test
    void heldListingWithoutJoin_terminatesTheResolvedInstance() {
        terminable();
        server();
        var ticket = gate.decide(NODE, Option.none());

        provider.holding.set(true);
        var result = lifecycle.terminateNode(ticket, EAST);

        pollUntil(provider.heldFilter::get, filter -> filter != null, Duration.ofSeconds(5));
        provider.release.get().run();

        assertThat(result.await().isSuccess()).isTrue();
        assertThat(provider.terminated).hasSize(1);
        assertThat(model.serversNamed(NODE.id())).isEmpty();
    }

    /// RESOLVE, none: the instance is already gone, the requested end state: success with no provider terminate.
    @Test
    void noInstance_isSuccessWithoutTerminate() {
        terminable();

        assertThat(lifecycle.terminateNode(gate.decide(NODE, Option.none()), EAST).await().isSuccess()).isTrue();
        assertThat(provider.terminated).isEmpty();
    }

    /// RESOLVE, more than one: the `operationNotSupported` answer of NLM's matched-instance rule, with no provider terminate.
    @Test
    void twoInstances_areRefusedWithoutTerminate() {
        terminable();
        model.uniqueNames = false;
        server();
        server();

        assertThat(lifecycle.terminateNode(gate.decide(NODE, Option.none()), EAST).await().isFailure()).isTrue();
        assertThat(provider.terminated).isEmpty();
        assertThat(model.serversNamed(NODE.id())).hasSize(2);
    }
}
