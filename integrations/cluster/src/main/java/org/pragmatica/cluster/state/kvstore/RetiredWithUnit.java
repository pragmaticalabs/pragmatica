package org.pragmatica.cluster.state.kvstore;

import java.util.List;

import org.pragmatica.lang.Option;


/// Marker for a KEY that is written only as a member of a unit (#3860, #3828): the committed value is never replaced, it enters the store only
/// beside its issue mate, and it leaves the store only in a transaction that retires its unit mates too.
///
/// Admission is by the SHAPE of the transaction against committed storage, never by a flag the builder sets: one table over every mutation
/// of such a key (`KVStore.unitAdmits`), whose inputs are the command and committed storage only, so every replica decides identically.
///
/// | Mutation of a RetiredWithUnit key k, inside a leader transaction | Admitted iff |
/// |---|---|
/// | Put, expected absent (the issue) | the same transaction puts a present value at k's [#issueMate] |
/// | Put, expected present (a replacement) | never |
/// | Remove (the retirement) | every key of [#unitMates] is removed in the transaction, or witnessed absent in it (a read witness whose expected value is none, which the applier has already compared to committed storage) |
///
/// A bare `Put` (not in a leader transaction) is dropped by the key's marker whatever its value, a [KVCommand.FencedWrite] of such a key is refused
/// ([KVCommand.RefusalKind#SPECIAL], naming the key; #3885), and a bare `Remove` is refused by the committed value's [LeaderAuthorized] marker. Both mates are declared by the key, so a builder cannot make a transaction admissible except by building
/// the issue or the retirement of the whole unit: a put without its mate, a put beside another node's mate or a mate's removal, a replacement,
/// a removal of the member alone, a removal beside a mate that is present and untouched, or another node's unit is refused
/// ([KVCommand.RefusalKind#ARM], naming the key). The expected-value fence runs first, so an issue over a present member is refused twice.
/// Snapshot install and replica effects replay already-admitted state and bypass the fence, as they do every other one.
///
/// Not claimed: the AUTHOR of the transaction. The table admits any transaction of the issue's shape or of the retirement's shape, whoever built
/// it (#3873).
public interface RetiredWithUnit {
    /// The other keys of this key's retirement unit, each of which must be removed or witnessed absent in a transaction that removes this key.
    List<? extends StructuredKey> unitMates();

    /// The key whose present put must accompany a put of this key (the issue), declared by the key and never chosen by the builder. Empty (the
    /// default) when the key is never put: every put of it is refused.
    default Option<? extends StructuredKey> issueMate() {
        return Option.none();
    }
}
