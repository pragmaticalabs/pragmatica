// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.cli.AetherCli;
import org.pragmatica.aether.cli.ExitCode;
import org.pragmatica.lang.Result;

import picocli.CommandLine;

import static org.assertj.core.api.Assertions.assertThat;


/// #3413 E5 (owner question Q5): `aether cluster drain-attest <node> --confirm-gone` and its exit codes: 0 ended, 3 no open drain (the server's 404),
/// 1 any other refusal (the entry's process shown live, or not known, is the server's 409) or failure, 64 a missing `--confirm-gone`
/// (`ExitCode.USAGE`, as `cluster clear-unconfirmed` returns for its own argument check). The request seam is replaced so the exit code is the
/// command's, not a socket's; the route and body shape are pinned by the node's route test.
class ClusterDrainAttestCommandTest {
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private final List<String> requests = new ArrayList<>();
    private PrintStream originalOut;
    private PrintStream originalErr;
    private BiFunction<String, String, Result<String>> originalRequester;

    @BeforeEach
    void capture() {
        originalOut = System.out;
        originalErr = System.err;
        originalRequester = ClusterDrainAttestCommand.requester;
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void restore() {
        System.setOut(originalOut);
        System.setErr(originalErr);
        ClusterDrainAttestCommand.requester = originalRequester;
    }

    private int run(Result<String> answer, String... args) {
        ClusterDrainAttestCommand.requester = (node, body) -> {
            requests.add(node + "|" + body);

            return answer;
        };

        var all = new ArrayList<String>(List.of("cluster", "drain-attest"));

        all.addAll(List.of(args));

        return new CommandLine(new AetherCli()).execute(all.toArray(String[]::new));
    }

    @Test
    void attested_exitsZero_andSendsTheNodeAndTheStatement() {
        var code = run(Result.success("{}"), "core-1", "--confirm-gone");

        assertThat(code).isEqualTo(ExitCode.SUCCESS);
        assertThat(requests).containsExactly("core-1|{\"confirmGone\":true}");
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("core-1");
    }

    @Test
    void noOpenDrain_exitsNotFound() {
        var code = run(new ClusterHttpClient.HttpError.ApiError(404, "no open drain").result(), "core-1", "--confirm-gone");

        assertThat(code).isEqualTo(ExitCode.NOT_FOUND);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("no open drain");
    }

    @Test
    void aLiveProcessRefusal_exitsError_notNotFound() {
        var code = run(new ClusterHttpClient.HttpError.ApiError(409, "process shown live").result(), "core-1", "--confirm-gone");

        assertThat(code).isEqualTo(ExitCode.ERROR);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("process shown live");
    }

    @Test
    void aTransportFailure_exitsError() {
        var code = run(new ClusterHttpClient.HttpError.SimpleError("connection refused").result(), "core-1", "--confirm-gone");

        assertThat(code).isEqualTo(ExitCode.ERROR);
    }

    /// The statement is the command: without `--confirm-gone` nothing is sent (64, not picocli's 2).
    @Test
    void aMissingStatement_exitsUsage_andSendsNothing() {
        var code = run(Result.success("{}"), "core-1");

        assertThat(code).isEqualTo(ExitCode.USAGE);
        assertThat(requests).isEmpty();
    }
}
