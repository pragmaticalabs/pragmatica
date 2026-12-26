// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.pragmatica.aether.api.ManagementApiResponses;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.update.CanaryStage;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.aether.update.StrategyConfig;
import org.pragmatica.aether.update.StrategyConfig.CanaryConfig;
import org.pragmatica.aether.update.StrategyConfig.RollingConfig;
import org.pragmatica.http.ContentType;
import org.pragmatica.http.Headers;
import org.pragmatica.http.HttpMethod;
import org.pragmatica.http.HttpRequest;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.QueryParams;
import org.pragmatica.http.routing.Route;
import org.pragmatica.http.routing.RouteSource;
import org.pragmatica.http.server.ResponseWriter;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;


/// #4578: a management request body with a field the request type does not declare, top level or nested, answers 400
/// naming the field and reaches no handler. Every body the CLI sends is accepted by the same codec, so a field the CLI
/// sends that a route does not declare fails here.
class ManagementStrictBodyTest {
    private static final String DEPLOY_PATH = "/api/v1/deploy";
    private static final String BLUEPRINT = "\"blueprint\":\"org.example:app:2.0.0\"";
    private static final String CANARY = "{" + BLUEPRINT + ",\"strategy\":\"canary\",\"instances\":3,";

    @Test
    void deployStart_unknownTopLevelField_refusedNamingItAndNothingApplied() {
        assertRefused("{" + BLUEPRINT + ",\"strategy\":\"rolling\",\"instanses\":5}", "'instanses'");
    }

    @Test
    void deployStart_unknownThresholdField_refusedNamingItAndNothingApplied() {
        assertRefused("{" + BLUEPRINT + ",\"strategy\":\"rolling\",\"thresholds\":{\"maxErrorRat\":0.5}}",
                      "'thresholds.maxErrorRat'");
    }

    @Test
    void deployStart_unknownCanaryStageField_refusedNamingItAndNothingApplied() {
        assertRefused(CANARY + "\"canary\":{\"stages\":[{\"trafficPercent\":5},{\"trafficPercent\":50,\"observeMinutes\":1}]}}",
                      "'canary.stages[1].observeMinutes'");
    }

    @Test
    void deployStart_unknownBlueGreenField_refusedNamingItAndNothingApplied() {
        assertRefused("{" + BLUEPRINT + ",\"strategy\":\"blue_green\",\"blueGreen\":{\"drainTimeout\":1}}",
                      "'blueGreen.drainTimeout'");
    }

    @Test
    void deployStart_unknownRollingField_refusedNamingItAndNothingApplied() {
        assertRefused("{" + BLUEPRINT + ",\"strategy\":\"rolling\",\"rolling\":{\"manualApproval\":true}}",
                      "'rolling.manualApproval'");
    }

    @Test
    void deployStart_nullOrMissingRequiredMember_refusedNamingItAndNothingApplied() {
        Stream.of("{\"blueprint\":null,\"strategy\":\"rolling\"}", "{\"strategy\":\"rolling\"}")
              .forEach(body -> assertRefusedNaming(body, "blueprint"));
    }

    /// The control for the refusals above: the same route and codec hand a fully declared body to the manager.
    @Test
    void deployStart_everyDeclaredField_reachesTheManager() {
        var bodies = Stream.of(CANARY + "\"canary\":{\"stages\":[{\"trafficPercent\":5,\"observationMinutes\":10}]},"
                               + "\"thresholds\":{\"maxErrorRate\":0.01,\"maxLatencyMs\":500},\"cleanupPolicy\":\"MANUAL\"}",
                               "{" + BLUEPRINT + ",\"strategy\":\"blue_green\",\"instances\":3,\"blueGreen\":{\"drainTimeoutMs\":1000},"
                               + "\"thresholds\":{\"maxErrorRate\":0.01,\"maxLatencyMs\":500}}",
                               "{" + BLUEPRINT + ",\"strategy\":\"rolling\",\"rolling\":{\"requireManualApproval\":true}}");

        bodies.forEach(body -> {
            var manager = manager();

            post(deployRoutes(manager), DEPLOY_PATH, body);

            assertThat(mockingDetails(manager).getInvocations()).as(body)
                      .hasSize(1);
        });
    }

    /// A quoted number or boolean is what the sender wrote, so it is applied rather than replaced by the default.
    @Test
    void deployStart_quotedNumberAndBoolean_areAppliedAsWritten() {
        var canary = (CanaryConfig) strategyConfigFor(CANARY + "\"canary\":{\"stages\":[{\"trafficPercent\":\"50\"}]}}");

        assertThat(canary.stages()).extracting(CanaryStage::trafficPercent).containsExactly(50);
        Stream.of("\"true\"", "1").forEach(ManagementStrictBodyTest::assertManualApprovalRequired);
    }

    /// The literals are the bodies as `aether/cli` builds them.
    @Test
    void cliBodies_areAllAccepted() {
        assertAccepted(ManagementApiResponses.PromoteNodeRequest.class, "{\"targetRole\":\"CORE\"}");
        assertAccepted(SliceRoutes.ScaleRequest.class,
                       "{\"artifact\":\"g:a:1.0.0\",\"instances\":3,\"placement\":\"CORE_ONLY\"}");
        assertAccepted(SliceRoutes.BlueprintDeployRequest.class, "{\"artifact\":\"g:a:1.0.0\"}");
        assertAccepted(SliceRoutes.BlueprintDeployRequest.class, "{\"artifact\":\"g:a:1.0.0\",\"force\":true}");
        assertAccepted(AlertRoutes.InjectRequest.class,
                       "{\"name\":\"n\",\"severity\":\"WARNING\",\"message\":\"m\",\"metric\":\"cpu\",\"value\":1.5}");
        assertAccepted(AlertRoutes.ThresholdRequest.class, "{\"metric\":\"cpu\",\"warning\":0.5,\"critical\":0.9}");
        assertAccepted(ObservabilityRoutes.InjectTraceRequest.class,
                       "{\"operation\":\"op\",\"durationMs\":5,\"depth\":1,\"requestId\":\"r\",\"traceId\":\"t\"}");
        assertAccepted(ObservabilityRoutes.SetDepthRequest.class,
                       "{\"artifact\":\"g:a:1.0.0\",\"method\":\"m\",\"depthThreshold\":2}");
        assertAccepted(ObservabilityRoutes.SetConfigRequest.class,
                       "{\"artifact\":\"g:a:1.0.0\",\"method\":\"m\",\"logging\":true,\"metrics\":true,\"spans\":false,"
                       + "\"tracing\":false,\"depth\":1}");
        assertAccepted(LogLevelRoutes.SetLogLevelRequest.class, "{\"logger\":\"org.example\",\"level\":\"DEBUG\"}");
        assertAccepted(ConfigRoutes.SetConfigRequest.class, "{\"key\":\"a.b\",\"value\":\"1\"}");
        assertAccepted(ConfigRoutes.SetConfigRequest.class, "{\"key\":\"a.b\",\"value\":\"1\",\"nodeId\":\"node-1\"}");
        assertAccepted(ManagementApiResponses.ScheduledTaskInjectRequest.class,
                       "{\"section\":\"s\",\"artifact\":\"g:a:1.0.0\",\"method\":\"m\"}");
        assertAccepted(ManagementApiResponses.ScaleRequest.class,
                       "{\"source\":\"s\",\"role\":\"CORE\",\"count\":3,\"expectedVersion\":1}");
        assertAccepted(NodeLifecycleRoutes.AttestRequest.class, "{\"confirmGone\":true}");
        assertAccepted(ManagementApiResponses.ReserveNodeIdsRequest.class,
                       "{\"source\":\"s\",\"role\":\"CORE\",\"count\":1}");
        assertAccepted(ManagementApiResponses.UpgradeRequest.class,
                       "{\"targetVersion\":\"1.0.0\",\"expectedVersion\":1}");
        assertAccepted(ApiKeyRoutes.CreateKeyRequest.class,
                       "{\"keyId\":\"k\",\"keyHash\":\"h\",\"gracePeriodMs\":0,\"auditAction\":\"a\","
                       + "\"operatorHint\":\"o\",\"authorizationRole\":\"ADMIN\"}");
        assertAccepted(ApiKeyRoutes.RevokeKeyRequest.class,
                       "{\"immediate\":false,\"gracePeriodMs\":1,\"operatorHint\":\"o\"}");
        assertAccepted(UnconfirmedMarkRoutes.ClearRequest.class, "{\"instance\":\"i\",\"force\":true}");
        assertAccepted(MachineDeleteRoutes.DeleteRequest.class, "{\"confirmDataLoss\":true}");
        assertAccepted(CommunityPlacementRoutes.ClearRequest.class, "{\"reason\":\"r\"}");
        assertAccepted(ManagementApiResponses.ApplyConfigRequest.class,
                       "{\"tomlContent\":\"x = 1\",\"expectedVersion\":1}");
        assertAccepted(StreamApiRoutes.PublishRequest.class, "{\"data\":\"d\"}");
        assertAccepted(StreamApiRoutes.PublishRequest.class, "{\"data\":\"d\",\"partition\":1}");
        assertAccepted(StreamApiRoutes.CreateRequest.class, "{\"partitions\":4}");
        assertAccepted(StreamApiRoutes.CreateRequest.class, "{}");
        assertAccepted(StreamApiRoutes.GroupCreateRequest.class, "{\"groupId\":\"g\",\"initialPosition\":\"EARLIEST\"}");
    }

    private static void assertManualApprovalRequired(String value) {
        var body = "{" + BLUEPRINT + ",\"strategy\":\"rolling\",\"rolling\":{\"requireManualApproval\":" + value + "}}";

        assertThat(strategyConfigFor(body)).as(value).isEqualTo(new RollingConfig(true));
    }

    /// The strategy config the route hands to the manager for `body`.
    private static StrategyConfig strategyConfigFor(String body) {
        var manager = manager();

        post(deployRoutes(manager), DEPLOY_PATH, body);
        var invocations = mockingDetails(manager).getInvocations();

        assertThat(invocations).as(body).hasSize(1);

        return invocations.iterator().next().getArgument(3);
    }

    private static <T> void assertAccepted(Class<T> type, String body) {
        var probe = ManagementRoutes.<String> route(ManagementRoute.LOG_LEVEL_SET)
                         .withBody(type)
                         .toResult(_ -> Result.success("accepted"))
                         .asText();
        var response = post(() -> Stream.of(probe), ManagementRoute.LOG_LEVEL_SET.prefix(), body);

        assertThat(response.text()).as("%s %s", type.getSimpleName(), body)
                  .isEqualTo("accepted");
    }

    private static void assertRefused(String body, String field) {
        var manager = manager();
        var response = post(deployRoutes(manager), DEPLOY_PATH, body);

        assertThat(response.status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.text()).contains("Unknown field " + field);
        assertThat(mockingDetails(manager).getInvocations()).isEmpty();
    }

    private static void assertRefusedNaming(String body, String member) {
        var manager = manager();
        var response = post(deployRoutes(manager), DEPLOY_PATH, body);

        assertThat(response.status()).as(body)
                  .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.text()).as(body)
                  .contains("Invalid JSON body for DeployRequest")
                  .contains(member);
        assertThat(mockingDetails(manager).getInvocations()).isEmpty();
    }

    /// Every call answers a failed result: the tests look only at whether the request got this far.
    private static DeploymentManager manager() {
        return mock(DeploymentManager.class, _ -> Causes.cause("reached the manager")
                                                        .result());
    }

    private static RouteSource deployRoutes(DeploymentManager manager) {
        var node = (ManageableNode) Proxy.newProxyInstance(ManageableNode.class.getClassLoader(),
                                                           new Class[]{ManageableNode.class},
                                                           (_, method, _) -> "deploymentManager".equals(method.getName())
                                                                             ? manager
                                                                             : null);

        return DeployRoutes.deployRoutes(() -> node);
    }

    private static Response post(RouteSource source, String path, String body) {
        var writer = new CapturingWriter();

        assertThat(ManagementRouter.managementRouter(source)
                                   .unwrap()
                                   .handle(new PostRequest(path, body.getBytes(StandardCharsets.UTF_8)), writer)).isTrue();

        return writer.response();
    }

    private record Response(HttpStatus status, String text) {}

    private record PostRequest(String path, byte[] body) implements HttpRequest {
        @Override
        public String requestId() {
            return "req-strict-body";
        }

        @Override
        public HttpMethod method() {
            return HttpMethod.POST;
        }

        @Override
        public Headers headers() {
            return Headers.empty();
        }

        @Override
        public QueryParams queryParams() {
            return QueryParams.empty();
        }

        @Override
        public Headers trailers() {
            return Headers.empty();
        }
    }

    private static final class CapturingWriter implements ResponseWriter {
        private final AtomicReference<Response> response = new AtomicReference<>();

        Response response() {
            assertThat(response.get()).as("the route answered")
                      .isNotNull();

            return response.get();
        }

        @Override
        public void write(HttpStatus status, byte[] content, ContentType contentType) {
            response.set(new Response(status, new String(content, StandardCharsets.UTF_8)));
        }

        @Override
        public ResponseWriter header(String name, String value) {
            return this;
        }
    }
}
