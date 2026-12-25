// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.nio.charset.StandardCharsets;

import org.pragmatica.aether.config.cluster.TypedRefusal;
import org.pragmatica.http.ContentCategory;
import org.pragmatica.http.ContentType;
import org.pragmatica.http.HttpError;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.ProblemDetail;
import org.pragmatica.http.server.ResponseWriter;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.pragmatica.config.toml.PrintedKey.printedKey;


/// Canonical RFC 9457 ProblemDetail emission helper for the management plane.
///
/// Replaces ad-hoc `{"error":"..."}` envelopes scattered across `ManagementRouter`,
/// `ManagementServer` forward/probe error paths, and the inline 404 builder. All
/// management error responses now share one wire shape: `application/problem+json`
/// with the standard `type/title/status/detail/instance` members plus the `requestId`
/// extension for request tracing.
///
/// Cause → status resolution is [ManagementStatus]: one classification for every cause, with the 500 fallback
/// reserved for causes no rule covers and reported when one is met.
public final class ProblemResponses {
    private static final JsonMapper MAPPER = JsonMapper.defaultJsonMapper();

    private static final ContentType CONTENT_TYPE_PROBLEM = ContentType.contentType("application/problem+json",
                                                                                    ContentCategory.JSON);

    private ProblemResponses() {}

    /// Write a ProblemDetail response derived from a Cause: status from [ManagementStatus], detail from the cause's
    /// client text, `type` derived from the cause by `ProblemType.of` (`about:blank` for an untyped cause).
    ///
    /// @param response  the underlying response writer
    /// @param cause     failure cause (status taken from `HttpError.status()`, else 500)
    /// @param instance  request path (becomes the `instance` member)
    /// @param requestId request identifier (extension member)
    @Contract
    public static void writeProblem(ResponseWriter response, Cause cause, String instance, String requestId) {
        writeProblem(response, cause, resolveStatus(cause), HttpError.clientMessage(cause), instance, requestId);
    }

    /// Write a ProblemDetail response for a cause whose status and detail the caller owns (a forward failure that names
    /// its own status, a denial whose text names the plane). The `type` is still derived from the cause, never passed.
    ///
    /// @param response  the underlying response writer
    /// @param cause     failure cause the `type` is derived from
    /// @param status    routing-layer HTTP status (becomes both wire status and `status` member)
    /// @param detail    error detail text (becomes the `detail` member)
    /// @param instance  request path (becomes the `instance` member)
    /// @param requestId request identifier (extension member)
    @Contract
    public static void writeProblem(ResponseWriter response,
                                    Cause cause,
                                    HttpStatus status,
                                    String detail,
                                    String instance,
                                    String requestId) {
        write(response, status, detail, requestId, problemJson(cause, status, detail, instance, requestId));
    }

    /// Write a ProblemDetail response with explicit status and detail and no cause behind it: the `type` is `about:blank`.
    ///
    /// @param response  the underlying response writer
    /// @param status    routing-layer HTTP status (becomes both wire status and `status` member)
    /// @param detail    error detail text (becomes the `detail` member)
    /// @param instance  request path (becomes the `instance` member)
    /// @param requestId request identifier (extension member)
    @Contract
    public static void writeProblem(ResponseWriter response,
                                    HttpStatus status,
                                    String detail,
                                    String instance,
                                    String requestId) {
        write(response,
              status,
              detail,
              requestId,
              MAPPER.writeAsString(ProblemDetail.problemDetail(status, detail, printedKey(instance), requestId)));
    }

    /// The problem body for a cause: the RFC 9457 members, plus the `code` extension member when the cause is a
    /// [TypedRefusal] (#686), so a client classifies the refusal by its code rather than by the status alone.
    private static Result<String> problemJson(Cause cause,
                                              HttpStatus status,
                                              String detail,
                                              String instance,
                                              String requestId) {
        var problem = ProblemDetail.problemDetail(cause, status, detail, printedKey(instance), requestId);

        return switch (cause) {
            case TypedRefusal typed -> MAPPER.writeAsString(CodedProblem.codedProblem(problem, typed.code()));
            default -> MAPPER.writeAsString(problem);
        };
    }

    @Contract
    private static void write(ResponseWriter response,
                              HttpStatus status,
                              String detail,
                              String requestId,
                              Result<String> body) {
        var serverStatus = toServerStatus(status.code());

        body.onSuccess(json -> response.header(ResponseWriter.X_REQUEST_ID, requestId)
                                       .write(serverStatus,
                                              json.getBytes(StandardCharsets.UTF_8),
                                              CONTENT_TYPE_PROBLEM))
            .onFailure(_ -> response.error(serverStatus, detail));
    }

    /// [ProblemDetail] with the `code` extension member (RFC 9457 section 3.2).
    record CodedProblem(String type,
                        String title,
                        int status,
                        Option<String> detail,
                        Option<String> instance,
                        String requestId,
                        String code) {
        static CodedProblem codedProblem(ProblemDetail problem, String code) {
            return new CodedProblem(problem.type(),
                                    problem.title(),
                                    problem.status(),
                                    problem.detail(),
                                    problem.instance(),
                                    problem.requestId(),
                                    code);
        }
    }

    /// Render a ProblemDetail as JSON bytes — used by paths that must bypass `ResponseWriter`
    /// (e.g. inline construction of `HttpResponseData` for the cluster-forward channel).
    /// Falls back to the legacy `{"error":"..."}` envelope on serialization failure.
    public static byte[] renderProblemBytes(HttpStatus status, String detail, String instance, String requestId) {
        var problem = ProblemDetail.problemDetail(status, detail, printedKey(instance), requestId);

        return MAPPER.writeAsString(problem)
                     .map(json -> json.getBytes(StandardCharsets.UTF_8))
                     .or(() -> ("{\"error\":\"" + escapeJson(detail) + "\"}").getBytes(StandardCharsets.UTF_8));
    }

    public static String problemContentType() {
        return "application/problem+json";
    }

    /// The status the funnel answers for a cause. Total: every cause gets one, through the single classification in
    /// [ManagementStatus]; a cause no rule covers answers 500 and is reported there.
    static HttpStatus resolveStatus(Cause cause) {
        return ManagementStatus.statusOf(cause);
    }

    private static org.pragmatica.http.HttpStatus toServerStatus(int code) {
        for (var status : org.pragmatica.http.HttpStatus.values()) {
            if (status.code() == code) {
                return status;
            }
        }

        return org.pragmatica.http.HttpStatus.INTERNAL_SERVER_ERROR;
    }

    // RET-06: defensive null-coalescing when serializing a possibly-absent string field to JSON.
    @SuppressWarnings("JBCT-RET-06")
    private static String escapeJson(String s) {
        return s == null
               ? ""
               : s.replace("\\", "\\\\")
                  .replace("\"", "\\\"")
                  .replace("\n", "\\n")
                  .replace("\r", "\\r");
    }
}
