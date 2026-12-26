// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.io.PrintWriter;
import java.io.StringWriter;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.cli.AetherCli;
import picocli.CommandLine;

import static org.assertj.core.api.Assertions.assertThat;

/// #3925 — the client-side rollout is gone, and with it `apply --resume` / `apply --rollback`: the CLI refuses them as
/// picocli refuses any unknown option, before anything is read or sent.
class ClusterApplyRemovedFlagsTest {
    private record Outcome(int exitCode, String stderr) {}

    private static Outcome apply(String flag) {
        var err = new StringWriter();
        var exit = new CommandLine(new AetherCli()).setErr(new PrintWriter(err, true))
                                                   .execute("cluster", "apply", flag, "no-such-cluster.toml");

        return new Outcome(exit, err.toString());
    }

    @Test
    void resume_isAnUnknownOption() {
        var outcome = apply("--resume");

        assertThat(outcome.exitCode()).isEqualTo(CommandLine.ExitCode.USAGE);
        assertThat(outcome.stderr()).contains("Unknown option: '--resume'");
    }

    @Test
    void rollback_isAnUnknownOption() {
        var outcome = apply("--rollback");

        assertThat(outcome.exitCode()).isEqualTo(CommandLine.ExitCode.USAGE);
        assertThat(outcome.stderr()).contains("Unknown option: '--rollback'");
    }

    /// #4355: both flags were accepted and never read.
    @Test
    void yes_isAnUnknownOption() {
        var outcome = apply("--yes");

        assertThat(outcome.exitCode()).isEqualTo(CommandLine.ExitCode.USAGE);
        assertThat(outcome.stderr()).contains("Unknown option: '--yes'");
    }

    @Test
    void fullCheck_isAnUnknownOption() {
        var outcome = apply("--full-check");

        assertThat(outcome.exitCode()).isEqualTo(CommandLine.ExitCode.USAGE);
        assertThat(outcome.stderr()).contains("Unknown option: '--full-check'");
    }
}
