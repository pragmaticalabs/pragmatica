package org.pragmatica.cluster.state.kvstore;

import java.util.List;
import java.util.UUID;

import org.pragmatica.consensus.Command;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.Codec;


/// The text of a command (`toString`) names its kind and key and never a value: consensus logs print whole commands and
/// batches, and a value can be a credential. A record here that holds a value overrides `toString`.
@Codec
public sealed interface KVCommand<K extends StructuredKey> extends Command {
    K key();

    record Put<K extends StructuredKey, V>(K key, V value) implements KVCommand<K> {
        @Override
        public String toString() {
            return "Put[key=" + key + "]";
        }
    }

    @Codec
    record ReadWitness<K extends StructuredKey>(K key, Option<Object> expected) {
        @Override
        public String toString() {
            return "ReadWitness[key=" + key + "]";
        }
    }

    /// A command that carries the id its [TransactionResult] answers to. [WriteEvidence#submit] matches a reply to the write by this id, so it
    /// takes exactly the commands that have one.
    sealed interface IdBearing<K extends StructuredKey> extends KVCommand<K> {
        String transactionId();
    }

    /// One all-or-nothing mutation, authorized by the committed core leader and a complete read set.
    record LeaderTransaction<K extends StructuredKey, V>(K key,
                                                         String transactionId,
                                                         LeaderValue leader,
                                                         List<ReadWitness<K>> guards,
                                                         List<Mutation<K, V>> mutations) implements IdBearing<K> {
        public LeaderTransaction {
            guards = List.copyOf(guards);
            mutations = List.copyOf(mutations);
        }
    }

    /// Several puts decided together (#3885): all admitted or none, each judged by the plain `Put`'s own rule (`KVStore.putRefusal`) against the
    /// storage BEFORE the command, so no put sees another put of the same command. The result is a [TransactionResult] under this write's own id:
    /// the evidence a caller reads through [WriteEvidence#submit]. It carries no leader and no read set, so a leader change neither admits nor
    /// refuses it. The caller must never resubmit a write under its id; a retry is a new write with a new id ([#fencedWrite]). Nothing here
    /// enforces that: a same-id resubmit is judged against the storage that now holds the first, so [WriteEvidence] can read `Refused` for a
    /// write that committed (a false negative). `key()` is the first put's key.
    record FencedWrite<K extends StructuredKey, V>(String transactionId, List<Put<K, V>> puts) implements IdBearing<K> {
        @SuppressWarnings("JBCT-EX-01") public FencedWrite {
            if (puts.isEmpty()) {
                throw new IllegalArgumentException("a fenced write needs at least one put");
            }

            puts = List.copyOf(puts);
        }

        /// A write under a freshly minted id; the id is the only thing that tells it from an identical write submitted again.
        public static <K extends StructuredKey, V> FencedWrite<K, V> fencedWrite(List<Put<K, V>> puts) {
            return new FencedWrite<>(UUID.randomUUID().toString(),
                                     puts);
        }

        @Override
        public K key() {
            return puts.getFirst()
                       .key();
        }
    }

    /// An absent replacement deletes the key. Every mutation carries its exact previous value.
    @Codec
    record Mutation<K extends StructuredKey, V>(K key, Option<V> expected, Option<V> replacement) {
        @Override
        public String toString() {
            return "Mutation[key=" + key + ", delete=" + replacement.isEmpty() + "]";
        }
    }

    /// A result is matched on its transaction ID; callers must select their own.
    /// A refused transaction carries its [Refusal]: the first check that failed and, where the check names one, the key it
    /// failed on (#3303). `accepted` holds exactly when `refusal` is empty for every result the applier produces.
    @Codec
    record TransactionResult(String transactionId, boolean accepted, Option<Refusal> refusal) {
        /// A result without a refusal kind; the applier never builds one (see [#transactionResult]).
        public TransactionResult(String transactionId, boolean accepted) {
            this(transactionId, accepted, Option.none());
        }

        /// The applier's result: accepted exactly when nothing refused it.
        public static TransactionResult transactionResult(String transactionId, Option<Refusal> refusal) {
            return new TransactionResult(transactionId, refusal.isEmpty(), refusal);
        }
    }

    /// Why a transaction was refused: the first failing check, in the applier's order, and the key it names (none for
    /// [RefusalKind#LEADER]). A refused write changed nothing, whatever its kind. For a [LeaderTransaction] the kind is diagnostic; for a
    /// [FencedWrite] the caller branches on it (GUARD versus the rest).
    @Codec
    record Refusal(RefusalKind kind, Option<Object> key) {
        public static Refusal refusal(RefusalKind kind, Option<Object> key) {
            return new Refusal(kind, key);
        }
    }

    /// The applier's checks, in the order it runs them (#3303). LEADER, WITNESS and EXPECTED are transient (a re-read and
    /// retry may pass); DISTINCT, ARM and UNIT are deterministic for the same mutations. A [FencedWrite] reports, per put, the first
    /// of SPECIAL, GUARD, EPOCH, SCOPE and ARM that refuses it (#3885): GUARD is transient for the writer's tenure but terminal for its
    /// token (a retry under the same token is refused again; a new assignment token may pass); EPOCH is deterministic for the same
    /// write (a newer rewind epoch is committed; only a write at that epoch passes); SCOPE is deterministic at an older scope and
    /// transient at the same scope; SPECIAL is deterministic. The ordinal IS the encoding: add a kind only before [#UNKNOWN].
    @Codec
    enum RefusalKind {
        /// The transaction's leader is not the committed one.
        LEADER,
        /// A read witness does not equal the committed value at its key.
        WITNESS,
        /// A mutation's expected value does not equal the committed value at its key.
        EXPECTED,
        /// Two mutations name the same key.
        DISTINCT,
        /// A committed-state fence refuses the mutation at its key.
        ARM,
        /// A restore-unit check refuses the mutation at its key (reserved for #3303 RA-4b; not produced yet).
        UNIT,
        /// The assignment guard refuses the put: the committed assignment does not carry its token (#3885).
        GUARD,
        /// The rewind and mint fence refuses the put: the committed rewind epoch is newer than its own (#3885).
        EPOCH,
        /// The scoped advance-only fence refuses the put: an older scope, or the same scope below the committed watermark (#3885).
        SCOPE,
        /// A special key refuses the put whatever its value: a leader-authorized value, a restore-authority key, or a retired-with-unit key (#3885).
        SPECIAL,
        /// Decoded from an ordinal this build does not know (a newer peer).
        UNKNOWN
    }

    record Get<K extends StructuredKey>(K key) implements KVCommand<K> {}

    /// A consensus barrier command: ordered through the single Rabia log like any other command, but
    /// with NO effect on the applier — the [KVStore] applies it as a no-op (no storage mutation, no
    /// notification, no fence). Its purpose is the linearizable-read no-op round (#345 item 1e-a): the
    /// stream owner submits one `Noop` and awaits its OWN local apply; because Rabia applies decisions
    /// in a single total order, once this `Noop` has applied locally every ownership change committed
    /// before it has ALSO applied locally, so re-checking the epoch fence AFTER the round makes the
    /// serve decision current. The carried `key` is INERT — the applier never reads it — and exists
    /// only to satisfy the `KVCommand<K>` contract and to name the arc the barrier orders behind (e.g.
    /// the `StreamPartitionOwnershipKey`). Each submitted round is its own submission and takes its own
    /// slot; callers on one node share a round only while it is not submitted yet.
    record Noop<K extends StructuredKey>(K key) implements KVCommand<K> {}

    /// A delete command. The optional `witness` carries the remover's CURRENT authority value — a
    /// [LeaderValue] or an [EpochBearing] value — proving the right to delete a fenced key. The
    /// applier ([KVStore]) rejects a delete of a key whose committed value is fenced UNLESS the
    /// witness is present, of the matching kind, and current (#379) — so a deposed owner cannot
    /// delete a fenced key, even with a bare `Remove(key)`. A legitimate deleter of a fenced key
    /// passes an appropriate authority witness; OwnerFenced deletion requires a strictly newer
    /// owner epoch. Deleting a NON-fenced key
    /// (lock, blueprint, registry entry) needs no witness: use the convenience
    /// [#Remove(StructuredKey)] constructor.
    record Remove<K extends StructuredKey>(K key, Option<Object> witness) implements KVCommand<K> {
        /// Witnessless delete — admitted by the applier ONLY for a key whose committed value is not
        /// fenced (the common case: locks, blueprints, registry entries). A witnessless delete of a
        /// fenced key is rejected; supply the current committed value as the witness to delete it.
        public Remove(K key) {
            this(key, Option.none());
        }

        @Override
        public String toString() {
            return "Remove[key=" + key + ", witnessed=" + witness.isPresent() + "]";
        }
    }
}
