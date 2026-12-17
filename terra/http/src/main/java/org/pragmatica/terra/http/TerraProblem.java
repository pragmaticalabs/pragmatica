// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.terra.http;

import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.http.handler.HttpResponseData;
import org.pragmatica.http.ContentCategory;
import org.pragmatica.http.ContentType;
import org.pragmatica.http.HttpError;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.ProblemDetail;
import org.pragmatica.http.ProblemDetailJson;
import org.pragmatica.http.server.ResponseWriter;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;


/// #2791: the error answers Terra writes itself (a route miss, a failed dispatch, a refused admission) are RFC 9457
/// problem documents, encoded by the same generated codec as the slice router's, so a Terra route answers every error
/// as `application/problem+json`, as it does on Aether.
sealed interface TerraProblem {
    String PROBLEM_JSON = "application/problem+json";
    ContentType CONTENT_TYPE = ContentType.contentType(PROBLEM_JSON, ContentCategory.JSON);

    /// The problem as a router answer, for a failure Terra answers inside the routing path with no cause behind it
    /// (a route miss): its `type` is `about:blank`.
    static HttpResponseData response(HttpStatus status, String detail, String path, String requestId) {
        return answer(ProblemDetail.problemDetail(status, detail, path, requestId), Map.of());
    }

    /// The problem as a router answer for a failure with a cause behind it: the `type` is derived from the cause.
    static HttpResponseData response(Cause cause, HttpStatus status, String detail, String path, String requestId) {
        return answer(ProblemDetail.problemDetail(cause, status, detail, path, requestId), Map.of());
    }

    /// The problem as a router answer for a refusal: its status, its headers (a 401 keeps its challenge) and its client
    /// text, the `type` derived from its origin. Mount calls answer through here, as slice routes do through the router.
    static HttpResponseData refusal(HttpError error, String path, String requestId) {
        return answer(ProblemDetail.fromHttpError(error, path, requestId), error.responseHeaders());
    }

    /// The problem written straight to the transport, for a request refused before routing (no cause behind it).
    @Contract
    static void write(ResponseWriter writer, HttpStatus status, String detail, String path, String requestId) {
        writer.write(status,
                     ProblemDetailJson.CODEC.encode(ProblemDetail.problemDetail(status, detail, path, requestId)),
                     CONTENT_TYPE);
    }

    private static HttpResponseData answer(ProblemDetail problem, Map<String, String> headers) {
        return HttpResponseData.httpResponseData(problem.status(),
                                                 withProblemContentType(headers),
                                                 ProblemDetailJson.CODEC.encode(problem));
    }

    private static Map<String, String> withProblemContentType(Map<String, String> headers) {
        return Stream.concat(headers.entrySet()
                                    .stream()
                                    .filter(entry -> !entry.getKey()
                                                           .equalsIgnoreCase("Content-Type")),
                             Stream.of(Map.entry("Content-Type", PROBLEM_JSON)))
                     .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    record unused() implements TerraProblem {}
}
