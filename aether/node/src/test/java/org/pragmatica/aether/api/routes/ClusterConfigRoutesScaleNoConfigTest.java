// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

import org.junit.jupiter.api.Test;

import org.pragmatica.aether.api.ManagementApiResponses.ScaleClusterResponse;
import org.pragmatica.aether.api.ManagementApiResponses.ScaleRequest;
import org.pragmatica.aether.config.cluster.ClusterConfigError;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopologyEntry;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;

/// #335: `POST /api/cluster/scale` against a cluster with no stored config (e.g. the freshly
/// bootstrapped cluster left behind by a `docker compose down -v` volume wipe) used to answer HTTP
/// 500 `{"detail":"No cluster configuration stored"}` — the bare, statusless `ConfigNotFoundError`
/// [ClusterConfigRoutes] uses for the read routes, reached through [ClusterConfigRoutes#lookupClusterConfig].
///
/// Bootstrapping a config here — the #290 formation-bootstrap class of fix — would need the cluster
/// name, semver version, distribution strategy, zones, and deployment settings a `ClusterConfigValue`
/// requires. A [ScaleRequest] carries only source/role/count/expectedVersion: there is no honest way
/// to synthesize the rest, so the route now refuses with a typed 409 naming the actual recovery
/// (`aether cluster bootstrap`) instead of guessing or 500ing. The stored-config path is pinned
/// unchanged alongside it.
class ClusterConfigRoutesScaleNoConfigTest {
    @Test
    void handleScale_noStoredConfig_refusesWithTypedConflict_namingBootstrapRecovery() {
        var result = scale(new TestKVStore(), new ScaleRequest(Option.some("hetzner"), Option.some("core"), 5, 0));

        assertThat(result.isFailure()).isTrue();
        result.onFailure(cause -> {
            assertThat(cause).isInstanceOf(ClusterConfigError.NoConfigToScale.class);
            assertThat(cause).isInstanceOf(HttpStatusAware.class);
            assertThat(((HttpStatusAware) cause).httpStatus()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(cause.message()).contains("aether cluster bootstrap",
                                                 "--source hetzner",
                                                 "--role core",
                                                 "--count 5");
        });
    }

    /// `--source` is optional on the real CLI command (inferred when exactly one source declares the
    /// role) — the recovery command must not suggest a flag the operator never supplied.
    @Test
    void handleScale_noStoredConfig_absentSource_omitsSourceFlagFromRecoveryCommand() {
        var result = scale(new TestKVStore(), new ScaleRequest(Option.some(""), Option.some("worker"), 2, 0));

        assertThat(result.isFailure()).isTrue();
        result.onFailure(cause -> assertThat(cause.message()).doesNotContain("--source")
                                                              .contains("--role worker", "--count 2"));
    }

    /// The guard must not touch the path where a config genuinely is stored — scaling still works
    /// exactly as before.
    @Test
    void handleScale_storedConfig_scalesNormally_unaffectedByTheNoConfigGuard() {
        var store = storeWith(topology(new TopologyEntry("eu", "core", 3)));

        var result = scale(store, new ScaleRequest(Option.some("eu"), Option.some("core"), 5, 1));

        assertThat(result.isSuccess()).isTrue();
        var response = result.unwrap();
        assertThat(response.previousCount()).isEqualTo(3);
        assertThat(response.newCount()).isEqualTo(5);
    }

    /// #4398: a stored text that does not parse cannot say whether communities own the workers, so the scale is refused with the parse
    /// error and nothing is written. The same entry with no stored text is the control: it scales.
    @Test
    void handleScale_storedTextDoesNotParse_isRefusedWithTheParseError_andWritesNothing() {
        var worker = new TopologyEntry("eu", "worker", 1);
        var broken = new ClusterConfigValue(Option.some("[cluster"), "prod", "1.0.0", List.of(new TopologyEntry("eu", "core", 3), worker), 3, 9, "hetzner", 1L, 0L);
        var store = storeWith(broken);
        var control = scale(storeWith(topology(new TopologyEntry("eu", "core", 3), worker)),
                            new ScaleRequest(Option.some("eu"), Option.some("worker"), 2, 1));

        var result = scale(store, new ScaleRequest(Option.some("eu"), Option.some("worker"), 2, 1));

        assertThat(control.isSuccess()).as("control: the same scale with no stored text").isTrue();
        assertThat(store.get(ClusterConfigKey.CURRENT)).as("the stored configuration is untouched").isEqualTo(Option.some(broken));
        result.onSuccess(response -> org.assertj.core.api.Assertions.fail("scaled on an unreadable configuration: " + response))
              .onFailure(cause -> assertThat(cause).isInstanceOf(ClusterConfigError.ParseFailed.class));
    }

    private static Result<ScaleClusterResponse> scale(TestKVStore store, ScaleRequest request) {
        return ClusterConfigRoutes.clusterConfigRoutes(() -> nodeWith(store))
                                  .handleScale(request)
                                  .await();
    }

    private static ClusterConfigValue topology(TopologyEntry... entries) {
        // Blank seed TOML: every committed config is re-read for [replication.cluster_events] (#1564 B1), and the
        // placeholder "toml" this used before is not a TOML document.
        return ClusterConfigValue.bootstrapSeed("prod", "1.0.0", List.of(entries), 3, 9, "hetzner", 1);
    }

    private static TestKVStore storeWith(ClusterConfigValue committed) {
        var store = new TestKVStore();

        store.seed(ClusterConfigKey.CURRENT, committed);

        return store;
    }

    private static ManageableNode nodeWith(TestKVStore store) {
        return (ManageableNode) Proxy.newProxyInstance(ManageableNode.class.getClassLoader(),
                                                       new Class[]{ManageableNode.class},
                                                       (_, method, args) -> dispatch(store, method, args));
    }

    private static Object dispatch(TestKVStore store, Method method, Object[] args) {
        return switch (method.getName()) {
            case "kvStore" -> store;
            case "isLeader" -> true;
            case "self" -> new org.pragmatica.consensus.NodeId("core");
            case "apply" -> applyBatch(store, args);
            default -> throw new UnsupportedOperationException("Not implemented in test proxy: " + method.getName());
        };
    }

    @SuppressWarnings("unchecked")
    private static Promise<List<Object>> applyBatch(TestKVStore store, Object[] args) {
        return Promise.success(((List<KVCommand<AetherKey>>) args[0]).stream().map(command -> {
            if (command instanceof KVCommand.LeaderTransaction<?, ?> transaction) {
                var mutation = transaction.mutations().getFirst();
                var key = (AetherKey) mutation.key();
                boolean accepted = store.get(key).equals(mutation.expected());
                if (accepted) { store.applyPut(key, (AetherValue) mutation.replacement().unwrap()); }
                return (Object) new KVCommand.TransactionResult(transaction.transactionId(), accepted);
            }
            return (Object) new KVCommand.TransactionResult("unexpected", false);
        }).toList());
    }

    /// Unconditional write, unlike [ClusterConfigRoutesApplyTest]'s successor-fence model — the
    /// RFC-0018 fence itself is already pinned there; this harness only needs a store that round-trips
    /// a `Put`.
    private static final class TestKVStore extends KVStore<AetherKey, AetherValue> {
        private final Map<AetherKey, AetherValue> storage = new HashMap<>();

        private TestKVStore() {
            super(null, null, null);
        }

        void seed(AetherKey key, AetherValue value) {
            storage.put(key, value);
        }

        void applyPut(AetherKey key, AetherValue value) {
            storage.put(key, value);
        }

        @Override
        public <VV> Option<VV> getTyped(org.pragmatica.cluster.state.kvstore.StructuredKey key, Class<VV> type) {
            if (key == org.pragmatica.cluster.state.kvstore.LeaderKey.INSTANCE) {
                return Option.some(type.cast(new org.pragmatica.cluster.state.kvstore.LeaderValue(
                    new org.pragmatica.consensus.NodeId("core"), 1)));
            }
            return Option.option(storage.get(key)).filter(type::isInstance).map(type::cast);
        }

        @Override
        public Map<AetherKey, AetherValue> snapshot() {
            return new HashMap<>(storage);
        }

        @Override
        public Option<AetherValue> get(AetherKey key) {
            return Option.option(storage.get(key));
        }

        @Override
        @SuppressWarnings("unchecked")
        public <KK, VV> void forEach(Class<KK> keyClass, Class<VV> valueClass, BiConsumer<KK, VV> consumer) {
            storage.forEach((key, value) -> {
                if (keyClass.isInstance(key) && valueClass.isInstance(value)) {
                    consumer.accept((KK) key, (VV) value);
                }
            });
        }
    }
}
