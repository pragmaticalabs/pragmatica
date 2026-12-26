// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.http;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;

import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.TimeoutsConfig.ForwardingTimeouts;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.type.TypeToken;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AppHttpServerHealthJsonTest {
    @Test
    void healthBody_parses_whenTheNodeIdHoldsAQuote() throws Exception {
        var nodeId = "node\"1\\a";
        var server = AppHttpServer.appHttpServer(AppHttpConfig.insecureAppHttpConfig(0),
                                                 ForwardingTimeouts.forwardingTimeouts(),
                                                 NodeId.nodeId(nodeId).unwrap(),
                                                 HttpRouteRegistry.httpRouteRegistry(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none());
        TlsProbe.requireStarted(server.start().await(), "app listener");

        try (var client = HttpClient.newHttpClient()) {
            var port = TlsProbe.requireBoundPort(server.boundPort(), "app listener");
            var request = HttpRequest.newBuilder().uri(URI.create("http://localhost:" + port + "/health")).GET().build();
            var body = client.send(request, HttpResponse.BodyHandlers.ofString()).body();
            var parsed = JsonMapper.defaultJsonMapper()
                                   .readString(body, new TypeToken<Map<String, String>>() {})
                                   .unwrap();

            assertThat(parsed).containsEntry("nodeId", nodeId);
        } finally {
            server.stop().await();
        }
    }
}
