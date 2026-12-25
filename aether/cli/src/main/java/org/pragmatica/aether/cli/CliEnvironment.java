// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.Option;

import static org.pragmatica.lang.Option.option;


/// The environment variables and the home directory of one CLI run. Every command reads them here: a run started
/// by [AetherCli#run] sees what it was given, any other caller sees those of the process at the time of the read.
public record CliEnvironment(Map<String, String> variables, Path home) {
    private static final AtomicReference<Option<CliEnvironment>> OF_THE_RUN = new AtomicReference<>(Option.empty());

    public static CliEnvironment cliEnvironment(Map<String, String> variables, Path home) {
        return new CliEnvironment(variables, home);
    }

    public static CliEnvironment processEnvironment() {
        return cliEnvironment(System.getenv(),
                              Path.of(System.getProperty("user.home")));
    }

    public static CliEnvironment current() {
        return OF_THE_RUN.get().or(CliEnvironment::processEnvironment);
    }

    public static Option<String> variable(String name) {
        return option(current().variables().get(name));
    }

    /// For the seams that take the shape of `System::getenv`.
    @NullReturn
    public static String variableOrNull(String name) {
        return current().variables()
                      .get(name);
    }

    /// A path under the home directory of the current run.
    public static Path underHome(String first, String... more) {
        return current().home()
                      .resolve(Path.of(first, more));
    }

    /// Runs `action` with this environment as the current one and puts the previous one back.
    <T> T during(Supplier<T> action) {
        var before = OF_THE_RUN.getAndSet(option(this));

        try {
            return action.get();
        } finally {
            OF_THE_RUN.set(before);
        }
    }
}
