package org.pragmatica.cluster.state.kvstore;

/// Marker for a KEY that holds values of ONE type (#2981): a put of a value of any other type is refused, over an absent key and over a committed
/// value alike. A value fence compares a committed value with an incoming one of its own type, so without this marker a value of another type
/// replaces the committed one unjudged and ends the fence.
///
/// It judges only the incoming value: a committed value of another type, which only a snapshot install or a replicated effect can bring, is
/// replaced and removed as the other fences say.
///
/// Deterministic like every other arm: reads only the command. A rejected write mutates nothing and emits NO notification (see [VersionFenced] for
/// the caller-side caveat); a leader transaction reports it as [KVCommand.RefusalKind#ARM].
public interface ValueTypedKey {
    /// The type of every value a put to this key may carry.
    Class<?> valueType();
}
