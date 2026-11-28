// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.pragmatica.http.ContentType;
import org.pragmatica.http.Headers;
import org.pragmatica.http.HttpMethod;
import org.pragmatica.http.HttpRequest;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.QueryParams;
import org.pragmatica.http.server.ResponseWriter;

/// Drives one request through the production request path (`AppHttpServerAdapter.handleRequest`, which runs `handleRequestInScope`) with a
/// writer that records EVERY response written, so a test sees how many answers a request got, not only the last. The dispatch is synchronous
/// for a request without an upload: the answers are complete when `dispatch` returns.
final class RecordedDispatch {
    private RecordedDispatch() {}

    /// One response written to the writer: its status, body, and the headers set before it was written.
    record Answer(HttpStatus status, String body, Map<String, String> headers) {
        boolean mentions(String text) {
            return body.contains(text);
        }
    }

    static List<Answer> dispatch(AppHttpServer server, String method, String path) {
        var answers = new CopyOnWriteArrayList<Answer>();
        var headers = new ConcurrentHashMap<String, String>();
        var writer = new ResponseWriter() {
            @Override
            public void write(HttpStatus status, byte[] body, ContentType contentType) {
                answers.add(new Answer(status, new String(body, StandardCharsets.UTF_8), Map.copyOf(headers)));
            }

            @Override
            public ResponseWriter header(String name, String value) {
                headers.put(name, value);

                return this;
            }
        };

        ((AppHttpServerAdapter) server).handleRequest(new PlainRequest("req-" + method + path, HttpMethod.valueOf(method), path), writer);

        return List.copyOf(answers);
    }

    private record PlainRequest(String requestId, HttpMethod method, String path) implements HttpRequest {
        @Override
        public Headers headers() {
            return Headers.headers(Map.of());
        }

        @Override
        public QueryParams queryParams() {
            return QueryParams.queryParams(Map.of());
        }

        @Override
        public byte[] body() {
            return new byte[0];
        }
    }
}
