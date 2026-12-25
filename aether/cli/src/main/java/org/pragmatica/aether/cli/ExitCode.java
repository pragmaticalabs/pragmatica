// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

/// The one exit-code table of the `aether` CLI (#3942). Scripts branch on the numbers: a command returns one of these and
/// nothing else, and a new meaning gets a row here instead of a second table. The language does not enforce that (a command
/// returns a plain `int`); `ExitCodeTest` pins the numbers and picocli's own usage and failure exits.
public sealed interface ExitCode {
    int SUCCESS = 0;
    int ERROR = 1;
    /// The command line was rejected, by picocli or by the command's own validation.
    int USAGE = 2;
    int NOT_FOUND = 3;
    int CLEANUP_FAILED = 4;
    int CONFLICT = 5;
    int GONE = 6;
    int TIMEOUT = 7;
    int CANCELLED = 8;

    record unused() implements ExitCode {}
}
