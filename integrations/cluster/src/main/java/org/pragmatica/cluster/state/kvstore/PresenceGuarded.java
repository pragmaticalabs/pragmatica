package org.pragmatica.cluster.state.kvstore;

/// Marker for a KEY that describes the subject of ANOTHER key and has no meaning without it (#2981): a put is admitted only while a value is
/// committed under [#requiredKey], and a removal only when none is, or when the same leader transaction removes the required key as well. So a value
/// fence of the guarded key cannot be undone by a removal and a first write while its subject exists.
///
/// Unlike [AssignmentGuarded] and [HolderGuarded] it compares no token: which value the required key holds does not matter, only that it holds one.
/// It judges puts against storage as committed BEFORE the command, so a leader transaction cannot create both keys at once, and it refuses a put in
/// the leader transaction that removes the required key. It does not judge that removal itself: who removes the required key removes this one in the
/// same transaction, or the entry stays behind until it is removed.
///
/// Deterministic like every other arm: reads only committed storage. A rejected write or removal mutates nothing and emits NO notification (see
/// [VersionFenced] for the caller-side caveat); a leader transaction reports it as [KVCommand.RefusalKind#ARM].
public interface PresenceGuarded {
    /// The key that must hold a committed value for a put to this key to be admitted, and none for its removal.
    StructuredKey requiredKey();
}
