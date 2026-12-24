// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember.ports;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.pragmatica.lang.Contract;

import static org.pragmatica.lang.Option.option;


/// The JVM-wide claim registry (M10): takes every port of a block or none, before any file lock is tried. In-JVM
/// exclusion must not depend on the file lock alone, because one JVM cannot lock a range twice
/// (`OverlappingFileLockException`).
sealed interface ClaimRegistry {
    ConcurrentMap<Integer, Object> HELD = new ConcurrentHashMap<>();

    /// All-or-none: a miss on any port leaves nothing of this owner behind.
    static boolean take(PortBlock block, Object owner) {
        return take(portsOf(block), owner);
    }

    /// All-or-none over an arbitrary port set (a test pool's blocks, whose offsets differ per test class).
    static boolean take(List<Integer> ports, Object owner) {
        var taken = ports.stream().takeWhile(port -> put(port, owner)).count();

        return taken == ports.size() || releaseAndFail(ports, owner);
    }

    @Contract
    static void release(PortBlock block, Object owner) {
        release(portsOf(block), owner);
    }

    @Contract
    static void release(List<Integer> ports, Object owner) {
        ports.forEach(port -> HELD.remove(port, owner));
    }

    private static List<Integer> portsOf(PortBlock block) {
        return block.ports()
                    .boxed()
                    .toList();
    }

    private static boolean put(int port, Object owner) {
        return option(HELD.putIfAbsent(port, owner)).isEmpty();
    }

    private static boolean releaseAndFail(List<Integer> ports, Object owner) {
        release(ports, owner);

        return false;
    }

    record unused() implements ClaimRegistry {}
}
