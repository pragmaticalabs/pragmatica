// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.forge.load;

import java.util.List;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;

import static org.pragmatica.lang.Result.success;


public sealed interface LoadConfigError extends Cause {
    record ParseFailed(String details) implements LoadConfigError {
        public static Result<ParseFailed> parseFailed(String details) {
            return success(new ParseFailed(details));
        }

        @Override
        public String message() {
            return "Failed to parse load config: " + details;
        }

        @Override
        public String clientMessage() {
            return "Failed to parse the load config";
        }
    }

    record ValidationFailed(List<String> errors) implements LoadConfigError {
        public static Result<ValidationFailed> validationFailed(List<String> errors) {
            return success(new ValidationFailed(errors));
        }

        @Override
        public String message() {
            return "Load config validation failed: " + String.join("; ", errors);
        }
    }

    record FileReadFailed(String path, Throwable cause) implements LoadConfigError {
        @Override
        public String clientMessage() {
            return "Load configuration file could not be read";
        }

        public static Result<FileReadFailed> fileReadFailed(String path, Throwable cause) {
            return success(new FileReadFailed(path, cause));
        }

        @Override
        public String message() {
            return "Cannot read load config file: " + path + " - " + cause.getMessage();
        }
    }

    record PatternInvalid(String pattern, String reason) implements LoadConfigError {
        public static Result<PatternInvalid> patternInvalid(String pattern, String reason) {
            return success(new PatternInvalid(pattern, reason));
        }

        @Override
        public String message() {
            return "Invalid pattern '" + pattern + "': " + reason;
        }
    }

    record unused() implements LoadConfigError {
        @Override
        public String message() {
            return "";
        }
    }
}
