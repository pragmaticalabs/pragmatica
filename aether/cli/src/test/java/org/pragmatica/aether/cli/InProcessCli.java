// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.pragmatica.lang.Option;

import org.apache.logging.log4j.core.config.Configurator;


/// One CLI run inside the test JVM: arguments, environment, home directory and standard input in; exit code and the
/// merged standard output and error out. The standard streams are the JVM's, so a class using this is `@Isolated`.
/// Not covered here, so each class keeps real processes for it: the exit of `main`, redirected stdin, and the
/// environment and `user.home` as the operating system hands them over.
final class InProcessCli {
    private InProcessCli() {}

    record Outcome(int exit, String output) {}

    static Outcome run(Path home, Map<String, String> variables, Option<Path> stdin, String... args) throws IOException {
        var captured = new ByteArrayOutputStream();
        var originalIn = System.in;
        var originalOut = System.out;
        var originalErr = System.err;

        try (var input = open(stdin); var output = new PrintStream(captured, true, StandardCharsets.UTF_8)) {
            System.setIn(input);
            System.setOut(output);
            System.setErr(output);
            // The console appender keeps the stream it was built on.
            Configurator.reconfigure();
            var exit = AetherCli.run(args, variables, home);

            output.flush();

            return new Outcome(exit, captured.toString(StandardCharsets.UTF_8));
        } finally {
            System.setIn(originalIn);
            System.setOut(originalOut);
            System.setErr(originalErr);
            Configurator.reconfigure();
        }
    }

    private static InputStream open(Option<Path> stdin) throws IOException {
        return stdin.isPresent()
               ? Files.newInputStream(stdin.unwrap())
               : new ByteArrayInputStream(new byte[0]);
    }
}
