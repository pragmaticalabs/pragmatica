// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongPredicate;

import org.pragmatica.portbind.HeldPort;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// #1553: the publisher harness of [AbstractMultiPartitionStream] holds a bounded number of connections
/// however long publishes stay unanswered, ends every exchange at its deadline, and leaves none behind
/// after `tearDown()`. No cluster: a loopback server that accepts and stalls stands in for ownership that
/// never settles. Every loop here is capped, so a regression fails on a count instead of exhausting the
/// host's ports.
class MultiPartitionStreamHarnessTest {
    private static final int SEND_CAP = 200;
    private static final int CONNECTION_BOUND = 16;
    private static final Duration PUBLISH_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration JOIN_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration BODY_STALL_TIMEOUT = Duration.ofSeconds(2);
    private static final String PARTIAL_RESPONSE = "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nx";

    @Test
    void publishSustained_interruptedPublisher_stops() throws IOException, InterruptedException {
        var harness = harness();
        var calls = new AtomicInteger();
        var stop = new AtomicBoolean(false);

        try (var server = StallingServer.silentServer()) {
            LongPredicate publish = seq -> {
                stop.compareAndSet(false, calls.incrementAndGet() >= SEND_CAP);

                return harness.publish(server.port(), seq, PUBLISH_TIMEOUT);
            };
            var publisher = Thread.ofVirtual().start(() -> AbstractMultiPartitionStream.publishSustained(publish,
                                                                                                         ConcurrentHashMap.newKeySet(),
                                                                                                         stop));

            await().atMost(JOIN_TIMEOUT).until(() -> server.accepted() >= 1);
            publisher.interrupt();
            assertThat(publisher.join(JOIN_TIMEOUT)).isTrue();
            assertThat(calls.get()).describedAs("publishes issued by an interrupted publisher").isLessThanOrEqualTo(2);
        }
    }

    @Test
    void publish_callerAbandonsEveryRequest_holdsBoundedConnections() throws IOException {
        var harness = harness();

        try (var server = StallingServer.silentServer()) {
            // Interrupted, every await() returns at once while the request itself stays in flight.
            Thread.currentThread().interrupt();
            for (var seq = 0; seq < SEND_CAP; seq++) {
                harness.publish(server.port(), seq, PUBLISH_TIMEOUT);
            }

            Thread.interrupted();
            await().atMost(JOIN_TIMEOUT).until(() -> server.accepted() >= 1);
            await().during(Duration.ofSeconds(1))
                 .atMost(JOIN_TIMEOUT)
                 .until(() -> server.accepted() <= CONNECTION_BOUND);
        }
    }

    @Test
    void whilePublishing_bodyFails_stopsThePublisher() throws InterruptedException {
        var abandon = new AtomicBoolean(false);
        var failure = new AssertionError("ownership never settled");
        var runner = Thread.ofVirtual().unstarted(() -> AbstractMultiPartitionStream.whilePublishing(_ -> abortWhen(abandon),
                                                                                                     ConcurrentHashMap.newKeySet(),
                                                                                                     () -> {
                                                                                                         throw failure;
                                                                                                     }));

        runner.setUncaughtExceptionHandler((_, _) -> {});
        runner.start();
        var returned = runner.join(JOIN_TIMEOUT);

        abandon.set(true);
        assertThat(returned).describedAs("a failed body returns instead of waiting on a publisher nobody stops")
                  .isTrue();
    }

    @Test
    void publish_bodyStalls_failsAtTheDeadlineAndClosesTheConnection() throws IOException, InterruptedException {
        var harness = harness();
        var published = new AtomicBoolean(true);

        try (var server = StallingServer.partialBodyServer()) {
            var publisher = Thread.ofVirtual().start(() -> published.set(harness.publish(server.port(),
                                                                                         0,
                                                                                         BODY_STALL_TIMEOUT)));

            assertThat(publisher.join(JOIN_TIMEOUT)).describedAs("a stalled body is bounded by the publish timeout")
                      .isTrue();
            assertThat(published).isFalse();
            await().atMost(JOIN_TIMEOUT).until(() -> server.closedByClient() >= 1);
        }
    }

    @Test
    void tearDown_abandonedRequest_closesItsConnection() throws IOException {
        var harness = harness();

        try (var server = StallingServer.silentServer()) {
            // The deadline is far off, so only tearDown() can end the exchange.
            Thread.currentThread().interrupt();
            harness.publish(server.port(), 0, Duration.ofMinutes(5));
            Thread.interrupted();
            await().atMost(JOIN_TIMEOUT).until(() -> server.accepted() >= 1);
            harness.tearDown();
            await().atMost(JOIN_TIMEOUT).until(() -> server.closedByClient() >= 1);
        }
    }

    /// Ends a publisher that outlived its test.
    private static boolean abortWhen(AtomicBoolean abandon) {
        if (abandon.get()) {
            throw new AssertionError("publisher abandoned by the test");
        }

        return false;
    }

    private static AbstractMultiPartitionStream harness() {
        return new AbstractMultiPartitionStream() {
            @Override
            int basePort() {
                return 0;
            }

            @Override
            int baseMgmtPort() {
                return 0;
            }

            @Override
            int baseAppHttpPort() {
                return 0;
            }

            @Override
            String nodePrefix() {
                return "harness";
            }

            @Override
            String blueprintId() {
                return "forge.test:harness:1.0.0";
            }
        };
    }

    /// Accepts every connection, sends `response` once the request starts arriving, then stalls. Counts the
    /// connections the client closed.
    private record StallingServer(ServerSocket socket,
                                  String response,
                                  List<Socket> connections,
                                  AtomicInteger closed) implements AutoCloseable {
        static StallingServer silentServer() throws IOException {
            return stallingServer("");
        }

        /// Sends the status, the headers and one byte of the body.
        static StallingServer partialBodyServer() throws IOException {
            return stallingServer(PARTIAL_RESPONSE);
        }

        private static StallingServer stallingServer(String response) throws IOException {
            var listener = HeldPort.tcp(SEND_CAP * 2, InetAddress.getByName("localhost"));
            var server = new StallingServer(listener, response, new CopyOnWriteArrayList<>(), new AtomicInteger());

            Thread.ofVirtual().start(server::acceptAll);

            return server;
        }

        int port() {
            return socket.getLocalPort();
        }

        int accepted() {
            return connections.size();
        }

        int closedByClient() {
            return closed.get();
        }

        private void acceptAll() {
            try {
                while (!socket.isClosed()) {
                    var connection = socket.accept();

                    connections.add(connection);
                    Thread.ofVirtual().start(() -> serve(connection));
                }
            } catch (IOException _) {
            // close() ends the accept
            }
        }

        private void serve(Socket connection) {
            try {
                var input = connection.getInputStream();

                input.read(new byte[4096]);
                reply(connection.getOutputStream());
                input.transferTo(OutputStream.nullOutputStream());
                closed.incrementAndGet();
            } catch (IOException _) {
                // a reset is the client closing too; after close() the count is no longer read
                closed.incrementAndGet();
            }
        }

        private void reply(OutputStream output) throws IOException {
            output.write(response.getBytes(StandardCharsets.US_ASCII));
            output.flush();
        }

        @Override
        public void close() throws IOException {
            socket.close();
            for (var connection : connections) {
                connection.close();
            }
        }
    }
}
