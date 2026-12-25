// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

import java.util.Arrays;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.lang.Verify;

import picocli.CommandLine.IParameterExceptionHandler;
import picocli.CommandLine.ParameterException;


/// picocli names a refused argument in its message. A message that would repeat the value of `--api-key` is replaced by
/// one that names only the option.
sealed interface UsageErrors {
    String KEY_OPTION = "--api-key";
    String KEY_ASSIGNMENT = KEY_OPTION + "=";

    String KEY_REFUSED = "The command line was refused at option '" + KEY_OPTION
                       + "' (its value is not repeated here). Give the option before the command, or set AETHER_API_KEY, "
                       + "which takes any key.";

    static IParameterExceptionHandler withoutKey(IParameterExceptionHandler print) {
        return (error, args) -> print.handleParseException(withoutKey(error, args), args);
    }

    private static ParameterException withoutKey(ParameterException error, String[] args) {
        return givenKeys(args).anyMatch(error.getMessage()::contains)
               ? new ParameterException(error.getCommandLine(), KEY_REFUSED)
               : error;
    }

    private static Stream<String> givenKeys(String[] args) {
        var separate = IntStream.range(1, args.length)
                                .filter(i -> args[i - 1].equals(KEY_OPTION))
                                .mapToObj(i -> args[i]);
        var assigned = Arrays.stream(args)
                             .filter(arg -> arg.startsWith(KEY_ASSIGNMENT))
                             .map(arg -> arg.substring(KEY_ASSIGNMENT.length()));

        return Stream.concat(separate, assigned).filter(Verify.Is::present);
    }

    record unused() implements UsageErrors {}
}
