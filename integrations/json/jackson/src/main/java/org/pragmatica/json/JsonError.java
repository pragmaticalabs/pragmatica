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
 *
 */
package org.pragmatica.json;

import java.util.stream.Collectors;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.Causes;

import tools.jackson.core.JacksonException;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.core.exc.StreamWriteException;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.exc.InvalidDefinitionException;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.exc.UnrecognizedPropertyException;


/// Typed error causes for JSON serialization/deserialization operations.
/// Maps common Jackson exceptions to domain-friendly error types with context.
public sealed interface JsonError extends Cause {
    /// Serialization failed (converting object to JSON).
    record SerializationFailed(String details, Option<Throwable> cause) implements JsonError {
        @Override
        public String clientMessage() {
            return "JSON serialization failed";
        }

        public static SerializationFailed serializationFailed(String details) {
            return new SerializationFailed(details, Option.none());
        }

        public static SerializationFailed serializationFailed(String details, Throwable cause) {
            return new SerializationFailed(details, Option.option(cause));
        }

        @Override
        public String message() {
            return "Serialization failed: " + details;
        }
    }

    /// Deserialization failed (converting JSON to object).
    record DeserializationFailed(String details, Option<Throwable> cause) implements JsonError {
        @Override
        public String clientMessage() {
            return "JSON deserialization failed";
        }

        public static DeserializationFailed deserializationFailed(String details) {
            return new DeserializationFailed(details, Option.none());
        }

        public static DeserializationFailed deserializationFailed(String details, Throwable cause) {
            return new DeserializationFailed(details, Option.option(cause));
        }

        @Override
        public String message() {
            return "Deserialization failed: " + details;
        }
    }

    /// A read was refused by our own deserializer code: a value object's factory refusing its value, a missing or null
    /// member, a `Patch` in an unsupported position. The refusal is a typed cause, carried as `origin`: its
    /// `clientMessage()` is what the client reads, as it is on the generated codecs' path, never the text of Jackson's
    /// exception that wrapped it (that stays in `details`, for logs).
    record Refused(String details, Cause origin) implements JsonError, Cause.Wrapped {
        public static Refused refused(String details, Cause origin) {
            return new Refused(details, origin);
        }

        @Override
        public String clientMessage() {
            return origin.clientMessage();
        }

        @Override
        public String message() {
            return "Deserialization failed: " + details;
        }
    }

    /// Invalid JSON syntax (parse error).
    record InvalidJson(String details, Option<String> locationInfo) implements JsonError {
        @Override
        public String clientMessage() {
            return "Invalid JSON";
        }

        public static InvalidJson invalidJson(String details) {
            return new InvalidJson(details, Option.none());
        }

        public static InvalidJson invalidJson(String details, Option<String> locationInfo) {
            return new InvalidJson(details, locationInfo);
        }

        @Override
        public String message() {
            return locationInfo.map(loc -> "Invalid JSON at " + loc + ": " + details)
                               .or("Invalid JSON: " + details);
        }
    }

    /// Type mismatch during deserialization.
    record TypeMismatch(String expectedType, String actualValue, Option<String> path) implements JsonError {
        public static TypeMismatch typeMismatch(String expectedType, String actualValue) {
            return new TypeMismatch(expectedType, actualValue, Option.none());
        }

        public static TypeMismatch typeMismatch(String expectedType, String actualValue, String path) {
            // #772: Jackson's getPathReference() returns "" (not null) for a root-level/pathless
            // mismatch — e.g. a missing request body — so Option.option's null-only filter left a
            // blank path present and message() rendered a dangling "... at " suffix.
            return new TypeMismatch(expectedType,
                                    actualValue,
                                    Option.option(path).filter(p -> !p.isBlank()));
        }

        /// The client reads the request's own diagnostics only: the expected type and the field path. `actualValue` is
        /// cut from Jackson's exception text, so it stays in `message()`, for logs.
        @Override
        public String clientMessage() {
            var base = "Type mismatch: expected " + expectedType;

            return path.map(p -> base + " at " + p)
                       .or(base);
        }

        @Override
        public String message() {
            var base = "Type mismatch: expected " + expectedType + ", got " + actualValue;

            return path.map(p -> base + " at " + p)
                       .or(base);
        }
    }

    /// An object member no component of the target type declares, refused by a mapper that fails on unknown properties.
    /// `path` is the member's place in the request, such as `canary.stages[1].observeMinutes`; it is the client's own
    /// text, so the client reads it.
    record UnknownField(String path) implements JsonError {
        public static UnknownField unknownField(String path) {
            return new UnknownField(path);
        }

        @Override
        public String message() {
            return "Unknown field '" + path + "'";
        }
    }

    /// Path not found during field extraction.
    record PathNotFound(String path) implements JsonError {
        public static PathNotFound pathNotFound(String path) {
            return new PathNotFound(path);
        }

        @Override
        public String message() {
            return "Path not found: " + path;
        }
    }

    /// Maps Jackson exceptions to typed JsonError causes.
    ///
    /// @param throwable Exception to map
    ///
    /// @return Corresponding Cause (JsonError for known types, generic Cause otherwise)
    static Cause fromException(Throwable throwable) {
        return refusalOf(throwable).<Cause> map(refusal -> Refused.refused(throwable.getMessage(),
                                                                           refusal))
                        .or(() -> mapped(throwable));
    }

    // The single reader of a refusal: it travels inside the exception Jackson wraps it in, as the deserializer threw it.
    private static Option<Cause> refusalOf(Throwable throwable) {
        return throwable instanceof JsonRefusal refusal
               ? Option.some(refusal.refusal())
               : Option.option(throwable.getCause()).flatMap(JsonError::refusalOf);
    }

    private static Cause mapped(Throwable throwable) {
        return switch (throwable) {
            // Serialization failures (write-side)
            case StreamWriteException e -> SerializationFailed.serializationFailed(e.getMessage(), e);
            // An undeclared member; checked before its MismatchedInputException supertype
            case UnrecognizedPropertyException e -> UnknownField.unknownField(fieldPath(e));
            // Type mismatches during deserialization
            case MismatchedInputException e -> TypeMismatch.typeMismatch(Option.option(e.getTargetType()).map(Class::getSimpleName).or("unknown"),
                                                                         extractValue(e),
                                                                         e.getPathReference());
            case InvalidDefinitionException e -> TypeMismatch.typeMismatch(Option.option(e.getType()).map(t -> t.getTypeName()).or("unknown"),
                                                                           "invalid definition: " + e.getOriginalMessage(),
                                                                           e.getPathReference());
            // JSON parsing errors (malformed JSON)
            case StreamReadException e -> InvalidJson.invalidJson(e.getMessage(), extractLocation(e));
            // General databind failures
            case DatabindException e -> DeserializationFailed.deserializationFailed(e.getMessage(), e);
            // Other Jackson exceptions
            case JacksonException e -> DeserializationFailed.deserializationFailed(e.getMessage(), e);
            // Non-Jackson exceptions - use generic wrapper
            default -> Causes.fromThrowable(throwable);
        };
    }

    private static String fieldPath(JacksonException failure) {
        var path = failure.getPath()
                          .stream()
                          .map(JsonError::pathSegment)
                          .collect(Collectors.joining());

        return path.startsWith(".")
               ? path.substring(1)
               : path;
    }

    private static String pathSegment(JacksonException.Reference reference) {
        return Option.option(reference.getPropertyName())
                     .map(name -> "." + name)
                     .or(() -> "[" + reference.getIndex() + "]");
    }

    private static String extractValue(MismatchedInputException e) {
        return Option.option(e.getMessage())
                     .filter(msg -> msg.contains("Cannot deserialize value of type"))
                     .flatMap(JsonError::extractValueFromMessage)
                     .or("unknown");
    }

    private static Option<String> extractValueFromMessage(String msg) {
        return Option.option(msg.indexOf("from "))
                     .filter(fromIdx -> fromIdx > 0)
                     .flatMap(fromIdx -> extractSubstring(msg, fromIdx + 5));
    }

    private static Option<String> extractSubstring(String msg, int startIdx) {
        return Option.option(msg.indexOf(" ", startIdx))
                     .filter(endIdx -> endIdx > startIdx)
                     .map(endIdx -> msg.substring(startIdx, endIdx));
    }

    private static Option<String> extractLocation(StreamReadException e) {
        return Option.option(e.getLocation()).map(loc -> "line " + loc.getLineNr() + ", column " + loc.getColumnNr());
    }
}
