// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.pragmatica.aether.api.ClusterEvent.Severity;
import org.pragmatica.aether.api.ManagementApiResponses.ClusterEventView;
import org.pragmatica.aether.ember.EmberConfig;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.http.JdkHttpOperations;
import org.pragmatica.http.routing.JsonCodecAdapter;
import org.pragmatica.lang.Option;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;


/// #3733: the node refuses a `since` that is not an ISO-8601 instant, so whatever an event carries, the next poll must
/// send the newest event's own `at`. The stub node answers with the node's own view type and codec.
@Timeout(60)
class ForgeServerEventPollTest {
    private static final long BASE_MILLIS = 1_705_314_600_000L;
    private static final String NESTED_TIMESTAMP = "1798034796306";
    private static final NodeId NODE = NodeId.nodeId("node-1").unwrap();

    private final List<String> queries = new CopyOnWriteArrayList<>();
    private volatile String batch = "[]";
    private HttpServer node;
    private ForgeServer forge;

    @BeforeEach
    void startStubNode() throws IOException {
        node = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        node.createContext("/", this::answer);
        node.start();
        var base = EmberConfig.DEFAULT;
        var config = new EmberConfig(base.nodes(),
                                     base.basePort(),
                                     node.getAddress().getPort(),
                                     base.forgePort(),
                                     base.appHttpPort(),
                                     base.observability(),
                                     base.lbEnabled(),
                                     base.lbPort(),
                                     base.coreMax(),
                                     base.startTimeoutSeconds());
        var startup = new StartupConfig(Option.none(), Option.none(), Option.none(), false, 8888, base.nodes(), 1000);

        forge = new ForgeServer(startup, config, JdkHttpOperations.jdkHttpOperations());
    }

    @AfterEach
    void stopStubNode() {
        node.stop(0);
    }

    @Test
    void nextPoll_afterInjectedAlertAndTrace_sendsTheNewestEventsOwnTime() {
        batch = serialize(injected("ALERT_INJECTED", BASE_MILLIS + 7, "disk is filling"),
                          injected("TRACE_INJECTED", BASE_MILLIS + 2, "slow call"));
        forge.pollNodeEvents();
        forge.pollNodeEvents();
        assertThat(queries).hasSize(2);
        assertThat(sinceOf(queries.get(1))).isEqualTo(Instant.ofEpochMilli(BASE_MILLIS + 7));
    }

    @Test
    void nextPoll_afterAnAlertMessageWithAnUnbalancedBrace_stillAdvances() {
        batch = serialize(injected("ALERT_INJECTED", BASE_MILLIS + 1, "threshold { exceeded \\\" {"),
                          injected("TRACE_INJECTED", BASE_MILLIS + 4, "slow call"));
        forge.pollNodeEvents();
        forge.pollNodeEvents();
        assertThat(queries).hasSize(2);
        assertThat(sinceOf(queries.get(1))).isEqualTo(Instant.ofEpochMilli(BASE_MILLIS + 4));
    }

    /// Both injected kinds carry a `details.timestamp` in epoch millis.
    private static ClusterEventView injected(String type, long millis, String summary) {
        return new ClusterEventView(type,
                                    new HlcTimestamp(HlcTimestamp.pack(millis, 3), NODE),
                                    Severity.INFO,
                                    summary,
                                    Map.of("timestamp", NESTED_TIMESTAMP));
    }

    private static String serialize(ClusterEventView... events) {
        return JsonCodecAdapter.defaultCodec()
                               .serialize(List.of(events))
                               .map(bytes -> new String(bytes, StandardCharsets.UTF_8))
                               .unwrap();
    }

    private static Instant sinceOf(String query) {
        assertThat(query).startsWith("since=");

        return Instant.parse(URLDecoder.decode(query.substring("since=".length()),
                                               StandardCharsets.UTF_8));
    }

    private void answer(HttpExchange exchange) throws IOException {
        queries.add(Option.option(exchange.getRequestURI().getRawQuery()).or(""));
        var body = batch.getBytes(StandardCharsets.UTF_8);

        exchange.sendResponseHeaders(200, body.length);
        try (var out = exchange.getResponseBody()) {
            out.write(body);
        }
    }
}
