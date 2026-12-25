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

/// #4578: the promote route declares no request body, so `aether deploy promote` sends no field with it. `--traffic`
/// stays accepted and says on stderr that it does nothing.
class DeployPromoteBodyTest {
    private HttpServer node;
    private final List<String> bodies = new CopyOnWriteArrayList<>();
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
    void deployPromote_withTraffic_sendsNoFieldAndSaysTrafficIsIgnored() throws Exception {
        assertThat(execute("deploy", "promote", "--traffic", "20", "d-1")).isEqualTo(ExitCode.SUCCESS);
        assertThat(bodies).containsExactly("{}");
        assertThat(errors.toString(StandardCharsets.UTF_8)).contains("--traffic is ignored");
    }

    @Test
    void deployPromote_withoutTraffic_saysNothingAboutIt() throws Exception {
        assertThat(execute("deploy", "promote", "d-1")).isEqualTo(ExitCode.SUCCESS);
        assertThat(bodies).containsExactly("{}");
        assertThat(errors.toString(StandardCharsets.UTF_8)).doesNotContain("--traffic");
    }

    private void answer(HttpExchange exchange) throws IOException {
        bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        var body = "{\"deploymentId\":\"d-1\",\"state\":\"DEPLOYING\"}".getBytes(StandardCharsets.UTF_8);

        exchange.sendResponseHeaders(200, body.length);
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
