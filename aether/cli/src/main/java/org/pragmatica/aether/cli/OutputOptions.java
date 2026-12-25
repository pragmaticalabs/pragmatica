// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

import org.pragmatica.lang.Option;

import picocli.CommandLine;
import picocli.CommandLine.ScopeType;

import static org.pragmatica.lang.Option.option;


public class OutputOptions {
    @CommandLine.Option(names = {"--format", "-o"}, description = "Output format: json, table, value, csv", defaultValue = "TABLE", scope = ScopeType.INHERIT, converter = OutputFormatConverter.class)
    private OutputFormat format;

    @CommandLine.Option(names = "--field", description = "Extract specific field (dot-notation, e.g. cluster.leaderId)", scope = ScopeType.INHERIT)
    private String field;

    @CommandLine.Option(names = {"--quiet", "-q"}, description = "Suppress non-essential output", scope = ScopeType.INHERIT)
    private boolean quiet;

    /// Chooses the colour of help and usage errors. Unset when the arguments do not name it, so that a session line
    /// without it keeps the session's choice.
    @CommandLine.Option(names = "--no-color", description = "Disable colored output", scope = ScopeType.INHERIT)
    private Boolean noColor;

    Option<Boolean> noColor() {
        return option(noColor);
    }

    public boolean isQuiet() {
        return quiet;
    }

    public OutputFormat format() {
        return field != null
               ? OutputFormat.VALUE
               : format;
    }

    public String field() {
        return field;
    }
}
