// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.TimeoutsConfig.ForwardingTimeouts;
import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.http.AppHttpServer;
import org.pragmatica.aether.http.HttpRouteRegistry;
import org.pragmatica.aether.http.TlsProbe;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeclaredRouteKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRoute;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRouteValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.ReplicaFilter;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.LcSupport.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.RouteFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

/// The declared-route lookup of #3389 part 3: a request no route resolves for is answered from the declared-route table, which the leader's
/// FSM2 writers fill. Every row a test reads is one the writers committed (blueprint put, node route publication, the Fatal FAILURE
/// transaction, blueprint removal), delivered to a real `AppHttpServer` as the committed notification the node's KV router delivers; no value is
/// put by hand. A second server is fed through [ReplicaFilter] only, as a worker's replica is (the filter INCLUDES the key), and answers the same.
class DeclaredRouteLookupTest {
    private static final String ATTEMPT_1 = "attempt-1";
    private static final String ATTEMPT_2 = "attempt-2";
    /// The Retry-After the declared-route 503 carries, in seconds.
    private static final String RETRY_AFTER = "2";
    private static final DeclaredRoute CUSTOMERS = DeclaredRoute.declaredRoute("GET", "/customers");
    private static final DeclaredRoute ONE = DeclaredRoute.declaredRoute("GET", "/orders/{id}");

    private final ReplicaFilter replicaFilter = ReplicaFilter.replicaFilter();
    private final HttpClient client = HttpClient.newBuilder()
                                                .connectTimeout(Duration.ofSeconds(5))
                                                .build();
    private AppHttpServer core;
    private AppHttpServer worker;
    private FsmHarness h;

    @BeforeEach
    void setUp() {
        h = leader(DeploymentAtomicity.BEST_EFFORT, 0.5, CORE_1);
        core = startedServer();
        worker = startedServer();
        h.router.addRoute(ValuePut.class, this::deliverPut);
        h.router.addRoute(ValueRemove.class, this::deliverRemove);
        h.activate();
    }

    @AfterEach
    void tearDown() {
        core.stop().await();
        worker.stop().await();
    }

    private static AppHttpServer startedServer() {
        var server = AppHttpServer.appHttpServer(AppHttpConfig.insecureAppHttpConfig(0),
                                                 ForwardingTimeouts.forwardingTimeouts(),
                                                 FsmHarness.SELF,
                                                 HttpRouteRegistry.httpRouteRegistry(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.<org.pragmatica.aether.update.DeploymentManager>none());

        TlsProbe.requireStarted(server.start().await(), "app listener");

        return server;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void deliverPut(ValuePut put) {
        if (put.cause().key() instanceof DeclaredRouteKey) {
            core.onDeclaredRoutePut(put);
            deliverToWorker(put);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void deliverRemove(ValueRemove remove) {
        if (remove.cause().key() instanceof DeclaredRouteKey) {
            core.onDeclaredRouteRemove(remove);
            if (!replicaFilter.excludes((AetherKey) remove.cause().key())) {
                worker.onDeclaredRouteRemove(remove);
            }
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void deliverToWorker(ValuePut put) {
        if (!replicaFilter.excludes((AetherKey) put.cause().key())) {
            worker.onDeclaredRoutePut(put);
        }
    }

    private HttpResponse<String> get(AppHttpServer server, String method, String path) throws Exception {
        var port = TlsProbe.requireBoundPort(server.boundPort(), "app listener");
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://localhost:" + port + path))
                                 .method(method, HttpRequest.BodyPublishers.noBody())
                                 .build();

        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private void assertAnswers(String method, String path, int status, Option<String> retryAfter) throws Exception {
        for (var server : new AppHttpServer[]{core, worker}) {
            var response = get(server, method, path);

            assertThat(response.statusCode()).as("%s %s on %s", method, path, server == core ? "core" : "worker").isEqualTo(status);
            assertThat(Option.option(response.headers().firstValue("Retry-After").orElse(null))).as("Retry-After of %s %s", method, path)
                      .isEqualTo(retryAfter);
        }
    }

    private void declare(String attempt, DeclaredRoute... routes) {
        publish(h, blueprintOf(attempt, routes));
    }

    private void failFatally() {
        node(h, CORE_1, 11).writes(ORDERS, SliceObservedState.LOADING).fails(ORDERS, true);
        h.drain();
    }

    /// Red when: the lookup does not read the table, so a declared route whose slice is still loading answers 404 (today's answer).
    @Test
    void declared_aLoadingRouteAnswers503WithRetryAfter() throws Exception {
        declare(ATTEMPT_1, LIST, GET_ONE);
        assertThat(committed(h, GET_ONE)).as("control: the leader declared the row").isEqualTo(Option.some(declared(ATTEMPT_1)));
        assertAnswers("GET", "/orders/17", 503, Option.some(RETRY_AFTER));
        assertAnswers("GET", "/orders", 503, Option.some(RETRY_AFTER));
    }

    /// Red when: a `Published` row with nothing serving it answers 404 (Q3: 503 while the deploy is non-terminal).
    @Test
    void published_aRowNoNodeServesYetAnswers503() throws Exception {
        declare(ATTEMPT_1, LIST, GET_ONE);
        publishRoutes(h, CORE_1);
        assertThat(committed(h, GET_ONE)).as("control: the node's publication flipped the row").isEqualTo(Option.some(published(ATTEMPT_1)));
        assertAnswers("GET", "/orders/17", 503, Option.some(RETRY_AFTER));
    }

    /// Input 1. Red when: the lookup answers 404 while Declared (the first half), or keeps answering 503 after the deploy failed terminally
    /// (the second half: a `Failed` row is 404).
    @Test
    void failure_aDeployThatFailsAfterItsRoutesWereDeclaredAnswers503Then404() throws Exception {
        declare(ATTEMPT_1, LIST, GET_ONE);
        assertAnswers("GET", "/orders/17", 503, Option.some(RETRY_AFTER));
        failFatally();
        assertThat(committed(h, GET_ONE)).as("control: the Fatal FAILURE transaction failed the row")
                  .isEqualTo(Option.some(failed(ATTEMPT_1, "boom")));
        assertAnswers("GET", "/orders/17", 404, Option.none());
    }

    /// Input 2. Red when: a removed slice's rows keep a request at 503 (the removal must reach the view), or the lookup never answered 503
    /// (first half).
    @Test
    void removal_aBlueprintRemovedWhileItsRoutesAreDeclaredAnswers404NeverA503Forever() throws Exception {
        declare(ATTEMPT_1, LIST, GET_ONE);
        assertAnswers("GET", "/orders/17", 503, Option.some(RETRY_AFTER));
        h.seedRemove(new AppBlueprintKey(APP_ID));
        h.drain();
        assertThat(committed(h, GET_ONE)).as("control: the leader removed the row").isEqualTo(Option.none());
        assertAnswers("GET", "/orders/17", 404, Option.none());
    }

    /// Input 2, the other way a slice leaves a blueprint: a republish that no longer declares the routes removes their rows. The kept route
    /// (`/customers`) shares no prefix with them: a kept `GET /orders` would route `/orders/17` by prefix (as the registry does once
    /// Published), so that request would stay 503 for a reason other than the dropped row.
    @Test
    void removal_aRepublishWithoutTheRouteAnswers404ForIt() throws Exception {
        declare(ATTEMPT_1, LIST, GET_ONE);
        h.seed(new AppBlueprintKey(APP_ID), blueprintOf(ATTEMPT_2, CUSTOMERS));
        h.drain();
        assertThat(committed(h, GET_ONE)).as("control: the leader removed the row of the dropped route").isEqualTo(Option.none());
        assertThat(committed(h, LIST)).as("control: the leader removed the row of the other dropped route").isEqualTo(Option.none());
        assertThat(committed(h, CUSTOMERS)).as("control: the kept route is declared on the new attempt")
                  .isEqualTo(Option.some(declared(ATTEMPT_2)));
        assertAnswers("GET", "/orders/17", 404, Option.none());
        assertAnswers("GET", "/orders", 404, Option.none());
        assertAnswers("GET", "/customers", 503, Option.some(RETRY_AFTER));
    }

    /// Input 3. Red when: a redeploy after `Failed` stays 404 (the new attempt re-declares the row; the view must follow the put).
    @Test
    void redeploy_aNewAttemptAfterFailedAnswers503Again() throws Exception {
        declare(ATTEMPT_1, LIST, GET_ONE);
        failFatally();
        assertAnswers("GET", "/orders/17", 404, Option.none());
        publish(h, blueprintOf(ATTEMPT_2, LIST, GET_ONE), Option.some(blueprintOf(ATTEMPT_1, LIST, GET_ONE)));
        assertThat(committed(h, GET_ONE)).as("control: the new attempt opened the row again").isEqualTo(Option.some(declared(ATTEMPT_2)));
        assertAnswers("GET", "/orders/17", 503, Option.some(RETRY_AFTER));
    }

    /// Input 4. Red when: a request that matches no declared template is answered 503 (a wrong method, another path, the prefix at no segment
    /// boundary, a path with more segments than the template names); the first assertion is the control that the template itself answers 503.
    @Test
    void mismatch_aRequestThatMatchesNoDeclaredTemplateAnswers404() throws Exception {
        declare(ATTEMPT_1, ONE);
        assertAnswers("GET", "/orders/17", 503, Option.some(RETRY_AFTER));
        assertAnswers("POST", "/orders/17", 404, Option.none());
        assertAnswers("GET", "/customers/17", 404, Option.none());
        assertAnswers("GET", "/ordersx/17", 404, Option.none());
        assertAnswers("GET", "/orders/17/lines", 404, Option.none());
        assertAnswers("GET", "/orders", 404, Option.none());
    }

    /// The method names a route as the template's own case or any other: HTTP method names are case-insensitive in the registry too.
    @Test
    void mismatch_theMethodIsMatchedWithoutRegardToCase() throws Exception {
        declare(ATTEMPT_1, ONE);
        assertAnswers("get", "/orders/17", 503, Option.some(RETRY_AFTER));
    }

    /// The parity input (#3389): `GET /orders` declared, a request for `/orders/17`. The registry routes it to that route by prefix once
    /// it is Published, so while it is Declared it must answer 503, not 404. Red when: the view gives a zero-parameter template its own path only.
    @Test
    void prefix_aZeroParameterRouteAnswers503ForADeeperPathToo() throws Exception {
        declare(ATTEMPT_1, LIST);
        assertAnswers("GET", "/orders", 503, Option.some(RETRY_AFTER));
        assertAnswers("GET", "/orders/17", 503, Option.some(RETRY_AFTER));
        assertAnswers("GET", "/ordersx", 404, Option.none());
    }

    /// A request reaches two rows in different states: one still loading, one failed. ANY loading row makes the answer 503 (the failed row
    /// does not veto it). The rows are delivered by hand to the lookup's listener; the leader's own writes move every row of an attempt together.
    /// Red when: the lookup needs ALL reached rows to be loading.
    @Test
    void mixed_aFailedRowDoesNotVetoALoadingOneTheRequestAlsoReaches() throws Exception {
        declare(ATTEMPT_1, LIST, GET_ONE);
        deliverPut(new ValuePut<>(new KVCommand.Put<>(key(GET_ONE), failed(ATTEMPT_1, "boom")), Option.none()));
        assertAnswers("GET", "/orders/17", 503, Option.some(RETRY_AFTER));
        deliverPut(new ValuePut<>(new KVCommand.Put<>(key(LIST), failed(ATTEMPT_1, "boom")), Option.none()));
        assertAnswers("GET", "/orders/17", 404, Option.none());
    }

    /// Input 5. Red when: the worker's replica does not carry the rows (a filter that EXCLUDES the key) or the worker does not read them: the
    /// worker server, fed only what [ReplicaFilter] admits, answers as the core does through the whole sequence.
    @Test
    void worker_aWorkerFedThroughTheReplicaFilterAnswersTheSame() throws Exception {
        var row = key(ONE);

        assertThat(replicaFilter.excludes(row)).as("the replica carries the key").isFalse();
        declare(ATTEMPT_1, ONE);
        assertAnswers("GET", "/orders/17", 503, Option.some(RETRY_AFTER));
        failFatally();
        assertAnswers("GET", "/orders/17", 404, Option.none());
    }

    /// LEGACY engine: the table is never written, so the lookup answers what it answered before: 404 for a route no node serves.
    @Test
    void legacy_anUnwrittenTableAnswers404() throws Exception {
        assertAnswers("GET", "/orders/17", 404, Option.none());
    }

    /// The row type a writer produces is the value the server reads: a guard that the test reads the committed type, not a lookalike.
    @Test
    void control_theCommittedRowIsTheWritersValueType() {
        declare(ATTEMPT_1, ONE);
        assertThat(committed(h, ONE).map(AetherValue::getClass)).isEqualTo(Option.some(DeclaredRouteValue.class));
    }
}
