// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.UUID;

import org.pragmatica.consensus.drain.AcceptId;


/// The caller's own check, run once, in the continuation of an accepted witness, immediately before the sink performs its write.
/// A gate answers two questions, so it is no lambda target: whether its attempt still owns the target, and whether the
/// calling thread holds the owner's monitor. A gate is the scope of ONE attempt of the issuer, so it also names that attempt (G37).
public interface DrainGate {
    /// The identity of the attempt this gate belongs to: minted once, where the issuer's attempt begins, and the same on every request the
    /// attempt makes through this gate (a retry carries it unchanged). The sink hands it to the ledger's ACCEPT; the ledger's admission
    /// decides replay (an open entry with an equal id) against it, so a sink never mints one.
    AcceptId attempt();
    /// Runs `write` only if the attempt that created this gate still owns the target; answers whether it ran.
    boolean runIfOwned(Runnable write);
    /// Whether the calling thread holds the owner's monitor. The sink reads it at entry of `request` and refuses a request made
    /// under that monitor. Abstract on purpose: a gate that forgot to answer would pass the guard by default.
    boolean ownerMonitorHeld();

    /// A gate that always runs the write and answers `true`, and never reports the owner's monitor as held. It is one attempt: its id is
    /// minted here, once, so every request through this gate is a request of that attempt.
    static DrainGate always() {
        return always(AcceptId.acceptId(UUID.randomUUID()));
    }

    /// [#always()] for the attempt named `attempt`.
    static DrainGate always(AcceptId attempt) {
        return new DrainGate() {
            @Override
            public AcceptId attempt() {
                return attempt;
            }

            @Override
            public boolean runIfOwned(Runnable write) {
                write.run();

                return true;
            }

            @Override
            public boolean ownerMonitorHeld() {
                return false;
            }
        };
    }
}
