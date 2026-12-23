// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.json.JsonMapper;
import org.pragmatica.portbind.HeldPort;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;


/// #1543 F2, #3454: a request to upgrade to the version the cluster config already stores is the server's to answer. It attaches to a live
/// run or starts the one that is still owed (a refused start leaves the version stored with no run), and only its refusal means "already at
/// version". The client cannot tell from the run status whether a run is owed.
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ClusterUpgradeRunOwedTest {
    private static final JsonMapper MAPPER = JsonMapper.defaultJsonMapper();

    private HttpServer server;
    private volatile String statusBody = "{\"present\":false}";
    private volatile int upgradeStatus = 200;
    private volatile String upgradeBody = "{\"started\":true}";
    private final AtomicInteger posts = new AtomicInteger();

    @BeforeEach
    void start() throws Exception {
        server = HeldPort.httpServer();
        server.createContext("/api/v1/upgrade/status", exchange -> reply(exchange, 200, statusBody));
        server.createContext("/api/v1/cluster/upgrade",
                             exchange -> {
                                 posts.incrementAndGet();
                                 reply(exchange, upgradeStatus, upgradeBody);
                             });
        server.start();
        ClusterHttpClient.setEndpointOverride("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void stop() {
        server.stop(0);
        ClusterHttpClient.setEndpointOverride("");
    }

    private static void reply(HttpExchange exchange, int status, String body) throws java.io.IOException {
        var bytes = body.getBytes(StandardCharsets.UTF_8);

        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private ClusterUpgradeCommand command() {
        var command = new ClusterUpgradeCommand();

        new picocli.CommandLine(command).parseArgs("--version", "2.0.0");

        return command;
    }

    private static tools.jackson.databind.JsonNode config() {
        return MAPPER.readTree("{\"version\":\"2.0.0\",\"configVersion\":7}").unwrap();
    }

    @Test
    void sameVersion_withALiveRun_goesToTheServer_insteadOfAlreadyAtVersion() {
        for (var state : java.util.List.of("RUNNING", "PAUSED")) {
            statusBody = "{\"present\":true,\"state\":\"" + state + "\"}";
            var before = posts.get();
            var result = command().initiateUpgrade(config());

            assertThat(result.isSuccess()).as(state + ": " + result).isTrue();
            assertThat(posts.get()).as(state).isEqualTo(before + 1);
        }
    }

    /// The retry after a refused start: the version is stored, no run exists (or only a finished earlier one), and the server starts it.
    @Test
    void sameVersion_afterARefusedStart_goesToTheServer_whichStartsTheOwedRun() {
        for (var body : java.util.List.of("{\"present\":false}", "{\"present\":true,\"state\":\"COMPLETED\"}")) {
            statusBody = body;
            var before = posts.get();
            var result = command().initiateUpgrade(config());

            assertThat(result.isSuccess()).as(body + ": " + result).isTrue();
            assertThat(posts.get()).as(body).isEqualTo(before + 1);
        }
    }

    /// The server's "already at version" refusal is the no-op answer (exit 0), not an error.
    @Test
    void sameVersion_refusedByTheServerAsAlreadyThere_isAlreadyAtVersion() {
        upgradeStatus = 409;
        upgradeBody = "{\"status\":409,\"detail\":\"Cluster is already at version 2.0.0\"}";
        var result = command().initiateUpgrade(config());

        assertThat(result.isFailure()).isTrue();
        result.onFailure(cause -> assertThat(cause).isEqualTo(new ClusterUpgradeCommand.UpgradeError.AlreadyAtVersion("2.0.0")));
        assertThat(posts.get()).isEqualTo(1);
    }

    /// Control: any other refusal of the same request stays an error.
    @Test
    void sameVersion_refusedByTheServerForAnotherReason_staysThatError() {
        upgradeStatus = 409;
        upgradeBody = "{\"status\":409,\"detail\":\"this node is not the leader\"}";
        var result = command().initiateUpgrade(config());

        assertThat(result.isFailure()).isTrue();
        result.onFailure(cause -> assertThat(cause.message()).contains("not the leader"));
    }
}
