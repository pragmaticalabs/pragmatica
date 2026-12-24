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

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.http.HttpRequest;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.pragmatica.http.websocket.WebSocketEndpoint.webSocketEndpoint;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #2406: RFC 9112 §3.2 — an HTTP/1.1 request that lacks a `Host` field line, or whose single `Host` value is not
/// `uri-host [ ":" port ]` (RFC 3986 §3.2.2, §3.2.3), is answered 400 with the connection closed, and never dispatched.
/// An HTTP/1.0 request without `Host` is served. The rule holds on every path a request takes: aggregated, streamed
/// (`/stream`, a [Disposition.Stream] route) and a WebSocket upgrade (`/ws`). Real server, raw socket, through the real
/// pipeline, as [HttpDuplicateHostTest] does for more than one `Host` line (#2386).
class HttpHostFieldTest {
    private static final List<String> INVALID = List.of("a b", "a/b", "u@h", "h:port", "[::1", "h:80:90");
    private static final List<String> VALID = List.of("localhost", "127.0.0.1:8080", "[::1]", "[::1]:8080", "h:", "a%20b", "");

    private final Recorder recorder = new Recorder();
    private final List<RecordingSink> sinks = new CopyOnWriteArrayList<>();
    private HttpServer server;

    @BeforeEach
    void start() {
        var config = HttpServerConfig.httpServerConfig("host-field", 0)
                                     .withWebSocket(webSocketEndpoint("/ws", () -> (_, _) -> {}))
                                     .withClassifier(head -> head.path().equals("/stream")
                                                             ? new Disposition.Stream(1024L * 1024, Option.none(), sink())
                                                             : Disposition.aggregate(1024L * 1024));

        server = HttpServer.httpServer(config, recorder)
                           .await(timeSpan(10).seconds())
                           .unwrap();
    }

    @AfterEach
    void stop() {
        server.stop().await(timeSpan(10).seconds());
    }

    @Test
    void missingHost_isRefused400_andNeverDispatched_aggregated() throws IOException {
        assertRefused("GET / HTTP/1.1\r\nConnection: close\r\n\r\n");
    }

    @Test
    void missingHost_isRefused400_andNeverDispatched_streamed() throws IOException {
        assertRefused("POST /stream HTTP/1.1\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello");
    }

    @Test
    void missingHost_isRefused400_andNeverUpgraded_webSocket() throws IOException {
        assertRefused(upgrade(""));
    }

    @Test
    void missingHost_closesTheConnection_evenWhenKeepAliveWasAsked() throws IOException {
        assertRefused("GET / HTTP/1.1\r\n\r\n");
    }

    @Test
    void invalidHost_isRefused400_andNeverDispatched_aggregated() {
        assertSoftly(softly -> INVALID.forEach(value -> softly.assertThat(status(get("/", value)))
                                                              .as("Host: %s", value)
                                                              .isEqualTo(400)));
        assertThat(recorder.requests()).as("no invalid Host reaches the handler").isEmpty();
    }

    @Test
    void invalidHost_isRefused400_andNeverDispatched_streamed() {
        assertSoftly(softly -> INVALID.forEach(value -> softly.assertThat(status(post("/stream", value)))
                                                              .as("streamed, Host: %s", value)
                                                              .isEqualTo(400)));
        assertThat(sinks).as("no invalid Host reaches a sink with a body").allSatisfy(sink -> assertThat(sink.bytes()).isZero());
        assertThat(sinks).allSatisfy(sink -> assertThat(sink.terminals()).doesNotContain("complete"));
    }

    @Test
    void invalidHost_isRefused400_andNeverUpgraded_webSocket() {
        assertSoftly(softly -> INVALID.forEach(value -> softly.assertThat(status(upgrade("Host: " + value + "\r\n")))
                                                              .as("upgrade, Host: %s", value)
                                                              .isEqualTo(400)));
    }

    @Test
    void validHost_isServed_inEveryShape() {
        assertSoftly(softly -> VALID.forEach(value -> softly.assertThat(status(get("/", value)))
                                                            .as("Host: '%s'", value)
                                                            .isEqualTo(200)));
        assertThat(recorder.requests()).hasSize(VALID.size());
    }

    @Test
    void validHost_isServed_streamed() {
        assertThat(status(post("/stream", "[::1]:8080"))).isEqualTo(200);
    }

    @Test
    void validHost_isUpgraded() throws IOException {
        try (var socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(upgrade("Host: localhost:8080\r\n").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();

            assertThat(new String(socket.getInputStream().readNBytes(12), StandardCharsets.US_ASCII)).isEqualTo("HTTP/1.1 101");
        }
    }

    /// RFC 9112 §3.2: the Host requirement is for HTTP/1.1; an HTTP/1.0 request has no such rule and is served.
    @Test
    void http10WithoutHost_isServed_aggregated() throws IOException {
        assertThat(rawStatus("GET / HTTP/1.0\r\n\r\n")).isEqualTo(200);
        assertThat(recorder.requests()).hasSize(1);
    }

    @Test
    void http10WithoutHost_isServed_streamed() throws IOException {
        assertThat(rawStatus("POST /stream HTTP/1.0\r\nContent-Length: 5\r\n\r\nhello")).isEqualTo(200);
    }

    private RecordingSink sink() {
        var sink = new RecordingSink();

        sinks.add(sink);

        return sink;
    }

    private void assertRefused(String raw) throws IOException {
        assertThat(rawStatus(raw)).isEqualTo(400);
        assertThat(recorder.requests()).as("a request without a valid Host must not be dispatched").isEmpty();
        assertThat(sinks).allSatisfy(sink -> assertThat(sink.terminals()).doesNotContain("complete"));
    }

    private static String get(String path, String host) {
        return "GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n";
    }

    private static String post(String path, String host) {
        return "POST " + path + " HTTP/1.1\r\nHost: " + host + "\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello";
    }

    /// An upgrade request to `/ws`, carrying `hostLine` (a whole header line with its CRLF, or nothing) as its Host.
    private static String upgrade(String hostLine) {
        return "GET /ws HTTP/1.1\r\n" + hostLine + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
               + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n";
    }

    private int status(String raw) {
        try {
            return rawStatus(raw);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /// Everything the server sent before it closed the connection: a connection left open fails the read by timeout.
    private int rawStatus(String raw) throws IOException {
        try (var socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(raw.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();

            var response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);

            return Integer.parseInt(response.substring(9, 12));
        }
    }

    /// Keeps every request the server dispatched and answers 200.
    private static final class Recorder implements BiConsumer<HttpRequest, ResponseWriter> {
        private final List<HttpRequest> requests = new CopyOnWriteArrayList<>();

        @Override
        public void accept(HttpRequest request, ResponseWriter writer) {
            requests.add(request);
            writer.ok("{}");
        }

        List<HttpRequest> requests() {
            return List.copyOf(requests);
        }
    }
}
