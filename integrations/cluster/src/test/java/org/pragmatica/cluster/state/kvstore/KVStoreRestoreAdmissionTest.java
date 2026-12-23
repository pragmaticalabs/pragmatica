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

/// The restore admission of a [TransitionFenced] value (#2981): a transaction that witnesses the committed, admitting [RestoreAuthority] installs a
/// value that is no legal first write into an absent key, if its type says so ([TransitionFenced#admitsRestored]). It lifts the step rule only.
class KVStoreRestoreAdmissionTest {
    private record Ka() implements StructuredKey, RestoreAuthorityKey {}

    private record PlainKey(String id) implements StructuredKey {}

    private record Marker(boolean admitsUnits) implements LeaderAuthorized, RestoreAuthority {
        @Override
        public boolean admitsAfter(Option<RestoreAuthority> committed) {
            return true;
        }
    }

    /// Never a legal step, so only the restore admission can install it.
    private record Restorable(String id, boolean admitsRestored) implements TransitionFenced {
        @Override
        public boolean admitsFrom(Option<Object> committed) {
            return false;
        }

        @Override
        public boolean admitsRemoval() {
            return true;
        }
    }

    /// The same without an opinion on restores: the default of the interface decides.
    private record Undeclared(String id) implements TransitionFenced {
        @Override
        public boolean admitsFrom(Option<Object> committed) {
            return false;
        }

        @Override
        public boolean admitsRemoval() {
            return true;
        }
    }

    /// Restorable by its type, but a [RestoreAuthority] may live only under a [RestoreAuthorityKey]: another arm refuses it.
    private record Homeless(String id) implements TransitionFenced, RestoreAuthority {
        @Override
        public boolean admitsFrom(Option<Object> committed) {
            return false;
        }

        @Override
        public boolean admitsRemoval() {
            return true;
        }

        @Override
        public boolean admitsRestored() {
            return true;
        }

        @Override
        public boolean admitsUnits() {
            return true;
        }

        @Override
        public boolean admitsAfter(Option<RestoreAuthority> committed) {
            return true;
        }
    }

    private static final Ka KA = new Ka();
    private static final PlainKey KEY = new PlainKey("restored");
    private static final PlainKey OTHER = new PlainKey("other");
    private static final LeaderValue LEADER = new LeaderValue(new NodeId("core"), 1);
    private static final Marker RESTORING = new Marker(true);
    private static final Marker TERMINAL = new Marker(false);
    private static final Restorable VALUE = new Restorable("backed-up", true);

    private final KVStore<StructuredKey, Object> store = new KVStore<>(MessageRouter.mutable(), new Serializer() {
        @Override public <T> void write(ByteBuf buffer, T value) {}
    }, new Deserializer() {
        @Override public <T> T read(ByteBuf buffer) { return null; }
    });

    @BeforeEach
    void electLeader() {
        store.process(store.createBatch(List.of(new KVCommand.Put<StructuredKey, Object>(LeaderKey.INSTANCE, LEADER))));
    }

    private Option<KVCommand.RefusalKind> write(List<KVCommand.ReadWitness<StructuredKey>> witnesses, StructuredKey key, Object value) {
        var mutation = new KVCommand.Mutation<StructuredKey, Object>(key, Option.none(), Option.some(value));
        var transaction = new KVCommand.LeaderTransaction<StructuredKey, Object>(key, "tx-" + key, LEADER, witnesses, List.of(mutation));

        return ((KVCommand.TransactionResult) store.process(store.createBatch(List.of(transaction))).getFirst()).refusal()
                                                                                                               .map(KVCommand.Refusal::kind);
    }

    private static List<KVCommand.ReadWitness<StructuredKey>> witness(StructuredKey key, Object expected) {
        return List.of(new KVCommand.ReadWitness<>(key, Option.some(expected)));
    }

    private void committed(StructuredKey key, Object value) {
        assertThat(write(List.of(), key, value)).as("setup").isEqualTo(Option.none());
    }

    @Test
    void theWitnessedRestore_installsAValueThatIsNoFirstWrite() {
        committed(KA, RESTORING);

        assertThat(write(witness(KA, RESTORING), KEY, VALUE)).isEqualTo(Option.none());
        assertThat(store.get(KEY)).isEqualTo(Option.some(VALUE));
    }

    @Test
    void withoutTheWitness_theFirstWriteRuleHolds() {
        committed(KA, RESTORING);

        assertThat(write(List.of(), KEY, VALUE)).isEqualTo(Option.some(KVCommand.RefusalKind.ARM));
        assertThat(store.get(KEY).isEmpty()).isTrue();
    }

    @Test
    void aWitnessOfAnotherKey_isNoRestore() {
        committed(KA, RESTORING);
        committed(OTHER, "plain");

        assertThat(write(witness(OTHER, "plain"), KEY, VALUE)).isEqualTo(Option.some(KVCommand.RefusalKind.ARM));
    }

    @Test
    void aDecisionThatAdmitsNoRestoreWrites_isNoRestore() {
        committed(KA, TERMINAL);

        assertThat(write(witness(KA, TERMINAL), KEY, VALUE)).isEqualTo(Option.some(KVCommand.RefusalKind.ARM));
    }

    @Test
    void anotherAdmittingDecisionThanTheCommittedOne_isRefusedAtTheWitness() {
        committed(KA, TERMINAL);

        assertThat(write(witness(KA, RESTORING), KEY, VALUE)).isEqualTo(Option.some(KVCommand.RefusalKind.WITNESS));
        assertThat(store.get(KEY).isEmpty()).isTrue();
    }

    @Test
    void aValueThatRefusesOrDoesNotDeclareTheAdmission_keepsTheFirstWriteRule() {
        committed(KA, RESTORING);

        assertThat(write(witness(KA, RESTORING), KEY, new Restorable("refused", false))).isEqualTo(Option.some(KVCommand.RefusalKind.ARM));
        assertThat(write(witness(KA, RESTORING), KEY, new Undeclared("default"))).isEqualTo(Option.some(KVCommand.RefusalKind.ARM));
        assertThat(store.get(KEY).isEmpty()).isTrue();
    }

    @Test
    void theOtherArms_stillJudgeARestoredValue() {
        committed(KA, RESTORING);

        assertThat(write(witness(KA, RESTORING), KEY, new Homeless("elsewhere"))).isEqualTo(Option.some(KVCommand.RefusalKind.ARM));
        assertThat(store.get(KEY).isEmpty()).isTrue();
    }
}
