// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.util.List;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.TimeoutsConfig.ForwardingTimeouts;
import org.pragmatica.aether.http.handler.RouteIdentity;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeclaredRouteKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRouteValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue.RouteEntry;
import org.pragmatica.aether.slice.kvstore.RouteState;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// What a request for a declared-but-loading route is ANSWERED (#3389), pinned at the production request path with a writer that records every
/// response: how many answers it got, which, with which header and instance. The end-to-end sequence over real HTTP is
/// `DeclaredRouteLookupTest`; this pins the shape of the one answer and its place among the 503s `answerNoRouteFound` can give.
class DeclaredRouteAnswerTest {
    private static final Artifact ARTIFACT = Artifact.artifact("org.test:orders:1.0.0").unwrap();
    private static final NodeId SELF = NodeId.nodeId("answer-self").unwrap();
    private static final String LOADING_DETAIL = "Route is declared and still loading; retry after a moment";
    private static final String QUIESCED_DETAIL = "Node quiesced: no quorum";
    private static final String PROPAGATING_DETAIL = "Route table propagating; retry after a moment";

    private final HttpRouteRegistry registry = HttpRouteRegistry.httpRouteRegistry();
    private AppHttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop().await();
        }
    }

    private void startServer(Option<HttpRoutePublisher> publisher) {
        server = AppHttpServer.appHttpServer(AppHttpConfig.insecureAppHttpConfig(0),
                                             ForwardingTimeouts.forwardingTimeouts(),
                                             SELF,
                                             registry,
                                             publisher,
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

    private void declare(String template) {
        var key = new DeclaredRouteKey(ARTIFACT, "GET", template);

        server.onDeclaredRoutePut(new ValuePut<>(new KVCommand.Put<>(key,
                                                                    DeclaredRouteValue.declaredRouteValue("blueprint",
                                                                                                          "attempt",
                                                                                                          RouteState.Declared.declared())),
                                                Option.none()));
    }

    /// Red when: the declared-route 503 does not end the request (a branch without its `return` falls through to the 404 on the same response),
    /// so the client is answered twice: the 503, then a 404.
    @Test
    void declared_theRequestIsAnsweredExactlyOnce_the503() {
        startServer(Option.none());
        declare("/orders/{id}");
        var answers = RecordedDispatch.dispatch(server, "GET", "/orders/17");

        assertThat(answers).as("exactly one response, not the 503 followed by a 404").hasSize(1);
        assertThat(answers.getFirst().status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(answers.getFirst().body()).contains(LOADING_DETAIL);
        assertThat(answers.getFirst().headers()).as("the retry hint rides on the one answer").containsEntry("Retry-After", "2");
    }

    /// Red when: the problem's `instance` is not the request path (an empty or another value), the field a client reads to tell which request
    /// the 503 is about.
    @Test
    void declared_theProblemNamesTheRequestPathAsItsInstance() {
        startServer(Option.none());
        declare("/orders/{id}");
        var answers = RecordedDispatch.dispatch(server, "GET", "/orders/17");

        assertThat(answers).as("control: the declared answer").hasSize(1);
        assertThat(answers.getFirst().body()).containsPattern("\"instance\"\\s*:\\s*\"/orders/17\"");
    }

    /// The first 503 of `answerNoRouteFound` (a publisher is present and the node is not route-ready) comes BEFORE the declared-route lookup:
    /// a node that lost its quorum (not route-ready) answers that it is quiesced, with no retry hint of the declared kind, though the row is
    /// Declared. Once the quorum is established again the same request answers the declared 503 (the control: the row was visible all along).
    /// Red when: the declared lookup is moved ahead of the barrier.
    @Test
    void notReady_theQuiescedAnswerComesBeforeTheDeclaredOne() {
        startServer(Option.some(new HostsNothingRoutePublisher()));
        declare("/orders/{id}");
        server.onQuorumStateChange(ClusterStateNotification.passive());
        var quiesced = RecordedDispatch.dispatch(server, "GET", "/orders/17");

        assertThat(server.isRouteReady()).as("control: the node is not route-ready, with a publisher present").isFalse();
        assertThat(quiesced).as("exactly one response").hasSize(1);
        assertThat(quiesced.getFirst().status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(quiesced.getFirst().body()).contains(QUIESCED_DETAIL).doesNotContain(LOADING_DETAIL);
        assertThat(quiesced.getFirst().headers()).as("the quiesced answer carries no declared-route retry hint").doesNotContainKey("Retry-After");

        server.onQuorumStateChange(ClusterStateNotification.active());
        var ready = RecordedDispatch.dispatch(server, "GET", "/orders/17");

        assertThat(ready).as("control: once ready, the Declared row answers").hasSize(1);
        assertThat(ready.getFirst().body()).contains(LOADING_DETAIL);
    }

    /// The second 503 (the registry has the route, the server's snapshot is not refreshed yet) also comes before the declared-route lookup, and
    /// carries no `Retry-After`. Red when: the declared lookup is moved ahead of it.
    @Test
    void propagating_theRegistryHasItAnswerComesBeforeTheDeclaredOne() {
        startServer(Option.none());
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

        registry.onNodeRoutesPut(new ValuePut<>(new KVCommand.Put<>(NodeRoutesKey.nodeRoutesKey(NodeId.nodeId("answer-host").unwrap(), ARTIFACT),
                                                                    NodeRoutesValue.nodeRoutesValue(List.of(entry))),
                                                Option.none()));
        declare("/orders/{id}");
        var answers = RecordedDispatch.dispatch(server, "GET", "/orders/17");

        assertThat(answers).as("exactly one response").hasSize(1);
        assertThat(answers.getFirst().status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(answers.getFirst().body()).contains(PROPAGATING_DETAIL).doesNotContain(LOADING_DETAIL);
        assertThat(answers.getFirst().headers()).doesNotContainKey("Retry-After");
    }
}
