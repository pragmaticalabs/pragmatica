// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.util.function.Supplier;
import java.util.stream.Stream;

import org.pragmatica.aether.api.DynamicConfigManager;
import org.pragmatica.aether.api.OperationalEvent;
import org.pragmatica.aether.api.RequestOrigin;
import org.pragmatica.aether.http.security.AuditLog;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.api.ManagementApiResponses.ConfigRemovedResponse;
import org.pragmatica.aether.api.ManagementApiResponses.ConfigSetResponse;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.http.routing.Route;
import org.pragmatica.http.routing.RouteSource;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;

import static org.pragmatica.http.routing.PathParameter.aString;


public final class ConfigRoutes implements RouteSource {
    private final DynamicConfigManager configManager;
    private final Supplier<ManageableNode> nodeSupplier;

    private ConfigRoutes(DynamicConfigManager configManager, Supplier<ManageableNode> nodeSupplier) {
        this.configManager = configManager;
        this.nodeSupplier = nodeSupplier;
    }

    public static ConfigRoutes configRoutes(DynamicConfigManager configManager, Supplier<ManageableNode> nodeSupplier) {
        return new ConfigRoutes(configManager, nodeSupplier);
    }

    record SetConfigRequest(String key, String value, Option<String> nodeId) {}

    @Override
    public Stream<Route<?>> routes() {
        return Stream.of(ManagementRoutes.<Object> route(ManagementRoute.CONFIG_LIST).toJson(configManager::allConfigAsJson),
                         ManagementRoutes.<Object> route(ManagementRoute.CONFIG_OVERRIDES).toJson(configManager::overridesAsJson),
                         ManagementRoutes.<ConfigSetResponse> route(ManagementRoute.CONFIG_SET)
                                         .withBody(SetConfigRequest.class)
                                         .toJson(this::handleSetConfig),
                         ManagementRoutes.<ConfigRemovedResponse> route(ManagementRoute.CONFIG_DELETE)
                                         .withPath(aString())
                                         .to(this::handleDeleteConfig)
                                         .asJson(),
                         ManagementRoutes.<ConfigRemovedResponse> route(ManagementRoute.CONFIG_NODE_DELETE)
                                         .withPath(aString(),
                                                   aString())
                                         .to(this::handleDeleteNodeConfig)
                                         .asJson());
    }

    private Promise<ConfigSetResponse> handleSetConfig(SetConfigRequest req) {
        var origin = RequestOrigin.current();

        return validateSetRequest(req).async()
                                 .flatMap(valid -> applySetConfig(valid, origin));
    }

    private Promise<ConfigSetResponse> applySetConfig(SetConfigRequest req, RequestOrigin origin) {
        return req.nodeId()
                  .filter(id -> !id.isEmpty())
                  .fold(() -> configManager.setConfig(req.key(),
                                                      req.value())
                                           .onSuccess(_ -> auditAndEmitConfigSet(req.key(),
                                                                                 "cluster",
                                                                                 origin))
                                           .map(_ -> new ConfigSetResponse("config_set",
                                                                           req.key(),
                                                                           req.value())),
                        nodeIdStr -> RequestParse.asRequest(NodeId.nodeId(nodeIdStr))
                                                 .async()
                                                 .flatMap(nodeId -> configManager.setNodeConfig(req.key(),
                                                                                                req.value(),
                                                                                                nodeId)
                                                                                 .onSuccess(_ -> auditAndEmitConfigSet(req.key(),
                                                                                                                       "node:" + nodeIdStr,
                                                                                                                       origin))
                                                                                 .map(_ -> new ConfigSetResponse("config_set",
                                                                                                                 req.key(),
                                                                                                                 req.value()))));
    }

    private Result<SetConfigRequest> validateSetRequest(SetConfigRequest req) {
        if (req.key() == null || req.key().isEmpty()) {
            return ConfigError.MISSING_FIELDS.result();
        }

        if (req.value() == null || req.value().isEmpty()) {
            return ConfigError.MISSING_FIELDS.result();
        }

        return Result.success(req);
    }

    private Promise<ConfigRemovedResponse> handleDeleteConfig(String key) {
        if (key.isEmpty()) {
            return ConfigError.KEY_REQUIRED.promise();
        }

        var origin = RequestOrigin.current();

        return configManager.removeConfig(key)
                            .onSuccess(_ -> auditAndEmitConfigRemove(key, "cluster", origin))
                            .map(_ -> new ConfigRemovedResponse("config_removed", key));
    }

    private Promise<ConfigRemovedResponse> handleDeleteNodeConfig(String nodeIdStr, String key) {
        if (nodeIdStr.isEmpty() || key.isEmpty()) {
            return ConfigError.KEY_REQUIRED.promise();
        }

        var origin = RequestOrigin.current();

        return RequestParse.asRequest(NodeId.nodeId(nodeIdStr))
                           .async()
                           .flatMap(nodeId -> configManager.removeNodeConfig(key, nodeId)
                                                           .onSuccess(_ -> auditAndEmitConfigRemove(key,
                                                                                                    "node:" + nodeIdStr,
                                                                                                    origin))
                                                           .map(_ -> new ConfigRemovedResponse("config_removed", key)));
    }

    private void auditAndEmitConfigSet(String key, String scope, RequestOrigin origin) {
        AuditLog.configSet(key, scope);
        nodeSupplier.get().route(OperationalEvent.ConfigChanged.configChanged(key, scope, "set", origin));
    }

    private void auditAndEmitConfigRemove(String key, String scope, RequestOrigin origin) {
        AuditLog.configRemoved(key, scope);
        nodeSupplier.get().route(OperationalEvent.ConfigChanged.configChanged(key, scope, "remove", origin));
    }

    /// #954: every constant is a request the caller got wrong, so each answers 400 instead of the 500 an untyped
    /// cause is resolved to.
    private enum ConfigError implements Cause, HttpStatusAware {
        MISSING_FIELDS("Missing key or value field"),
        KEY_REQUIRED("Config key required");
        private final String message;
        ConfigError(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.BAD_REQUEST;
        }
    }
}
