// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand.FencedWrite;
import org.pragmatica.cluster.state.kvstore.KVCommand.Put;
import org.pragmatica.cluster.state.kvstore.KVCommand.Refusal;
import org.pragmatica.cluster.state.kvstore.KVCommand.RefusalKind;
import org.pragmatica.cluster.state.kvstore.KVCommand.TransactionResult;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/// #3885 M1: [WriteEvidence.submit] reads a write's outcome from the results of ITS OWN id and nothing else. The outcome type has exactly three
/// cases and no public constructor: `Accepted` and `Refused` follow only from a [TransactionResult] carrying the write's id, and every other
/// shape of reply, an apply failure included, is `Unknown`, which claims nothing (fail closed).
///
/// Fid (mutant M3, `submit` ignores the id): a late forward reply matched by a reused correlation id hands the caller another writer's results
/// (§2.3, ForwardingClusterNode). The results list then holds another writer's accepted result while ours is refused, or only theirs.
class WriteEvidenceTest {
    private record Key(String id) implements StructuredKey {}

    private static final Key K = new Key("k");
    private static final Refusal REFUSAL = Refusal.refusal(RefusalKind.GUARD, Option.some(K));

    /// A node answering every `apply` with the scripted results (or failing it), and remembering what it was handed.
    private static final class Scripted implements ClusterNode<KVCommand<StructuredKey>> {
        final AtomicReference<List<KVCommand<StructuredKey>>> received = new AtomicReference<>();
        private final Promise<List<Object>> answer;

        Scripted(Promise<List<Object>> answer) {
            this.answer = answer;
        }

        static Scripted answering(Object... results) {
            return new Scripted(Promise.success(List.of(results)));
        }

        @Override public NodeId self() { return NodeId.randomNodeId(); }
        @Override public TopologyManager topologyManager() { return mock(TopologyManager.class); }
        @Override public Promise<Unit> start() { return Promise.unitPromise(); }
        @Override public Promise<Unit> stop() { return Promise.unitPromise(); }

        @Override
        @SuppressWarnings("unchecked")
        public <R> Promise<List<R>> apply(List<KVCommand<StructuredKey>> commands) {
            received.set(commands);

            return (Promise<List<R>>) (Promise<?>) answer;
        }
    }

    private static FencedWrite<StructuredKey, Object> write() {
        return FencedWrite.fencedWrite(List.of(new Put<StructuredKey, Object>(K, "v")));
    }

    private static TransactionResult accepted(String id) {
        return TransactionResult.transactionResult(id, Option.none());
    }

    private static TransactionResult refused(String id) {
        return TransactionResult.transactionResult(id, Option.some(REFUSAL));
    }

    @Test
    void submit_handsTheNodeExactlyTheWrite() {
        var write = write();
        var node = Scripted.answering(accepted(write.transactionId()));

        submit(node, write);

        assertThat(node.received.get()).containsExactly(write);
    }

    @Test
    void submit_withItsOwnAcceptedResult_isAccepted() {
        var write = write();

        assertThat(submit(Scripted.answering(accepted(write.transactionId())), write)).isInstanceOf(WriteEvidence.Accepted.class);
    }

    @Test
    void submit_withItsOwnRefusedResult_isRefusedCarryingTheRefusal() {
        var write = write();

        var evidence = submit(Scripted.answering(refused(write.transactionId())), write);

        assertThat(evidence).isInstanceOfSatisfying(WriteEvidence.Refused.class,
                                                    refused -> assertThat(refused.refusal()).isEqualTo(REFUSAL));
    }

    /// Fid: another writer's accepted result beside our refused one. M3 reads the first accepted result and reports Accepted.
    @Test
    void submit_withAnotherWritersAcceptedResultAndOursRefused_isRefused() {
        var write = write();

        var evidence = submit(Scripted.answering(accepted("another-writer"), refused(write.transactionId())), write);

        assertThat(evidence).isInstanceOfSatisfying(WriteEvidence.Refused.class,
                                                    refused -> assertThat(refused.refusal()).isEqualTo(REFUSAL));
    }

    @Test
    void submit_withAnotherWritersRefusedResultAndOursAccepted_isAccepted() {
        var write = write();

        assertThat(submit(Scripted.answering(refused("another-writer"), accepted(write.transactionId())), write))
                .isInstanceOf(WriteEvidence.Accepted.class);
    }

    /// Fail closed: a reply with no result of our id is Unknown, whatever else it holds.
    @Test
    void submit_withOnlyAnotherWritersAcceptedResult_isUnknown() {
        assertThat(submit(Scripted.answering(accepted("another-writer")), write())).isInstanceOf(WriteEvidence.Unknown.class);
    }

    @Test
    void submit_withNoResults_isUnknown() {
        assertThat(submit(Scripted.answering(), write())).isInstanceOf(WriteEvidence.Unknown.class);
    }

    @Test
    void submit_withAReplyThatIsNotATransactionResult_isUnknown() {
        assertThat(submit(Scripted.answering("a Get's value", Option.none()), write())).isInstanceOf(WriteEvidence.Unknown.class);
    }

    /// L5: a result whose id is null is a foreign result (it carries no id of ours), so it is skipped and the reply reads as Unknown. It must
    /// not throw out of the completion path.
    @Test
    void submit_withAResultWhoseIdIsNull_isUnknownAndDoesNotThrow() {
        assertThat(submit(Scripted.answering(accepted(null)), write())).isInstanceOf(WriteEvidence.Unknown.class);
    }

    @Test
    void submit_withAResultWhoseIdIsNullBesideOurs_isAccepted() {
        var write = write();

        assertThat(submit(Scripted.answering(accepted(null), accepted(write.transactionId())), write))
                .isInstanceOf(WriteEvidence.Accepted.class);
    }

    /// F3 (mutant we-nonresult-not-filtered): batch merging can interleave a reply that is not a TransactionResult with ours; it is skipped,
    /// not fatal.
    @Test
    void submit_withANonResultBesideOurs_isAccepted() {
        var write = write();

        assertThat(submit(Scripted.answering("a Get's value", accepted(write.transactionId())), write))
                .isInstanceOf(WriteEvidence.Accepted.class);
    }

    /// F4 (mutant we-unrefused-always-accepted): a result of our id that is neither accepted nor carries a refusal (only a foreign or old-peer
    /// result has that shape) claims nothing.
    @Test
    void submit_withOurResultNeitherAcceptedNorRefused_isUnknownNamingTheShape() {
        var write = write();

        var evidence = submit(Scripted.answering(new TransactionResult(write.transactionId(), false)), write);

        assertThat(evidence).isInstanceOfSatisfying(WriteEvidence.Unknown.class,
                                                    unknown -> assertThat(unknown.cause().message()).contains("neither accepted nor carrying a refusal"));
    }

    @Test
    void submit_whenTheApplyFails_isUnknownCarryingTheCause() {
        var cause = Causes.cause("apply failed");
        var node = new Scripted(cause.promise());

        var evidence = submit(node, write());

        assertThat(evidence).isInstanceOfSatisfying(WriteEvidence.Unknown.class, unknown -> assertThat(unknown.cause()).isEqualTo(cause));
    }

    /// The id match serves a [KVCommand.LeaderTransaction] too: `submit` takes the sealed `IdBearing` pair, not only a fenced write.
    @Test
    void submit_ofALeaderTransaction_matchesItsId() {
        var transaction = new KVCommand.LeaderTransaction<StructuredKey, Object>(K,
                                                                                  "tx-1",
                                                                                  new LeaderValue(new NodeId("core"), 1),
                                                                                  List.of(),
                                                                                  List.of());

        assertThat(submit(Scripted.answering(accepted("tx-1")), transaction)).isInstanceOf(WriteEvidence.Accepted.class);
        assertThat(submit(Scripted.answering(accepted("tx-2")), transaction)).isInstanceOf(WriteEvidence.Unknown.class);
    }

    private static WriteEvidence submit(Scripted node, KVCommand.IdBearing<StructuredKey> write) {
        return WriteEvidence.submit(node, write).await().unwrap();
    }
}
