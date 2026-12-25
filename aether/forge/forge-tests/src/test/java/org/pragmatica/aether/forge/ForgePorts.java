// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.util.Set;

import org.pragmatica.aether.ember.ports.EmberPortAllocator;
import org.pragmatica.aether.ember.ports.PortBlock;
import org.pragmatica.aether.ember.ports.PortClaim;

import static org.assertj.core.api.Assertions.fail;


/// The port block one forge test cluster binds: claimed through [EmberPortAllocator], so no other claimant on this machine
/// takes it while it is held. A forge test keeps it in an instance field, and [ForgePortsRelease] releases it when that
/// instance ends, after the instance's own teardown; a cluster stopped and started again on the same ports therefore keeps
/// its block. A block claimed for a shorter-lived cluster is closed by its own `try`.
///
/// A block has [PortBlock#MAX_SLOTS] slots on each of [#cluster], [#mgmt] and [#appHttp]; SWIM takes the cluster port plus 100.
record ForgePorts(PortClaim claim) implements AutoCloseable {
    static ForgePorts forgePorts() {
        return forgePorts(Set.of());
    }

    /// Skips `excludedBases`: a block whose cluster start lost a bind is not taken again.
    static ForgePorts forgePorts(Set<Integer> excludedBases) {
        return EmberPortAllocator.emberPortAllocator()
                                 .claim(PortBlock.MAX_SLOTS, excludedBases)
                                 .fold(cause -> fail("no port block for a forge cluster: " + cause.message()),
                                       ForgePorts::new);
    }

    int cluster() {
        return claim.block()
                    .quicBase();
    }

    int mgmt() {
        return claim.block()
                    .mgmtBase();
    }

    int appHttp() {
        return claim.block()
                    .appBase();
    }

    @Override
    public void close() {
        claim.close();
    }
}
