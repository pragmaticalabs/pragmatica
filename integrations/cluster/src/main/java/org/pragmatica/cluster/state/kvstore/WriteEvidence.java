package org.pragmatica.cluster.state.kvstore;

import java.util.List;

import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand.IdBearing;
import org.pragmatica.cluster.state.kvstore.KVCommand.Refusal;
import org.pragmatica.cluster.state.kvstore.KVCommand.TransactionResult;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.utils.Causes;


/// What the applier reported about ONE write (#3885): its own commit outcome, never the key's current value. `submit` is the only way to
/// build one, and `Accepted` or `Refused` follows only from a [TransactionResult] that carries the write's own id. Every other reply (an
/// apply failure, no results, another writer's results) is `Unknown`, which claims nothing: the write may or may not have committed, and
/// the caller may conclude only "retry" (fail closed).
///
/// Not claimed: that an accepted write is still the current value, or that this node's mirror shows it. Forging an outcome needs a named
/// [ClusterNode] that mints a [TransactionResult], a visible act in review; a read routed through a real node yields `Unknown`.
///
/// Caller obligation: never resubmit a write under its id; a retry is a new write with a new id. The evidence is exact for the first
/// submission only. A same-id resubmit is judged again against the storage that now holds the first, so it can read `Refused` for a write
/// that committed (a false negative: for example a rewind's own epoch is stale against itself, #3885). Nothing here detects a resubmit.
public sealed interface WriteEvidence {
    /// The applier committed the write under its id.
    final class Accepted implements WriteEvidence {
        private final String transactionId;

        private Accepted(String transactionId) {
            this.transactionId = transactionId;
        }

        private static Accepted accepted(String transactionId) {
            return new Accepted(transactionId);
        }

        /// The id of the write this evidence is about.
        public String transactionId() {
            return transactionId;
        }
    }

    /// The applier refused the write under its id, and changed nothing.
    final class Refused implements WriteEvidence {
        private final String transactionId;
        private final Refusal refusal;

        private Refused(String transactionId, Refusal refusal) {
            this.transactionId = transactionId;
            this.refusal = refusal;
        }

        private static Refused refused(String transactionId, Refusal refusal) {
            return new Refused(transactionId, refusal);
        }

        /// The id of the write this evidence is about.
        public String transactionId() {
            return transactionId;
        }

        /// The first check that refused the write, and the key it names.
        public Refusal refusal() {
            return refusal;
        }
    }

    /// Nothing is known about the write.
    final class Unknown implements WriteEvidence {
        private final Cause cause;

        private Unknown(Cause cause) {
            this.cause = cause;
        }

        private static Unknown unknown(Cause cause) {
            return new Unknown(cause);
        }

        /// Why nothing is known: the failed apply, or the missing result.
        public Cause cause() {
            return cause;
        }
    }

    /// Applies the write through the node and reads the reply for the write's own id.
    ///
    /// Recovery (FER, degrade forward): a failed apply becomes `Unknown` carrying its cause. The guarantee earned is the one `Unknown` states,
    /// that nothing is claimed; the mechanism is that `Accepted` and `Refused` have no other constructor path than a result of this id.
    static <K extends StructuredKey> Promise<WriteEvidence> submit(ClusterNode<KVCommand<K>> node, IdBearing<K> write) {
        return node.<Object> apply(List.of(write))
                   .map(results -> evidenceOf(write.transactionId(),
                                              results))
                   .recover(Unknown::unknown);
    }

    private static WriteEvidence evidenceOf(String transactionId, List<Object> results) {
        return Option.from(results.stream()
                                  .filter(TransactionResult.class::isInstance)
                                  .map(TransactionResult.class::cast)
                                  .filter(result -> transactionId.equals(result.transactionId()))
                                  .findFirst()).fold(() -> Unknown.unknown(Causes.cause("no result carries the write's id")),
                                                     WriteEvidence::evidenceOf);
    }

    private static WriteEvidence evidenceOf(TransactionResult result) {
        return result.refusal()
                     .fold(() -> unrefused(result),
                           refusal -> Refused.refused(result.transactionId(),
                                                      refusal));
    }

    private static WriteEvidence unrefused(TransactionResult result) {
        return result.accepted()
               ? Accepted.accepted(result.transactionId())
               : Unknown.unknown(Causes.cause("a result neither accepted nor carrying a refusal"));
    }
}
