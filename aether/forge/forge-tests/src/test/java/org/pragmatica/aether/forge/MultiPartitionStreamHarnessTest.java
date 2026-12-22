// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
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
/// however long publishes stay unanswered. No cluster: a loopback server that accepts and never answers
/// stands in for ownership that never settles. Every loop here is capped, so a regression fails on a
/// count instead of exhausting the host's ports.
class MultiPartitionStreamHarnessTest {
    private static final int SEND_CAP = 200;
    private static final int CONNECTION_BOUND = 16;
    private static final Duration PUBLISH_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration JOIN_TIMEOUT = Duration.ofSeconds(5);

    @Test
    void publishSustained_interruptedPublisher_stops() throws IOException, InterruptedException {
        var harness = harness();
        var calls = new AtomicInteger();
        var stop = new AtomicBoolean(false);

        try (var server = SilentServer.silentServer()) {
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

        try (var server = SilentServer.silentServer()) {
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

    /// Accepts and holds every connection without answering.
    private record SilentServer(ServerSocket socket, List<Socket> connections) implements AutoCloseable {
        static SilentServer silentServer() throws IOException {
            var listener = HeldPort.tcp(SEND_CAP * 2, InetAddress.getByName("localhost"));
            var server = new SilentServer(listener, new CopyOnWriteArrayList<>());

            Thread.ofVirtual().start(server::acceptAll);

            return server;
        }

        int port() {
            return socket.getLocalPort();
        }

        int accepted() {
            return connections.size();
        }

        private void acceptAll() {
            try {
                while (!socket.isClosed()) {
                    connections.add(socket.accept());
                }
            } catch (IOException _) {
            // close() ends the accept
            }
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
