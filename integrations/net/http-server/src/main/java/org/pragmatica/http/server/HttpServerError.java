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

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;


/// Error types for HTTP server operations.
public sealed interface HttpServerError extends Cause {
    /// Failed to bind to the specified port, on `bindHost` when the config named one (so an address this machine does
    /// not own reads as such, not as a bare port).
    record BindFailed(int port, Throwable cause, Option<String> bindHost) implements HttpServerError {
        @Override
        public String clientMessage() {
            return "HTTP server could not bind its port";
        }

        @Override
        public String message() {
            return "Failed to bind to " + bindHost.map(host -> host + ":" + port)
                                                  .or("port " + port)
                 + ": " + cause.getMessage();
        }
    }

    /// Failed to start server.
    record StartFailed(String reason) implements HttpServerError {
        @Override
        public String message() {
            return "Failed to start HTTP server: " + reason;
        }
    }

    /// The configured bind host is blank or does not resolve to an address at all, so there is no socket address to
    /// listen on (a host that resolves to an address this machine does not own passes here and fails in the bind, as
    /// [BindFailed]); the server refuses to start rather than falling back to every interface, which would widen exposure.
    record BindHostUnresolved(String serverName, String host, Cause cause) implements HttpServerError {
        @Override
        public String message() {
            return "Bind host '" + host
                 + "' of HTTP server '" + serverName
                 + "' could not be resolved: " + cause.message()
                 + "; refusing to start";
        }

        @Override
        public String clientMessage() {
            return "Bind host '" + host
                 + "' of HTTP server '" + serverName
                 + "' could not be resolved: " + cause.clientMessage()
                 + "; refusing to start";
        }
    }

    /// The TLS configuration could not be turned into a server context; the server refuses to start rather
    /// than listening in plain text.
    record TlsFailed(String serverName, int port, Cause cause) implements HttpServerError {
        @Override
        public String message() {
            return "TLS configuration of HTTP server '" + serverName
                 + "' (port " + port
                 + ") failed to build: " + cause.message()
                 + "; refusing to start without TLS";
        }

        @Override
        public String clientMessage() {
            return "TLS configuration of HTTP server '" + serverName
                 + "' (port " + port
                 + ") failed to build: " + cause.clientMessage()
                 + "; refusing to start without TLS";
        }
    }

    /// A certificate rotation was refused because the new TLS material did not build; the listener keeps serving
    /// its current certificate.
    record TlsRotationRefused(String serverName, Cause cause) implements HttpServerError {
        @Override
        public String message() {
            return "TLS certificate rotation of HTTP server '" + serverName
                 + "' refused, keeping the current certificate: " + cause.message();
        }

        @Override
        public String clientMessage() {
            return "TLS certificate rotation of HTTP server '" + serverName
                 + "' refused, keeping the current certificate: " + cause.clientMessage();
        }
    }

    /// #2032: a [LiveTls] holder was offered a context its protocol cannot serve; a refused swap keeps the current one.
    enum TlsContextRefused implements HttpServerError {
        NOT_HTTP1_SERVER("An HTTP/1.1 listener needs a server-side, non-QUIC TLS context"),
        NOT_HTTP3_SERVER("An HTTP/3 listener needs a server-side QUIC TLS context"),
        NOT_HTTP3_ALPN("An HTTP/3 listener needs a QUIC TLS context that offers the h3 ALPN protocol");
        private final String message;
        TlsContextRefused(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }

    /// The request target carried a malformed percent-escape, so it could not be decoded.
    record MalformedRequestTarget(Cause cause) implements HttpServerError {
        @Override
        public String message() {
            return "Request target could not be decoded: " + cause.message();
        }

        @Override
        public String clientMessage() {
            return "Request target could not be decoded: " + cause.clientMessage();
        }
    }

    /// The request target carried more query values than the server reads (#2430); it is refused rather than served
    /// with the excess dropped.
    record TooManyQueryValues(int limit) implements HttpServerError {
        @Override
        public String message() {
            return "Request target carries more than " + limit + " query parameters";
        }
    }
}
