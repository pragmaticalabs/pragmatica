// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
package org.pragmatica.aether.cli;

import java.nio.charset.CharacterCodingException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

import org.pragmatica.lang.Cause;

import static org.pragmatica.lang.Option.option;


/// A file named on the command line that could not be read: the file and why. A failure without a wording of its own
/// is reported with the text of the read that failed, which holds no part of the file's content.
public record UnreadableFile(Path path, String reason) implements Cause {
    public static UnreadableFile unreadableFile(Path path, Throwable failure) {
        return new UnreadableFile(path, reasonFor(path, failure));
    }

    private static String reasonFor(Path path, Throwable failure) {
        if (Files.isDirectory(path)) {
            return "it is a directory";
        }

        return switch (failure) {
            case NoSuchFileException _ -> "it does not exist";
            case AccessDeniedException _ -> "permission denied";
            case CharacterCodingException _ -> "it is not UTF-8 text";
            default -> "it could not be read (" + readText(failure) + ")";
        };
    }

    private static String readText(Throwable failure) {
        return option(failure.getMessage()).or(failure.getClass().getSimpleName());
    }

    @Override
    public String message() {
        return "Cannot read file '" + path + "': " + reason;
    }
}
