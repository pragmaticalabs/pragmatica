package org.pragmatica.cluster.state.kvstore;

/// Marker for a KEY whose committed value never changes (#4228, O-1219-ENC-A): once a value is committed, the applier refuses a different
/// value (kind ARM) on every write path, the bare `Put`, the [KVCommand.FencedWrite] and a leader transaction's mutation, and refuses every
/// removal, a bare `Remove` and a leader transaction's (C-D6MODE-1 Q2). An identical re-put is admitted, so a writer that restarts and writes
/// its own value again succeeds. A snapshot install (`restoreSnapshot`) and the storage reset are not writes and stay outside the rule: they
/// install committed state, so a restore reinstates the value. Precedent: [FencedWriteOnly], [RestoreAuthorityKey].
public interface WriteOnceKey {}
