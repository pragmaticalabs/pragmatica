// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.function.Consumer;

import org.pragmatica.aether.deployment.cluster.fsm2.ClusterEffect;
import org.pragmatica.aether.deployment.membership.committed.AppliedGlobalEpoch;
import org.pragmatica.aether.deployment.membership.committed.DrainCommandMessage;
import org.pragmatica.aether.deployment.membership.committed.NodeDrainGate.DrainInput;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Unit;

import static org.pragmatica.lang.Unit.unit;


/// Lane L6b (C-L6B-1): the transport half of the leader's DrainCommand. It maps a [ClusterEffect.SendDrainCommand] to the
/// core `DrainCommand`, stamping the GLOBAL ring epoch read from [AppliedGlobalEpoch] at issue (C-L5B-3 am.2), and hands it
/// to `transport` as a [DrainCommandMessage] from `self` to the commanded node.
///
/// Fire and forget: a send the network drops is repeated by the FSM's next send (the tick, `DrainCommands`), never
/// tracked here. UNARMED: no production code constructs it (the production translator drops the effect); lane L7 binds it
/// to the cluster network and DHT W2a binds the port.
@FunctionalInterface
public interface DrainCommandSender {
    Unit send(ClusterEffect.SendDrainCommand effect);

    static DrainCommandSender drainCommandSender(NodeId self,
                                                 AppliedGlobalEpoch globalEpoch,
                                                 Consumer<DrainCommandMessage> transport) {
        return effect -> sent(transport, DrainCommandMessage.drainCommandMessage(self, issued(effect, globalEpoch)));
    }

    /// The core command `effect` names, at the GLOBAL ring epoch this process has applied now.
    static DrainInput.DrainCommand issued(ClusterEffect.SendDrainCommand effect, AppliedGlobalEpoch globalEpoch) {
        return DrainInput.DrainCommand.drainCommand(effect.node(),
                                                    effect.boot(),
                                                    effect.ep(),
                                                    effect.drainSeq(),
                                                    globalEpoch.appliedGlobalEpoch());
    }

    private static Unit sent(Consumer<DrainCommandMessage> transport, DrainCommandMessage message) {
        transport.accept(message);

        return unit();
    }
}
