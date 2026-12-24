// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.http.adapter;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.http.handler.HttpRequestContext;
import org.pragmatica.aether.http.handler.HttpResponseData;
import org.pragmatica.http.CommonContentType;
import org.pragmatica.http.routing.Route;
import org.pragmatica.http.routing.RouteSource;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Promise;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// #2108: the 400 a refused request body answers never carries Jackson's exception text, and still says what the request
/// did wrong: the target type, and for a refused field the field path. The decoding failures here are raised by Jackson
/// itself, with a sentinel in the exception's message, through the real `SliceRouter` dispatch.
class SliceRouterJsonBodyClientTextTest {
    private static final String SENTINEL = "SECRET-/etc/x";

    record Guarded(String name) {
        Guarded {
            throw new IllegalArgumentException(SENTINEL);
        }
    }

    record Plain(String name, int count) {}

    private static String send400(Route<?> route, String body) {
        RouteSource source = () -> Stream.of(route);
        var router = SliceRouter.sliceRouter(source, ErrorMapper.defaultMapper(), JsonMapper.defaultJsonMapper());
        var request = HttpRequestContext.httpRequestContext("/items",
                                                            "POST",
                                                            Map.of(),
                                                            Map.of(),
                                                            body.getBytes(StandardCharsets.UTF_8),
                                                            "req_test");
        HttpResponseData response = router.handle(request).await().unwrap();

        assertThat(response.statusCode()).isEqualTo(400);

        return new String(response.body(), StandardCharsets.UTF_8);
    }

    private static Route<?> guardedRoute() {
        return Route.<Guarded>post("/items")
                    .withBody(Guarded.class)
                    .to(_ -> Promise.success(new Guarded("unreachable")))
                    .as(CommonContentType.APPLICATION_JSON);
    }

    private static Route<?> plainRoute() {
        return Route.<Plain>post("/items")
                    .withBody(Plain.class)
                    .to(Promise::success)
                    .as(CommonContentType.APPLICATION_JSON);
    }

    @Test
    void refusedConstruction_400_namesTheType_andNeverTheThrowableText() {
        var body = send400(guardedRoute(), "{\"name\":\"x\"}");

        assertThat(body).contains("Guarded").doesNotContain(SENTINEL).doesNotContain("SECRET");
    }

    @Test
    void malformedSyntax_400_namesTheType_andNeverTheParserText() {
        var body = send400(plainRoute(), "{\"name\":SECRET-/etc/x}");

        assertThat(body).contains("Plain").doesNotContain("SECRET").doesNotContain("Unrecognized token");
    }

    @Test
    void wrongFieldType_400_namesTheTypeAndTheFieldPath_notTheOffendingText() {
        var body = send400(plainRoute(), "{\"name\":\"x\",\"count\":\"SECRET-/etc/x\"}");

        assertThat(body).contains("Plain").contains("count").doesNotContain("SECRET");
    }
}
