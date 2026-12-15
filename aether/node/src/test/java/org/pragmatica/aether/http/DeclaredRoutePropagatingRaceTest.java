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
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #3991: `DeclaredRouteAnswerTest.propagating_theRegistryHasItAnswerComesBeforeTheDeclaredOne` flaked with "HTTP forwarding not available" where
/// it expects "Route table propagating". The cause: `AppHttpServer.start()` published its first route table from an `onSuccess` observer, and
/// `Promise.await()` returns as soon as the promise's result is set, before that observer has run. A caller that registers a route the moment
/// `start().await()` returns could therefore have the START's own publish read the registry AFTER the route was in it, so the server's snapshot
/// already held the route and the request was forwarded (503 "HTTP forwarding not available" with no forwarder) instead of answered "propagating".
///
/// The invariant pinned here: when `start()` resolves, the first route-table publish has already read the registry. The registry below makes that
/// read slow, so the losing order (a late publish) is certain without luck; the delay is not a timing knob for the fixed code, which simply waits
/// for the read inside the start promise. Nothing sleeps in the test.
class DeclaredRoutePropagatingRaceTest {
    private static final Artifact ARTIFACT = Artifact.artifact("org.test:orders:1.0.0").unwrap();
    private static final NodeId SELF = NodeId.nodeId("race-self").unwrap();
    private static final String FORWARDING_DETAIL = "HTTP forwarding not available";
    private static final String PROPAGATING_DETAIL = "Route table propagating; retry after a moment";
    private static final long SLOW_READ_MILLIS = 500;
    private static final long LATE_READ_WAIT_SECONDS = 10;

    private final HttpRouteRegistry real = HttpRouteRegistry.httpRouteRegistry();
    private final AtomicInteger allRoutesReads = new AtomicInteger();
    private final CountDownLatch lateReadDone = new CountDownLatch(1);
    private AppHttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop().await();
        }
    }

    /// The registry the server reads; its second `allRoutes()` (the publish `start()` completes with) is slow.
    private HttpRouteRegistry withSlowLateRead() {
        return (HttpRouteRegistry) Proxy.newProxyInstance(HttpRouteRegistry.class.getClassLoader(),
                                                          new Class<?>[] {HttpRouteRegistry.class},
                                                          (_, method, args) -> {
            var late = method.getName().equals("allRoutes") && allRoutesReads.incrementAndGet() == 2;

            if (late) {
                new CountDownLatch(1).await(SLOW_READ_MILLIS, TimeUnit.MILLISECONDS);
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

    private void startServer() {
        server = AppHttpServer.appHttpServer(AppHttpConfig.insecureAppHttpConfig(0),
                                             ForwardingTimeouts.forwardingTimeouts(),
                                             SELF,
                                             withSlowLateRead(),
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
    }

    private void putRoute() {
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
    }

    /// Red when: `start()` resolves before its first route-table publish has read the registry (the publish is an observer, not a stage of the
    /// start promise).
    @Test
    void startResolved_theFirstRouteTablePublishHasAlreadyReadTheRegistry() {
        startServer();

        assertThat(lateReadDone.getCount()).as("the start-completion publish read the registry before start() resolved").isZero();
        assertThat(allRoutesReads.get()).as("control: exactly the bind-time read and the start-completion read").isEqualTo(2);
    }

    /// Red when: the start's own publish can install, after the caller's route registration, a snapshot that already holds the route: the answer
    /// a caller sees must be "propagating", never the forwarding failure, whatever the publish's speed. The wait for the late read is bounded;
    /// with the fix it is already done when `start()` resolves.
    @Test
    void routePutAfterStart_isAnsweredPropagating_notForwarded() throws InterruptedException {
        startServer();
        putRoute();
        assertThat(lateReadDone.await(LATE_READ_WAIT_SECONDS, TimeUnit.SECONDS)).as("control: the start-completion publish has read the registry").isTrue();
        var answers = RecordedDispatch.dispatch(server, "GET", "/orders/17");

        assertThat(answers).as("exactly one response").hasSize(1);
        assertThat(answers.getFirst().status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(answers.getFirst().body()).contains(PROPAGATING_DETAIL).doesNotContain(FORWARDING_DETAIL);
    }
}
