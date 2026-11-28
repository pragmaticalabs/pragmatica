package org.pragmatica.cluster.state.kvstore;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/// #3828: the unit fence of a [RetiredWithUnit] key is ONE table over every mutation of such a key. These rows run it over toy keys, so
/// each row of the table, and the default of [RetiredWithUnit#issueMate] (a key that is never put), is pinned in the module that owns the fence.
class KVStoreUnitFenceTableTest {
    private record Mate(String id) implements StructuredKey {}
    private record Member(String id) implements StructuredKey, RetiredWithUnit {
        @Override
        public List<StructuredKey> unitMates() {
            return List.of(new Mate(id));
        }

        @Override
        public Option<StructuredKey> issueMate() {
            return Option.some(new Mate(id));
        }
    }
    private record Pair(String id) implements StructuredKey, RetiredWithUnit {
        @Override
        public List<StructuredKey> unitMates() {
            return List.of(new Mate(id), new Mate(id + "-2"));
        }

        @Override
        public Option<StructuredKey> issueMate() {
            return Option.some(new Mate(id));
        }
    }
    private record NeverPut(String id) implements StructuredKey, RetiredWithUnit {
        @Override
        public List<StructuredKey> unitMates() {
            return List.of(new Mate(id));
        }
    }

    private static final LeaderValue LEADER = new LeaderValue(new NodeId("core"), 1);
    private static final Member MEMBER = new Member("a");
    private static final Pair PAIR = new Pair("p");
    private static final NeverPut NEVER = new NeverPut("a");
    private final KVStore<StructuredKey, Object> store = new KVStore<>(MessageRouter.mutable(), new Serializer() {
        @Override public <T> void write(ByteBuf buffer, T value) {}
    }, new Deserializer() {
        @Override public <T> T read(ByteBuf buffer) { return null; }
    });

    @BeforeEach
    void commitLeader() {
        store.process(store.createBatch(List.of(new KVCommand.Put<StructuredKey, Object>(LeaderKey.INSTANCE, LEADER))));
    }

    @Test
    void anIssue_aPutExpectedAbsentBesideItsMatesPut_isAdmitted() {
        var result = apply(put(MEMBER), put(new Mate("a")));

        assertThat(result.accepted()).isTrue();
        assertThat(store.get(MEMBER)).isEqualTo(Option.some("v"));
        assertThat(store.get(new Mate("a"))).isEqualTo(Option.some("v"));
    }

    @Test
    void aPutWithoutItsMate_isRefusedAtTheMember() {
        var result = apply(put(MEMBER));

        assertThat(result.refusal()).isEqualTo(Option.some(KVCommand.Refusal.refusal(KVCommand.RefusalKind.ARM, Option.some(MEMBER))));
        assertThat(store.get(MEMBER)).isEqualTo(Option.none());
    }

    @Test
    void aPutBesideAnotherKeysMate_isRefusedAtTheMember() {
        var result = apply(put(MEMBER), put(new Mate("b")));

        assertThat(result.accepted()).isFalse();
        assertThat(store.get(new Mate("b"))).isEqualTo(Option.none());
    }

    @Test
    void aKeyThatDeclaresNoIssueMate_isNeverPut() {
        var result = apply(put(NEVER), put(new Mate("a")));

        assertThat(result.refusal()).isEqualTo(Option.some(KVCommand.Refusal.refusal(KVCommand.RefusalKind.ARM, Option.some(NEVER))));
        assertThat(store.get(NEVER)).isEqualTo(Option.none());
        assertThat(store.get(new Mate("a"))).isEqualTo(Option.none());
    }

    @Test
    void aReplacementBesideItsMatesPut_isRefused() {
        apply(put(MEMBER), put(new Mate("a")));

        var result = apply(new KVCommand.Mutation<>(MEMBER, Option.some("v"), Option.some("w")), new KVCommand.Mutation<>(new Mate("a"), Option.some("v"), Option.some("w")));

        assertThat(result.refusal()).isEqualTo(Option.some(KVCommand.Refusal.refusal(KVCommand.RefusalKind.ARM, Option.some(MEMBER))));
        assertThat(store.get(MEMBER)).isEqualTo(Option.some("v"));
    }

    @Test
    void aRemovalThatCoversItsMate_isAdmitted() {
        apply(put(MEMBER), put(new Mate("a")));

        var result = apply(new KVCommand.Mutation<>(MEMBER, Option.some("v"), Option.none()), new KVCommand.Mutation<>(new Mate("a"), Option.some("v"), Option.none()));

        assertThat(result.accepted()).isTrue();
        assertThat(store.get(MEMBER)).isEqualTo(Option.none());
    }

    @Test
    void aRemovalBesideAPresentUntouchedMate_isRefused() {
        apply(put(MEMBER), put(new Mate("a")));

        var result = apply(new KVCommand.Mutation<>(MEMBER, Option.some("v"), Option.none()));

        assertThat(result.refusal()).isEqualTo(Option.some(KVCommand.Refusal.refusal(KVCommand.RefusalKind.ARM, Option.some(MEMBER))));
        assertThat(store.get(MEMBER)).isEqualTo(Option.some("v"));
    }

    @Test
    void aPutBesideARemovalOfItsMate_isRefused() {
        var result = apply(put(MEMBER), new KVCommand.Mutation<>(new Mate("a"), Option.none(), Option.none()));

        assertThat(result.refusal()).isEqualTo(Option.some(KVCommand.Refusal.refusal(KVCommand.RefusalKind.ARM, Option.some(MEMBER))));
        assertThat(store.get(MEMBER)).isEqualTo(Option.none());
    }

    @Test
    void aRemovalThatCoversOneOfTwoMates_isRefusedAndTheUnitStands() {
        apply(put(PAIR), put(new Mate("p")), put(new Mate("p-2")));

        var result = apply(new KVCommand.Mutation<>(PAIR, Option.some("v"), Option.none()), new KVCommand.Mutation<>(new Mate("p"), Option.some("v"), Option.none()));

        assertThat(result.refusal()).isEqualTo(Option.some(KVCommand.Refusal.refusal(KVCommand.RefusalKind.ARM, Option.some(PAIR))));
        assertThat(store.get(PAIR)).isEqualTo(Option.some("v"));
        assertThat(store.get(new Mate("p-2"))).isEqualTo(Option.some("v"));
    }

    @Test
    void aRemovalThatCoversBothMates_isAdmitted() {
        apply(put(PAIR), put(new Mate("p")), put(new Mate("p-2")));

        var result = apply(new KVCommand.Mutation<>(PAIR, Option.some("v"), Option.none()),
                           new KVCommand.Mutation<>(new Mate("p"), Option.some("v"), Option.none()),
                           new KVCommand.Mutation<>(new Mate("p-2"), Option.some("v"), Option.none()));

        assertThat(result.accepted()).isTrue();
        assertThat(store.get(PAIR)).isEqualTo(Option.none());
    }

    private static KVCommand.Mutation<StructuredKey, Object> put(StructuredKey key) {
        return new KVCommand.Mutation<>(key, Option.none(), Option.some("v"));
    }

    @SafeVarargs
    private KVCommand.TransactionResult apply(KVCommand.Mutation<StructuredKey, Object>... mutations) {
        var transaction = new KVCommand.LeaderTransaction<StructuredKey, Object>(mutations[0].key(), "tx-" + System.nanoTime(), LEADER, List.of(), List.of(mutations));

        return (KVCommand.TransactionResult) store.process(store.createBatch(List.of(transaction))).getFirst();
    }
}
