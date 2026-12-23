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
/// every write path. The canonical consumer is a mark that describes one partition and means nothing without that partition's metadata.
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
        put(SUBJECT, "subject");
        put(MARK, "mark");
        store.process(store.createBatch(List.of(new Remove<StructuredKey>(SUBJECT))));

        assertThat(store.get(SUBJECT)).as("precondition: the required key is gone").isEqualTo(Option.none());

        put(MARK, "later mark");

        assertThat(store.get(MARK)).isEqualTo(Option.some("mark"));
    }
}
