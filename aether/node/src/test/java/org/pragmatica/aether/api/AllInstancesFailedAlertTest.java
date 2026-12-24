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

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.AlertConfig;
import org.pragmatica.aether.invoke.SliceFailureEvent.AllInstancesFailed;
import org.pragmatica.aether.invoke.SliceFailureEvent.AllInstancesFailureEnded;
import org.pragmatica.aether.invoke.SliceFailureEvent.Ending;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.portbind.HeldPort;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #4061: the all-instances-failed alert has the lifecycle of the other alerts: forwarded to the configured
/// webhooks once per episode, listed with the active alerts, and cleared when the episode ends.
class AllInstancesFailedAlertTest {
    private static final Artifact ARTIFACT = Artifact.artifact("org.test:my-slice:2.0.0").unwrap();
    private static final MethodName METHOD = MethodName.methodName("doSomething").unwrap();
    private static final String ALERT_ID = "slice.all_failed:org.test:my-slice:2.0.0/doSomething";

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

    @Test
    void everyInstanceFailed_isForwardedToTheWebhook() throws InterruptedException {
        bindWebhook();
        alertManager.onAllInstancesFailed(failure());
        assertThat(nextRequest()).contains("SLICE_ALL_INSTANCES_FAILED")
                  .contains(ALERT_ID)
                  .contains("CRITICAL")
                  .contains("node-a");
    }

    @Test
    void everyInstanceFailed_isListedWithTheActiveAlerts() {
        alertManager.onAllInstancesFailed(failure());
        assertThat(activeAlerts()).singleElement()
                  .satisfies(view -> {
                                 assertThat(view.alertId()).isEqualTo(ALERT_ID);
                                 assertThat(view.source()).isEqualTo("slice_failure");
                                 assertThat(view.severity()).isEqualTo("CRITICAL");
                                 assertThat(view.message()).contains("doSomething");
                             });
    }

    @Test
    void methodServingAgain_clearsTheAlert() {
        alertManager.onAllInstancesFailed(failure());
        assertThat(activeAlerts()).hasSize(1);
        alertManager.onAllInstancesFailureEnded(ended(Ending.SERVING_AGAIN));
        assertThat(activeAlerts()).isEmpty();
    }

    @Test
    void leadershipLoss_dropsTheAlert() {
        alertManager.onAllInstancesFailed(failure());
        assertThat(activeAlerts()).hasSize(1);
        alertManager.onAllInstancesFailureEnded(ended(Ending.LEADERSHIP_LOST));
        assertThat(activeAlerts()).isEmpty();
    }

    @Test
    void repeatedFailureWhileActive_sendsNoDuplicate() throws InterruptedException {
        bindWebhook();
        alertManager.onAllInstancesFailed(failure());
        nextRequest();
        alertManager.onAllInstancesFailed(failure());
        assertThat(requests.poll(2, TimeUnit.SECONDS)).isNull();
        assertThat(activeAlerts()).hasSize(1);
    }

    @Test
    void failureAfterTheClear_sendsOneNewAlert() throws InterruptedException {
        bindWebhook();
        alertManager.onAllInstancesFailed(failure());
        nextRequest();
        alertManager.onAllInstancesFailureEnded(ended(Ending.SERVING_AGAIN));
        alertManager.onAllInstancesFailed(failure());
        assertThat(nextRequest()).contains(ALERT_ID);
        assertThat(requests.poll(2, TimeUnit.SECONDS)).isNull();
        assertThat(activeAlerts()).hasSize(1);
    }

    private void bindWebhook() {
        var url = "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";

        alertManager.withAlertForwarder(AlertConfig.alertConfig(List.of(url)));
    }

    private String nextRequest() throws InterruptedException {
        return Option.option(requests.poll(10, TimeUnit.SECONDS)).or("");
    }

    private List<AlertManager.AlertView> activeAlerts() {
        return alertManager.activeAlertsAsList()
                           .await(timeSpan(10).seconds())
                           .unwrap();
    }

    private static AllInstancesFailed failure() {
        return AllInstancesFailed.allInstancesFailed("all-instances-failed:" + ARTIFACT.asString(),
                                                     ARTIFACT,
                                                     METHOD,
                                                     Option.none(),
                                                     List.of(NodeId.nodeId("node-a").unwrap()));
    }

    private static AllInstancesFailureEnded ended(Ending ending) {
        return AllInstancesFailureEnded.allInstancesFailureEnded(ARTIFACT, METHOD, ending);
    }
}
