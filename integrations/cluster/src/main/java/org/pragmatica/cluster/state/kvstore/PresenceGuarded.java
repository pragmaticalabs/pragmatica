package org.pragmatica.cluster.state.kvstore;

/// Marker for a KEY that describes the subject of ANOTHER key and has no meaning without it (#2981): a put is admitted only while a value is
/// committed under [#requiredKey].
///
/// Unlike [AssignmentGuarded] and [HolderGuarded] it compares no token: which value the required key holds does not matter, only that it holds one.
/// It judges puts against storage as committed BEFORE the command, so a leader transaction cannot create both keys at once, and it does not judge
/// the removal of the required key: who removes that key removes this one in the same transaction, or the entry stays behind.
///
/// Deterministic like every other arm: reads only committed storage. A rejected write mutates nothing and emits NO notification (see
/// [VersionFenced] for the caller-side caveat); a leader transaction reports it as [KVCommand.RefusalKind#ARM].
public interface PresenceGuarded {
    /// The key that must hold a committed value for a put to this key to be admitted.
    StructuredKey requiredKey();
}
