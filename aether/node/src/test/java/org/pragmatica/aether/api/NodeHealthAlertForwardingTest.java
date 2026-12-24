// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.pragmatica.aether.config.AlertConfig;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.portbind.HeldPort;
import org.pragmatica.utility.warning.OperatorWarningSink;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;


/// #4061: a node-health alert is forwarded to the configured webhooks once per raise on the observing node.
class NodeHealthAlertForwardingTest {
    private static final NodeId FAILED = new NodeId("failed-node");
    private static final NodeId OBSERVER = new NodeId("observer-node");
    private static final String ALERT_ID = "node.failed:failed-node";

    private final LinkedBlockingQueue<String> requests = new LinkedBlockingQueue<>();
    private HttpServer server;
    private AlertManager alertManager;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws IOException {
        server = HeldPort.httpServer();
        server.createContext("/hook",
                             exchange -> {
                                 requests.add(new String(exchange.getRequestBody().readAllBytes(),
                                                         StandardCharsets.UTF_8));
                                 exchange.sendResponseHeaders(204, -1);
                                 exchange.close();
                             });
        server.start();
        alertManager = AlertManager.readOnly((KVStore<AetherKey, AetherValue>) Mockito.mock(KVStore.class));
    }

    @AfterEach
    void tearDown() {
        alertManager.closeForwarder().await(timeSpan(10).seconds());
        server.stop(0);
    }

    /// The production entry point: the membership DEAD edge reaches the manager through the departure notifier.
    @Test
    void confirmedDeparture_isForwardedToTheWebhook() throws InterruptedException {
        bindWebhook();
        NodeDepartureNotifier.nodeDepartureNotifier(Mockito.mock(ClusterEventAggregator.class),
                                                    alertManager,
                                                    OBSERVER,
                                                    OperatorWarningSink.handingOffTo(_ -> {}))
                             .onConfirmedDeparture(FAILED);
        assertThat(nextRequest()).contains("NODE_FAILED")
                  .contains(ALERT_ID)
                  .contains("CRITICAL")
                  .contains("observer-node");
    }

    @Test
    void reobservedDeath_sendsNoDuplicate() throws InterruptedException {
        bindWebhook();
        alertManager.onNodeFailed(FAILED, OBSERVER);
        assertThat(nextRequest()).contains(ALERT_ID);
        alertManager.onNodeFailed(FAILED, OBSERVER);
        assertThat(requests.poll(2, TimeUnit.SECONDS)).isNull();
    }

    @Test
    void deathAfterRejoin_sendsOneNewAlert() throws InterruptedException {
        bindWebhook();
        alertManager.onNodeFailed(FAILED, OBSERVER);
        assertThat(nextRequest()).contains(ALERT_ID);
        alertManager.clearNodeHealthAlert(FAILED);
        alertManager.onNodeFailed(FAILED, OBSERVER);
        assertThat(nextRequest()).contains(ALERT_ID);
        assertThat(requests.poll(2, TimeUnit.SECONDS)).isNull();
    }

    @Test
    void announcedDeparture_isNotForwarded() throws InterruptedException {
        bindWebhook();
        alertManager.noteMembershipTransition(FAILED, "DrainRequested");
        alertManager.onNodeFailed(FAILED, OBSERVER);
        assertThat(requests.poll(2, TimeUnit.SECONDS)).isNull();
    }

    /// The DEAD edge goes on to emit the NODE_FAILED event, so a webhook URL that does not parse must not throw into it.
    @Test
    void unparsableWebhookUrl_doesNotThrowIntoTheDeadEdge() {
        alertManager.withAlertForwarder(AlertConfig.alertConfig(List.of("http://bad host/hook")));
        assertThatCode(() -> alertManager.onNodeFailed(FAILED, OBSERVER)).doesNotThrowAnyException();
        assertThat(alertManager.getActiveNodeHealthAlerts()).hasSize(1);
    }

    /// The unparsable URL is first: a failure that escaped its own delivery would stop the one after it.
    @Test
    void unparsableWebhookUrlBesideAGoodOne_stillDeliversToTheGoodOne() throws InterruptedException {
        alertManager.withAlertForwarder(AlertConfig.alertConfig(List.of("http://bad host/hook", goodUrl())));
        assertThatCode(() -> alertManager.onNodeFailed(FAILED, OBSERVER)).doesNotThrowAnyException();
        assertThat(nextRequest()).contains(ALERT_ID);
    }

    private void bindWebhook() {
        alertManager.withAlertForwarder(AlertConfig.alertConfig(List.of(goodUrl())));
    }

    private String goodUrl() {
        return "http://127.0.0.1:" + server.getAddress()
                                           .getPort() + "/hook";
    }

    private String nextRequest() throws InterruptedException {
        return Option.option(requests.poll(10, TimeUnit.SECONDS)).or("");
    }
}
