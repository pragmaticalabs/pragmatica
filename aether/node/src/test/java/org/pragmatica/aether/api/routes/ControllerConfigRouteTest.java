// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import org.pragmatica.aether.api.ManagementApiResponses.ControllerConfigUpdatedResponse;
import org.pragmatica.aether.api.ManagementApiResponses.ControllerStatusResponse;
import org.pragmatica.aether.controller.ControlLoop;
import org.pragmatica.aether.controller.ControllerConfig;
import org.pragmatica.aether.controller.ScalingConfig;
import org.pragmatica.aether.controller.ScalingMetric;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.http.routing.RequestContext;
import org.pragmatica.http.routing.Route;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.type.TypeToken;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #4056 part 1: `POST /controller/config` changes exactly the fields the request names and every other field of the
/// live configuration, including the three the request cannot carry, keeps its live value; `GET /controller/status`
/// reports the interval the control loop is scheduled with (the scaling evaluation interval), not the unread
/// `ControllerConfig.evaluationInterval`.
class ControllerConfigRouteTest {
    private static final JsonMapper MAPPER = JsonMapper.defaultJsonMapper();
    private static final long WARM_UP_MS = 45_000L;
    private static final long COOLDOWN_MS = 22_000L;
    private static final long LOOP_INTERVAL_MS = 3_000L;

    private final ScalingConfig liveScaling = ScalingConfig.scalingConfig(7,
                                                                          LOOP_INTERVAL_MS,
                                                                          2.5,
                                                                          0.25,
                                                                          Map.of(ScalingMetric.ACTIVE_INVOCATIONS, 1.0),
                                                                          0.3)
                                                           .unwrap();
    private final ControllerConfig live = ControllerConfig.controllerConfig(0.8,
                                                                           0.2,
                                                                           2000,
                                                                           1000,
                                                                           WARM_UP_MS,
                                                                           COOLDOWN_MS,
                                                                           liveScaling)
                                                          .unwrap();
    private final AtomicReference<ControllerConfig> loopConfig = new AtomicReference<>(live);

    @Test
    void update_namingOneThreshold_keepsWarmUpCooldownAndScalingConfig() {
        var response = post("{\"cpuScaleUpThreshold\":0.9}").unwrap();
        var updated = loopConfig.get();

        assertThat(response.status()).isEqualTo("updated");
        assertThat(updated.cpuScaleUpThreshold()).isEqualTo(0.9);
        assertThat(updated.warmUpPeriod()
                          .millis()).as("warmUpPeriod keeps its live value").isEqualTo(WARM_UP_MS);
        assertThat(updated.sliceCooldown()
                          .millis()).as("sliceCooldown keeps its live value").isEqualTo(COOLDOWN_MS);
        assertThat(updated.scalingConfig()).as("scalingConfig keeps its live value").isEqualTo(liveScaling);
    }

    @Test
    void update_namingOneThreshold_leavesTheOtherNamedFieldsAtTheirLiveValues() {
        post("{\"cpuScaleUpThreshold\":0.9}").unwrap();

        var updated = loopConfig.get();

        assertThat(updated.cpuScaleDownThreshold()).isEqualTo(live.cpuScaleDownThreshold());
        assertThat(updated.callRateScaleUpThreshold()).isEqualTo(live.callRateScaleUpThreshold());
        assertThat(updated.evaluationInterval()).isEqualTo(live.evaluationInterval());
    }

    @Test
    void update_namingEveryAcceptedField_stillKeepsWarmUpCooldownAndScalingConfig() {
        post("{\"cpuScaleUpThreshold\":0.7,\"cpuScaleDownThreshold\":0.1,\"callRateScaleUpThreshold\":500,\"evaluationIntervalMs\":2500}").unwrap();

        var updated = loopConfig.get();

        assertThat(updated.cpuScaleUpThreshold()).isEqualTo(0.7);
        assertThat(updated.cpuScaleDownThreshold()).isEqualTo(0.1);
        assertThat(updated.callRateScaleUpThreshold()).isEqualTo(500.0);
        assertThat(updated.evaluationInterval()
                          .millis()).isEqualTo(2500L);
        assertThat(updated.warmUpPeriod()
                          .millis()).isEqualTo(WARM_UP_MS);
        assertThat(updated.sliceCooldown()
                          .millis()).isEqualTo(COOLDOWN_MS);
        assertThat(updated.scalingConfig()).isEqualTo(liveScaling);
    }

    @Test
    void update_echoesTheConfigurationItApplied() {
        var response = post("{\"cpuScaleUpThreshold\":0.9}").unwrap();

        assertThat(response.config()).isEqualTo(loopConfig.get());
    }

    @Test
    void status_reportsTheIntervalTheLoopIsScheduledWith() {
        var status = (ControllerStatusResponse) route(ManagementRoute.CONTROLLER_STATUS).handler()
                                                                                         .handle(requestWith(""))
                                                                                         .await()
                                                                                         .unwrap();

        assertThat(status.evaluationIntervalMs()).as("the scaling evaluation interval is the loop's interval")
                                                 .isEqualTo(LOOP_INTERVAL_MS);
        assertThat(status.evaluationIntervalMs()).isNotEqualTo(live.evaluationInterval()
                                                                   .millis());
    }

    private Result<ControllerConfigUpdatedResponse> post(String body) {
        return route(ManagementRoute.CONTROLLER_CONFIG_SET).handler()
                                                           .handle(requestWith(body))
                                                           .await()
                                                           .map(ControllerConfigUpdatedResponse.class::cast);
    }

    private Route<?> route(ManagementRoute management) {
        return ControllerRoutes.controllerRoutes(this::node)
                               .routes()
                               .filter(route -> route.name()
                                                     .equals(management.name()))
                               .findFirst()
                               .orElseThrow();
    }

    private ManageableNode node() {
        var loop = (ControlLoop) Proxy.newProxyInstance(ControlLoop.class.getClassLoader(),
                                                        new Class[]{ControlLoop.class},
                                                        (_, method, args) -> switch (method.getName()) {
                                                            case "configuration" -> loopConfig.get();
                                                            case "updateConfiguration" -> store(args);
                                                            default -> throw new UnsupportedOperationException(method.getName());
                                                        });

        return (ManageableNode) Proxy.newProxyInstance(ManageableNode.class.getClassLoader(),
                                                       new Class[]{ManageableNode.class},
                                                       (_, method, _) -> switch (method.getName()) {
                                                           case "controlLoop" -> loop;
                                                           default -> throw new UnsupportedOperationException(method.getName());
                                                       });
    }

    private Object store(Object[] args) {
        loopConfig.set((ControllerConfig) args[0]);
        return null;
    }

    private static RequestContext requestWith(String body) {
        InvocationHandler handler = (proxy, method, args) -> switch (method.getName()) {
            case "body" -> body.getBytes(StandardCharsets.UTF_8);
            case "fromJson" -> MAPPER.readString(body, (TypeToken<?>) args[0]);
            default -> InvocationHandler.invokeDefault(proxy, method, args);
        };

        return (RequestContext) Proxy.newProxyInstance(RequestContext.class.getClassLoader(),
                                                       new Class[]{RequestContext.class},
                                                       handler);
    }
}
