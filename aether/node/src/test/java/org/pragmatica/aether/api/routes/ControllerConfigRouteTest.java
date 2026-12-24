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
import org.pragmatica.http.HttpError;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.routing.RequestContext;
import org.pragmatica.http.routing.Route;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.type.TypeToken;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/// #4056 (C-4056-2): `POST /controller/config` accepts only fields the control loop reads, and the four it does not read
/// (`cpuScaleUpThreshold`, `cpuScaleDownThreshold`, `callRateScaleUpThreshold`, `evaluationIntervalMs`) are refused with a 400 naming
/// the field and the scaling setting to use instead; `GET /controller/status` reports the interval the control loop is scheduled
/// with (the scaling evaluation interval), not the unread `ControllerConfig.evaluationInterval`.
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

    @ParameterizedTest
    @CsvSource({"cpuScaleUpThreshold,0.9,scalingConfig.scaleUpThreshold",
                "cpuScaleDownThreshold,0.1,scalingConfig.scaleDownThreshold",
                "callRateScaleUpThreshold,500,scalingConfig.weights",
                "evaluationIntervalMs,2500,scalingConfig.evaluationInterval"})
    void update_namingAnUnreadField_refusedBadRequest_namingTheFieldAndTheSettingToUse(String field,
                                                                                         String value,
                                                                                         String setting) {
        var outcome = post("{\"" + field + "\":" + value + "}");

        assertThat(outcome.isFailure()).as(field + " is not read by the control loop").isTrue();
        outcome.onFailure(cause -> assertRefusal(cause, field, setting));
        assertThat(loopConfig.get()).as("a refused request changes nothing").isSameAs(live);
    }

    @Test
    void update_namingSeveralUnreadFields_refusalNamesEachOfThem() {
        var outcome = post("{\"cpuScaleUpThreshold\":0.9,\"evaluationIntervalMs\":2500}");

        outcome.onFailure(cause -> assertThat(cause.message()).contains("cpuScaleUpThreshold").contains("evaluationIntervalMs"));
        assertThat(outcome.isFailure()).isTrue();
    }

    @Test
    void update_namingNothing_changesNothingAndSaysSo() {
        var response = post("{}").unwrap();

        assertThat(response.status()).isEqualTo("unchanged");
        assertThat(response.config()).isEqualTo(live);
        assertThat(loopConfig.get()).isSameAs(live);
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

    private static void assertRefusal(Cause cause, String field, String setting) {
        assertThat(cause).isInstanceOfSatisfying(HttpError.class,
                                                 error -> assertThat(error.status()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThat(cause.message()).contains(field).contains(setting);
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
