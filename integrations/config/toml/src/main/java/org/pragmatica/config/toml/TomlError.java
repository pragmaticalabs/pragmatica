/*
 *  Copyright (c) 2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.pragmatica.config.toml;

import java.util.List;
import java.util.stream.Collectors;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Result;


/// Typed errors for TOML parsing operations.
///
/// `message()` quotes the file for the operator who holds it. `clientMessage()` names the line and what was expected there and never
/// repeats text of the file (a value, a key or a table name), because a configuration file holds secrets in all three places.
public sealed interface TomlError extends Cause {
    record SyntaxError(int line, String details) implements TomlError {
        @Override
        public String message() {
            return "TOML syntax error at line " + line + ": " + details;
        }

        @Override
        public String clientMessage() {
            return "TOML syntax error at line " + line;
        }
    }

    record InvalidValue(int line, String value, String expectedType) implements TomlError {
        @Override
        public String message() {
            return "Invalid value at line " + line + ": expected " + expectedType + ", got '" + value + "'";
        }

        @Override
        public String clientMessage() {
            return "Invalid value at line " + line + ": expected " + expectedType;
        }
    }

    record UnterminatedString(int line) implements TomlError {
        @Override
        public String message() {
            return "Unterminated string at line " + line;
        }
    }

    record UnterminatedArray(int line) implements TomlError {
        @Override
        public String message() {
            return "Unterminated array at line " + line;
        }
    }

    record UnterminatedMultilineString(int line) implements TomlError {
        @Override
        public String message() {
            return "Unterminated multiline string starting at line " + line;
        }
    }

    /// #1455 — typed reads that found their key PRESENT but not of the asked-for type; raised by
    /// [TomlDocument#requireNoTypeMismatches()] so a load fails naming every such key rather than
    /// silently applying the reader's default to a value the operator wrote.
    record TypeMismatches(List<TomlDocument.TypeMismatch> mismatches) implements TomlError {
        @Override
        public String message() {
            return describing(TomlDocument.TypeMismatch::describe);
        }

        /// Names each key the reader asked for, not its section: a section name is text of the file.
        @Override
        public String clientMessage() {
            return describing(TomlDocument.TypeMismatch::describeExpectation);
        }

        /// The refusal with each mismatch rendered by `description`, for a caller that knows which of its section names are not secrets.
        public String describing(Fn1<String, TomlDocument.TypeMismatch> description) {
            return "Config value(s) present but not of the expected type: " + mismatches.stream()
                                                                                        .map(description::apply)
                                                                                        .collect(Collectors.joining("; "));
        }
    }

    record FileReadFailed(String path, String details) implements TomlError {
        @Override
        public String message() {
            return "Failed to read file '" + path + "': " + details;
        }
    }

    record DuplicateKey(int line, String key) implements TomlError {
        @Override
        public String message() {
            return "Duplicate key at line " + line + ": '" + key + "'";
        }

        @Override
        public String clientMessage() {
            return "Duplicate key at line " + line;
        }
    }

    record InvalidEscapeSequence(int line, String sequence) implements TomlError {
        @Override
        public String message() {
            return "Invalid escape sequence at line " + line + ": '\\" + sequence + "'";
        }

        @Override
        public String clientMessage() {
            return "Invalid escape sequence at line " + line;
        }
    }

    record TableTypeMismatch(int line, String name, String existingType) implements TomlError {
        @Override
        public String message() {
            return "Table type mismatch at line " + line + ": '" + name + "' was previously defined as " + existingType;
        }

        @Override
        public String clientMessage() {
            return "Table type mismatch at line " + line + ": previously defined as " + existingType;
        }
    }

    static TomlError syntaxError(int line, String details) {
        return new SyntaxError(line, details);
    }

    static TomlError invalidValue(int line, String value, String expectedType) {
        return new InvalidValue(line, value, expectedType);
    }

    static TomlError unterminatedString(int line) {
        return new UnterminatedString(line);
    }

    static TomlError unterminatedArray(int line) {
        return new UnterminatedArray(line);
    }

    static TomlError unterminatedMultilineString(int line) {
        return new UnterminatedMultilineString(line);
    }

    static TomlError fileReadFailed(String path, String details) {
        return new FileReadFailed(path, details);
    }

    static TomlError duplicateKey(int line, String key) {
        return new DuplicateKey(line, key);
    }

    static TomlError invalidEscapeSequence(int line, String sequence) {
        return new InvalidEscapeSequence(line, sequence);
    }

    static TomlError tableTypeMismatch(int line, String name, String existingType) {
        return new TableTypeMismatch(line, name, existingType);
    }

    record DuplicateSection(int line, String name) implements TomlError {
        @Override
        public String message() {
            return "Duplicate section at line " + line + ": '" + name + "'";
        }

        @Override
        public String clientMessage() {
            return "Duplicate section at line " + line;
        }
    }

    static TomlError duplicateSection(int line, String name) {
        return new DuplicateSection(line, name);
    }

    record UnsupportedFeature(int line, String feature) implements TomlError {
        @Override
        public String message() {
            return "Unsupported TOML feature at line " + line + ": " + feature;
        }
    }

    static TomlError unsupportedFeature(int line, String feature) {
        return new UnsupportedFeature(line, feature);
    }

    record InvalidSurrogate(int line, String codepoint) implements TomlError {
        @Override
        public String message() {
            return "Invalid Unicode surrogate at line " + line + ": \\u" + codepoint;
        }

        @Override
        public String clientMessage() {
            return "Invalid Unicode surrogate at line " + line;
        }
    }

    static TomlError invalidSurrogate(int line, String codepoint) {
        return new InvalidSurrogate(line, codepoint);
    }

    record DottedKeyConflict(int line, String key, String existingPath) implements TomlError {
        @Override
        public String message() {
            return "Cannot define '" + key
                 + "' at line " + line
                 + ": '" + existingPath
                 + "' is already defined as a value";
        }

        @Override
        public String clientMessage() {
            return "Cannot define the key at line " + line + ": its path is already defined as a value";
        }
    }

    static TomlError dottedKeyConflict(int line, String key, String existingPath) {
        return new DottedKeyConflict(line, key, existingPath);
    }

    default <T> Result<T> result() {
        return Result.failure(this);
    }
}
