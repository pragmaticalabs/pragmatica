// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember.ports;

import java.nio.channels.FileLock;
import java.util.List;

import org.pragmatica.lang.Contract;


/// A claim on an arbitrary set of ports, taken by [EmberPortAllocator#tryClaim] (#4121, #4122, #4139). `close()` releases the
/// file locks and the registry entries, and is safe to repeat; a claim that is never closed is held until JVM exit, when the
/// kernel drops its locks.
public record PortSetClaim(List<Integer> ports, Object owner, List<FileLock> locks) implements AutoCloseable {
    public static PortSetClaim portSetClaim(List<Integer> ports, Object owner, List<FileLock> locks) {
        return new PortSetClaim(ports, owner, locks);
    }

    @Override
    @Contract
    public void close() {
        PortLockFile.release(locks);
        ClaimRegistry.release(ports, owner);
    }
}
