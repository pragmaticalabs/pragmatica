// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.api.routes.ManagementRouter.GrantedHandler;
import org.pragmatica.aether.http.handler.security.SecurityContext;
import org.pragmatica.aether.http.security.AdminGrant;
import org.pragmatica.aether.http.security.Authenticated;
import org.pragmatica.aether.http.security.TestAdminGrants;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.http.ContentType;
import org.pragmatica.http.Headers;
import org.pragmatica.http.HttpMethod;
import org.pragmatica.http.HttpRequest;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.QueryParams;
import org.pragmatica.http.server.ResponseWriter;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

import static org.assertj.core.api.Assertions.assertThat;


/// #3907, RULING C-3907-1: a grant used after its request scope ended is refused, and the refusing party is the consuming
/// API itself, so no caller can skip the check. [ManagementRouter] is the one place a grant is handed to route code
/// (`invoke` -> [GrantedHandler]); both of its dispatch branches (the declared [ManagementRoute] name and the plain path
/// lookup) end there. Each test stores a grant from inside a scope, lets the scope end, then dispatches a granted route
/// with it: red while the route runs, green when the router refuses before the route body.
class ManagementRouterDeadGrantTest {
    @Test
    void handle_plainPathRoute_grantStoredFromAnEndedScope_isRefusedBeforeTheRouteRuns() {
        var probe = GrantedRouteProbe.answering();
        var router = ManagementRouter.managementRouter(probe).unwrap();
        var writer = new RecordingWriter();

        router.handle(new PathRequest(GrantedRouteProbe.PATH), writer, deadAuthenticated());

        assertThat(probe.received().isPresent()).as("the granted route body never ran on a dead grant").isFalse();
        assertRefusedAsGenericServerFault(writer);
    }

    @Test
    void handle_matchedManagementRoute_grantStoredFromAnEndedScope_isRefusedBeforeTheRouteRuns() {
        var ran = new AtomicBoolean();
        GrantedHandler<String> handler = (_, _) -> markRan(ran);
        var router = ManagementRouter.managementRouter(ManagementRoutes.<String>route(ManagementRoute.HEALTH_LIVE).toJson(handler))
                                     .unwrap();
        var writer = new RecordingWriter();

        router.handle(new PathRequest("/health/live"), writer, deadAuthenticated());

        assertThat(ran.get()).as("the granted route body never ran on a dead grant").isFalse();
        assertRefusedAsGenericServerFault(writer);
    }

    /// Control: the same dispatch with a grant that is live while the route runs is served, so a refusal above is the
    /// liveness check and not a broken harness.
    @Test
    void handle_plainPathRoute_liveGrant_isServed() {
        var probe = GrantedRouteProbe.answering();
        var router = ManagementRouter.managementRouter(probe).unwrap();
        var writer = new RecordingWriter();

        TestAdminGrants.withAdminGrant(grant -> router.handle(new PathRequest(GrantedRouteProbe.PATH),
                                                              writer,
                                                              Authenticated.authenticated(SecurityContext.securityContext(),
                                                                                          Option.some(grant))));

        assertThat(writer.status()).isEqualTo(HttpStatus.OK);
        assertThat(probe.liveAtCall()).as("the grant was live while the route ran").isTrue();
    }

    /// RULING C-3907-2: a dead grant is a server defect, so 500 (never 401/403), and the body names neither grant nor scope.
    private static void assertRefusedAsGenericServerFault(RecordingWriter writer) {
        assertThat(writer.status()).as("a dead grant is a server fault, not a credential refusal").isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        // The route path legitimately appears in the body (instance), so the probe path's own "grant" is not an internal.
        assertThat(writer.body().toLowerCase()).as("the client body carries no grant or scope internals")
                                               .doesNotContain("admin grant", "adminGrant".toLowerCase(), "scope", "requestscope", "ended")
                                               .contains("internal error");
        // RULING C-4031-1: the problem type is about:blank, not the derived security-error.grant-expired URN.
        assertThat(writer.body()).as("a dead grant answers a generic problem type").contains("\"type\":\"about:blank\"");
    }

    private static Authenticated deadAuthenticated() {
        var held = new AtomicReference<AdminGrant>();

        TestAdminGrants.withAdminGrant(held::set);

        assertThat(held.get().live()).as("precondition: the stored grant is dead after its scope ended").isFalse();

        return Authenticated.authenticated(SecurityContext.securityContext(), Option.some(held.get()));
    }

    private static Promise<String> markRan(AtomicBoolean ran) {
        ran.set(true);

        return Promise.success("\"ran\"");
    }

    private record PathRequest(String path) implements HttpRequest {
        @Override public String requestId() {return "req-dead-grant";}
        @Override public HttpMethod method() {return HttpMethod.GET;}
        @Override public Headers headers() {return Headers.empty();}
        @Override public QueryParams queryParams() {return QueryParams.empty();}
        @Override public byte[] body() {return new byte[0];}
    }

    private static final class RecordingWriter implements ResponseWriter {
        private final AtomicReference<HttpStatus> status = new AtomicReference<>();
        private final AtomicReference<String> body = new AtomicReference<>("");

        String body() {
            return body.get();
        }

        HttpStatus status() {
            assertThat(status.get()).as("the router answered the request").isNotNull();

            return status.get();
        }

        @Override
        public void write(HttpStatus status, byte[] content, ContentType contentType) {
            this.status.set(status);
            this.body.set(new String(content, java.nio.charset.StandardCharsets.UTF_8));
        }

        @Override
        public ResponseWriter header(String name, String value) {
            return this;
        }
    }
}
