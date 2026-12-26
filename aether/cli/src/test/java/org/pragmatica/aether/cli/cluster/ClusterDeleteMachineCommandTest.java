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


/// `aether cluster delete-machine <node> --confirm-data-loss`: what it sends, what it says and its exit codes. The request seam is replaced; the route and the
/// body shape are pinned by the node's route test.
class ClusterDeleteMachineCommandTest {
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
        originalRequester = ClusterDeleteMachineCommand.requester;
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void restore() {
        System.setOut(originalOut);
        System.setErr(originalErr);
        ClusterDeleteMachineCommand.requester = originalRequester;
    }

    private int run(Result<String> answer, String... args) {
        ClusterDeleteMachineCommand.requester = (node, body) -> {
            requests.add(node + "|" + body);

            return answer;
        };

        var all = new ArrayList<String>(List.of("cluster", "delete-machine"));

        all.addAll(List.of(args));

        return new CommandLine(new AetherCli()).execute(all.toArray(String[]::new));
    }

    @Test
    void deleted_exitsZero_andSendsTheNodeAndTheConfirmation() {
        var code = run(Result.success("{\"node\":\"core-1\",\"state\":\"DELETED\",\"operator\":\"alice\"}"), "core-1", "--confirm-data-loss");

        assertThat(code).isEqualTo(ExitCode.SUCCESS);
        assertThat(requests).containsExactly("core-1|{\"confirmDataLoss\":true}");
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("Deleted the machine of node core-1");
    }

    @Test
    void notShownGoneYet_exitsZero_andAsksForARepeat() {
        var code = run(Result.success("{\"node\":\"core-1\",\"state\":\"DELETING\",\"operator\":\"alice\"}"), "core-1", "--confirm-data-loss");

        assertThat(code).isEqualTo(ExitCode.SUCCESS);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("core-1").contains("Repeat the command").doesNotContain("Deleted");
    }

    @Test
    void noMachineOnRecord_exitsNotFound() {
        var code = run(new ClusterHttpClient.HttpError.ApiError(404, "no machine on record").result(), "core-1", "--confirm-data-loss");

        assertThat(code).isEqualTo(ExitCode.NOT_FOUND);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("no machine on record");
    }

    @Test
    void aRefusal_exitsError_notNotFound() {
        var code = run(new ClusterHttpClient.HttpError.ApiError(409, "the node is a member").result(), "core-1", "--confirm-data-loss");

        assertThat(code).isEqualTo(ExitCode.ERROR);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("the node is a member");
    }

    @Test
    void aMissingConfirmation_exitsUsage_andSendsNothing() {
        var code = run(Result.success("{}"), "core-1");

        assertThat(code).isEqualTo(ExitCode.USAGE);
        assertThat(requests).isEmpty();
    }
}
