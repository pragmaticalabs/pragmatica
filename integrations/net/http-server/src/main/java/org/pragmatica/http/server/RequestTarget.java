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
package org.pragmatica.http.server;

import java.util.List;

import org.pragmatica.http.QueryParams;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import io.netty.handler.codec.http.HttpConstants;
import io.netty.handler.codec.http.QueryStringDecoder;


/// The decoded path and query of a request target, the one place either transport percent-decodes it (#2419): HTTP/1.1
/// and HTTP/3 both build `HttpRequest.path()` and `HttpRequest.queryParams()` from this, so a handler sees the same
/// values whichever transport carried the request. The path keeps `+` literal; only the query reads it as a space.
/// Everything past this point treats the values as decoded and never decodes them again (#2420).
record RequestTarget(String path, QueryParams queryParams) {
    /// The most query values a target may carry (#2430), on both transports.
    static final int MAX_QUERY_VALUES = 1024;
    private static final Cause TOO_MANY_QUERY_VALUES = new HttpServerError.TooManyQueryValues(MAX_QUERY_VALUES);

    /// A malformed percent-escape (`%zz`, a lone `%`) is a failure, not a throw, and so is a query with more than
    /// [#MAX_QUERY_VALUES] values: each transport answers either 400. Netty's decoder drops the excess without a word,
    /// so it is asked for one value more than the bound, and a target that fills that extra place is refused rather
    /// than served as a cut list.
    static Result<RequestTarget> requestTarget(String uri) {
        return Result.lift(t -> new HttpServerError.MalformedRequestTarget(Causes.fromThrowable(t)),
                           () -> decode(uri))
                     .filter(TOO_MANY_QUERY_VALUES, RequestTarget::withinQueryBound);
    }

    /// The target for classification before dispatch: an undecodable or over-long one keeps its undecoded path and no
    /// query, so the gate never throws. The transport still answers it 400 at dispatch, so no handler sees this value.
    static RequestTarget lenientTarget(String uri) {
        return requestTarget(uri).or(() -> undecoded(uri));
    }

    private static RequestTarget undecoded(String uri) {
        var queryStart = uri.indexOf('?');

        return new RequestTarget(queryStart < 0
                                 ? uri
                                 : uri.substring(0, queryStart),
                                 QueryParams.empty());
    }

    private boolean withinQueryBound() {
        return queryParams.asMap()
                          .values()
                          .stream()
                          .mapToInt(List::size)
                          .sum() <= MAX_QUERY_VALUES;
    }

    private static RequestTarget decode(String uri) {
        var decoder = new QueryStringDecoder(uri, HttpConstants.DEFAULT_CHARSET, true, MAX_QUERY_VALUES + 1);

        return new RequestTarget(decoder.path(),
                                 QueryParams.queryParams(decoder.parameters()));
    }
}
