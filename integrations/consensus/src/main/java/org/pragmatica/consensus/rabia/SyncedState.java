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

import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

import org.pragmatica.consensus.Command;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.Codec;


/// The consensus state one node hands to another in a sync answer ([RabiaProtocolMessage.Synchronous.SyncResponse]): the state
/// machine snapshot, the phase it reflects, the batches still undecided and the voter configuration that governs the next slot.
@Codec
public record SyncedState<C extends Command>(byte[] snapshot,
                                             Phase lastCommittedPhase,
                                             List<Batch<C>> pendingBatches,
                                             Option<VoterConfiguration> configuration) {
    public SyncedState {
        snapshot = snapshot.clone();
        pendingBatches = List.copyOf(pendingBatches);
    }

    public SyncedState(byte[] snapshot, Phase lastCommittedPhase, List<Batch<C>> pendingBatches) {
        this(snapshot, lastCommittedPhase, pendingBatches, Option.none());
    }

    public SyncedState(byte[] snapshot, Phase lastCommittedPhase, Collection<Batch<C>> pendingBatches) {
        this(snapshot, lastCommittedPhase, List.copyOf(pendingBatches));
    }

    public static <C extends Command> SyncedState<C> syncedState(byte[] snapshot,
                                                                 Phase lastCommittedPhase,
                                                                 Collection<Batch<C>> pendingBatches) {
        return new SyncedState<>(snapshot, lastCommittedPhase, pendingBatches);
    }

    public static <C extends Command> SyncedState<C> empty() {
        return new SyncedState<>(new byte[0], Phase.ZERO, List.of());
    }

    @Override
    public boolean equals(Object o) {
        if (! (o instanceof SyncedState<?> other)) {
            return false;
        }

        return Arrays.equals(snapshot, other.snapshot())
               && lastCommittedPhase.equals(other.lastCommittedPhase())
               && pendingBatches.equals(other.pendingBatches())
               && configuration.equals(other.configuration());
    }

    @Override
    public int hashCode() {
        return Objects.hash(Arrays.hashCode(snapshot()), lastCommittedPhase(), pendingBatches(), configuration());
    }
}
