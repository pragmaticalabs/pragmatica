// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.IntPredicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import picocli.CommandLine;
import picocli.CommandLine.MissingParameterException;
import picocli.CommandLine.Model.ArgSpec;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Model.OptionSpec;
import picocli.CommandLine.OverwrittenOptionException;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.UnmatchedArgumentException;

import static org.pragmatica.lang.Option.option;


/// Every message about a refused command line is built here, from the kind of error, the command's own options and the
/// position of the refused argument. picocli's message and the refused value are never read: both repeat what was typed.
/// A command that throws is reported here too, by classes and frames: the message of an exception can hold any value.
sealed interface UsageErrors {
    /// A chain of causes can be a cycle.
    int CAUSES_SHOWN = 16;
    String LINE_REFUSED = "The command line was refused.";

    String LINE_CONFIG_REFUSED = "Error: --config is read only when a session is started, so this line would ignore it. "
                               + "Nothing was changed and nothing was sent. Remove it, or leave the session and give "
                               + "--config on the command line.";

    String MESSAGE_LEFT_OUT = "The error message is left out because it can contain input.";

    /// Runs `line` and reports a refusal by the arguments of `typed`: a session puts its own arguments before those
    /// typed on the line.
    static int execute(CommandLine command, String[] typed, String[] line) {
        command.setParameterExceptionHandler((error, _) -> report(error, typed));
        command.setExecutionExceptionHandler((error, failed, _) -> reportThrown(error, failed));

        return position(typed,
                        i -> isFile(typed[i]) && expand(typed[i]).isFailure()).map(unreadable -> refuseFile(command,
                                                                                                            unreadable))
                       .or(() -> command.execute(line));
    }

    /// A session line picocli accepts and the session refuses (C-4420-TARGET).
    @Contract
    static void refuseLineConfig(CommandLine command) {
        command.getErr().println(LINE_CONFIG_REFUSED);
    }

    /// picocli answers an argument file it cannot open with a stack trace, before any handler is asked.
    private static int refuseFile(CommandLine command, int position) {
        print(command, "The argument file could not be read (argument " + position + ").");

        return command.getCommandSpec()
                      .exitCodeOnExecutionException();
    }

    /// picocli's own handling with our message: suggestions name declared options and commands only.
    private static int report(ParameterException error, String[] typed) {
        var command = error.getCommandLine();

        print(command, message(error, typed));
        if (!UnmatchedArgumentException.printSuggestions(error, command.getErr())) {
            command.usage(command.getErr(), command.getColorScheme());
        }

        return command.getCommandSpec()
                      .exitCodeOnInvalidInput();
    }

    /// picocli prints the stack trace with every message in it; the exit code is the one it answers with.
    private static int reportThrown(Exception error, CommandLine command) {
        var spec = command.getCommandSpec();

        print(command,
              "The command '" + spec.qualifiedName()
             + "' failed. " + MESSAGE_LEFT_OUT
             + "\n" + Stream.<Throwable> iterate(error, Objects::nonNull, Throwable::getCause)
                            .limit(CAUSES_SHOWN)
                            .map(UsageErrors::classAndFrames)
                            .collect(Collectors.joining("\nCaused by: ")));

        return spec.exitCodeOnExecutionException();
    }

    private static String classAndFrames(Throwable error) {
        return Stream.concat(Stream.of(error.getClass().getName()),
                             Arrays.stream(error.getStackTrace()).map(frame -> "\tat " + frame))
                     .collect(Collectors.joining("\n"));
    }

    private static void print(CommandLine command, String message) {
        command.getErr().println(command.getColorScheme().errorText(message));
    }

    private static String message(ParameterException error, String[] typed) {
        return switch (error) {
            case UnmatchedArgumentException unmatched when!unmatched.getUnmatched().isEmpty() -> unknown(unmatched,
                                                                                                         typed);
            case MissingParameterException missing when!missing.getMissing().isEmpty() -> "No value for " + describe(missing.getMissing()) + ". A value that looks like an option is read as one.";
            case OverwrittenOptionException repeated -> "More than one value for " + describe(repeated.getOverwritten()) + ".";
            default -> option(error.getArgSpec()).map(UsageErrors::invalidValue).or(LINE_REFUSED);
        };
    }

    private static String unknown(UnmatchedArgumentException error, String[] typed) {
        return "Unknown option or argument (" + place(error.getUnmatched().getFirst(),
                                                      typed) + ").";
    }

    private static String invalidValue(ArgSpec argument) {
        return "Invalid value for " + describe(argument) + (refusesBlank(argument)
                                                            ? ": " + NonBlankTarget.REFUSAL
                                                            : ".");
    }

    private static boolean refusesBlank(ArgSpec argument) {
        return Arrays.stream(argument.converters()).anyMatch(NonBlankTarget.class::isInstance);
    }

    private static String describe(List<ArgSpec> arguments) {
        return arguments.stream()
                        .map(UsageErrors::describe)
                        .collect(Collectors.joining(", "));
    }

    private static String describe(ArgSpec argument) {
        var subject = argument instanceof OptionSpec named
                      ? "option '" + named.longestName() + "'"
                      : "a parameter";

        return subject + ", which expects " + argument.paramLabel() + " (" + argument.type()
                                                                                     .getSimpleName() + ")";
    }

    /// Of two equal words `==` tells the refused one: picocli hands over the object it was given. An element beginning with
    /// `-` comes back as a copy and is placed at the first equal argument. A word of an argument file is no object of the
    /// line and is placed at the file, ahead of an equal word typed before it. A piece picocli cut out of an argument has no place of its own.
    @SuppressWarnings("StringEquality")
    private static String place(String refused, String[] typed) {
        return position(typed, i -> typed[i] == refused).orElse(() -> filePosition(refused, typed))
                       .orElse(() -> position(typed,
                                              i -> holds(typed[i], refused)))
                       .map(found -> "argument " + found)
                       .or("part of an argument");
    }

    private static Option<Integer> filePosition(String refused, String[] typed) {
        return position(typed, i -> !refused.startsWith("-")
                                    && isFile(typed[i])
                                    && holds(typed[i], refused));
    }

    private static Option<Integer> position(String[] typed, IntPredicate matches) {
        return Option.from(IntStream.range(0, typed.length).filter(matches).mapToObj(i -> i + 1).findFirst());
    }

    private static boolean holds(String argument, String element) {
        return argument.equals(element) || isFile(argument) && expand(argument).map(elements -> elements.contains(element))
                                                                     .or(false);
    }

    private static boolean isFile(String argument) {
        return argument.startsWith("@");
    }

    /// The elements picocli reads from an argument file, nested files included.
    private static Result<List<String>> expand(String file) {
        return Result.lift(() -> new CommandLine(CommandSpec.create()).setUnmatchedArgumentsAllowed(true)
                                                                      .parseArgs(file)
                                                                      .unmatched());
    }

    record unused() implements UsageErrors {}
}
