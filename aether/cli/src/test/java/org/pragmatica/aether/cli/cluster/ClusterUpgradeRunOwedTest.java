// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.pragmatica.aether.cli.AetherCli;
import org.pragmatica.aether.cli.ExitCode;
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

    private static final String CONFIG = "{\"version\":\"2.0.0\",\"configVersion\":7}";

    /// What the server sends; `ClusterConfigRoutesUpgradeRunTest` pins the two ATTACHED bodies on its side.
    private static final String INITIATED = "{\"status\":\"INITIATED\",\"from\":\"2.0.0\",\"to\":\"2.0.0\"}";
    private static final String ATTACHED = "{\"status\":\"ATTACHED\",\"from\":\"2.0.0\",\"to\":\"2.0.0\"}";
    private static final String ATTACHED_PAUSED = "{\"status\":\"ATTACHED_PAUSED\",\"from\":\"2.0.0\",\"to\":\"2.0.0\"}";

    private HttpServer server;
    private volatile String laterStatusBody = "";
    private final ByteArrayOutputStream stdout = new ByteArrayOutputStream();
    private final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
    private volatile String statusBody = "{\"present\":false}";
    private volatile int upgradeStatus = 200;
    private volatile String upgradeBody = INITIATED;
    private final AtomicInteger posts = new AtomicInteger();

    @BeforeEach
    void start() throws Exception {
        server = HeldPort.httpServer();
        server.createContext("/api/v1/upgrade/status", exchange -> reply(exchange, 200, nextStatus()));
        server.createContext("/api/v1/cluster/config", exchange -> reply(exchange, 200, CONFIG));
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
        return MAPPER.readTree(CONFIG).unwrap();
    }

    /// The current status answer; `laterStatusBody`, when set, replaces it from the second poll on.
    private synchronized String nextStatus() {
        var answer = statusBody;

        if (!laterStatusBody.isEmpty()) {
            statusBody = laterStatusBody;
        }

        return answer;
    }

    /// Runs the command as an operator does.
    private int execute(String... options) {
        var line = Stream.concat(Stream.of("cluster", "upgrade", "--version", "2.0.0"), Stream.of(options)).toArray(String[]::new);
        var out = System.out;
        var err = System.err;

        System.setOut(new PrintStream(stdout, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(stderr, true, StandardCharsets.UTF_8));
        try {
            return new picocli.CommandLine(new AetherCli()).execute(line);
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
    }

    private static String liveRun(String state, String reason) {
        return "{\"present\":true,\"targetVersion\":\"2.0.0\",\"state\":\"" + state + "\",\"stop\":\"NONE\",\"index\":1,\"total\":3,\"reason\":\"" + reason + "\"}";
    }

    @Test
    void sameVersion_overARunningRun_saysItAttached() {
        upgradeBody = ATTACHED;
        statusBody = liveRun("RUNNING", "");

        assertThat(execute()).isEqualTo(ExitCode.SUCCESS);
        assertThat(posts.get()).isEqualTo(1);
        assertThat(stdout.toString()).contains("Attached to the upgrade run to 2.0.0").doesNotContain("Already at version").doesNotContain("initiated");
        assertThat(stderr.toString()).isEmpty();
    }

    /// The exit code is the run's: the wait follows the run it attached to.
    @Test
    void sameVersion_withWait_overARunningRun_followsThatRunToItsEnd() {
        upgradeBody = ATTACHED;
        statusBody = liveRun("RUNNING", "");
        laterStatusBody = liveRun("ABORTED", "aborted by an operator");

        assertThat(execute("--wait")).isEqualTo(ExitCode.ERROR);
        assertThat(stdout.toString()).contains("2.0.0 RUNNING").doesNotContain("Already at version");
        assertThat(stderr.toString()).contains("aborted by an operator");
    }

    /// Attaching does not resume: the run stays paused, and the operator is told so.
    @Test
    void sameVersion_overAPausedRun_saysItIsPaused_andHowToResume() {
        upgradeBody = ATTACHED_PAUSED;
        statusBody = liveRun("PAUSED", "never joined");

        assertThat(execute()).isEqualTo(ExitCode.SUCCESS);
        assertThat(stdout.toString()).contains("Attached to the upgrade run to 2.0.0").doesNotContain("Already at version");
        assertThat(stderr.toString()).contains("paused").contains("upgrade-resume");
    }

    @Test
    void sameVersion_withWait_overAPausedRun_exitsWithThePauseReason() {
        upgradeBody = ATTACHED_PAUSED;
        statusBody = liveRun("PAUSED", "never joined");

        assertThat(execute("--wait")).isEqualTo(ExitCode.ERROR);
        assertThat(stdout.toString()).doesNotContain("Already at version");
        assertThat(stderr.toString()).contains("never joined").contains("upgrade-resume").containsOnlyOnce("paused");
    }

    /// Control: a run that really completed leaves nothing to do, and the command says so.
    @Test
    void sameVersion_afterACompletedRun_isStillAlreadyAtVersion_withAndWithoutWait() {
        upgradeStatus = 409;
        upgradeBody = "{\"status\":409,\"detail\":\"Cluster is already at version 2.0.0\"}";
        statusBody = liveRun("COMPLETED", "");

        assertThat(execute()).isEqualTo(ExitCode.SUCCESS);
        assertThat(execute("--wait")).isEqualTo(ExitCode.SUCCESS);
        assertThat(stdout.toString()).contains("Already at version 2.0.0. No upgrade needed.");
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
