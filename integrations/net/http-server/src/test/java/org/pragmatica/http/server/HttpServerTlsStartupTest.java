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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import org.junit.jupiter.api.Test;
import org.pragmatica.http.CommonContentType;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.lang.Promise;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.portbind.HeldPort;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// A TLS configuration that fails to build refuses startup instead of silently serving plain HTTP, and the
/// server reports the port it actually bound. Ports come from the OS so the tests do not collide with other
/// modules running concurrently (#939).
class HttpServerTlsStartupTest {
    private static final long WAIT_MS = 10_000L;

    private static HttpServerConfig brokenTls(String name, int port) {
        return HttpServerConfig.httpServerConfig(name, port)
                               .withTls(TlsConfig.server(Path.of("/missing/node-cert.pem"), Path.of("/missing/node-key.pem")));
    }

    /// RED at rc4: the failed TLS build was swallowed and the listener opened in plain text.
    @Test
    void start_unbuildableTls_failsWithTypedCauseNamingTlsAndConfig() throws Exception {
        try (var held = HeldPort.tcp()) {
            var port = held.getLocalPort();
            var outcome = HttpServer.httpServer(brokenTls("mgmt-tls", port), (_, writer) -> writer.okText("must not serve"))
                                    .await(timeSpan(WAIT_MS).millis());

            outcome.onSuccess(HttpServer::stop);
            assertThat(outcome.isFailure()).as("startup must fail, not fall back to plain HTTP").isTrue();
            outcome.onFailure(cause -> {
                assertThat(cause).isInstanceOf(HttpServerError.TlsFailed.class);
                assertThat(cause.message()).contains("TLS").contains("mgmt-tls").contains("port " + port);
            });
        }
    }

    /// RED at rc4 (the plain-HTTP listener answers): the refusal precedes the bind. The test HOLDS the port, so a server that
    /// reached its bind step would fail with a bind error instead of the typed TLS failure, and no rival can change the verdict
    /// (#3321: probing a guessed port for "nothing listens" was a false red whenever another process took it).
    @Test
    void start_unbuildableTls_failsBeforeAnyBind() throws Exception {
        try (var held = HeldPort.tcp()) {
            var outcome = HttpServer.httpServer(brokenTls("no-listener", held.getLocalPort()), (_, writer) -> writer.okText("plain"))
                                    .await(timeSpan(WAIT_MS).millis());

            outcome.onSuccess(HttpServer::stop);
            assertThat(outcome.isFailure()).as("startup refused").isTrue();
            outcome.onFailure(cause -> assertThat(cause).as("a bind attempt on the held port would surface as a bind error")
                                                        .isInstanceOf(HttpServerError.TlsFailed.class));
        }
    }

    /// Owned event loops are released before the TLS failure is reported, like a failed bind.
    @Test
    void createOwning_unbuildableTls_terminatesOwnedGroupsBeforeReporting() throws Exception {
        EventLoopGroup boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        EventLoopGroup worker = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        var groups = Set.of(boss, worker);
        var terminatedAtFailure = new AtomicReference<Boolean>();

        try (var held = HeldPort.tcp()) {
            var outcome = NettyHttpServer.createOwning(brokenTls("owning-tls", held.getLocalPort()), (_, _) -> {}, boss, worker)
                                         .fold(result -> {
                                             result.onFailure(_ -> terminatedAtFailure.set(groups.stream()
                                                                                                  .allMatch(EventLoopGroup::isTerminated)));
                                             return Promise.resolved(result);
                                         })
                                         .await(timeSpan(WAIT_MS).millis());

            assertThat(outcome.isFailure()).as("control: startup refused").isTrue();
            outcome.onFailure(cause -> assertThat(cause).isInstanceOf(HttpServerError.TlsFailed.class));
        }

        assertThat(terminatedAtFailure.get()).as("owned groups terminated when the failure was reported").isTrue();
    }

    /// Control, so the refusal is not "TLS never works": a buildable TLS config still starts.
    @Test
    void start_selfSignedTls_starts() {
        var outcome = HttpServer.httpServer(HttpServerConfig.httpServerConfig("tls-ok", 0)
                                                            .withTls(TlsConfig.selfSignedServer()),
                                            (_, writer) -> writer.okText("secure"))
                                .await(timeSpan(WAIT_MS).millis());

        assertThat(outcome.isSuccess()).isTrue();
        outcome.onSuccess(server -> assertThat(server.stop().await(timeSpan(WAIT_MS).millis()).isSuccess()).isTrue());
    }

    /// RED at rc4: port 0 was reported as 0.
    @Test
    void start_ephemeralPort_reportsBoundPort() throws Exception {
        var server = HttpServer.httpServer(HttpServerConfig.httpServerConfig("bound-port", 0),
                                           (_, writer) -> writer.write(HttpStatus.OK, "hello".getBytes(), CommonContentType.TEXT_PLAIN))
                               .await(timeSpan(WAIT_MS).millis())
                               .unwrap();

        try (var client = HttpClient.newHttpClient()) {
            assertThat(server.port()).isPositive();
            var response = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port())).build(),
                                       HttpResponse.BodyHandlers.ofString());

            assertThat(response.body()).isEqualTo("hello");
        } finally {
            assertThat(server.stop().await(timeSpan(WAIT_MS).millis()).isSuccess()).isTrue();
        }
    }

    /// Each half valid, the key from another certificate: the context would build and then complete no handshake.
    @Test
    void start_keyDoesNotMatchCertificate_failsInsteadOfOpeningADeadTlsListener() throws Exception {
        var certificateOwner = bundle("startup-cert-node");
        var keyOwner = bundle("startup-key-node");
        var identity = new TlsConfig.Identity.FromProvider(certificateOwner.certificatePem(), keyOwner.privateKeyPem());

        try (var held = HeldPort.tcp()) {
            var config = HttpServerConfig.httpServerConfig("mismatch-tls", held.getLocalPort())
                                         .withTls(new TlsConfig.Server(identity, org.pragmatica.lang.Option.none()));
            var outcome = HttpServer.httpServer(config, (_, writer) -> writer.okText("must not serve")).await(timeSpan(WAIT_MS).millis());

            outcome.onSuccess(HttpServer::stop);
            assertThat(outcome.isFailure()).as("startup must refuse the mismatched pair").isTrue();
            outcome.onFailure(cause -> {
                assertThat(cause).isInstanceOf(HttpServerError.TlsFailed.class);
                assertThat(cause.message()).contains("does not match");
            });
        }
    }

    private static org.pragmatica.net.tcp.security.CertificateBundle bundle(String nodeId) {
        return org.pragmatica.net.tcp.security.SelfSignedCertificateProvider.selfSignedCertificateProvider("startup-secret".getBytes())
                                                                            .unwrap()
                                                                            .issueCertificate(nodeId, "localhost")
                                                                            .unwrap();
    }
}
