package org.pragmatica.cluster.state.kvstore;

/// Marker for a KEY whose one write path through the applier is [KVCommand.FencedWrite] (#3885): a bare `Put` of such a key is dropped whatever
/// its value, the stored value is returned as for the other dropped puts, and the drop is counted ([KVStore#fencedWriteOnlyDrops] and the
/// process-wide [KVStore#processFencedWriteOnlyDrops]).
///
/// The drop is a backstop, never a path: the test harness reads the process counter after every test and fails the module on a drop outside
/// the one test package that asserts it. A fenced write of such a key still passes every admission row of `KVStore.putRefusal`. `Remove`, a
/// leader transaction's mutation, replica effects and snapshot install are outside the drop: none of them is a bare `Put` through the applier.
/// Precedent: [RetiredWithUnit], whose bare `Put` is dropped by the same line.
public interface FencedWriteOnly {}
