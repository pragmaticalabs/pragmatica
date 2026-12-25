// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;

import org.pragmatica.aether.slice.kvstore.AetherKey.BackupRestoreKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRestoreValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import io.netty.buffer.ByteBuf;

/// A real [KVStore] (the Rabia applier) with a committed leader and a test key, for the guard tests of the streams values (streams W1 V). Every
/// leader transaction carries a second, unguarded mutation on a key of its own, so a test can tell that a refused transaction applied none of
/// its mutations. The stub codec is the posture of the existing guard tests: batches are applied directly, never snapshotted.
final class StreamsKvHarness {
    record TestKey(String name) implements StructuredKey {}

    static final TestKey KEY = new TestKey("guarded");
    private static final BackupRestoreKey MARKER_KEY = BackupRestoreKey.backupRestoreKey();
    private static final LeaderValue LEADER = new LeaderValue(NodeId.nodeId("core-7").unwrap(), 5L);

    private final KVStore<StructuredKey, Object> store;
    private int sequence;

    StreamsKvHarness() {
        store = new KVStore<>(MessageRouter.mutable(),
                              new Serializer() {
                                  @Override
                                  public <T> void write(ByteBuf buffer, T value) {}
                              },
                              new Deserializer() {
                                  @Override
                                  public <T> T read(ByteBuf buffer) {
                                      return null;
                                  }
                              });
        store.process(store.createBatch(List.of(new KVCommand.Put<>(LeaderKey.INSTANCE, LEADER))));
    }

    /// Replaces `expected` (none for a first write) with `replacement` under [#KEY] in one leader transaction that also writes a fresh side key.
    /// True iff the transaction was accepted; an accepted one leaves the side key written, a refused one leaves it absent.
    boolean step(Option<Object> expected, Object replacement) {
        return transact(List.of(), KEY, expected, replacement);
    }

    /// Commits `marker` as the restore decision, replacing `expected`, the way the restore commits it: by a leader transaction.
    boolean mark(Option<Object> expected, BackupRestoreValue marker) {
        return transact(List.of(), MARKER_KEY, expected, marker);
    }

    /// A [#step] as the restore sends it: the leader transaction also witnesses `marker` (none: that no decision is committed).
    boolean restoreStep(Option<Object> marker, Option<Object> expected, Object replacement) {
        return transact(List.of(new KVCommand.ReadWitness<>(MARKER_KEY, marker)), KEY, expected, replacement);
    }

    private boolean transact(List<KVCommand.ReadWitness<StructuredKey>> witnesses, StructuredKey key, Option<Object> expected, Object replacement) {
        var side = new TestKey("side-" + sequence++);
        var guarded = new KVCommand.Mutation<StructuredKey, Object>(key, expected, Option.option(replacement));
        var companion = new KVCommand.Mutation<StructuredKey, Object>(side, Option.none(), Option.option("side"));
        var transaction = new KVCommand.LeaderTransaction<StructuredKey, Object>(key,
                                                                                  "tx-" + sequence,
                                                                                  LEADER,
                                                                                  witnesses,
                                                                                  List.of(guarded, companion));
        var accepted = ((KVCommand.TransactionResult) store.process(store.createBatch(List.of(transaction))).getFirst()).accepted();

        sidePresent = store.get(side).isPresent();

        return accepted;
    }

    /// One leader transaction that first writes `record` under the absent `recordKey`, then makes the [#step] under [#KEY].
    boolean stepAfterRecord(StructuredKey recordKey, Object record, Option<Object> expected, Object replacement) {
        var first = new KVCommand.Mutation<StructuredKey, Object>(recordKey, Option.none(), Option.option(record));
        var second = new KVCommand.Mutation<StructuredKey, Object>(KEY, expected, Option.option(replacement));
        var transaction = new KVCommand.LeaderTransaction<StructuredKey, Object>(KEY,
                                                                                  "rec-" + sequence++,
                                                                                  LEADER,
                                                                                  List.of(),
                                                                                  List.of(first, second));

        return ((KVCommand.TransactionResult) store.process(store.createBatch(List.of(transaction))).getFirst()).accepted();
    }

    /// Commits `value` under the absent `key` in a leader transaction of its own.
    boolean commit(StructuredKey key, Object value) {
        return transact(List.of(), key, Option.none(), value);
    }

    Option<Object> stored(StructuredKey key) {
        return store.get(key);
    }

    /// Whether the side key of the LAST leader transaction with a side key was written.
    boolean sidePresent;

    /// A leader transaction that removes the committed `expected` under [#KEY].
    boolean remove(Object expected) {
        var removal = new KVCommand.Mutation<StructuredKey, Object>(KEY, Option.option(expected), Option.none());
        var transaction = new KVCommand.LeaderTransaction<StructuredKey, Object>(KEY,
                                                                                  "rm-" + sequence++,
                                                                                  LEADER,
                                                                                  List.of(),
                                                                                  List.of(removal));

        return ((KVCommand.TransactionResult) store.process(store.createBatch(List.of(transaction))).getFirst()).accepted();
    }

    /// A bare `Remove` carrying `witness` (the path of the witnessed-removal arm); read the outcome from [#stored].
    void removeWitnessed(Object witness) {
        store.process(store.createBatch(List.of(new KVCommand.Remove<StructuredKey>(KEY, Option.option(witness)))));
    }

    /// A bare `Put` (the path of the monotonic arms, which apply to plain puts), under [#KEY].
    void put(Object value) {
        store.process(store.createBatch(List.of(new KVCommand.Put<StructuredKey, Object>(KEY, value))));
    }

    Object stored() {
        return store.get(KEY).or((Object) null);
    }
}
