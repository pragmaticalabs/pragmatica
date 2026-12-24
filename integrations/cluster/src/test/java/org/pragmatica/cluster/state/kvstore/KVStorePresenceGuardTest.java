package org.pragmatica.cluster.state.kvstore;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.cluster.state.kvstore.KVCommand.FencedWrite;
import org.pragmatica.cluster.state.kvstore.KVCommand.LeaderTransaction;
import org.pragmatica.cluster.state.kvstore.KVCommand.Mutation;
import org.pragmatica.cluster.state.kvstore.KVCommand.Put;
import org.pragmatica.cluster.state.kvstore.KVCommand.Refusal;
import org.pragmatica.cluster.state.kvstore.KVCommand.RefusalKind;
import org.pragmatica.cluster.state.kvstore.KVCommand.Remove;
import org.pragmatica.cluster.state.kvstore.KVCommand.TransactionResult;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/// Cross-key presence fence (#2981): a put to a [PresenceGuarded] key is applied only while a value is committed under the key it requires, on
/// every write path, and a removal of one only once that value is gone or goes with it. The canonical consumer is a mark that describes one partition and means nothing without that partition's metadata.
///
/// Same stub-codec posture as `KVStoreAssignmentGuardTest`: batches are applied directly.
class KVStorePresenceGuardTest {
    private record SubjectKey(String name) implements StructuredKey {}

    private record MarkKey(String name) implements StructuredKey, PresenceGuarded {
        @Override
        public StructuredKey requiredKey() {
            return new SubjectKey(name);
        }
    }

    private static final LeaderValue LEADER = new LeaderValue(new NodeId("core"), 1);
    private static final SubjectKey SUBJECT = new SubjectKey("orders/0");
    private static final MarkKey MARK = new MarkKey("orders/0");

    private KVStore<StructuredKey, Object> store;
    private List<Object> putNotifications;

    private static Serializer stubSerializer() {
        return new Serializer() {
            @Override
            public <T> void write(ByteBuf byteBuf, T object) {}
        };
    }

    private static Deserializer stubDeserializer() {
        return new Deserializer() {
            @Override
            public <T> T read(ByteBuf byteBuf) {
                return null;
            }
        };
    }

    @BeforeEach
    void setUp() {
        var router = MessageRouter.mutable();

        store = new KVStore<>(router, stubSerializer(), stubDeserializer());
        putNotifications = new ArrayList<>();
        put(LeaderKey.INSTANCE, LEADER);
        put(new SubjectKey("orders/1"), "another subject");
        router.addRoute(ValuePut.class,
                        (ValuePut<StructuredKey, Object> event) -> putNotifications.add(event.cause().value()));
    }

    private void put(StructuredKey key, Object value) {
        store.process(store.createBatch(List.of(new Put<>(key, value))));
    }

    private TransactionResult submit(KVCommand<StructuredKey> command) {
        return (TransactionResult) store.process(store.createBatch(List.of(command))).getFirst();
    }

    private TransactionResult fencedWrite(Object value) {
        return submit(new FencedWrite<StructuredKey, Object>("fw", List.of(new Put<StructuredKey, Object>(MARK, value))));
    }

    private TransactionResult leaderTransaction(List<Mutation<StructuredKey, Object>> mutations) {
        return submit(new LeaderTransaction<StructuredKey, Object>(MARK, "tx", LEADER, List.of(), mutations));
    }

    private static Mutation<StructuredKey, Object> firstWrite(StructuredKey key, Object value) {
        return new Mutation<>(key, Option.none(), Option.some(value));
    }

    private static Option<Refusal> armRefusal() {
        return Option.some(Refusal.refusal(RefusalKind.ARM, Option.some(MARK)));
    }

    private void assertNothingWritten() {
        assertThat(store.get(MARK)).isEqualTo(Option.none());
        assertThat(putNotifications).as("a refused write emits no notification").isEmpty();
    }

    @Test
    void barePut_isDropped_whileTheRequiredKeyIsAbsent() {
        put(MARK, "mark");

        assertNothingWritten();
    }

    @Test
    void barePut_isApplied_onceTheRequiredKeyIsCommitted() {
        put(SUBJECT, "subject");
        put(MARK, "mark");

        assertThat(store.get(MARK)).isEqualTo(Option.some("mark"));
    }

    @Test
    void fencedWrite_isRefusedArm_whileTheRequiredKeyIsAbsent() {
        assertThat(fencedWrite("mark").refusal()).isEqualTo(armRefusal());
        assertNothingWritten();
    }

    @Test
    void fencedWrite_isApplied_onceTheRequiredKeyIsCommitted() {
        put(SUBJECT, "subject");

        assertThat(fencedWrite("mark").accepted()).isTrue();
        assertThat(store.get(MARK)).isEqualTo(Option.some("mark"));
    }

    @Test
    void leaderTransaction_isRefusedArm_whileTheRequiredKeyIsAbsent() {
        assertThat(leaderTransaction(List.of(firstWrite(MARK, "mark"))).refusal()).isEqualTo(armRefusal());
        assertNothingWritten();
    }

    @Test
    void leaderTransaction_isApplied_onceTheRequiredKeyIsCommitted() {
        put(SUBJECT, "subject");

        assertThat(leaderTransaction(List.of(firstWrite(MARK, "mark"))).accepted()).isTrue();
        assertThat(store.get(MARK)).isEqualTo(Option.some("mark"));
    }

    /// The stated limit of [PresenceGuarded]: storage is read as committed before the command, so one transaction cannot create both keys.
    @Test
    void leaderTransaction_thatCreatesBothKeys_isRefused_andWritesNeither() {
        assertThat(leaderTransaction(List.of(firstWrite(SUBJECT, "subject"), firstWrite(MARK, "mark"))).refusal()).isEqualTo(armRefusal());
        assertThat(store.get(SUBJECT)).isEqualTo(Option.none());
        assertNothingWritten();
    }

    /// The other stated limit: the removal of the required key is not judged, and the guarded value it leaves behind can no longer be replaced.
    @Test
    void removalOfTheRequiredKey_leavesTheGuardedValue_andRefusesItsNextPut() {
        committedPair();
        remove(SUBJECT);

        assertThat(store.get(SUBJECT)).as("precondition: the required key is gone").isEqualTo(Option.none());

        put(MARK, "later mark");

        assertThat(store.get(MARK)).isEqualTo(Option.some("mark"));
    }

    private void committedPair() {
        put(SUBJECT, "subject");
        put(MARK, "mark");
    }

    private void remove(StructuredKey key) {
        store.process(store.createBatch(List.of(new Remove<StructuredKey>(key))));
    }

    private static Mutation<StructuredKey, Object> removal(StructuredKey key, Object committed) {
        return new Mutation<>(key, Option.some(committed), Option.none());
    }

    @Test
    void bareRemove_ofTheGuardedKey_isDropped_whileTheRequiredKeyIsCommitted() {
        committedPair();
        remove(MARK);

        assertThat(store.get(MARK)).isEqualTo(Option.some("mark"));
    }

    @Test
    void bareRemove_ofTheGuardedKey_isApplied_onceTheRequiredKeyIsGone() {
        committedPair();
        remove(SUBJECT);
        remove(MARK);

        assertThat(store.get(MARK)).isEqualTo(Option.none());
    }

    @Test
    void leaderTransaction_thatRemovesTheGuardedKey_isRefusedArm_whileTheRequiredKeyIsCommitted() {
        committedPair();

        assertThat(leaderTransaction(List.of(removal(MARK, "mark"))).refusal()).isEqualTo(armRefusal());
        assertThat(store.get(MARK)).isEqualTo(Option.some("mark"));
    }

    @Test
    void leaderTransaction_thatRemovesTheGuardedKey_isApplied_onceTheRequiredKeyIsGone() {
        committedPair();
        remove(SUBJECT);

        assertThat(leaderTransaction(List.of(removal(MARK, "mark"))).accepted()).isTrue();
        assertThat(store.get(MARK)).isEqualTo(Option.none());
    }

    /// One command that ends both leaves no moment at which the guarded key is gone and the required one is not.
    @Test
    void leaderTransaction_thatRemovesBothKeys_isApplied() {
        committedPair();

        assertThat(leaderTransaction(List.of(removal(MARK, "mark"), removal(SUBJECT, "subject"))).accepted()).isTrue();
        assertThat(store.get(MARK)).isEqualTo(Option.none());
        assertThat(store.get(SUBJECT)).isEqualTo(Option.none());
    }

    /// Naming the required key is not enough: a transaction that replaces it keeps it.
    @Test
    void leaderTransaction_thatRemovesTheGuardedKey_andReplacesTheRequiredOne_isRefusedArm() {
        committedPair();

        var replaced = new Mutation<StructuredKey, Object>(SUBJECT, Option.some("subject"), Option.some("subject, changed"));

        assertThat(leaderTransaction(List.of(replaced, removal(MARK, "mark"))).refusal()).isEqualTo(armRefusal());
        assertThat(store.get(MARK)).isEqualTo(Option.some("mark"));
    }

    /// The required key is committed before the transaction and gone after it, so the put would leave the guarded key alone.
    @Test
    void leaderTransaction_thatPutsTheGuardedKey_andRemovesTheRequiredOne_isRefusedArm_inEitherOrder() {
        put(SUBJECT, "subject");

        assertThat(leaderTransaction(List.of(removal(SUBJECT, "subject"), firstWrite(MARK, "mark"))).refusal()).isEqualTo(armRefusal());
        assertThat(leaderTransaction(List.of(firstWrite(MARK, "mark"), removal(SUBJECT, "subject"))).refusal()).isEqualTo(armRefusal());
        assertThat(store.get(SUBJECT)).as("a refused transaction removes nothing").isEqualTo(Option.some("subject"));
        assertThat(store.get(MARK)).isEqualTo(Option.none());
    }

    @Test
    void leaderTransaction_thatReplacesTheGuardedKey_andRemovesTheRequiredOne_isRefusedArm() {
        committedPair();

        var replaced = new Mutation<StructuredKey, Object>(MARK, Option.some("mark"), Option.some("mark, changed"));

        assertThat(leaderTransaction(List.of(removal(SUBJECT, "subject"), replaced)).refusal()).isEqualTo(armRefusal());
        assertThat(store.get(SUBJECT)).isEqualTo(Option.some("subject"));
        assertThat(store.get(MARK)).isEqualTo(Option.some("mark"));
    }

    /// A transaction that writes both keys keeps the required one.
    @Test
    void leaderTransaction_thatReplacesBothKeys_isApplied() {
        committedPair();

        var subject = new Mutation<StructuredKey, Object>(SUBJECT, Option.some("subject"), Option.some("subject, changed"));
        var mark = new Mutation<StructuredKey, Object>(MARK, Option.some("mark"), Option.some("mark, changed"));

        assertThat(leaderTransaction(List.of(subject, mark)).accepted()).isTrue();
        assertThat(store.get(MARK)).isEqualTo(Option.some("mark, changed"));
    }
}
