// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.stream;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.cli.AetherCli;

import picocli.CommandLine;

import static org.assertj.core.api.Assertions.assertThat;

/// Streams Wave 0, item 0f: the plural `aether streams` tree is removed so exactly one `aether stream`
/// tree remains. The singular subcommand list is the enforcer: `publish` and `read` moved into it
/// (a user feature does not disappear in Wave 0); `status`, `consumers`, `consumer-group` and the
/// `create` tombstone were dropped with the plural tree (the singular tree has `show`, `create` and
/// `group`).
class StreamPluralTreeRemovedTest {
    private static final Set<String> SINGULAR_TREE = Set.of("list",
                                                            "show",
                                                            "replicas",
                                                            "hydration",
                                                            "tail",
                                                            "create",
                                                            "delete",
                                                            "group",
                                                            "publish",
                                                            "read");

    @Test
    void pluralStreams_isNotACommand_picocliRefusesIt() {
        var err = new StringWriter();
        var cmd = new CommandLine(new AetherCli());

        cmd.setErr(new PrintWriter(err));

        var exitCode = cmd.execute("streams", "list");

        assertThat(exitCode).as("stderr: " + err)
                            .isEqualTo(CommandLine.ExitCode.USAGE);
        assertThat(err.toString()).contains("Unmatched argument");
    }

    @Test
    void rootCommand_hasNoPluralStreamsSubcommand() {
        assertThat(new CommandLine(new AetherCli()).getSubcommands()).doesNotContainKey("streams")
                                                                     .containsKey("stream");
    }

    @Test
    void singularStreamTree_listsExactlyTheRetainedAndMovedCommands() {
        var stream = new CommandLine(new AetherCli()).getSubcommands()
                                                     .get("stream");

        assertThat(stream.getSubcommands()
                         .keySet()).isEqualTo(SINGULAR_TREE);
    }
}
