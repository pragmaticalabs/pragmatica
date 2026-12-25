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
import org.pragmatica.cluster.state.kvstore.KVCommand.TransactionResult;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/// Value type fence of a [ValueTypedKey] (#2981): on every route the applier judges, a put of a value of another type is refused, over an absent key
/// and over a committed value. A replicated effect is applied without it, as without every other rule.
///
/// Same stub-codec posture as `KVStorePresenceGuardTest`: batches are applied directly.
class KVStoreValueTypedKeyTest {
    private record Setting(String text) {}

    private record SettingKey() implements StructuredKey, ValueTypedKey {
        @Override
        public Class<?> valueType() {
            return Setting.class;
        }
    }

    private record OnceKey() implements StructuredKey, ValueTypedKey, WriteOnceKey {
        @Override
        public Class<?> valueType() {
            return Setting.class;
        }
    }

    private record FreeKey() implements StructuredKey {}

    private static final LeaderValue LEADER = new LeaderValue(new NodeId("core"), 1);
    private static final SettingKey KEY = new SettingKey();
    private static final Setting SETTING = new Setting("on");
    private static final String FOREIGN = "a value of another type";

    private KVStore<StructuredKey, Object> store;

    @BeforeEach
    void setUp() {
        store = new KVStore<>(MessageRouter.mutable(),
                              new Serializer() {
                                  @Override
                                  public <T> void write(ByteBuf byteBuf, T object) {}
                              },
                              new Deserializer() {
                                  @Override
                                  public <T> T read(ByteBuf byteBuf) {
                                      return null;
                                  }
                              });
        put(LeaderKey.INSTANCE, LEADER);
    }

    private void put(StructuredKey key, Object value) {
        store.process(store.createBatch(List.of(new Put<>(key, value))));
    }

    private Option<Refusal> submit(KVCommand<StructuredKey> command) {
        return ((TransactionResult) store.process(store.createBatch(List.of(command))).getFirst()).refusal();
    }

    private Option<Refusal> fencedWrite(StructuredKey key, Object value) {
        return submit(new FencedWrite<StructuredKey, Object>("fw", List.of(new Put<StructuredKey, Object>(key, value))));
    }

    private Option<Refusal> leaderWrite(StructuredKey key, Object value) {
        return submit(new LeaderTransaction<StructuredKey, Object>(key,
                                                                   "tx",
                                                                   LEADER,
                                                                   List.of(),
                                                                   List.of(new Mutation<>(key, store.get(key), Option.some(value)))));
    }

    private void assertEveryRouteRefusesAForeignValue() {
        var committed = store.get(KEY);
        var refusal = Option.some(Refusal.refusal(RefusalKind.ARM, Option.some(KEY)));

        put(KEY, FOREIGN);
        assertThat(store.get(KEY)).as("a bare put is dropped").isEqualTo(committed);
        assertThat(fencedWrite(KEY, FOREIGN)).isEqualTo(refusal);
        assertThat(leaderWrite(KEY, FOREIGN)).isEqualTo(refusal);
        assertThat(store.get(KEY)).isEqualTo(committed);
    }

    @Test
    void aForeignValue_isRefusedOnEveryRoute_overAnAbsentKey() {
        assertEveryRouteRefusesAForeignValue();
    }

    @Test
    void aForeignValue_isRefusedOnEveryRoute_overACommittedValue() {
        put(KEY, SETTING);

        assertEveryRouteRefusesAForeignValue();
    }

    @Test
    void aValueOfTheOwnType_isAppliedOnEveryRoute() {
        put(KEY, SETTING);
        assertThat(store.get(KEY)).isEqualTo(Option.some(SETTING));

        assertThat(fencedWrite(KEY, new Setting("fenced"))).isEqualTo(Option.none());
        assertThat(leaderWrite(KEY, new Setting("leader"))).isEqualTo(Option.none());
        assertThat(store.get(KEY)).isEqualTo(Option.some(new Setting("leader")));
    }

    /// A dropped bare put tells its caller nothing, so it is counted. A refusal with another cause is not.
    @Test
    void aBarePutRefusedForItsValueType_isCounted() {
        var once = new OnceKey();

        put(once, SETTING);
        put(once, new Setting("off"));
        assertThat(store.get(once)).as("precondition: the second put is refused").isEqualTo(Option.some(SETTING));
        assertThat(store.mistypedPutRefusals()).as("an applied put and one refused for another cause").isZero();

        put(KEY, FOREIGN);
        put(KEY, FOREIGN);

        assertThat(store.mistypedPutRefusals()).isEqualTo(2);
    }

    @Test
    void aKeyWithoutTheMarker_takesValuesOfAnyType() {
        var free = new FreeKey();

        put(free, SETTING);
        assertThat(leaderWrite(free, FOREIGN)).isEqualTo(Option.none());
        assertThat(store.get(free)).isEqualTo(Option.some(FOREIGN));
    }

    /// The fence judges what comes in, so a foreign value that a replicated effect brought is replaced by one of the own type.
    @Test
    void aForeignValue_ofAReplicatedEffect_isApplied_andReplacedByTheOwnType() {
        var effect = new Put<StructuredKey, Object>(KEY, FOREIGN);

        assertThat(store.applyEffects(new ReplicaEntry(IncarnationTag.NONE, 100L, 100L, "effects-1", List.of(effect))).isSuccess()).isTrue();
        assertThat(store.get(KEY)).isEqualTo(Option.some(FOREIGN));

        assertThat(leaderWrite(KEY, SETTING)).isEqualTo(Option.none());
        assertThat(store.get(KEY)).isEqualTo(Option.some(SETTING));
    }
}
