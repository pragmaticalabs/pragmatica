// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.http.ContentType;
import org.pragmatica.http.Headers;
import org.pragmatica.http.HttpMethod;
import org.pragmatica.http.HttpRequest;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.QueryParams;
import org.pragmatica.http.server.ResponseWriter;
import org.pragmatica.lang.Promise;

import static org.assertj.core.api.Assertions.assertThat;


/// #4480: a node without the preview route has the apply route alone, and a route with no path parameter also answers
/// every child of its path. The preview path must therefore not be a child of the apply path, or such a node would store
/// the file a dry run sent.
class ManagementRouterPreviewPathTest {
    @Test
    void handle_applyRouteOnly_findsNoRouteForThePreviewPath() {
        var applied = new AtomicBoolean();
        var router = ManagementRouter.managementRouter(ManagementRoutes.<String>route(ManagementRoute.CLUSTER_CONFIG_APPLY)
                                                                       .to(_ -> markApplied(applied))
                                                                       .asJson())
                                     .unwrap();

        assertThat(router.handle(post(ManagementRoute.CLUSTER_CONFIG_PREVIEW), new SilentWriter())).isFalse();
        assertThat(applied).as("the apply handler ran for a preview request").isFalse();
        assertThat(router.handle(post(ManagementRoute.CLUSTER_CONFIG_APPLY), new SilentWriter())).as("control: apply is routed")
                                                                                                 .isTrue();
    }

    private static Promise<String> markApplied(AtomicBoolean applied) {
        applied.set(true);

        return Promise.success("applied");
    }

    private static HttpRequest post(ManagementRoute route) {
        return new PostRequest(route.assemble(List.of()).unwrap());
    }

    private record PostRequest(String path) implements HttpRequest {
        @Override public String requestId() {return "req-preview-path";}
        @Override public HttpMethod method() {return HttpMethod.POST;}
        @Override public Headers headers() {return Headers.empty();}
        @Override public QueryParams queryParams() {return QueryParams.empty();}
        @Override public byte[] body() {return new byte[0];}
    }

    private static final class SilentWriter implements ResponseWriter {
        @Override
        public void write(HttpStatus status, byte[] content, ContentType contentType) {}

        @Override
        public ResponseWriter header(String name, String value) {
            return this;
        }
    }
}
