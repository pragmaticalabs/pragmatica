// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import org.pragmatica.aether.api.DynamicConfigManager;
import org.pragmatica.aether.api.OperationalEvent.ConfigChanged;
import org.pragmatica.aether.http.security.AuditLog;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConfigValue;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.config.DynamicConfigurationProvider;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.http.Headers;
import org.pragmatica.http.HttpMethod;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.QueryParams;
import org.pragmatica.http.routing.RequestContext;
import org.pragmatica.http.routing.Route;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.testlogging.LogCapture;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.http.HttpHeaders;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;


/// The node prints a configuration key in its printed form in its log, its audit record, its events and its problem
/// answers; the listeners and the overlay get the key itself.
class PrintedConfigKeyRoutesTest {
    private static final NodeId SELF = NodeId.nodeId("node-1").unwrap();
    private static final String SEGMENT = "planted-segment";
    private static final String KEY = "app-http.api-keys." + SEGMENT + ".name";
    private static final String MASKED = "app-http.api-keys.<redacted>.name";

    private final List<Object> routed = new CopyOnWriteArrayList<>();
    private final LogCapture managerLog = LogCapture.capture(DynamicConfigManager.class, Level.DEBUG, false);
    private final LogCapture auditLog = LogCapture.capture("org.pragmatica.aether.audit", Level.DEBUG, false);

    @AfterEach
    void closeCaptures() {
        auditLog.close();
        managerLog.close();
    }

    @Test
    void setAndRemove_printTheKeyMasked_inLogAuditAndEvents() {
        var manager = manager(Promise.success(List.of()));

        call(manager, ManagementRoute.CONFIG_SET, List.of(), new ConfigRoutes.SetConfigRequest(KEY, "ops", Option.none()));
        call(manager, ManagementRoute.CONFIG_SET, List.of(), new ConfigRoutes.SetConfigRequest(KEY, "ops", Option.some(SELF.id())));
        call(manager, ManagementRoute.CONFIG_DELETE, List.of(KEY), "");
        call(manager, ManagementRoute.CONFIG_NODE_DELETE, List.of(SELF.id(), KEY), "");

        assertThat(routed).hasSize(4)
                          .allSatisfy(event -> assertThat(((ConfigChanged) event).key()).isEqualTo(MASKED));
        assertMasked(managerLog, 4);
        assertMasked(auditLog, 4);
    }

    @Test
    void refusedWrites_printTheKeyMasked() {
        var manager = manager(Causes.cause("not applied").promise());

        manager.setConfig(KEY, "ops").await();
        manager.setNodeConfig(KEY, "ops", SELF).await();
        manager.removeConfig(KEY).await();
        manager.removeNodeConfig(KEY, SELF).await();

        assertMasked(managerLog, 4);
    }

    @Test
    void committedWrite_printsTheKeyMasked_andHandsTheListenersTheKeyItself() {
        var manager = manager(Promise.success(List.of()));
        var applied = new CopyOnWriteArrayList<String>();
        var key = ConfigKey.forKey(KEY);

        manager.onApplied(applied::add);
        manager.onApplied(_ -> {
            throw new IllegalStateException("listener failed");
        });
        manager.onConfigPut(new ValuePut<>(new KVCommand.Put<>(key, ConfigValue.configValue(KEY, "ops")), Option.none()));

        assertThat(manager.overrides()).containsEntry(KEY, "ops");

        manager.onConfigRemove(new ValueRemove<>(new KVCommand.Remove<>(key), Option.none()));

        assertThat(manager.overrides()).doesNotContainKey(KEY);
        assertThat(applied).containsExactly(KEY, KEY);
        assertMasked(managerLog, 4);
    }

    @Test
    void writes_logTheKey_notTheValue() {
        var manager = manager(Promise.success(List.of()));
        var key = ConfigKey.forKey("database.url");

        manager.setConfig("database.url", "planted-value").await();
        manager.setNodeConfig("database.url", "planted-value", SELF).await();
        manager.onConfigPut(new ValuePut<>(new KVCommand.Put<>(key, ConfigValue.configValue("database.url", "planted-value")), Option.none()));

        assertThat(managerLog.messages()).noneMatch(line -> line.contains("planted-value"))
                                         .filteredOn(line -> line.contains("database.url"))
                                         .hasSize(3);
    }

    @Test
    void auditedRequestPath_isPrintedMasked() {
        var path = "/api/v1/config/" + KEY;

        AuditLog.authSuccess("req-1", "ops", "DELETE", path);
        AuditLog.authFailure("req-1", "no credential", "DELETE", path);
        AuditLog.managementAccess("req-1", "ops", "DELETE", path);
        AuditLog.accessDenied("ops", "DELETE", path, "service", "admin");

        assertMasked(auditLog, 4);
    }

    @Test
    void problemAnswer_namesTheRequestPathMasked() {
        var body = new String(ProblemResponses.renderProblemBytes(HttpStatus.NOT_FOUND, "none", "/api/v1/config/" + KEY, "req-1"),
                              StandardCharsets.UTF_8);

        assertThat(body).contains("/api/v1/config/" + MASKED).doesNotContain(SEGMENT);
    }

    /// The listings hide a value when its key contains one of four words, whether or not the runtime owns the key.
    @Test
    void listings_hideTheValueOfAKeyNamedLikeASecret() {
        for (var key : List.of("database.password", "client.secret_text", "cache.key_prefix", "push.Token")) {
            assertThat(listings(Map.of(key, "planted-value"))).allSatisfy(listing -> assertThat(listing).containsOnly(Map.entry(key, "<redacted>")));
        }
    }

    /// `cloud.credentials.region_id` contains none of the four words; the runtime owns it as a secret.
    @Test
    void listings_hideTheValueOfARuntimeSecretWhateverItsName() {
        assertThat(listings(Map.of("cloud.credentials.region_id", "planted-value")))
            .allSatisfy(listing -> assertThat(listing).containsOnly(Map.entry("cloud.credentials.region_id", "<redacted>")));
    }

    @Test
    void listings_showAnOrdinaryValue_inTheOrderOfTheKeys() {
        assertThat(listings(Map.of("server.port", "8070", "database.url", "db-1", "retention.days", "7")))
            .allSatisfy(listing -> assertThat(listing).containsExactly(Map.entry("database.url", "db-1"),
                                                                       Map.entry("retention.days", "7"),
                                                                       Map.entry("server.port", "8070")));
    }

    @Test
    void listings_keepOneEntryPerKey_whenKeysPrintTheSame() {
        assertThat(listings(Map.of(KEY, "first", "app-http.api-keys.planted-segment-2.name", "second")))
            .allSatisfy(listing -> assertThat(listing).containsExactly(Map.entry(MASKED, "<redacted>"),
                                                                       Map.entry(MASKED + " (2)", "<redacted>")));
    }

    /// `GET /config` and `GET /config/overrides` over the same stored values, read as a client reads them.
    private List<Map<String, String>> listings(Map<String, String> stored) {
        var manager = manager(Promise.success(List.of()));

        stored.forEach((key, value) -> manager.onConfigPut(new ValuePut<>(new KVCommand.Put<>(ConfigKey.forKey(key),
                                                                                             ConfigValue.configValue(key, value)),
                                                                          Option.none())));

        return Stream.of(ManagementRoute.CONFIG_LIST, ManagementRoute.CONFIG_OVERRIDES)
                     .map(route -> String.valueOf(answer(manager, route, List.of(), "")))
                     .map(PrintedConfigKeyRoutesTest::parsed)
                     .toList();
    }

    private static Map<String, String> parsed(String json) {
        return JsonMapper.defaultJsonMapper()
                         .readString(json, new TypeToken<LinkedHashMap<String, String>>() {})
                         .unwrap();
    }

    private static void assertMasked(LogCapture log, int lines) {
        assertThat(log.messages()).noneMatch(line -> line.contains(SEGMENT))
                                  .filteredOn(line -> line.contains(MASKED))
                                  .hasSize(lines);
    }

    private void call(DynamicConfigManager manager, ManagementRoute which, List<String> pathParams, Object body) {
        answer(manager, which, pathParams, body);
    }

    private Object answer(DynamicConfigManager manager, ManagementRoute which, List<String> pathParams, Object body) {
        return routes(manager).filter(candidate -> candidate.name().equals(which.name()))
                              .findFirst()
                              .orElseThrow()
                              .handler()
                              .handle(new StubRequestContext(pathParams, body))
                              .await()
                              .fold(cause -> org.junit.jupiter.api.Assertions.fail(which.name() + ": " + cause.message()),
                                    value -> (Object) value);
    }

    private Stream<Route<?>> routes(DynamicConfigManager manager) {
        return ConfigRoutes.configRoutes(manager, this::recordingNode).routes();
    }

    private ManageableNode recordingNode() {
        return (ManageableNode) Proxy.newProxyInstance(ManageableNode.class.getClassLoader(),
                                                       new Class[]{ManageableNode.class},
                                                       (_, method, args) -> recordRouted(method.getName(), args));
    }

    private Object recordRouted(String method, Object[] args) {
        if (!"route".equals(method)) {
            throw new UnsupportedOperationException(method);
        }

        routed.add(args[0]);

        return null;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static DynamicConfigManager manager(Promise<List<Object>> applied) {
        var node = (ClusterNode<KVCommand<AetherKey>>) mock(ClusterNode.class);

        when(node.apply(anyList())).thenReturn((Promise) applied);

        return DynamicConfigManager.dynamicConfigManager(node,
                                                         emptyStore(),
                                                         DynamicConfigurationProvider.dynamicConfigurationProvider(ConfigurationProvider.builder().build()),
                                                         SELF);
    }

    private static KVStore<AetherKey, AetherValue> emptyStore() {
        return new KVStore<>(MessageRouter.mutable(), new Serializer() {
            @Override
            public <T> void write(ByteBuf byteBuf, T object) {}
        }, new Deserializer() {
            @Override
            public <T> T read(ByteBuf byteBuf) {
                return null;
            }
        });
    }

    private record StubRequestContext(List<String> pathParams, Object requestBody) implements RequestContext {
        @Override
        public String path() {
            return "/api/v1/config";
        }

        @Override
        public QueryParams queryParams() {
            return QueryParams.queryParams(Map.of());
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> Result<T> fromJson(TypeToken<T> literal) {
            return Result.success((T) requestBody);
        }

        @Override
        public String requestId() {
            return "req-1";
        }

        @Override
        public Route<?> route() {
            throw new UnsupportedOperationException("route");
        }

        @Override
        public HttpHeaders responseHeaders() {
            throw new UnsupportedOperationException("responseHeaders");
        }

        @Override
        public HttpMethod method() {
            throw new UnsupportedOperationException("method");
        }

        @Override
        public Headers headers() {
            throw new UnsupportedOperationException("headers");
        }

        @Override
        public byte[] body() {
            throw new UnsupportedOperationException("body");
        }
    }
}
