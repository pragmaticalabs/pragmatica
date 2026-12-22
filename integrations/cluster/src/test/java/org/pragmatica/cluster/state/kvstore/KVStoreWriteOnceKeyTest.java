// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.pragmatica.cluster.state.kvstore.KVCommand.FencedWrite;
import org.pragmatica.cluster.state.kvstore.KVCommand.Put;
import org.pragmatica.cluster.state.kvstore.KVCommand.Refusal;
import org.pragmatica.cluster.state.kvstore.KVCommand.RefusalKind;
import org.pragmatica.cluster.state.kvstore.KVCommand.Remove;
import org.pragmatica.cluster.state.kvstore.KVCommand.TransactionResult;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;

import static org.assertj.core.api.Assertions.assertThat;

/// #4228 O-1219-ENC-A, invariant I1: once committed, the value at a [WriteOnceKey] never changes. One arm of the put admission rule
/// (`KVStore.otherArmRefuses`, kind ARM, C-D6MODE-1 Q1) refuses a different value over a committed one on all three apply paths: the bare
/// `Put`, the [FencedWrite] and a leader transaction's mutation. Write-once includes deletion (C-D6MODE-1 Q2): a bare `Remove` and a leader
/// transaction's removal are refused too. A snapshot install is not a write and still reinstates the value (Q2 condition); an identical
/// re-put is admitted, so a restarted first opener re-opens.
///
/// The test key implements only [WriteOnceKey], not [FencedWriteOnly], so its bare `Put` reaches the arm instead of the drop.
class KVStoreWriteOnceKeyTest {
    private record Marker(String id) implements StructuredKey, WriteOnceKey {}

    private record Mode(boolean encrypted) {}

    private static final LeaderValue LEADER = new LeaderValue(new NodeId("core"), 1);
    private static final Marker KEY = new Marker("namespace");
    private static final Mode A = new Mode(true);
    private static final Mode B = new Mode(false);

    /// A store at a committed leader, committing one command per slot through the real applier.
    private static final class Rig {
        final KVStore<StructuredKey, Object> store;
        private long slot;

        Rig(Map<?, ?> snapshot) {
            store = new KVStore<>(MessageRouter.mutable(),
                                  RingFixtures.TEXT,
                                  RingFixtures.deserializerReturning(snapshot),
                                  ReplicaKeyFilter.includeAll(),
                                  RingFixtures.SOURCE,
                                  CommitRing.DEFAULT_BUDGET_BYTES,
                                  ValueSizeTable.valueSizeTable(),
                                  Runnable::run);
            commit(RingFixtures.putIncarnation(1, "A"));
            commit(new Put<>(LeaderKey.INSTANCE, LEADER));
        }

        static Rig committedA() {
            var rig = new Rig(Map.of());

            rig.commit(put(A));

            return rig;
        }

        @SuppressWarnings("unchecked")
        <R> R commit(KVCommand<StructuredKey> command) {
            List<R> results = store.processCommitted(store.createBatch(List.of(command)), slot + 1);

            store.onPhaseCompleted(slot + 1);
            slot++;

            return results.getFirst();
        }

        TransactionResult fenced(Mode mode) {
            return commit(FencedWrite.fencedWrite(List.of(put(mode))));
        }

        Object value() {
            return store.get(KEY).or((Object) null);
        }
    }

    private static Put<StructuredKey, Object> put(Mode mode) {
        return new Put<>(KEY, mode);
    }

    private static KVCommand<StructuredKey> leaderMutation(Option<Object> expected, Option<Object> replacement) {
        return new KVCommand.LeaderTransaction<>(KEY,
                                                 "tx-" + replacement,
                                                 LEADER,
                                                 List.of(),
                                                 List.of(new KVCommand.Mutation<StructuredKey, Object>(KEY, expected, replacement)));
    }

    private static Option<Refusal> armRefusal() {
        return Option.some(Refusal.refusal(RefusalKind.ARM, Option.some(KEY)));
    }

    @Test
    void fencedWrite_ofTheOtherValue_overACommittedOne_isRefusedArm_andChangesNothing() {
        var rig = Rig.committedA();
        var result = rig.fenced(B);

        assertThat(result.refusal()).as("I1: a write-once key refuses a different value under ARM (C-D6MODE-1 Q1, no new kind)")
                                    .isEqualTo(armRefusal());
        assertThat(rig.value()).as("I1: the committed value is unchanged").isEqualTo(A);
    }

    @Test
    void barePut_ofTheOtherValue_overACommittedOne_leavesTheCommittedValue() {
        var rig = Rig.committedA();

        rig.commit(put(B));

        assertThat(rig.value()).as("I1: a bare Put reaches the same arm and is not applied").isEqualTo(A);
    }

    @Test
    void leaderTransactionPut_ofTheOtherValue_overACommittedOne_isRefusedArm() {
        var rig = Rig.committedA();
        TransactionResult result = rig.commit(leaderMutation(Option.some(A), Option.some(B)));

        assertThat(result.refusal()).as("I1: a leader transaction's put reaches the arm through armAdmits").isEqualTo(armRefusal());
        assertThat(rig.value()).isEqualTo(A);
    }

    @Test
    void bareRemove_ofACommittedValue_isRefused() {
        var rig = Rig.committedA();

        rig.commit(new Remove<>(KEY, Option.some(A)));

        assertThat(rig.value()).as("I1, C-D6MODE-1 Q2: write-once includes deletion; a bare Remove changes nothing").isEqualTo(A);
    }

    @Test
    void leaderTransactionRemove_ofACommittedValue_isRefusedArm() {
        var rig = Rig.committedA();
        TransactionResult result = rig.commit(leaderMutation(Option.some(A), Option.none()));

        assertThat(result.refusal()).as("I1, C-D6MODE-1 Q2: a leader transaction may not delete a write-once value")
                                    .isEqualTo(armRefusal());
        assertThat(rig.value()).isEqualTo(A);
    }

    @Test
    void fencedWrite_ofTheSameValue_isAdmitted() {
        var rig = Rig.committedA();
        var result = rig.fenced(A);

        assertThat(result.accepted()).as("I1: an identical re-put is admitted, so a restarted first opener re-opens").isTrue();
        assertThat(rig.value()).isEqualTo(A);
    }

    @Test
    void fencedWrite_onAbsent_isAdmitted_andThenFrozen() {
        var rig = new Rig(Map.of());

        assertThat(rig.fenced(B).accepted()).as("the first write of a write-once key decides it").isTrue();
        assertThat(rig.fenced(A).refusal()).as("I1: the first committed value wins").isEqualTo(armRefusal());
        assertThat(rig.value()).isEqualTo(B);
    }

    @Test
    void snapshotInstall_reinstatesAWriteOnceValue_whichThenStaysWriteOnce() {
        var rig = new Rig(Map.of(KEY, A));

        assertThat(rig.store.restoreSnapshot(new byte[0]).isSuccess()).isTrue();

        assertThat(rig.value()).as("C-D6MODE-1 Q2: a snapshot install is not a write and still reinstates the value").isEqualTo(A);
        assertThat(rig.fenced(B).refusal()).as("I1: the reinstated value is write-once too").isEqualTo(armRefusal());
    }

    @Test
    void leaderTransactionRestore_ofAWriteOnceValue_onAbsent_isAdmitted() {
        var rig = new Rig(Map.of());
        TransactionResult result = rig.commit(leaderMutation(Option.none(), Option.some(A)));

        assertThat(result.accepted()).as("C-D6MODE-1 Q2/Q3: a backup restore's leader-transaction put reinstates the value").isTrue();
        assertThat(rig.value()).isEqualTo(A);
    }
}
