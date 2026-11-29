// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.List;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.ProvisionSpec;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import static org.assertj.core.api.Assertions.assertThat;

/// #3413 P9, the kind seam (R15 row 20, seam half): the registry answers the provider kind of a committed source, and
/// answers a REFUSAL (never a default, never a guess) whenever no kind can be named. The lifecycle manager and its
/// capacity decorator answer exactly what the registry answers, in the order production wires them (the decorator over
/// the source-routing manager over the registry).
class ProviderKindSeamTest {
    private static final String CONFIG = """
        config_version = "1.0.0"
        [cluster]
        name = "test"
        version = "1.0.0"
        [source.east]
        type = "cloud"
        provider = "hetzner"
        credentials = "east-token"
        region = "east-region"
        [source.east.core]
        count = 3
        instance_type = "small"
        [source.pool]
        type = "docker"
        [source.pool.core]
        count = 3
        [source.lab]
        type = "forge"
        [source.lab.core]
        count = 3
        """;
    private static final NodeId SELF = new NodeId("core");

    private static SourceName source(String name) {
        return SourceName.sourceName(name).unwrap();
    }

    private static SourceComputeRegistry registry(Option<String> toml) {
        return SourceComputeRegistry.sourceComputeRegistry(() -> toml.map(ProviderKindSeamTest::value),
                                                           _ -> {
                                                               org.assertj.core.api.Assertions.fail("A kind answer never builds an integration");

                                                               return EnvironmentError.operationNotSupported("unreachable").result();
                                                           });
    }

    private static ClusterConfigValue value(String toml) {
        return new ClusterConfigValue(Option.some(toml), "test", "1.0.0", List.of(), 3, 9, "test", 1L, 1L);
    }

    private static NodeLifecycleManager sourceRouting(SourceComputeRegistry registry) {
        return NodeLifecycleManager.nodeLifecycleManager(registry,
                                                         _ -> Causes.cause("no placement").result(),
                                                         Option.none(),
                                                         Option.none());
    }

    private static CapacityControlledLifecycle decorated(NodeLifecycleManager delegate) {
        var store = new KVStore<AetherKey, AetherValue>(MessageRouter.mutable(), new Serializer() {
            @Override public <T> void write(ByteBuf buffer, T value) {}
        }, new Deserializer() {
            @Override public <T> T read(ByteBuf buffer) { return null; }
        });

        return CapacityControlledLifecycle.capacityControlledLifecycle(delegate,
                                                                       SELF,
                                                                       store,
                                                                       _ -> Promise.success(List.of()),
                                                                       () -> true,
                                                                       () -> 1);
    }

    @Test
    void registry_cloudSource_answersItsProviderName() {
        assertThat(registry(Option.some(CONFIG)).providerKind(source("east")).or("refused")).isEqualTo("hetzner");
    }

    @Test
    void registry_dockerSource_answersDocker() {
        assertThat(registry(Option.some(CONFIG)).providerKind(source("pool")).or("refused")).isEqualTo("docker");
    }

    /// A forge source has no provider: no kind, so a caller cannot confirm. Never the provider of the boot node.
    @Test
    void registry_forgeSource_refuses() {
        assertThat(registry(Option.some(CONFIG)).providerKind(source("lab")).isFailure()).isTrue();
    }

    @Test
    void registry_unknownSource_refuses() {
        assertThat(registry(Option.some(CONFIG)).providerKind(source("nowhere")).isFailure()).isTrue();
    }

    @Test
    void registry_noCommittedConfiguration_refuses() {
        assertThat(registry(Option.none()).providerKind(source("east")).isFailure()).isTrue();
    }

    /// The interface default is a refusal: a registry that cannot answer a kind never answers one by omission.
    @Test
    void registryDefault_refuses() {
        SourceComputeRegistry bare = _ -> EnvironmentError.operationNotSupported("no provider").result();

        assertThat(bare.providerKind(source("east")).isFailure()).isTrue();
    }

    @Test
    void lifecycleManager_answersWhatTheRegistryAnswers() {
        var lifecycle = sourceRouting(registry(Option.some(CONFIG)));

        assertThat(lifecycle.providerKindOf(source("east")).or("refused")).isEqualTo("hetzner");
        assertThat(lifecycle.providerKindOf(source("lab")).isFailure()).isTrue();
    }

    /// The default manager (a fake, a non-provisioning host) refuses: never a default kind.
    @Test
    void lifecycleManagerDefault_refuses() {
        NodeLifecycleManager bare = new NodeLifecycleManager() {
            @Override public Promise<ActionResult> executeAction(NodeAction action) { return Causes.cause("unused").promise(); }
            @Override public Promise<InstanceInfo> provisionNode(ProvisionSpec spec) { return Causes.cause("unused").promise(); }
            @Override public Promise<Unit> terminateNode(NodeId nodeId) { return Promise.unitPromise(); }
            @Override public boolean isCloudManaged() { return false; }
        };

        assertThat(bare.providerKindOf(source("east")).isFailure()).isTrue();
    }

    /// G22 item 1: a decorator answers every kind method as the decorated manager does. Production order: the capacity
    /// decorator over the source-routing manager over the registry. Without the forward the decorator answers the
    /// interface default, a refusal.
    @Test
    void capacityDecorator_answersWhatTheDecoratedManagerAnswers() {
        var lifecycle = decorated(sourceRouting(registry(Option.some(CONFIG))));

        assertThat(lifecycle.providerKindOf(source("east")).or("refused")).isEqualTo("hetzner");
        assertThat(lifecycle.providerKindOf(source("pool")).or("refused")).isEqualTo("docker");
        assertThat(lifecycle.providerKindOf(source("lab")).isFailure()).isTrue();
    }
}
