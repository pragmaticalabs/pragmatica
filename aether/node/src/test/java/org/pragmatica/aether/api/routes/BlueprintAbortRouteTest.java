// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.api.ManagementApiResponses.BlueprintAbortResponse;
import org.pragmatica.aether.api.ManagementRoutePermissions;
import org.pragmatica.aether.api.OperationalEvent;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.deployment.cluster.AbortResult;
import org.pragmatica.aether.deployment.cluster.BlueprintService;
import org.pragmatica.aether.http.handler.security.AuthorizationRole;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence.SliceTargetFenceError;
import org.pragmatica.http.ContentType;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.routing.RequestContext;
import org.pragmatica.http.routing.Route;
import org.pragmatica.http.server.ResponseWriter;
import org.pragmatica.http.Headers;
import org.pragmatica.http.HttpMethod;
import org.pragmatica.http.QueryParams;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;

import io.netty.handler.codec.http.HttpHeaders;
import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.utils.Causes.cause;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;


/// #4534: `POST /api/v1/blueprints/abort/{id}`, one answer per outcome of `BlueprintService.abort`, through the real route handler.
class BlueprintAbortRouteTest {
    private static final BlueprintId SHOP = BlueprintId.blueprintId("org.example:shop:1.0.0").unwrap();
    private static final BlueprintId SHOP_V2 = BlueprintId.blueprintId("org.example:shop:2.0.0").unwrap();
    private static final ArtifactBase CART = ArtifactBase.artifactBase("org.example:cart").unwrap();
    private static final String ATTEMPT = "attempt-1";

    private final List<Object> events = new ArrayList<>();

    @Test
    void aborted_is200_namingTheRestoredVersion() {
        var answer = accepted(AbortResult.Aborted.aborted(SHOP_V2, ATTEMPT, some(SHOP)));

        assertThat(answer.httpStatus()).isEqualTo(HttpStatus.OK);
        assertThat(answer.status()).isEqualTo(BlueprintAbortResponse.ABORTED);
        assertThat(answer.restored()).isEqualTo(some(SHOP.asString()));
        assertThat(events).singleElement().isInstanceOf(OperationalEvent.BlueprintAborted.class);
    }

    @Test
    void alreadyAborted_is200_andNotAudited() {
        var answer = accepted(AbortResult.AlreadyAborted.alreadyAborted(SHOP, ATTEMPT));

        assertThat(answer.httpStatus()).isEqualTo(HttpStatus.OK);
        assertThat(answer.status()).isEqualTo("already_aborted");
        assertThat(events).isEmpty();
    }

    @Test
    void pending_is202_namingWhatItWaitsFor() {
        var answer = accepted(AbortResult.Pending.pending(SHOP, ATTEMPT, List.of(CART)));

        assertThat(answer.httpStatus()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(answer.status()).isEqualTo("abort_pending");
        assertThat(answer.waitingOn().or("")).contains(CART.asString());
        assertThat(events).singleElement().isInstanceOf(OperationalEvent.BlueprintAborted.class);
    }

    @Test
    void staleAttempt_is409_namingTheOpenOneAndTheCommand() {
        var written = refused(Promise.success(AbortResult.StaleAttempt.staleAttempt(SHOP_V2, "attempt-2")));

        assertThat(written.status.get()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(written.body()).contains("aether blueprints abort " + SHOP_V2.asString() + " --attempt attempt-2");
        assertThat(events).isEmpty();
    }

    @Test
    void nothingOpen_is409_namingHowTheAttemptEnded() {
        var ended = DeploymentOutcomeValue.succeeded(1_000L, 1L, ATTEMPT);
        var written = refused(Promise.success(AbortResult.NothingOpen.nothingOpen(some(ended))));

        assertThat(written.status.get()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(written.body()).contains("ended as SUCCEEDED");
        assertThat(events).isEmpty();
    }

    @Test
    void unknownBlueprint_is404() {
        var written = refused(Promise.success(AbortResult.UnknownBlueprint.unknownBlueprint(SHOP)));

        assertThat(written.status.get()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void noCommittedLeader_is503_sayingNothingWasWritten() {
        var written = refused(SliceTargetFenceError.NoCommittedLeader.INSTANCE.promise());

        assertThat(written.status.get()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(written.body()).contains("nothing was written");
    }

    @Test
    void otherFailure_isNotReportedAsUnchanged() {
        var written = refused(cause("consensus timed out").promise());

        assertThat(written.status.get()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(written.body()).doesNotContainIgnoringCase("nothing was");
    }

    @Test
    void missingAttempt_is400() {
        var written = write(answerTo(Promise.success(AbortResult.UnknownBlueprint.unknownBlueprint(SHOP)),
                                     none()));

        assertThat(written.status.get()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void role_viewerIsRefused_operatorIsAllowed() {
        var permission = ManagementRoutePermissions.permissionFor(ManagementRoute.BLUEPRINT_ABORT);

        assertThat(permission.allows(AuthorizationRole.VIEWER)).isFalse();
        assertThat(permission.allows(AuthorizationRole.OPERATOR)).isTrue();
    }

    private BlueprintAbortResponse accepted(AbortResult result) {
        var answer = answerTo(Promise.success(result), some(ATTEMPT));

        return (BlueprintAbortResponse) answer.await()
                                              .unwrap();
    }

    private RecordingWriter refused(Promise<AbortResult> result) {
        return write(answerTo(result, some(ATTEMPT)));
    }

    private static RecordingWriter write(Promise<?> answer) {
        var writer = new RecordingWriter();

        ProblemResponses.writeProblem(writer, failureOf(answer), "/api/v1/blueprints/abort", "request-1");

        return writer;
    }

    private static Cause failureOf(Promise<?> answer) {
        return answer.await()
                     .fold(cause -> cause,
                           value -> fail("Expected a refusal, got " + value));
    }

    private Promise<?> answerTo(Promise<AbortResult> result, Option<String> attempt) {
        return abortRoute(node(result)).handler()
                         .handle(AbortRequestContext.abortRequestContext(attempt));
    }

    private static Route<?> abortRoute(ManageableNode node) {
        return SliceRoutes.sliceRoutes(() -> node)
                          .routes()
                          .filter(BlueprintAbortRouteTest::isAbortRoute)
                          .toList()
                          .getFirst();
    }

    private static boolean isAbortRoute(Route<?> route) {
        return route.name()
                    .equals(ManagementRoute.BLUEPRINT_ABORT.name());
    }

    private ManageableNode node(Promise<AbortResult> result) {
        var service = proxy(BlueprintService.class, (_, method, _) -> serviceCall(method.getName(), result));

        return proxy(ManageableNode.class, (_, method, args) -> nodeCall(method.getName(), args, service));
    }

    private static Object serviceCall(String methodName, Promise<AbortResult> result) {
        return "abort".equals(methodName)
               ? result
               : unsupported(methodName);
    }

    private Object nodeCall(String methodName, Object[] args, BlueprintService service) {
        return switch (methodName) {
            case "blueprintService" -> service;
            case "route" -> events.add(args[0]);
            default -> unsupported(methodName);
        };
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class[]{type}, handler));
    }

    private static Object unsupported(String methodName) {
        return fail("Not implemented in test proxy: " + methodName);
    }

    private static final class RecordingWriter implements ResponseWriter {
        private final AtomicReference<HttpStatus> status = new AtomicReference<>();
        private final AtomicReference<byte[]> body = new AtomicReference<>(new byte[0]);

        @Override
        public void write(HttpStatus status, byte[] body, ContentType contentType) {
            this.status.set(status);
            this.body.set(body);
        }

        @Override
        public ResponseWriter header(String name, String value) {
            return this;
        }

        String body() {
            return new String(body.get(), StandardCharsets.UTF_8);
        }
    }

    private record AbortRequestContext(List<String> pathParams, Option<String> attempt) implements RequestContext {
        static AbortRequestContext abortRequestContext(Option<String> attempt) {
            return new AbortRequestContext(List.of(SHOP.asString()),
                                           attempt);
        }

        @SuppressWarnings("unchecked")
        @Override
        public <T> Result<T> fromJson(TypeToken<T> literal) {
            return success((T) SliceRoutes.BlueprintAbortRequest.blueprintAbortRequest(attempt));
        }

        @Override
        public Route<?> route() {
            return fail("route is not stubbed");
        }

        @Override
        public HttpHeaders responseHeaders() {
            return fail("responseHeaders is not stubbed");
        }

        @Override
        public String requestId() {
            return fail("requestId is not stubbed");
        }

        @Override
        public HttpMethod method() {
            return fail("method is not stubbed");
        }

        @Override
        public String path() {
            return fail("path is not stubbed");
        }

        @Override
        public Headers headers() {
            return fail("headers is not stubbed");
        }

        @Override
        public QueryParams queryParams() {
            return fail("queryParams is not stubbed");
        }

        @Override
        public byte[] body() {
            return fail("body is not stubbed");
        }
    }
}
