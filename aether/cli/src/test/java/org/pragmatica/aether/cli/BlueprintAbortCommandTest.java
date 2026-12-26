// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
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

/// #4534: `aether blueprints abort` is the client of `POST /api/v1/blueprints/abort/{id}`; the exit code and the text
/// tell an aborted attempt from a pending one and from a refusal.
class BlueprintAbortCommandTest {
    private static final String BLUEPRINT = "org.example:app:1.0.0";

    private HttpServer node;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errors = new ByteArrayOutputStream();
    private PrintStream originalOut;
    private PrintStream originalErr;
    private int status = 200;
    private String reply = "{}";

    @BeforeEach
    void listener() throws IOException {
        node = HeldPort.httpServer();
        node.createContext("/", this::answer);
        node.start();
        originalOut = System.out;
        originalErr = System.err;
        System.setOut(new PrintStream(output, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(errors, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void stopListener() {
        System.setOut(originalOut);
        System.setErr(originalErr);
        node.stop(0);
    }

    @Test
    void abort_aborted_postsTheAttemptAndShowsTheRestoredVersion() throws Exception {
        answerWith(200, "{\"status\":\"aborted\",\"id\":\"org.example:app:1.0.0\",\"attempt\":\"a-1\",\"restored\":\"0.9.0\"}");

        assertThat(abort()).isEqualTo(ExitCode.SUCCESS);
        assertThat(requests).containsExactly("POST /api/v1/blueprints/abort/org.example:app:1.0.0 {\"attempt\":\"a-1\"}");
        assertThat(printed()).contains("Aborted attempt a-1 of " + BLUEPRINT, "restored version 0.9.0");
    }

    @Test
    void abort_alreadyAborted_succeeds() throws Exception {
        answerWith(200, "{\"status\":\"already_aborted\",\"id\":\"org.example:app:1.0.0\",\"attempt\":\"a-1\"}");

        assertThat(abort()).isEqualTo(ExitCode.SUCCESS);
        assertThat(printed()).contains("Already aborted: attempt a-1").doesNotContain("restored");
    }

    @Test
    void abort_pending_succeedsAndSaysWhatItWaitsFor() throws Exception {
        answerWith(202, "{\"status\":\"abort_pending\",\"id\":\"org.example:app:1.0.0\",\"attempt\":\"a-1\","
                        + "\"waitingOn\":\"schema migration\"}");

        assertThat(abort()).isEqualTo(ExitCode.SUCCESS);
        assertThat(printed()).contains("is pending, not complete: waiting on schema migration");
    }

    @Test
    void abort_staleAttempt_isAnError() throws Exception {
        answerWith(409, "{\"status\":409,\"detail\":\"attempt a-1 is not open\"}");

        assertThat(abort()).isEqualTo(ExitCode.ERROR);
        assertThat(failure()).contains("attempt a-1 is not open");
    }

    @Test
    void abort_forbidden_isAnError() throws Exception {
        answerWith(403, "{\"status\":403,\"detail\":\"forbidden\"}");

        assertThat(abort()).isEqualTo(ExitCode.ERROR);
        assertThat(failure()).contains("Access denied");
    }

    @Test
    void abort_noLeader_isAnError() throws Exception {
        answerWith(503, "{\"status\":503,\"detail\":\"no committed leader\"}");

        assertThat(abort()).isEqualTo(ExitCode.ERROR);
        assertThat(failure()).contains("no committed leader");
    }

    @Test
    void abort_unknownBlueprint_isNotFound() throws Exception {
        answerWith(404, "{\"status\":404,\"detail\":\"no such blueprint\"}");

        assertThat(abort()).isEqualTo(ExitCode.NOT_FOUND);
        assertThat(failure()).contains("no such blueprint");
    }

    @Test
    void abort_withoutAttempt_isAUsageErrorAndSendsNothing() throws Exception {
        assertThat(execute("blueprints", "abort", BLUEPRINT)).isEqualTo(ExitCode.USAGE);
        assertThat(requests).isEmpty();
    }

    @Test
    void status_openAttempt_isShownBelowTheTable() throws Exception {
        answerWith(200, "{\"slices\":[],\"openAttempt\":\"a-1\"}");

        assertThat(execute("blueprints", "status", BLUEPRINT)).isEqualTo(ExitCode.SUCCESS);
        assertThat(printed()).contains("Open attempt: a-1");
    }

    @Test
    void status_noOpenAttempt_saysNothingAboutIt() throws Exception {
        answerWith(200, "{\"slices\":[]}");

        assertThat(execute("blueprints", "status", BLUEPRINT)).isEqualTo(ExitCode.SUCCESS);
        assertThat(printed()).doesNotContain("Open attempt");
    }

    private void answerWith(int code, String body) {
        status = code;
        reply = body;
    }

    private String printed() {
        return output.toString(StandardCharsets.UTF_8);
    }

    private String failure() {
        return errors.toString(StandardCharsets.UTF_8);
    }

    private int abort() throws Exception {
        return execute("blueprints", "abort", BLUEPRINT, "--attempt", "a-1");
    }

    private void answer(HttpExchange exchange) throws IOException {
        requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath() + " "
                     + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        var body = reply.getBytes(StandardCharsets.UTF_8);

        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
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
