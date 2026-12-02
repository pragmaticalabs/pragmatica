package org.pragmatica.cluster.state.kvstore;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/// #3413 P3: a [LeaderAuthorizedKey] key is written only by a leader transaction, whether or not a value is stored under
/// it, and the value need not carry the [LeaderAuthorized] marker. Each refusal test carries an in-run control (the same
/// command against a plain key is applied, and the leader transaction still writes the marked key), so a refusal is the
/// arm and not a blanket rejection.
class KVStoreLeaderAuthorizedKeyTest {
    private record LedgerKey() implements StructuredKey, LeaderAuthorizedKey {}

    private record PlainKey(String id) implements StructuredKey {}

    /// Deliberately NOT [LeaderAuthorized]: only the key-typed arms can hold it.
    private record Plain(String text) {}

    private static final LedgerKey LEDGER = new LedgerKey();
    private static final PlainKey PLAIN_KEY = new PlainKey("elsewhere");
    private static final LeaderValue LEADER = new LeaderValue(new NodeId("core"), 1);

    private final AtomicInteger puts = new AtomicInteger();
    private final KVStore<StructuredKey, Object> store = new KVStore<>(router(), new Serializer() {
        @Override public <T> void write(ByteBuf buffer, T value) {}
    }, new Deserializer() {
        @Override public <T> T read(ByteBuf buffer) { return null; }
    });

    private MessageRouter router() {
        var router = MessageRouter.mutable();
        router.addRoute(KVStoreNotification.ValuePut.class, _ -> puts.incrementAndGet());
        return router;
    }

    private void apply(KVCommand<StructuredKey> command) {
        store.process(store.createBatch(List.of(command)));
    }

    private boolean transaction(String id, KVCommand.Mutation<StructuredKey, Object> mutation) {
        var result = (KVCommand.TransactionResult) store.process(store.createBatch(List.of(new KVCommand.LeaderTransaction<>(mutation.key(),
                                                                                                                               id,
                                                                                                                               LEADER,
                                                                                                                               List.of(),
                                                                                                                               List.of(mutation)))))
                                                        .getFirst();
        return result.accepted();
    }

    private void electLeader() {
        apply(new KVCommand.Put<>(LeaderKey.INSTANCE, LEADER));
    }

    @Test
    void barePutOfUnmarkedValue_atAbsentLedgerKey_isDroppedWithoutNotification() {
        apply(new KVCommand.Put<>(PLAIN_KEY, new Plain("control")));
        assertThat(store.get(PLAIN_KEY).unwrap()).isEqualTo(new Plain("control"));
        var controlPuts = puts.get();

        apply(new KVCommand.Put<>(LEDGER, new Plain("forged")));

        assertThat(store.get(LEDGER).isEmpty()).isTrue();
        assertThat(puts.get()).isEqualTo(controlPuts);
    }

    @Test
    void bareRemove_atPresentLedgerKey_isRefused() {
        electLeader();
        var committed = new Plain("committed");
        assertThat(transaction("commit", new KVCommand.Mutation<>(LEDGER, Option.none(), Option.some(committed)))).isTrue();

        apply(new KVCommand.Remove<>(LEDGER));
        apply(new KVCommand.Remove<>(LEDGER, Option.some(committed)));

        assertThat(store.get(LEDGER).unwrap()).isEqualTo(committed);
    }

    @Test
    void leaderTransaction_stillWritesAndReplacesLedgerKey() {
        electLeader();

        assertThat(transaction("first", new KVCommand.Mutation<>(LEDGER, Option.none(), Option.some(new Plain("one"))))).isTrue();
        assertThat(transaction("second", new KVCommand.Mutation<>(LEDGER, Option.some(new Plain("one")), Option.some(new Plain("two"))))).isTrue();

        assertThat(store.get(LEDGER).unwrap()).isEqualTo(new Plain("two"));
    }

    /// De-authorizing means DELETING through an authorized transaction (see [LeaderAuthorized]); the key arm on the bare
    /// Remove side must not also close that door for a value without the value marker.
    @Test
    void leaderTransaction_stillDeletesLedgerKeyHoldingUnmarkedValue() {
        electLeader();
        var committed = new Plain("committed");
        assertThat(transaction("commit", new KVCommand.Mutation<>(LEDGER, Option.none(), Option.some(committed)))).isTrue();

        assertThat(transaction("delete", new KVCommand.Mutation<>(LEDGER, Option.some(committed), Option.none()))).isTrue();

        assertThat(store.get(LEDGER).isEmpty()).isTrue();
    }
}
