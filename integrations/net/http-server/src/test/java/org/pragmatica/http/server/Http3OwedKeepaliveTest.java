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

import io.netty.handler.codec.http3.Http3;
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

    private Http3Server server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop().await(timeSpan(10).seconds());
        }
    }

    /// A request stream that never sends its HEADERS owes nothing: the connection closes at the server's idle timeout.
    @Test
    void aConnectionThatOwesNothing_closesAtItsIdleTimeout() throws Exception {
        server = Http3Server.create(HttpServerConfig.httpServerConfig("h3-owed-nothing", 0),
                                    QuicSslContextFactory.createSelfSignedServer(Http3.supportedApplicationProtocols())
                                                         .flatMap(LiveTls::liveQuicTls)
                                                         .unwrap(),
                                    (_, writer) -> writer.ok("{}"))
                            .await(timeSpan(10).seconds())
                            .unwrap();
        var started = System.nanoTime();

        var answer = Http3TestClient.exchange(Http3TestClient.boundPort(server), _ -> {});
        var elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(answer.status()).as(answer.diagnostics()).isEqualTo("closed");
        assertThat(answer.diagnostics()).contains("finish:quic-closed");
        assertThat(elapsedMs).as("closed by the server's idle timeout, not by the client's: " + answer.diagnostics())
                             .isGreaterThanOrEqualTo(SERVER_IDLE_MS - 1_000)
                             .isLessThan(CLIENT_IDLE_MS - 5_000);
    }
}
