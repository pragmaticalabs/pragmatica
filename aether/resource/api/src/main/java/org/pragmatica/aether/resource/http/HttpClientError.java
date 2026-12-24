// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.http;

import org.pragmatica.lang.Cause;


public sealed interface HttpClientError extends Cause {
    record SerializationFailed(String message) implements HttpClientError {
        @Override
        public String clientMessage() {
            return "Serialization failed";
        }
    }

    /// The request could not be built at all — a URI that does not parse, has no scheme, or a header
    /// name/value the JDK refuses. Terminal: the same arguments produce the same refusal (#270 R6).
    record InvalidRequest(String uri, String detail) implements HttpClientError, Cause.Terminal {
        @Override
        public String message() {
            return "Invalid request for " + uri + ": " + detail;
        }

        @Override
        public String clientMessage() {
            return "Invalid HTTP request";
        }
    }

    record DeserializationFailed(String detail, String responseBody) implements HttpClientError {
        @Override
        public String message() {
            return "Deserialization failed: " + detail;
        }

        @Override
        public String clientMessage() {
            return "Deserialization failed";
        }
    }

    record RequestFailed(int statusCode, String responseBody) implements HttpClientError {
        @Override
        public String message() {
            return "HTTP " + statusCode + ": " + responseBody;
        }
    }

    record RequestFailedWithBody(int statusCode, Object parsedError, String rawBody) implements HttpClientError {
        @Override
        public String message() {
            return "HTTP " + statusCode + ": " + parsedError;
        }
    }
}
