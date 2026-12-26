// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.http.adapter;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.http.handler.HttpRequestContext;
import org.pragmatica.aether.http.handler.HttpResponseData;
import org.pragmatica.http.CommonContentType;
import org.pragmatica.http.HttpError;
import org.pragmatica.http.HttpMethod;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.routing.Route;
import org.pragmatica.http.routing.RouteSource;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.testlogging.LogCapture;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// #2101: a failure wrapper keeps its origin chain (JBCT M7). The chain is for the server log; no client-facing error
/// body contains anything below the top cause's message -- on the normal problem path and on the fallback taken when
/// the problem body cannot be serialized.
class SliceRouterCauseChainLeakTest {
    private static final String SENTINEL = "SENTINEL-origin-detail";
    private static final String TOP = "top-level-failure";

    record Wrapped(String message, Cause origin) implements Cause {
        @Override
        public Option<Cause> source() {
            return Option.some(origin);
        }
    }

    private static final ErrorMapper GENERATED_STYLE_MAPPER = cause -> switch (cause) {
        case HttpError he -> he;
        default -> HttpError.httpError(HttpStatus.INTERNAL_SERVER_ERROR, cause);
    };

    private LogCapture capture;

    @BeforeEach
    void attach() {
        capture = LogCapture.capture(SliceRouter.class, Level.WARN, true);
    }

    @AfterEach
    void detach() {
        capture.close();
    }

    private static JsonMapper failingSerializer() {
        var real = JsonMapper.defaultJsonMapper();

        return (JsonMapper) Proxy.newProxyInstance(JsonMapper.class.getClassLoader(),
                                                   new Class[]{JsonMapper.class},
                                                   (self, method, args) -> {
                                                       if (method.getName().equals("writeAsBytes")) {
                                                           return Result.failure(Causes.cause("serializer down"));
                                                       }
                                                       // The HTTP codec derives its mapper with clientFacing().requestReading(); it must still be this failing one.
                                                       if (method.getName().equals("clientFacing") || method.getName().equals("requestReading")) {
                                                           return self;
                                                       }
                                                       return method.invoke(real, args);
                                                   });
    }

    private HttpResponseData respond(JsonMapper mapper) {
        return respond(mapper, new Wrapped(TOP, Causes.cause(SENTINEL)));
    }

    private HttpResponseData respond(JsonMapper mapper, Cause failure) {
        Route<String> route = Route.route(HttpMethod.GET,
                                          "/boom",
                                          ctx -> failure.<String> promise(),
                                          CommonContentType.APPLICATION_JSON,
                                          List.of(),
                                          "boom");
        RouteSource source = () -> Stream.of(route);
        var request = HttpRequestContext.httpRequestContext("/boom", "GET", Map.of(), Map.of(), "req_2101");

        return SliceRouter.sliceRouter(source, GENERATED_STYLE_MAPPER, mapper).handle(request).await().unwrap();
    }

    private static String body(HttpResponseData response) {
        return new String(response.body(), StandardCharsets.UTF_8);
    }

    private String serverLog() {
        return String.join("\n", capture.messages());
    }

    @Test
    void serializationFallback_omitsOriginChainFromClientBody_andLogsIt() {
        var response = respond(failingSerializer());

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(body(response)).doesNotContain(SENTINEL);
        assertThat(serverLog()).contains(SENTINEL);
    }

    @Test
    void problemBody_omitsOriginChain_andSliceErrorLogCarriesIt() {
        var response = respond(JsonMapper.defaultJsonMapper());

        assertThat(body(response)).contains(TOP).doesNotContain(SENTINEL);
        assertThat(serverLog()).contains("req_2101").contains(TOP).contains(SENTINEL);
    }

    /// A chain of three-plus links with an [HttpError] in the middle, each link carrying its own sentinel. The origin
    /// of the outer error is itself an [HttpError], so a detail built from the origin's `message()` walks the chain.
    private static HttpError nestedChain() {
        var plain = Causes.cause("S3-plain-deep");
        var mid = new Wrapped("S2-mid", plain);
        var inner = HttpError.httpError(HttpStatus.CONFLICT, new Wrapped("S1-top", mid));

        return HttpError.httpError(HttpStatus.BAD_GATEWAY, inner);
    }

    @Test
    void nestedHttpErrorOrigin_control_chainWalkerSeesEverySentinel() {
        assertThat(nestedChain().message()).contains("S1-top", "S2-mid", "S3-plain-deep");
    }

    @Test
    void nestedHttpErrorOrigin_problemBodyKeepsTopCauseOnly() {
        var response = respond(JsonMapper.defaultJsonMapper(), nestedChain());

        assertThat(response.statusCode()).isEqualTo(502);
        assertThat(body(response)).contains("S1-top").doesNotContain("S2-mid").doesNotContain("S3-plain-deep");
    }

    @Test
    void nestedHttpErrorOrigin_serverLogCarriesEveryLinkInOrder() {
        respond(JsonMapper.defaultJsonMapper(), nestedChain());

        assertThat(serverLog()).contains("(cause chain: Bad Gateway <- Conflict <- S1-top <- S2-mid <- S3-plain-deep)");
    }

    private static final String THROWN = "SENTINEL-3723-route-throwable";

    /// #3723: a route that fails with a caught throwable answers 500 with the fixed text; the trace is in the server log.
    @Test
    void throwableFailure_clientBodyIsFixedText_andServerLogCarriesTheTrace() {
        var response = respond(JsonMapper.defaultJsonMapper(), Causes.fromThrowable(new IllegalStateException(THROWN)));

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(body(response)).contains("Internal error")
                                  .doesNotContain(THROWN)
                                  .doesNotContain("IllegalStateException")
                                  .doesNotContain("at java")
                                  .doesNotContain("\\tat ")
                                  .doesNotContain("\tat ");
        assertThat(serverLog()).contains(THROWN).contains("\tat ").contains("req_2101");
    }

    /// #3723: the serializer's cause of a SUCCESS response is the only record of why it was not written; it is logged WARN
    /// with the requestId and the chain, and the client body says only "Serialization failed".
    @Test
    void successSerializationFailure_isLoggedWithRequestId_andClientBodyStaysGeneric() {
        Route<String> route = Route.route(HttpMethod.GET,
                                          "/ok",
                                          ctx -> Promise.success("fine"),
                                          CommonContentType.APPLICATION_JSON,
                                          List.of(),
                                          "ok");
        RouteSource source = () -> Stream.of(route);
        var request = HttpRequestContext.httpRequestContext("/ok", "GET", Map.of(), Map.of(), "req_3723");
        var response = SliceRouter.sliceRouter(source, GENERATED_STYLE_MAPPER, failingSerializer()).handle(request).await().unwrap();

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(body(response)).contains("Serialization failed").doesNotContain("serializer down");
        assertThat(serverLog()).contains("req_3723").contains("serializer down").contains("response serialization failed");
    }
}
