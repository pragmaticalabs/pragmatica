// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.net.http.HttpRequest;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;

import static org.pragmatica.lang.Result.success;


/// A management API key that can be sent. Every request takes its key as this type, so a key from any source has
/// passed the one check here before it reaches a header.
public record ApiKey(String value) {
    private static final String HEADER = "X-API-Key";

    /// `source` names the option, the environment variable or the setting the key came from, never the key.
    public static Result<ApiKey> apiKey(String source, String value) {
        return apiKey(value, new UnusableApiKey(source));
    }

    /// The JDK refuses a header value holding a control character or a character above U+00FF, and quotes the
    /// whole value in the refusal, so such a key is stopped here, unechoed.
    static Result<ApiKey> apiKey(String value, Cause unusable) {
        return value.chars()
                    .allMatch(ApiKey::isHeaderChar)
               ? success(new ApiKey(value))
               : unusable.result();
    }

    private static boolean isHeaderChar(int c) {
        return c == '\t' || (c >= ' '
                             && c != 0x7F
                             && c <= 0xFF);
    }

    public HttpRequest.Builder attachTo(HttpRequest.Builder builder) {
        return builder.header(HEADER, value);
    }

    /// The key itself stays out of any text built from this object.
    @Override
    public String toString() {
        return "ApiKey[hidden]";
    }

    public record UnusableApiKey(String origin) implements Cause {
        @Override
        public String message() {
            return "The API key from " + origin
                 + " cannot be sent: it holds a line break, another control character or a character above U+00FF.";
        }
    }
}
