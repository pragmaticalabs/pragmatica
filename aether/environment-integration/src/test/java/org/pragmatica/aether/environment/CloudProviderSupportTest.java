// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.environment.SourceName.sourceNameOrDefault;


class CloudProviderSupportTest {

    @Test
    void mintNodeId_isClusterScoped_andUnique() {
        var cluster = ClusterName.maybeClusterName("dock");
        var first = ProvisionContext.mintNodeId(cluster);

        assertThat(first).startsWith("aether-dock-node-");
        assertThat(ProvisionContext.mintNodeId(cluster)).isNotEqualTo(first);
    }

    @Nested
    class ProvisionOneTests {

        /// The provider receives the caller's spec as built (context, size, pool, placement), and the node comes back keyed by the
        /// caller's attribution key with the server id and first address the provider reported.
        @Test
        void provisionOne_handsTheSpecToTheProvider_andKeysTheNodeByTheCallersId() {
            var captured = new AtomicReference<ProvisionSpec>();
            var context = ProvisionContext.provisionContext(ClusterName.maybeClusterName("test-a"),
                                                            "core",
                                                            sourceNameOrDefault("hetzner-eu"),
                                                            ProvisionContext.PROVISIONED_BY_BOOTSTRAP);
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "cx22", "core", context).unwrap();

            var node = CloudProviderSupport.provisionOne(new RecordingComputeProvider(captured), "hetzner-eu-core-0", spec)
                                           .await()
                                           .unwrap();

            assertThat(captured.get()).isSameAs(spec);
            assertThat(node).isEqualTo(ProvisionedNode.provisionedNode("hetzner-eu-core-0", "srv-1", "1.2.3.4"));
        }
    }

    /// Stub provider that captures the ProvisionSpec it receives so the test can
    /// assert what CloudProviderSupport hands to the provider.
    static final class RecordingComputeProvider implements ComputeProvider {
        private final AtomicReference<ProvisionSpec> captured;

        RecordingComputeProvider(AtomicReference<ProvisionSpec> captured) {
            this.captured = captured;
        }

        @Override
        public Promise<InstanceInfo> provision(InstanceType instanceType) {
            return Promise.success(stubInstance("srv-default"));
        }

        @Override
        public Promise<InstanceInfo> provision(ProvisionSpec spec) {
            captured.set(spec);
            return Promise.success(stubInstance("srv-1"));
        }

        @Override
        public Promise<InstanceInfo> createFrom(ProvisionRequest request) {
            return Promise.success(stubInstance("srv-createFrom"));
        }

        @Override
        public Promise<Unit> terminate(InstanceId instanceId) {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<List<InstanceInfo>> listInstances() {
            return Promise.success(List.of());
        }

        @Override
        public Promise<InstanceInfo> instanceStatus(InstanceId instanceId) {
            return Promise.success(stubInstance(instanceId.value()));
        }

        private static InstanceInfo stubInstance(String id) {
            return new InstanceInfo(new InstanceId(id),
                                    InstanceStatus.RUNNING,
                                    List.of("1.2.3.4"),
                                    InstanceType.ON_DEMAND,
                                    Map.of());
        }
    }
}
