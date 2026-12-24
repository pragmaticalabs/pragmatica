// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.io.IOException;

/// A second allocator JVM for [EmberTestPortsConcurrentAllocatorsTest] (#4121, #4122, #4139): picks a base from the shared
/// pool exactly as a test of another module's JVM would, prints it, binds nothing, and stays alive until its stdin closes, so
/// the pick is "selected and not yet bound" for as long as the parent needs. Exiting ends whatever the pick holds.
///
/// Args: none. Output: one line, the chosen base.
public final class EmberPortPickChild {
    private EmberPortPickChild() {}

    public static void main(String[] args) throws IOException {
        EmberTestPorts.resetBackoffBudget(EmberTestPorts.EXHAUSTION_WAIT_MS);
        EmberTestPorts.arm(true);

        System.out.println(EmberTestPorts.freeBase(StreamTripwireSupport.PORTS));
        System.out.flush();
        System.in.readAllBytes();
    }
}
