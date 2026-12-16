/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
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
package org.pragmatica.http;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.json.Json;


/// RFC 9457 Problem Details for HTTP APIs.
///
/// Provides a standardized format for returning error information in HTTP responses.
/// See [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) (supersedes RFC 7807, fully backward-compatible).
///
/// Serialized as `application/problem+json`. All five standard members are supported.
/// Extension member `requestId` is mandatory for request tracing per Aether conventions.
///
/// `type` is set only through the cause-taking factories, which derive it from the cause by [ProblemType] (#2791); there
/// is no factory taking a type string. The canonical constructor stays public because a record's constructor is as
/// visible as the record, and the wire decoder (and a round-trip test) must build any received value.
///
/// @param type      URI reference identifying the problem type: derived from the cause by [ProblemType], else "about:blank"
/// @param title     Short human-readable summary of the problem type
/// @param status    HTTP status code
/// @param detail    Human-readable explanation specific to this occurrence (Section 3.1.4)
/// @param instance  URI reference identifying the specific occurrence (Section 3.1.5)
/// @param requestId Unique identifier for the request (extension member per Section 3.2)
@Json
public record ProblemDetail(String type,
                            String title,
                            int status,
                            Option<String> detail,
                            Option<String> instance,
                            String requestId) {
    /// Create a ProblemDetail from an HttpError. The type is derived from the error's origin ([ProblemType#of(Cause)]).
    ///
    /// @param error     The HTTP error
    /// @param instance  Request path/URI
    /// @param requestId Request identifier
    /// @return ProblemDetail instance
    public static ProblemDetail fromHttpError(HttpError error, String instance, String requestId) {
        return new ProblemDetail(ProblemType.of(error),
                                 error.status().message(),
                                 error.status().code(),
                                 Option.option(extractDetail(error)),
                                 Option.option(instance),
                                 requestId);
    }

    /// Create a ProblemDetail from a generic Cause (defaults to 500 Internal Server Error). The type is derived from
    /// the cause ([ProblemType#of(Cause)]).
    ///
    /// @param cause     The error cause
    /// @param instance  Request path/URI
    /// @param requestId Request identifier
    /// @return ProblemDetail instance
    public static ProblemDetail fromCause(Cause cause, String instance, String requestId) {
        return problemDetail(cause,
                             HttpStatus.INTERNAL_SERVER_ERROR,
                             HttpError.clientMessage(cause),
                             instance,
                             requestId);
    }

    /// Create a ProblemDetail for a cause with the status and detail the emitter chose. The type is derived from the
    /// cause ([ProblemType#of(Cause)]); this and the other cause-taking factories are the only way to set `type`.
    ///
    /// @param cause     The error cause the type is derived from
    /// @param status    HTTP status
    /// @param detail    Error detail message
    /// @param instance  Request path/URI
    /// @param requestId Request identifier
    /// @return ProblemDetail instance
    public static ProblemDetail problemDetail(Cause cause,
                                              HttpStatus status,
                                              String detail,
                                              String instance,
                                              String requestId) {
        return new ProblemDetail(ProblemType.of(cause),
                                 status.message(),
                                 status.code(),
                                 Option.option(detail),
                                 Option.option(instance),
                                 requestId);
    }

    /// Create a ProblemDetail with no cause behind it (a route miss, a refused admission): the type is `about:blank`.
    ///
    /// @param status    HTTP status
    /// @param detail    Error detail message
    /// @param instance  Request path/URI
    /// @param requestId Request identifier
    /// @return ProblemDetail instance
    public static ProblemDetail problemDetail(HttpStatus status, String detail, String instance, String requestId) {
        return new ProblemDetail(ProblemType.ABOUT_BLANK,
                                 status.message(),
                                 status.code(),
                                 Option.option(detail),
                                 Option.option(instance),
                                 requestId);
    }

    private static String extractDetail(HttpError error) {
        // The origin's client-safe message, never the chain below it (an origin may itself be an HttpError)
        return error.source()
                    .map(HttpError::clientMessage)
                    .or(error.status().message());
    }
}
