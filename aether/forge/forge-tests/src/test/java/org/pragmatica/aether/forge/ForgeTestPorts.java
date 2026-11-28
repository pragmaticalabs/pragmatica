// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import org.pragmatica.aether.node.health.CoreSwimHealthDetector;
import org.pragmatica.lang.Option;

/// The forge-tests port reservation for a NAMED block of ports (#1826, #3801): the one place this tree binds a candidate block.
///
/// An Ember cluster is told its ports (a QUIC base, a management base, an app-HTTP base) before any node boots, so "bind port 0
/// and read it back" is not available. A block is `slots` consecutive ports from `base` for the cluster (TCP and UDP), the same
/// slots at `base + mgmtOffset` and `base + appOffset` (TCP), and SWIM's UDP at the cluster port plus
/// [CoreSwimHealthDetector#SWIM_PORT_OFFSET]: every port a node binds.
///
/// [#reserve] binds EVERY port of the first free candidate and keeps the sockets open, so no other prober in any process sees the
/// block as free while it is reserved. [Reservation#handOver] closes the sockets and runs the cluster start in the same call, the
/// nearest the helper can get to the component's own bind; a port a foreign binder takes in that gap is a bind collision that the
/// caller's bounded retry on a fresh block (with the failed base in `excluded`) absorbs. It cannot be closed to zero: the cluster
/// takes its ports by number and cannot adopt an open socket.
final class ForgeTestPorts {
    private ForgeTestPorts() {}

    /// The candidate bases (`first`..`last` by `step`) and the layout of one block.
    record Range(int first, int last, int step, int slots, int mgmtOffset, int appOffset) {
        int candidates() {
            return (last - first) / step + 1;
        }
    }

    /// A block whose every port this reservation holds open until [#handOver] (or [#close]).
    static final class Reservation implements AutoCloseable {
        private final int base;
        private final List<AutoCloseable> sockets;

        private Reservation(int base, List<AutoCloseable> sockets) {
            this.base = base;
            this.sockets = sockets;
        }

        int base() {
            return base;
        }

        /// Releases the block and runs `start` at once, so the sockets stay open until the call that makes the component bind.
        <T> T handOver(Supplier<T> start) {
            close();

            return start.get();
        }

        /// Idempotent.
        @Override
        public void close() {
            sockets.forEach(Reservation::closeQuietly);
            sockets.clear();
        }

        private static void closeQuietly(AutoCloseable socket) {
            try {
                socket.close();
            } catch (Exception _) {
                // a held test socket that fails to close has nothing left to release
            }
        }
    }

    /// Reserves the first free candidate of `range` not in `excluded`, scanning from a random candidate and wrapping so concurrent
    /// runs that probe together do not all take the lowest block. Fails with an `AssertionError` naming the range when none is free.
    static Reservation reserve(Range range, Set<Integer> excluded) {
        var candidates = range.candidates();
        var start = ThreadLocalRandom.current().nextInt(candidates);

        for (int i = 0; i < candidates; i++) {
            var base = range.first() + (start + i) % candidates * range.step();

            var reservation = excluded.contains(base)
                              ? Option.<Reservation> none()
                              : tryReserve(range, base);

            if (reservation.isPresent()) {
                return reservation.unwrap();
            }
        }

        throw new AssertionError("no free port block between " + range.first() + " and " + range.last());
    }

    private static Option<Reservation> tryReserve(Range range, int base) {
        var opened = new ArrayList<AutoCloseable>();

        try {
            for (int slot = 0; slot < range.slots(); slot++) {
                opened.add(udp(base + slot));
                opened.add(tcp(base + slot));
                opened.add(udp(base + slot + CoreSwimHealthDetector.SWIM_PORT_OFFSET));
                opened.add(tcp(base + range.mgmtOffset() + slot));
                opened.add(tcp(base + range.appOffset() + slot));
            }

            return Option.some(new Reservation(base, opened));
        } catch (IOException _) {
            new Reservation(base, opened).close();

            return Option.none();
        }
    }

    private static ServerSocket tcp(int port) throws IOException {
        var socket = new ServerSocket();

        try {
            socket.setReuseAddress(false);
            socket.bind(loopback(port));
        } catch (IOException e) {
            socket.close();

            throw e;
        }

        return socket;
    }

    private static DatagramSocket udp(int port) throws IOException {
        var socket = new DatagramSocket(null);

        try {
            socket.setReuseAddress(false);
            socket.bind(loopback(port));
        } catch (IOException e) {
            socket.close();

            throw e;
        }

        return socket;
    }

    private static InetSocketAddress loopback(int port) {
        return new InetSocketAddress(InetAddress.getLoopbackAddress(), port);
    }
}
