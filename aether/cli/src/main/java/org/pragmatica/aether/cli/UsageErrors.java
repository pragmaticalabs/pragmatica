// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import picocli.CommandLine.IParameterExceptionHandler;
import picocli.CommandLine.MaxValuesExceededException;
import picocli.CommandLine.MissingParameterException;
import picocli.CommandLine.Model.ArgSpec;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Model.OptionSpec;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.UnmatchedArgumentException;

import static org.pragmatica.lang.Option.option;


/// picocli quotes what was typed in the message of a refused command line. These messages do not:
///
/// - refused options and arguments are reported by the first refused element that begins with `-`, cut at `=`, with
///   picocli's suggestions for it; only that one, because a later element can be the value given with it;
/// - a refused or missing value is reported by what was expected, when the line can hold a key: it has `--api-key`, or an
///   element beginning with `-` that names no option (a misspelled one).
///
/// A message is picked by the kind of error and by what the line holds, never by searching its text for a value.
sealed interface UsageErrors {
    String KEY_OPTION = "--api-key";
    String BLANK_KEY = KEY_OPTION + "=";

    String KEY_REFUSED = "The command line was refused at option '" + KEY_OPTION
                       + "' (its value is not repeated here). Give the option before the command, or set AETHER_API_KEY, "
                       + "which takes any key.";

    String VALUE_REFUSED = "Invalid or missing value for %s (what was typed is not repeated here).";
    String LINE_REFUSED = "The command line was refused (what was typed is not repeated here).";

    static IParameterExceptionHandler withoutValues(IParameterExceptionHandler print) {
        return (error, args) -> print.handleParseException(withoutValues(error, args), args);
    }

    private static ParameterException withoutValues(ParameterException error, String[] args) {
        return error instanceof UnmatchedArgumentException unmatched && !unmatched.getUnmatched()
                                                                                  .isEmpty()
               ? withoutRefusedElements(unmatched, args)
               : withoutRefusedValue(error, args);
    }

    /// `--api-key=` with nothing after it leaves the key, if one follows, standing alone. A mistyped command has no
    /// element beginning with `-` and keeps picocli's message.
    private static ParameterException withoutRefusedElements(UnmatchedArgumentException error, String[] args) {
        return Arrays.asList(args).contains(BLANK_KEY)
               ? new ParameterException(error.getCommandLine(), KEY_REFUSED)
               : error.getUnmatched()
                      .stream()
                      .filter(item -> item.startsWith("-"))
                      .findFirst()
                      .map(item -> namedOnly(error,
                                             nameOf(item)))
                      .orElse(error);
    }

    private static ParameterException namedOnly(ParameterException error, String name) {
        return name.startsWith(KEY_OPTION)
               ? new ParameterException(error.getCommandLine(), KEY_REFUSED)
               : new UnmatchedArgumentException(error.getCommandLine(), List.of(name));
    }

    private static ParameterException withoutRefusedValue(ParameterException error, String[] args) {
        return quotesValue(error) && mayHoldKey(error.getCommandLine().getCommandSpec(),
                                                args)
               ? new ParameterException(error.getCommandLine(), expectation(refusedArguments(error)))
               : error;
    }

    /// The kinds of error whose message can carry typed text. A refused blank value is none: its message says so, and
    /// it cannot be a key.
    private static boolean quotesValue(ParameterException error) {
        return error instanceof MissingParameterException || error instanceof MaxValuesExceededException || error instanceof UnmatchedArgumentException || refusesTypedValue(error);
    }

    private static boolean refusesTypedValue(ParameterException error) {
        return option(error.getArgSpec()).isPresent() && option(error.getValue()).filter(String::isBlank)
                                                               .isEmpty();
    }

    private static List<ArgSpec> refusedArguments(ParameterException error) {
        return error instanceof MissingParameterException missing
               ? missing.getMissing()
               : option(error.getArgSpec()).map(argument -> List.of(argument))
                       .or(List.of());
    }

    private static String expectation(List<ArgSpec> refused) {
        if (refused.stream().anyMatch(UsageErrors::isKeyOption)) {
            return KEY_REFUSED;
        }

        return refused.isEmpty()
               ? LINE_REFUSED
               : VALUE_REFUSED.formatted(refused.stream().map(UsageErrors::describe).collect(Collectors.joining(", ")));
    }

    private static boolean isKeyOption(ArgSpec argument) {
        return argument instanceof OptionSpec named && named.longestName()
                                                            .equals(KEY_OPTION);
    }

    private static String describe(ArgSpec argument) {
        var subject = argument instanceof OptionSpec named
                      ? "option '" + named.longestName() + "', which expects "
                      : "a parameter, which expects ";

        return subject + argument.paramLabel() + " (" + argument.type()
                                                                .getSimpleName() + ")";
    }

    private static boolean mayHoldKey(CommandSpec command, String[] args) {
        return Arrays.stream(args)
                     .filter(arg -> arg.startsWith("-"))
                     .map(UsageErrors::nameOf)
                     .anyMatch(name -> name.equals(KEY_OPTION) || !isDeclared(command, name));
    }

    private static boolean isDeclared(CommandSpec command, String name) {
        return Stream.iterate(command, Objects::nonNull, CommandSpec::parent).anyMatch(spec -> option(spec.findOption(name)).isPresent());
    }

    private static String nameOf(String element) {
        return element.split("=", 2) [0];
    }

    record unused() implements UsageErrors {}
}
