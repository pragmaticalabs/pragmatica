// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.pragmatica.aether.api.routes.ClusterConfigRoutes;
import org.pragmatica.aether.config.ApiKeyEntry;
import org.pragmatica.aether.http.handler.HttpRequestContext;
import org.pragmatica.aether.http.handler.security.RoleEnforcer;
import org.pragmatica.aether.http.handler.security.SecurityContext;
import org.pragmatica.aether.http.handler.security.SecurityPolicy;
import org.pragmatica.aether.http.security.SecurityValidator;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopologyEntry;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.http.HttpMethod;
import org.pragmatica.http.routing.RequestContext;
import org.pragmatica.http.routing.Route;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// The configuration text needs an ADMIN key. For each role the test asks every GET route of the stored cluster
/// configuration the way `ManagementServerImpl` does (validator, then the route's role), runs the handlers that
/// role is admitted to, and looks at the serialized answers.
class ClusterConfigTextPermissionTest {
    private static final JsonMapper MAPPER = JsonMapper.defaultJsonMapper();
    private static final String NODE_CONFIG_VALUE = "planted-node-config-value";
    private static final String RESOLVED_VALUE = "planted-resolved-value";
    private static final String STORED_TEXT = """
        [cluster]
        name = "prod"

        [source.main]
        credentials = "%s"

        [node_config.app-http.api-keys.%s]
        authorization_role = "ADMIN"
        """.formatted(RESOLVED_VALUE, NODE_CONFIG_VALUE);

    private static final SecurityValidator VALIDATOR =
        SecurityValidator.apiKeyValidator(Map.of("VIEWER-key", ApiKeyEntry.apiKeyEntry("view", Set.of("service"), "VIEWER"),
                                                 "OPERATOR-key", ApiKeyEntry.apiKeyEntry("ops", Set.of("service"), "OPERATOR"),
                                                 "ADMIN-key", ApiKeyEntry.apiKeyEntry("root", Set.of("service"), "ADMIN")));

    @ParameterizedTest
    @ValueSource(strings = {"VIEWER", "OPERATOR"})
    void configAnswers_carryNoStoredText_belowAdmin(String role) {
        var answers = admittedAnswers(role);

        assertThat(answers).as("a role below ADMIN still reads name, version and counts").isNotEmpty();
        assertThat(answers).allSatisfy(answer -> assertThat(answer).contains("\"configVersion\":7", "\"clusterName\":\"prod\"")
                                                                   .doesNotContain(NODE_CONFIG_VALUE, RESOLVED_VALUE, "tomlContent"));
    }

    /// Control: the planted values are in the stored text and reach an ADMIN, so their absence above is the role's doing.
    @Test
    void configAnswers_carryTheStoredText_forAdmin() {
        assertThat(admittedAnswers("ADMIN")).anySatisfy(answer -> assertThat(answer).contains(NODE_CONFIG_VALUE, RESOLVED_VALUE));
    }

    private static List<String> admittedAnswers(String role) {
        return ClusterConfigRoutes.clusterConfigRoutes(ClusterConfigTextPermissionTest::nodeWithStoredConfig)
                                  .routes()
                                  .filter(ClusterConfigTextPermissionTest::readsStoredConfig)
                                  .filter(route -> access(role, route).isSuccess())
                                  .map(ClusterConfigTextPermissionTest::answer)
                                  .toList();
    }

    private static boolean readsStoredConfig(Route<?> route) {
        return route.method() == HttpMethod.GET && route.name().startsWith("CLUSTER_CONFIG");
    }

    private static Result<SecurityContext> access(String role, Route<?> route) {
        var path = ManagementRoute.valueOf(route.name()).assemble(List.of()).unwrap();
        var request = HttpRequestContext.httpRequestContext(path,
                                                            "GET",
                                                            Map.of(),
                                                            Map.of("X-API-Key", List.of(role + "-key")),
                                                            new byte[0],
                                                            "mgmt");

        return VALIDATOR.context(request, SecurityPolicy.apiKeyRequired())
                        .flatMap(sc -> RoleEnforcer.enforce(sc, ManagementServerImpl.resolvePermission("GET", path)));
    }

    private static String answer(Route<?> route) {
        return route.handler()
                    .handle(mock(RequestContext.class))
                    .await()
                    .flatMap(MAPPER::writeAsString)
                    .unwrap();
    }

    @SuppressWarnings("unchecked")
    private static ManageableNode nodeWithStoredConfig() {
        KVStore<AetherKey, AetherValue> store = mock(KVStore.class);
        var node = mock(ManageableNode.class);

        when(store.get(ClusterConfigKey.CURRENT)).thenReturn(Option.some(storedConfig()));
        when(node.kvStore()).thenReturn(store);

        return node;
    }

    private static AetherValue storedConfig() {
        return ClusterConfigValue.clusterConfigValue(STORED_TEXT,
                                                     "prod",
                                                     "1.0.0",
                                                     List.of(TopologyEntry.topologyEntry("main", "core", 3)),
                                                     3,
                                                     9,
                                                     "hetzner",
                                                     7);
    }
}
