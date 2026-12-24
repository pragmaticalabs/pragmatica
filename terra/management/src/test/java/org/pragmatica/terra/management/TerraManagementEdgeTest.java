// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.terra.management;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.pragmatica.http.server.HttpServerConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #3867: configuration the server cannot act on is refused, and the edges of the actuator surface.
class TerraManagementEdgeTest {
    private static final String KEY = "management-key-0123456789abcdef";
    private static final String INCLUDE = "management.endpoints.web.exposure.include";
    private static final String EXCLUDE = "management.endpoints.web.exposure.exclude";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void terraManagement_unknownEndpointId_refusedNamingTheKeyAndId() {
        assertThat(refusal(Map.of(INCLUDE, "health,helth"))).contains(INCLUDE, "helth");
        assertThat(refusal(Map.of(INCLUDE, "*", EXCLUDE, "helth"))).contains(EXCLUDE, "helth");
        assertThat(refusal(Map.of("management.endpoint.helth.enabled", "false"))).contains("management.endpoint.helth.enabled");
    }

    /// Without a metrics provider `metrics` cannot be served, so including it or switching it on is refused;
    /// excluding or disabling it asks for what the server already does.
    @Test
    void terraManagement_unservedBuiltInEndpoint_refusedWhenIncludedOrSwitchedOn() {
        assertThat(refusal(Map.of(INCLUDE, "health,metrics"))).contains(INCLUDE, "metrics");
        assertThat(refusal(Map.of(INCLUDE, "*", EXCLUDE, "metrics,prometheus"))).isEqualTo("accepted");
        assertThat(refusal(Map.of("management.endpoint.prometheus.enabled", "false"))).isEqualTo("accepted");
        assertThat(refusal(Map.of(INCLUDE, "health,info"))).isEqualTo("accepted");
        for (var id : List.of("metrics", "prometheus")) {
            var key = "management.endpoint." + id + ".enabled";

            assertThat(refusal(Map.of(key, "true"))).as(id).contains(key, "not served");
        }
        assertThat(refusal(Map.of("management.endpoint.info.enabled", "true"))).isEqualTo("accepted");
    }

    @Test
    void managementConfig_portOutOfRange_refusedNamingTheKey() {
        var key = "management.server.port";

        assertThat(parseRefusal(Map.of(key, "65536"))).contains(key, "65536");
        assertThat(parseRefusal(Map.of(key, "-2"))).contains(key);
        assertThat(parseRefusal(Map.of(key, "65535"))).isEqualTo("accepted");
    }

    @Test
    void managementConfig_infoKeyBothValueAndParent_refused() {
        var settings = Map.of("management.info.env.enabled", "true", "info.app", "demo", "info.app.name", "demo");

        assertThat(parseRefusal(settings)).contains("both a value and a parent", "info.app.name");
    }

    @Test
    void request_infoSelectorAndEmptyPathSegments_answer404() throws Exception {
        try (var host = TerraManagementHttpTest.Host.start(Map.of(INCLUDE, "health,info"), Map.of())) {
            assertThat(host.get("/actuator/info").statusCode()).isEqualTo(200);
            assertThat(host.get("/actuator/info/build").statusCode()).isEqualTo(404);
            assertThat(host.get("/actuator//health").statusCode()).isEqualTo(404);
            assertThat(host.get("/actuator/health/").statusCode()).isEqualTo(404);
        }
    }

    /// The standard endpoints answer 404 to an empty selector by themselves, so only an endpoint that answers 200 to
    /// every selector shows that the server refuses empty path segments.
    @Test
    void request_emptyPathSegments_answer404BeforeTheEndpointIsAsked() throws Exception {
        var echo = ManagementEndpoint.managementEndpoint("echo",
                                                         false,
                                                         Option.some("{name}"),
                                                         _ -> Promise.success(new ManagementEndpoint.Reply.Empty(200)));
        var config = ManagementConfig.managementConfig(Map.of(INCLUDE, "echo")).unwrap();
        var management = TerraManagement.terraManagement(config, List.of(echo)).unwrap();

        try (var host = TerraManagementHttpTest.Host.start(management)) {
            assertThat(host.get("/actuator/echo").statusCode()).isEqualTo(200);
            assertThat(host.get("/actuator/echo/a/b").statusCode()).isEqualTo(200);
            assertThat(host.get("/actuator/echo/").statusCode()).isEqualTo(404);
            assertThat(host.get("/actuator/echo//a").statusCode()).isEqualTo(404);
            assertThat(host.get("/actuator/echo/a/").statusCode()).isEqualTo(404);
        }
    }

    @Test
    void discovery_servedWithTrailingSlash_marksTemplatedLinks() throws Exception {
        try (var host = TerraManagementHttpTest.Host.start(Map.of(INCLUDE, "*"), Map.of())) {
            var response = host.get("/actuator/", "X-API-Key", KEY);
            var links = json(response).get("_links");

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(links.at("/metrics-requiredMetricName/templated").asBoolean()).isTrue();
            assertThat(links.at("/metrics/templated").asBoolean()).isFalse();
            assertThat(links.at("/self/templated").asBoolean()).isFalse();
        }
    }

    @Test
    void sensitiveEndpoint_refusal_carriesAProblemBody() throws Exception {
        try (var host = TerraManagementHttpTest.Host.start(Map.of(INCLUDE, "*"), Map.of())) {
            var response = host.get("/actuator/metrics");
            var body = json(response);

            assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("application/problem+json");
            assertThat(body.get("status").asInt()).isEqualTo(401);
            assertThat(body.get("detail").asString()).isNotBlank();
        }
    }

    @Test
    void terraManagement_duplicateEndpointIds_refused() {
        var endpoint = InfoEndpoint.infoEndpoint(Map.of(), Map.of());
        var config = ManagementConfig.managementConfig(Map.of()).unwrap();

        assertThat(message(TerraManagement.terraManagement(config, List.of(endpoint, endpoint)))).contains("unique");
    }

    @Test
    void metrics_tagFilterWithoutAName_answers400() {
        var registry = new SimpleMeterRegistry();

        registry.counter("requests", "route", "a");
        assertThat(status(describe(registry, "requests", ":a"))).isEqualTo(400);
        assertThat(status(describe(registry, "requests", "route"))).isEqualTo(400);
        assertThat(status(describe(registry, "requests", "route:a"))).isEqualTo(200);
    }

    @Test
    void metrics_maxStatistic_isTheMaximumAcrossMeters_notTheSum() {
        var registry = new SimpleMeterRegistry();

        registry.timer("latency", "route", "a").record(Duration.ofSeconds(1));
        registry.timer("latency", "route", "b").record(Duration.ofSeconds(3));
        var body = JSON.valueToTree(((ManagementEndpoint.Reply.Json) describe(registry, "latency")).body());

        assertThat(body.at("/measurements/0/statistic").asString()).isEqualTo("COUNT");
        assertThat(body.at("/measurements/0/value").asDouble()).isEqualTo(2.0);
        assertThat(body.at("/measurements/2/statistic").asString()).isEqualTo("MAX");
        assertThat(body.at("/measurements/2/value").asDouble()).isEqualTo(3.0);
    }

    @Test
    void metrics_names_areSorted() {
        var registry = new SimpleMeterRegistry();
        var names = List.of("h", "c", "f", "a", "g", "b", "e", "d");

        names.forEach(name -> registry.counter(name));
        var reply = (ManagementEndpoint.Reply.Json) call(registry, List.of(), Map.of());

        assertThat(reply.body()).isEqualTo(Map.of("names", List.of("a", "b", "c", "d", "e", "f", "g", "h")));
    }

    @Test
    void negotiate_invalidQualityValue_matchesNothing() {
        var v3 = TerraManagement.ACTUATOR_V3;

        for (var quality : List.of("2", "1.5", "0.0001", "abc", "", ".", " 0.5")) {
            var range = "application/json;q=" + quality;

            assertThat(TerraManagement.negotiate(Option.some(range))).as(range).isEqualTo(Option.none());
            assertThat(TerraManagement.negotiate(Option.some(range + ", " + v3 + ";q=0.1"))).as(range)
                      .isEqualTo(Option.some(v3));
        }
    }

    @Test
    void negotiate_upperCaseQualityName_isRead() {
        var v3 = TerraManagement.ACTUATOR_V3;

        assertThat(TerraManagement.negotiate(Option.some("*/*;Q=0"))).isEqualTo(Option.none());
        assertThat(TerraManagement.negotiate(Option.some(v3 + ";Q=0.1, application/json;Q=0.5")))
            .isEqualTo(Option.some("application/json"));
    }

    /// `.2` is outside the RFC 9110 grammar, but older Java HTTP clients send it and it names one value only.
    @Test
    void negotiate_qualityWithoutLeadingZero_isRead() {
        var v3 = TerraManagement.ACTUATOR_V3;

        assertThat(TerraManagement.negotiate(Option.some("text/html, *; q=.2, */*; q=.2"))).isEqualTo(Option.some(v3));
        assertThat(TerraManagement.negotiate(Option.some(v3 + ";q=.1, application/json;q=.5")))
            .isEqualTo(Option.some("application/json"));
    }

    /// The base path `/` (or `""`) takes every path, so it cannot share the slice listener.
    @Test
    void mount_rootBasePath_requiresAListenerOfItsOwn() {
        var application = HttpServerConfig.httpServerConfig("terra-app", 8080);

        for (var root : List.of("", "/")) {
            var shared = Map.of("management.endpoints.web.base-path", root);
            var separate = Map.of("management.endpoints.web.base-path", root, "management.server.port", "9090");

            assertThat(message(manage(shared).flatMap(management -> management.mount(application)))).contains("requires its own listener");
            assertThat(message(manage(separate).flatMap(management -> management.mount(application)))).isEqualTo("accepted");
        }
    }

    private static Result<TerraManagement> manage(Map<String, String> settings) {
        return ManagementConfig.managementConfig(settings).flatMap(config -> TerraManagement.terraManagement(config,
                                                                                                             Map.of(),
                                                                                                             Map.of(),
                                                                                                             Option.empty()));
    }

    private static String refusal(Map<String, String> settings) {
        return message(manage(settings));
    }

    private static String parseRefusal(Map<String, String> settings) {
        return message(ManagementConfig.managementConfig(settings));
    }

    private static String message(Result<?> result) {
        return result.fold(cause -> cause.message(), _ -> "accepted");
    }

    private static ManagementEndpoint.Reply describe(SimpleMeterRegistry registry, String name, String... filters) {
        return call(registry,
                    List.of(name),
                    Map.of("tag", List.of(filters)));
    }

    private static ManagementEndpoint.Reply call(SimpleMeterRegistry registry,
                                                 List<String> selectors,
                                                 Map<String, List<String>> query) {
        var metrics = ManagementMetrics.managementMetrics(registry, Option::empty);

        return MetricsEndpoint.metricsEndpoint(metrics)
                              .handler()
                              .apply(ManagementEndpoint.Call.call(selectors, query, true, true))
                              .await(timeSpan(5).seconds())
                              .unwrap();
    }

    private static int status(ManagementEndpoint.Reply reply) {
        return switch (reply) {
            case ManagementEndpoint.Reply.Empty(var status) -> status;
            case ManagementEndpoint.Reply.Text(var status, var _, var _) -> status;
            case ManagementEndpoint.Reply.Json(var status, var _) -> status;
        };
    }

    private static JsonNode json(HttpResponse<String> response) throws Exception {
        return JSON.readTree(response.body());
    }
}
