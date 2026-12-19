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
package org.pragmatica.cloud.hetzner;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn3;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;


/// Typed error causes for Hetzner Cloud API operations.
public sealed interface HetznerError extends Cause {
    /// Hetzner API returned an error response.
    record ApiError(int statusCode, String code, String errorMessage) implements HetznerError {
        @Override
        public String message() {
            return "Hetzner API error " + statusCode + " (" + code + "): " + errorMessage;
        }
    }

    /// Rate limit exceeded (HTTP 429).
    record RateLimited(long retryAfterSeconds) implements HetznerError {
        @Override
        public String message() {
            return "Hetzner API rate limited, retry after " + retryAfterSeconds + " seconds";
        }
    }

    /// Failed to parse API response.
    record ParseError(String context, Throwable cause) implements HetznerError {
        @Override
        public String message() {
            return "Failed to parse Hetzner response: " + context + " - " + Causes.fromThrowable(cause).message();
        }

        @Override
        public String clientMessage() {
            return "Failed to parse Hetzner response: " + context + " - " + Causes.fromThrowable(cause).clientMessage();
        }
    }

    /// A paginated listing that cannot be completed: `next_page` failed to advance, or the page cap was
    /// exceeded. Never degraded to a partial list, which would look like the whole inventory. `endpoint`
    /// is the path without its query (a label selector can carry names), `pages` the pages read.
    record PaginationFailed(String endpoint, int pages, String reason, String message) implements HetznerError {
        static final Fn3<PaginationFailed, String, Integer, String> FACTORY = Causes.forThreeValues("Hetzner listing of %s stopped after %s page(s): %s",
                                                                                                    PaginationFailed::new);
    }

    /// A label selector refused before any request: null, blank, or carrying an empty clause (`a=b,`, `,a=b`, `a=b,,c`).
    /// An empty `label_selector=` is not "no filter" to the caller who built it, so the client refuses rather than guess;
    /// the unfiltered list is the no-argument overload. The selector text is not echoed (it can carry names).
    record InvalidLabelSelector(String message) implements HetznerError {
        static final InvalidLabelSelector REFUSED = new InvalidLabelSelector("Refusing Hetzner label selector: must be non-blank with no empty clause; "
                                                                            + "use the no-argument overload for the unfiltered list");
    }

    /// Hetzner error response JSON structure.
    @JsonIgnoreProperties(ignoreUnknown = true)
    record ErrorResponse(@JsonProperty("error") ErrorBody error) {
        /// Error body within the response.
        @JsonIgnoreProperties(ignoreUnknown = true)
        record ErrorBody(String code, String message) {}
    }

    /// Maps an HTTP status code and response body to a HetznerError.
    static HetznerError fromResponse(int statusCode, String body, org.pragmatica.json.JsonMapper mapper) {
        if (statusCode == 429) {
            return new RateLimited(extractRetryAfter(body));
        }

        return mapper.readString(body, ErrorResponse.class)
                     .map(resp -> extractApiError(statusCode, resp))
                     .or(new ApiError(statusCode, "unknown", body));
    }

    private static long extractRetryAfter(String body) {
        return Option.option(body)
                     .filter(b -> b.contains("retry_after"))
                     .flatMap(HetznerError::parseRetryAfterFromJson)
                     .or(60L);
    }

    private static Option<Long> parseRetryAfterFromJson(String body) {
        var colonIdx = body.indexOf(':', body.indexOf("retry_after"));

        return findEndIndex(body, colonIdx).filter(endIdx -> endIdx > colonIdx)
                           .flatMap(endIdx -> parseLongSafe(body.substring(colonIdx + 1, endIdx).trim()));
    }

    private static Option<Integer> findEndIndex(String body, int colonIdx) {
        var commaIdx = body.indexOf(',', colonIdx);
        var braceIdx = body.indexOf('}', colonIdx);

        return Option.option(commaIdx > 0 && (braceIdx < 0 || commaIdx < braceIdx)
                             ? commaIdx
                             : braceIdx).filter(idx -> idx > 0);
    }

    private static Option<Long> parseLongSafe(String value) {
        return Result.lift(() -> Long.parseLong(value)).option();
    }

    private static HetznerError extractApiError(int statusCode, ErrorResponse resp) {
        return new ApiError(statusCode,
                            Option.option(resp.error()).map(ErrorResponse.ErrorBody::code).or("unknown"),
                            Option.option(resp.error()).map(ErrorResponse.ErrorBody::message).or("No details"));
    }
}
