// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.stream;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.cli.AetherCli;

import picocli.CommandLine;

import static org.assertj.core.api.Assertions.assertThat;

/// #1480 — a command that takes a stream address advertised the bare-name default that #1044 removed
/// ("bare name defaults to system:name:1.0.0"), so following the help produced the very error the same
/// binary raises. Moved with `publish` and `read` from the removed plural `aether streams` tree
/// (streams Wave 0, item 0f). These pin the rendered usage text — what the operator actually reads —
/// not the constant behind it.
class StreamHelpTextTest {
    private static final List<String> BARE_NAME_REFUSING_COMMANDS = List.of("publish", "read");

    private static CommandLine stream() {
        return new CommandLine(new AetherCli()).getSubcommands()
                                               .get("stream");
    }

    /// picocli wraps long descriptions across indented lines, so whitespace is collapsed before matching.
    private static String usage(CommandLine command) {
        return command.getUsageMessage(CommandLine.Help.Ansi.OFF)
                      .replaceAll("\\s+", " ");
    }

    @Test
    void publishAndRead_helpSaysABareNameIsRefused() {
        BARE_NAME_REFUSING_COMMANDS.forEach(name -> {
            var text = usage(stream().getSubcommands()
                                     .get(name));

            assertThat(text).as("stream " + name + " --help")
                            .contains("namespace:stream:version")
                            .contains("A bare name is refused")
                            .contains("system:<name>:1.0.0")
                            .doesNotContainIgnoringCase("defaults to system");
        });
    }

    /// The whole command tree, so the stale convention cannot survive in a sibling nobody listed.
    /// Positive control: the tree walk must reach `publish` and `read`, or an empty walk would pass
    /// this vacuously.
    @Test
    void noCommandInTheTree_advertisesTheRemovedBareNameDefault() {
        var visited = new ArrayList<String>();

        walk(new CommandLine(new AetherCli()), "aether", visited);

        assertThat(visited).contains("aether stream publish", "aether stream read");
    }

    private static void walk(CommandLine command, String path, List<String> visited) {
        visited.add(path);
        assertThat(usage(command)).as(path + " --help")
                                  .doesNotContainIgnoringCase("bare name defaults")
                                  .doesNotContainIgnoringCase("defaults to system:");
        command.getSubcommands()
               .forEach((name, sub) -> {
                   if (sub.getCommandName()
                          .equals(name)) {
                       walk(sub, path + " " + name, visited);
                   }
               });
    }
}
