// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.lang.reflect.Proxy;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import org.pragmatica.aether.api.ManagementApiResponses.ComponentHealth;
import org.pragmatica.aether.api.ManagementApiResponses.ReadinessResponse;
import org.pragmatica.aether.api.routes.StatusRoutes;
import org.pragmatica.aether.deployment.membership.ntt.QuorumLossSnapshot;
import org.pragmatica.aether.http.AppHttpServer;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.node.lifecycle.NodeLifecycle;
import org.pragmatica.aether.resource.HealthRequirement;
import org.pragmatica.aether.resource.ProvisionedResource;
import org.pragmatica.aether.resource.ResourceHealth;
import org.pragmatica.aether.resource.ResourceHealthMonitor;
import org.pragmatica.aether.resource.ResourceHolder;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #3943: what `/health/ready` answers while a resource of the node does not. The resources are fakes; the monitor, the
/// response and the status rule of the probe are the ones a node runs.
class ResourceReadinessTest {
    private static final NodeId SELF = NodeId.nodeId("node-1").unwrap();
    private static final String HOST = "db-7.internal.example";

    private static final ResourceHealth DEAD = ResourceHealth.Unhealthy.unhealthy(Causes.cause("cannot connect to " + HOST));

    private static final ResourceHealth ALIVE = ResourceHealth.Healthy.healthy();

    private volatile List<ProvisionedResource> open = List.of();
    private volatile ResourceHealth answer = ALIVE;

    private final ResourceHealthMonitor monitor = ResourceHealthMonitor.resourceHealthMonitor(() -> open,
                                                                                              (_, _) -> Unit.unit(),
                                                                                              Clock.systemUTC());

    private final StatusRoutes routes = readyRoutes();

    @Test
    void readiness_noOpenResources_isUp() {
        assertThat(resources().status()).isEqualTo("UP");
        assertThat(httpStatus()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void readiness_warnResourceUnhealthy_isDegradedAndAnswers200() {
        open = List.of(resource("database.audit", HealthRequirement.WARN));
        answer = DEAD;
        ticks(ResourceHealthMonitor.FAILURES_TO_UNHEALTHY);
        assertThat(resources().status()).isEqualTo("DEGRADED");
        assertThat(resources().detail()).contains("database.audit (sql, warn): UNHEALTHY since ");
        assertThat(response().ready()).isTrue();
        assertThat(httpStatus()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void readiness_requiredResourceUnhealthy_answers503UntilHealthyAgain() {
        open = List.of(resource("database.main", HealthRequirement.REQUIRED));
        answer = DEAD;
        ticks(ResourceHealthMonitor.FAILURES_TO_UNHEALTHY - 1);
        assertThat(httpStatus()).isEqualTo(HttpStatus.OK);
        ticks(1);
        assertThat(resources().status()).isEqualTo("DOWN");
        assertThat(resources().detail()).contains("database.main (sql, required): UNHEALTHY since ");
        assertThat(response().ready()).isFalse();
        assertThat(httpStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        answer = ALIVE;
        ticks(1);
        assertThat(resources().status()).isEqualTo("UP");
        assertThat(response().ready()).isTrue();
        assertThat(httpStatus()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void readiness_requiredResourceHealthyBesideUnhealthyWarn_answers200() {
        open = List.of(resource("database.audit", HealthRequirement.WARN),
                       ProvisionedResource.provisionedResource("database.main",
                                                               "sql",
                                                               List.of(holder("database.main",
                                                                              HealthRequirement.REQUIRED)),
                                                               () -> Promise.success(ALIVE)));
        answer = DEAD;
        ticks(ResourceHealthMonitor.FAILURES_TO_UNHEALTHY);
        assertThat(resources().status()).isEqualTo("DEGRADED");
        assertThat(httpStatus()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void readiness_resourceReleasedWhileUnhealthy_answers200() {
        open = List.of(resource("database.main", HealthRequirement.REQUIRED));
        answer = DEAD;
        ticks(ResourceHealthMonitor.FAILURES_TO_UNHEALTHY);
        assertThat(httpStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        open = List.of();
        assertThat(resources().status()).isEqualTo("UP");
        assertThat(httpStatus()).isEqualTo(HttpStatus.OK);
    }

    /// The probe answers without authentication, and a cause can name hosts and users.
    @Test
    void readiness_unhealthyResource_neverShowsTheCause() {
        open = List.of(resource("database.main", HealthRequirement.REQUIRED));
        answer = DEAD;
        ticks(ResourceHealthMonitor.FAILURES_TO_UNHEALTHY);
        assertThat(monitor.snapshot().getFirst().cause().isPresent()).as("the monitor holds the cause the body must not show")
                  .isTrue();
        assertThat(JsonMapper.defaultJsonMapper().writeAsString(response()).unwrap()).contains("database.main")
                  .doesNotContain(HOST)
                  .doesNotContain("cannot connect");
    }

    private void ticks(int count) {
        IntStream.range(0, count).forEach(_ -> monitor.tick());
    }

    private ReadinessResponse response() {
        return routes.buildReadinessResponse();
    }

    private HttpStatus httpStatus() {
        return ManagementServerImpl.probeHttpStatus(response().status());
    }

    private ComponentHealth resources() {
        return response().components()
                       .stream()
                       .filter(component -> "resources".equals(component.name()))
                       .findFirst()
                       .orElseThrow();
    }

    private ProvisionedResource resource(String section, HealthRequirement requirement) {
        return ProvisionedResource.provisionedResource(section,
                                                       "sql",
                                                       List.of(holder(section, requirement)),
                                                       () -> Promise.success(answer));
    }

    private static ResourceHolder holder(String section, HealthRequirement requirement) {
        return ResourceHolder.resourceHolder("org.example:orders:1.0.0", section, requirement);
    }

    private StatusRoutes readyRoutes() {
        var lifecycle = NodeLifecycle.nodeLifecycle();

        lifecycle.subsystemsReady();
        lifecycle.signalReady();

        return StatusRoutes.statusRoutes(() -> stubNode(lifecycle), ResourceReadinessTest::stubAppHttpServer);
    }

    private ManageableNode stubNode(NodeLifecycle lifecycle) {
        return (ManageableNode) Proxy.newProxyInstance(ManageableNode.class.getClassLoader(),
                                                       new Class[]{ManageableNode.class},
                                                       (_, method, _) -> switch (method.getName()) {
                                                           case "self" -> SELF;
                                                           case "nodeLifecycle" -> lifecycle;
                                                           case "isReady" -> true;
                                                           case "quorumLossSnapshot" -> Option.some(new QuorumLossSnapshot(1,
                                                                                                                           1,
                                                                                                                           false,
                                                                                                                           false));
                                                           case "storageSetups" -> Map.of();
                                                           case "resourceHealth" -> monitor.snapshot();
                                                           case "dhtNode" -> Option.none();
                                                           default -> throw new UnsupportedOperationException("Not stubbed in test proxy: " + method.getName());
                                                       });
    }

    private static AppHttpServer stubAppHttpServer() {
        return (AppHttpServer) Proxy.newProxyInstance(AppHttpServer.class.getClassLoader(),
                                                      new Class[]{AppHttpServer.class},
                                                      (_, method, _) -> switch (method.getName()) {
                                                          case "isRouteReady" -> true;
                                                          default -> throw new UnsupportedOperationException("Not stubbed in test proxy: " + method.getName());
                                                      });
    }
}
