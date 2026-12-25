// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

import java.io.OutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import picocli.CommandLine;

import static org.assertj.core.api.Assertions.assertThat;


/// #3942 — one exit-code table for the whole CLI. The table is pinned by literal number: scripts branch on the numbers,
/// not on the Java names.
class ExitCodeTest {
    @Test
    void table_isTheOnePublished() {
        assertThat(table()).containsExactlyInAnyOrderEntriesOf(Map.of("SUCCESS",
                                                                      0,
                                                                      "ERROR",
                                                                      1,
                                                                      "USAGE",
                                                                      2,
                                                                      "NOT_FOUND",
                                                                      3,
                                                                      "CLEANUP_FAILED",
                                                                      4,
                                                                      "CONFLICT",
                                                                      5,
                                                                      "GONE",
                                                                      6,
                                                                      "TIMEOUT",
                                                                      7,
                                                                      "CANCELLED",
                                                                      8));
    }

    @Test
    void table_valuesAreDistinct() {
        assertThat(table().values()).doesNotHaveDuplicates();
    }

    @Test
    void usageError_fromPicocli_isTwo() {
        assertThat(run("cluster", "destroy", "--no-such-option")).isEqualTo(2);
    }

    /// The command's own validation, after picocli has accepted the line.
    @Test
    void usageError_fromCommandValidation_isTwo() {
        assertThat(run("cluster", "destroy", "--cluster", "Not_A_Name", "--yes")).isEqualTo(2);
    }

    /// picocli's own two exits come from each command's spec, which an annotation can override.
    @Test
    void everyCommand_keepsUsageAndFailureInTheTable() {
        assertThat(commands(new CommandLine(new AetherCli())).toList()).allSatisfy(command -> {
            assertThat(command.getCommandSpec().exitCodeOnInvalidInput()).as(command.getCommandName())
                      .isEqualTo(2);
            assertThat(command.getCommandSpec().exitCodeOnExecutionException()).as(command.getCommandName())
                      .isEqualTo(1);
            assertThat(command.getCommandSpec().exitCodeOnSuccess()).as(command.getCommandName())
                      .isZero();
        });
    }

    private static Stream<CommandLine> commands(CommandLine root) {
        return Stream.concat(Stream.of(root),
                             root.getSubcommands().values().stream().flatMap(ExitCodeTest::commands));
    }

    private static int run(String... args) {
        var original = System.err;

        System.setErr(new PrintStream(OutputStream.nullOutputStream()));
        try {
            return new CommandLine(new AetherCli()).setErr(new PrintWriter(new StringWriter(),
                                                                           true))
                                                   .execute(args);
        } finally {
            System.setErr(original);
        }
    }

    private static Map<String, Integer> table() {
        return Arrays.stream(ExitCode.class.getFields())
                     .filter(field -> field.getType() == int.class)
                     .collect(Collectors.toMap(Field::getName, ExitCodeTest::value));
    }

    private static int value(Field field) {
        try {
            return field.getInt(null);
        } catch (IllegalAccessException e) {
            throw new AssertionError(e);
        }
    }
}
