package org.pragmatica.cluster.state.kvstore;

/// Marker for a KEY that only a leader transaction may write (#3413), typing the key as [RestoreAuthorityKey] does.
///
/// Every plain write to a `LeaderAuthorizedKey` key is fenced by the key, not by the value it carries, so the fence holds
/// before any value is stored and for a value without the [LeaderAuthorized] marker: a bare `Put` is dropped without a
/// notification, a bare `Remove` is refused, and a fenced write is refused SPECIAL. A leader transaction writes, replaces
/// and deletes the key as for any other (deleting is how the protection is retired). Snapshot install bypasses the fence,
/// as it does every other one.
public interface LeaderAuthorizedKey {}
