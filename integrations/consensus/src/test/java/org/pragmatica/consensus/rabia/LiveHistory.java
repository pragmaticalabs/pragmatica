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

package org.pragmatica.consensus.rabia;

import java.util.List;

import org.pragmatica.consensus.Command;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.rabia.RabiaEngineTest.TestCommand;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Propose;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.SyncResponse;

import static org.assertj.core.api.Assertions.assertThat;

/// Gives a cold-started engine history of its own. A node keeps no state across a restart, so the only `Syncing` engine
/// that has history is one that was active and had to synchronise again; this drives an engine there through its real inputs.
final class LiveHistory {
    /// More than `MAX_PHASE_AHEAD` (100) past the live phase, so a proposal this far ahead forces a resync.
    private static final long FAR_FUTURE = 200;

    private LiveHistory() {}

    /// `engine` (self is `node-1`) adopts `snapshot` at `phase` from a LIVE majority, activates, and is sent back to `Syncing`
    /// by a far-future proposal. On return its live phase is `phase` and its new sync round has no answers.
    static void resyncWithHistory(RabiaEngine<TestCommand> engine, int clusterSize, Phase phase, byte[] snapshot) {
        resyncWithHistory(engine, clusterSize, phase, snapshot, new TestCommand("resync"));
    }

    /// As above, for an engine of any command type: `command` is the content of the far-future proposal.
    static <C extends Command> void resyncWithHistory(RabiaEngine<C> engine,
                                                      int clusterSize,
                                                      Phase phase,
                                                      byte[] snapshot,
                                                      C command) {
        for (var peer = 2; peer <= clusterSize / 2 + 2; peer++) {
            engine.processSyncResponse(new SyncResponse<>(new NodeId("node-" + peer),
                                                          SyncedState.syncedState(snapshot, phase, List.of()),
                                                          ResponderState.LIVE));
        }
        settle(engine);
        assertThat(engine.isActive()).as("set-up: a LIVE majority activates the engine").isTrue();
        assertThat(engine.currentPhaseForTesting()).as("set-up: the engine holds the majority's phase").isEqualTo(phase);

        engine.processPropose(new Propose<>(new NodeId("node-2"), Phase.phase(phase.value() + FAR_FUTURE), farFutureBatch(command)));
        settle(engine);
        assertThat(engine.isActive()).as("set-up: the far-future proposal forces a resync").isFalse();
    }

    private static <C extends Command> Batch<C> farFutureBatch(C command) {
        return new Batch<>(Batch.Id.randomId(),
                           List.of(CorrelationId.randomCorrelationId()),
                           System.nanoTime(),
                           List.of(command));
    }

    private static void settle(RabiaEngine<?> engine) {
        engine.settleForTesting().await();
        engine.settleForTesting().await();
    }
}
