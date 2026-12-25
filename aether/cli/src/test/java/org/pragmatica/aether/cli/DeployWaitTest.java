// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.pragmatica.http.JdkHttpOperations;
import org.pragmatica.portbind.HeldPort;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

import static org.assertj.core.api.Assertions.assertThat;

/// #4577: `aether deploy --wait` and `aether blueprints deploy --wait` exit 0 only when the node reports the deployment
/// complete, and 1 when it records it as failed. Each test runs the real command against a listener that answers the deploy request and then the given status documents in order, the last
/// one for ever.
class DeployWaitTest {
    private static final String COORDINATES = "org.example:shop:1.0.0";
    private static final String ACCEPTED = """
            {"status":"applied","blueprint":"org.example:shop:1.0.0","targetInstances":3}""";

    private static final String DEPLOYED = status("DEPLOYED", "", 0);
    private static final String IN_PROGRESS = status("IN_PROGRESS", "", 0);

    private HttpServer node;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final Queue<String> statuses = new ArrayDeque<>();
    private final ByteArrayOutputStream errors = new ByteArrayOutputStream();
    private PrintStream originalErr;

    @BeforeEach
    void listener() throws IOException {
        node = HeldPort.httpServer();
        node.createContext("/", this::answer);
        node.start();
        originalErr = System.err;
        System.setErr(new PrintStream(errors, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void stopListener() {
        System.setErr(originalErr);
        node.stop(0);
    }

    @Test
    void deployWait_reportedComplete_exitsZero() throws Exception {
        statuses.add(DEPLOYED);

        assertThat(execute("deploy", "--wait", COORDINATES)).isEqualTo(ExitCode.SUCCESS);
        assertThat(requests).hasSize(2);
    }

    @Test
    void deployWait_completeOnALaterSample_exitsZeroOnlyThen() throws Exception {
        statuses.add(IN_PROGRESS);
        statuses.add(DEPLOYED);

        assertThat(execute("deploy", "--wait", COORDINATES)).isEqualTo(ExitCode.SUCCESS);
        assertThat(requests).hasSize(3);
    }

    @Test
    void deployWait_reportedFailed_exitsOneWithTheReason() throws Exception {
        assertFailureReported("FAILED");
    }

    @Test
    void deployWait_reportedRolledBack_exitsOneWithTheReason() throws Exception {
        assertFailureReported("ROLLED_BACK");
    }

    /// `PARTIAL` next to an outcome record: some slices failed for good, the rest stay up.
    @Test
    void deployWait_reportedPartialFailure_exitsOneWithTheReason() throws Exception {
        assertFailureReported("PARTIAL");
    }

    /// A live `FAILED` without an outcome record is not final: one failed instance produces it while the node retries.
    @Test
    void deployWait_failedInstanceWithoutAnOutcome_keepsWaiting() throws Exception {
        statuses.add(status("FAILED", "", 0));
        statuses.add(DEPLOYED);

        assertThat(execute("deploy", "--wait", COORDINATES)).isEqualTo(ExitCode.SUCCESS);
    }

    @Test
    void deployWait_neverComplete_exitsTimeout() throws Exception {
        statuses.add(IN_PROGRESS);

        assertThat(execute("deploy", "--wait", "--timeout", "1", COORDINATES)).isEqualTo(ExitCode.TIMEOUT);
        assertThat(errorText()).contains("IN_PROGRESS");
    }

    @Test
    void deployWithoutWait_accepted_doesNotAskForStatus() throws Exception {
        statuses.add(IN_PROGRESS);

        assertThat(execute("deploy", COORDINATES)).isEqualTo(ExitCode.SUCCESS);
        assertThat(requests).hasSize(1);
    }

    @Test
    void deployTimeout_withoutWait_isRefusedBeforeAnythingIsSent() throws Exception {
        assertThat(execute("deploy", "--timeout", "30", COORDINATES)).isEqualTo(ExitCode.USAGE);
        assertThat(errorText()).contains("--wait");
        assertThat(requests).isEmpty();
    }

    @Test
    void deployWait_withCanary_isRefusedBeforeAnythingIsSent() throws Exception {
        assertStrategyRefused("--canary");
    }

    @Test
    void deployWait_withBlueGreen_isRefusedBeforeAnythingIsSent() throws Exception {
        assertStrategyRefused("--blue-green");
    }

    @Test
    void deployWait_withRolling_isRefusedBeforeAnythingIsSent() throws Exception {
        assertStrategyRefused("--rolling");
    }

    @Test
    void deployWait_withoutCoordinates_isRefused() throws Exception {
        assertThat(execute("deploy", "--wait")).isEqualTo(ExitCode.USAGE);
        assertThat(requests).isEmpty();
    }

    @Test
    void blueprintsDeployWait_reportedFailed_exitsOneWithTheReason() throws Exception {
        statuses.add(status("FAILED", "slice refused to start", 1_700_000_000_000L));

        assertThat(execute("blueprints", "deploy", "--wait", "--timeout", "5", COORDINATES)).isEqualTo(ExitCode.ERROR);
        assertThat(errorText()).contains("FAILED", "slice refused to start", "org.example:shop-api:1.0.0");
    }

    @Test
    void blueprintsDeployWait_reportedComplete_exitsZero() throws Exception {
        statuses.add(IN_PROGRESS);
        statuses.add(DEPLOYED);

        assertThat(execute("blueprints", "deploy", "--wait", COORDINATES)).isEqualTo(ExitCode.SUCCESS);
        assertThat(requests).hasSize(3);
    }

    @Test
    void blueprintsDeployWait_neverComplete_exitsTimeout() throws Exception {
        statuses.add(IN_PROGRESS);

        assertThat(execute("blueprints", "deploy", "--wait", "--timeout", "1", COORDINATES)).isEqualTo(ExitCode.TIMEOUT);
        assertThat(errorText()).contains("IN_PROGRESS", "did not complete within 1s");
    }

    @Test
    void deployWait_timeoutNotPositive_isRefusedBeforeAnythingIsSent() throws Exception {
        assertTimeoutRefused("deploy", "0");
        assertTimeoutRefused("deploy", "-1");
    }

    @Test
    void blueprintsDeployWait_timeoutNotPositive_isRefusedBeforeAnythingIsSent() throws Exception {
        assertTimeoutRefused("blueprints deploy", "0");
        assertTimeoutRefused("blueprints deploy", "-1");
    }

    @Test
    void blueprintsDeployTimeout_notPositiveWithoutWait_isRefusedBeforeAnythingIsSent() throws Exception {
        statuses.add(DEPLOYED);

        assertThat(execute("blueprints", "deploy", "--timeout", "0", COORDINATES)).isEqualTo(ExitCode.USAGE);
        assertThat(errorText()).contains("--timeout must be a positive number of seconds");
        assertThat(requests).isEmpty();
    }

    private void assertTimeoutRefused(String command, String seconds) throws Exception {
        statuses.clear();
        statuses.add(DEPLOYED);
        var args = Stream.concat(Stream.of(command.split(" ")), Stream.of("--wait", "--timeout", seconds, COORDINATES))
                         .toArray(String[]::new);

        assertThat(execute(args)).isEqualTo(ExitCode.USAGE);
        assertThat(errorText()).contains("--timeout must be a positive number of seconds");
        assertThat(requests).isEmpty();
    }

    private void assertFailureReported(String overallStatus) throws Exception {
        statuses.add(status(overallStatus, "slice refused to start", 1_700_000_000_000L));

        assertThat(execute("deploy", "--wait", "--timeout", "30", COORDINATES)).isEqualTo(ExitCode.ERROR);
        assertThat(errorText()).contains(overallStatus, "slice refused to start", "org.example:shop-api:1.0.0");
    }

    private void assertStrategyRefused(String strategy) throws Exception {
        assertThat(execute("deploy", "--wait", strategy, COORDINATES)).isEqualTo(ExitCode.USAGE);
        assertThat(errorText()).contains("promote is manual");
        assertThat(requests).isEmpty();
    }

    private void answer(HttpExchange exchange) throws IOException {
        var method = exchange.getRequestMethod();

        requests.add(method + " " + exchange.getRequestURI().getPath());
        var body = ("POST".equals(method)
                    ? ACCEPTED
                    : nextStatus()).getBytes(StandardCharsets.UTF_8);

        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private String nextStatus() {
        return statuses.size() > 1
               ? statuses.poll()
               : statuses.peek();
    }

    private String errorText() {
        return errors.toString(StandardCharsets.UTF_8);
    }

    private static String status(String overallStatus, String cause, long timestampMs) {
        var failing = cause.isEmpty()
                      ? "[]"
                      : "[\"org.example:shop-api:1.0.0\"]";

        return "{\"id\":\"" + COORDINATES + "\",\"overallStatus\":\"" + overallStatus + "\",\"slices\":[],\"cause\":\""
             + cause + "\",\"failingSlices\":" + failing + ",\"timestampMs\":" + timestampMs + "}";
    }

    private int execute(String... args) throws Exception {
        var cli = new AetherCli();
        var httpOps = AetherCli.class.getDeclaredField("httpOps");

        httpOps.setAccessible(true);
        httpOps.set(cli, JdkHttpOperations.jdkHttpOperations());

        var endpoint = "127.0.0.1:" + node.getAddress().getPort();
        var line = Stream.concat(Stream.of("--connect", endpoint), Stream.of(args)).toArray(String[]::new);

        return new CommandLine(cli).execute(line);
    }
}
