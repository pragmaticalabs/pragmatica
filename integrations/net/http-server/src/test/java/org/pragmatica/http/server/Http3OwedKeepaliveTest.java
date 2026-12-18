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

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import io.netty.handler.codec.http3.Http3;
import io.netty.handler.codec.quic.QuicStreamChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.net.tcp.QuicSslContextFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4072: the server keeps a QUIC connection alive only while it owes a response. This is the "no forever-alive" pin: a
/// connection that owes nothing still idles out at the negotiated idle timeout, so a keepalive that ran regardless of
/// the owed count would hold it open until the client gave up.
class Http3OwedKeepaliveTest {
    /// The server's QUIC idle timeout is 5 s and the client's 20 s ([Http3TestClient]): the connection must be gone well
    /// before the client's own bound could end it.
    private static final long SERVER_IDLE_MS = 5_000;
    private static final long CLIENT_IDLE_MS = 20_000;

    /// How long the client waits for the server to idle the connection out after the response: past the 5 s idle timeout, and
    /// well short of the client's own 20 s, so a connection the server kept alive reads as not closed.
    private static final long WAIT_FOR_CLOSE_MS = 12_000;

    private Http3Server server;

    private void start(String name) {
        server = Http3Server.create(HttpServerConfig.httpServerConfig(name, 0),
                                    QuicSslContextFactory.createSelfSignedServer(Http3.supportedApplicationProtocols())
                                                         .flatMap(LiveTls::liveQuicTls)
                                                         .unwrap(),
                                    (_, writer) -> writer.ok("{}"))
                            .await(timeSpan(10).seconds())
                            .unwrap();
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop().await(timeSpan(10).seconds());
        }
    }

    /// A request stream that never sends its HEADERS owes nothing: the connection closes at the server's idle timeout.
    @Test
    void aConnectionThatOwesNothing_closesAtItsIdleTimeout() throws Exception {
        start("h3-owed-nothing");
        var started = System.nanoTime();

        var answer = Http3TestClient.exchange(Http3TestClient.boundPort(server), _ -> {});
        var elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(answer.status()).as(answer.diagnostics()).isEqualTo("closed");
        assertThat(answer.diagnostics()).contains("finish:quic-closed");
        assertThat(elapsedMs).as("closed by the server's idle timeout, not by the client's: " + answer.diagnostics())
                             .isGreaterThanOrEqualTo(SERVER_IDLE_MS - 1_000)
                             .isLessThan(CLIENT_IDLE_MS - 5_000);
    }

    /// The last owed response is answered, and the connection then closes at its idle timeout: the keepalive stops with the
    /// owed count, it does not outlive the request that started it.
    @Test
    void aConnectionWhoseLastOwedResponseWasAnswered_closesAtItsIdleTimeout() throws Exception {
        start("h3-owed-answered");
        var closedAfterMs = new AtomicLong(-1);

        var answer = Http3TestClient.exchange(Http3TestClient.boundPort(server),
                                              stream -> closedAfterMs.set(awaitConnectionClose(stream)));

        assertThat(answer.status()).as(answer.diagnostics()).isEqualTo("200");
        assertThat(closedAfterMs.get()).as("the connection never closed: the keepalive outlived the answered request")
                                       .isGreaterThanOrEqualTo(SERVER_IDLE_MS - 1_000)
                                       .isLessThan(WAIT_FOR_CLOSE_MS);
    }

    /// Sends a complete request, then waits for the connection to close: the time it took, `-1` when it did not close.
    private long awaitConnectionClose(QuicStreamChannel stream) throws InterruptedException {
        var started = System.nanoTime();

        Http3TestClient.finishWith(stream, Http3TestClient.postHeaders(Http3TestClient.boundPort(server)));

        return stream.parent().closeFuture().await(WAIT_FOR_CLOSE_MS, TimeUnit.MILLISECONDS)
               ? (System.nanoTime() - started) / 1_000_000
               : -1;
    }
}
