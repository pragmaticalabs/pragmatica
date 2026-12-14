// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.TimeoutsConfig.ForwardingTimeouts;
import org.pragmatica.aether.http.handler.RouteIdentity;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue.RouteEntry;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #3991 lane A: `DeclaredRouteAnswerTest.propagating_theRegistryHasItAnswerComesBeforeTheDeclaredOne` flaked with "HTTP forwarding not
/// available" where it expects "Route table propagating". The cause, reproduced here with no timing luck: `AppHttpServer.start()` attaches
/// `onSuccess(_ -> onStartCompleted())` (a second `publishRouteTable()`) to the start promise, and `Promise.await()` returns as soon as the
/// promise's result is set, before that completion has run. A caller that registers a route the moment `start().await()` returns can therefore
/// have the START's own publish read the registry AFTER the route is in it, so the server's snapshot already has the route and the request is
/// forwarded (503 "HTTP forwarding not available" with no forwarder) instead of answered "propagating".
///
/// The registry below holds the start's second `allRoutes()` read (the late publish) until the test has put its route, which is the losing order,
/// made certain. Nothing sleeps: the hold is a latch with a bounded wait.
class DeclaredRoutePropagatingRaceTest {
    private static final Artifact ARTIFACT = Artifact.artifact("org.test:orders:1.0.0").unwrap();
    private static final NodeId SELF = NodeId.nodeId("race-self").unwrap();
    private static final String FORWARDING_DETAIL = "HTTP forwarding not available";
    private static final String PROPAGATING_DETAIL = "Route table propagating; retry after a moment";
    private static final long HOLD_SECONDS = 10;

    private final HttpRouteRegistry real = HttpRouteRegistry.httpRouteRegistry();
    private final AtomicInteger allRoutesReads = new AtomicInteger();
    private final CountDownLatch routePut = new CountDownLatch(1);
    private final CountDownLatch lateReadDone = new CountDownLatch(1);
    private AppHttpServer server;

    @AfterEach
    void tearDown() {
        routePut.countDown();
        if (server != null) {
            server.stop().await();
        }
    }

    /// The registry the server reads; its second `allRoutes()` (the publish `start()` attaches with `onSuccess`) waits for `routePut`.
    private HttpRouteRegistry holdingTheLateRead() {
        return (HttpRouteRegistry) Proxy.newProxyInstance(HttpRouteRegistry.class.getClassLoader(),
                                                          new Class<?>[] {HttpRouteRegistry.class},
                                                          (_, method, args) -> {
            var late = method.getName().equals("allRoutes") && allRoutesReads.incrementAndGet() == 2;

            if (late) {
                routePut.await(HOLD_SECONDS, TimeUnit.SECONDS);
            }
            try {
                return method.invoke(real, args);
            } finally {
                if (late) {
                    lateReadDone.countDown();
                }
            }
        });
    }

    private void startServerAndPutRouteBeforeTheLatePublishReads() throws InterruptedException {
        server = AppHttpServer.appHttpServer(AppHttpConfig.insecureAppHttpConfig(0),
                                             ForwardingTimeouts.forwardingTimeouts(),
                                             SELF,
                                             holdingTheLateRead(),
                                             Option.none(),
                                             Option.none(),
                                             Option.none(),
                                             Option.none(),
                                             Option.none(),
                                             Option.none(),
                                             Option.none(),
                                             Option.none(),
                                             Option.<DeploymentManager>none());
        TlsProbe.requireStarted(server.start().await(), "app listener");
        var identity = RouteIdentity.ofTemplate("GET", "/orders/{id}");
        var entry = new RouteEntry(identity.method(),
                                   identity.prefix(),
                                   "handle",
                                   "ACTIVE",
                                   100,
                                   0L,
                                   "PUBLIC",
                                   "PUBLIC",
                                   identity.arity(),
                                   identity.spacers(),
                                   identity.spacerSlots());

        real.onNodeRoutesPut(new ValuePut<>(new KVCommand.Put<>(NodeRoutesKey.nodeRoutesKey(NodeId.nodeId("race-host").unwrap(), ARTIFACT),
                                                                NodeRoutesValue.nodeRoutesValue(List.of(entry))),
                                            Option.none()));
        routePut.countDown();
        assertThat(lateReadDone.await(HOLD_SECONDS, TimeUnit.SECONDS)).as("control: the start's late publish read the registry after the route was put").isTrue();
        assertThat(allRoutesReads.get()).as("control: exactly the bind-time read and the start-completion read").isEqualTo(2);
    }

    /// TRIPWIRE: asserts today's behaviour. When the start's own publish reads the registry after the route is put, the server's snapshot has the
    /// route and the request is forwarded: 503 "HTTP forwarding not available". Goes red when `start()` stops publishing after it returns, or the
    /// publish stops racing the caller; then enable [#propagating_answerHoldsWhenTheStartPublishReadsLate].
    @Test
    void propagating_theLateStartPublishInstallsTheRoute_forwardingAnswerToday() throws InterruptedException {
        startServerAndPutRouteBeforeTheLatePublishReads();
        var answers = RecordedDispatch.dispatch(server, "GET", "/orders/17");

        assertThat(answers).as("exactly one response").hasSize(1);
        assertThat(answers.getFirst().status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(answers.getFirst().body()).contains(FORWARDING_DETAIL).doesNotContain(PROPAGATING_DETAIL);
    }

    /// The real assertion, @Disabled until lane B fixes #3991: the answer a caller sees must not depend on whether the start's late publish
    /// ran before or after its route registration (the order DeclaredRouteAnswerTest assumes). Enable once the fix lands.
    @Disabled("#3991: enable with the fix; today the late start publish decides the answer")
    @Test
    void propagating_theAnswerDoesNotDependOnWhenTheStartPublishReads_propagating() throws InterruptedException {
        startServerAndPutRouteBeforeTheLatePublishReads();
        var answers = RecordedDispatch.dispatch(server, "GET", "/orders/17");

        assertThat(answers).as("exactly one response").hasSize(1);
        assertThat(answers.getFirst().status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(answers.getFirst().body()).contains(PROPAGATING_DETAIL).doesNotContain(FORWARDING_DETAIL);
    }
}
