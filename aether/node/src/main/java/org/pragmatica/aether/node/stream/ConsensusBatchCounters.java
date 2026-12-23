// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.stream;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EntityCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamCursorCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamCursorCheckpointValue;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.rabia.SubmissionIds;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;


/// The consensus load of consumer progress, by key class (#2590, the P0.4 instrument moved to P1): how many batches the
/// cursor command writer proposed, and how many commands of each class they carried. The counted writer is a
/// [ClusterNode] decorator (#3885): the batch is counted on the applier's own `apply`, and the outcome a caller reads
/// is the delegate's, never the counter's. The S7 arms read it before and
/// after progress moves off consensus; it is exposed as node gauges, no endpoint of its own.
///
/// The class is decided by the KEY: a cursor key's `Put` is a checkpoint, unless its value is the rewind record (today a
/// rewind is a flagged cursor value, `StreamCursorCheckpointValue.rewind`), a cursor key's `Noop` is a forwarding node's
/// read barrier, an entity checkpoint key is an entity pointer, anything else is other. A `FencedWrite` is ONE command
/// of its FIRST put's key class (`keyClass` reads `key()`, which is that key): an entity checkpoint first key is an entity
/// pointer whatever the other puts hold, and a cursor first key is a rewind when ANY of its puts carries the rewind record,
/// otherwise a checkpoint (#3885).
public final class ConsensusBatchCounters {
    public enum KeyClass {
        CURSOR_PUT,
        CURSOR_NOOP,
        REWIND,
        ENTITY_POINTER,
        OTHER
    }

    private final AtomicLong batches = new AtomicLong();
    private final Map<KeyClass, AtomicLong> commands = new EnumMap<>(KeyClass.class);

    private ConsensusBatchCounters() {
        for (var keyClass : KeyClass.values()) {
            commands.put(keyClass, new AtomicLong());
        }
    }

    public static ConsensusBatchCounters consensusBatchCounters() {
        return new ConsensusBatchCounters();
    }

    /// `writer`, counting every batch it is handed and every command in it before passing the batch on unchanged.
    public Fn1<Promise<Unit>, List<KVCommand<AetherKey>>> counting(Fn1<Promise<Unit>, List<KVCommand<AetherKey>>> writer) {
        return batch -> writer.apply(counted(batch));
    }

    /// `node`, counting every batch handed to its `apply` and every command in it before delegating unchanged; `self`,
    /// `topologyManager`, `start` and `stop` reach `node` as they are.
    public ClusterNode<KVCommand<AetherKey>> counting(ClusterNode<KVCommand<AetherKey>> node) {
        return CountedNode.countedNode(this, node);
    }

    private List<KVCommand<AetherKey>> counted(List<KVCommand<AetherKey>> batch) {
        batches.incrementAndGet();
        batch.forEach(command -> commands.get(keyClass(command))
                                         .incrementAndGet());

        return batch;
    }

    /// Batches proposed through the counted writer since boot.
    public long batches() {
        return batches.get();
    }

    /// Commands of `keyClass` proposed through the counted writer since boot.
    public long commands(KeyClass keyClass) {
        return commands.get(keyClass)
                       .get();
    }

    static KeyClass keyClass(KVCommand<AetherKey> command) {
        return switch (command.key()) {
            case StreamCursorCheckpointKey _ -> cursorClass(command);
            case EntityCheckpointKey _ -> KeyClass.ENTITY_POINTER;
            default -> KeyClass.OTHER;
        };
    }

    private static KeyClass cursorClass(KVCommand<AetherKey> command) {
        return switch (command) {
            case KVCommand.Put<AetherKey, ?> put when put.value() instanceof StreamCursorCheckpointValue value && value.rewind() -> KeyClass.REWIND;
            case KVCommand.Put<AetherKey, ?>_ -> KeyClass.CURSOR_PUT;
            case KVCommand.FencedWrite<AetherKey, ?> write -> fencedWriteClass(write);
            case KVCommand.Noop<AetherKey>_ -> KeyClass.CURSOR_NOOP;
            default -> KeyClass.OTHER;
        };
    }

    private static KeyClass fencedWriteClass(KVCommand.FencedWrite<AetherKey, ?> write) {
        return write.puts()
                    .stream()
                    .anyMatch(ConsensusBatchCounters::isRewind)
               ? KeyClass.REWIND
               : KeyClass.CURSOR_PUT;
    }

    private static boolean isRewind(KVCommand.Put<AetherKey, ?> put) {
        return put.value() instanceof StreamCursorCheckpointValue value && value.rewind();
    }

    /// The decorator: delegation by hand, because `ClusterNode` has six members and no lambda form.
    private record CountedNode(ConsensusBatchCounters counters, ClusterNode<KVCommand<AetherKey>> delegate) implements ClusterNode<KVCommand<AetherKey>> {
        private static CountedNode countedNode(ConsensusBatchCounters counters,
                                               ClusterNode<KVCommand<AetherKey>> delegate) {
            return new CountedNode(counters, delegate);
        }

        @Override
        public NodeId self() {
            return delegate.self();
        }

        @Override
        public SubmissionIds submissionIds() {
            return delegate.submissionIds();
        }

        @Override
        public TopologyManager topologyManager() {
            return delegate.topologyManager();
        }

        @Override
        public Promise<Unit> start() {
            return delegate.start();
        }

        @Override
        public Promise<Unit> stop() {
            return delegate.stop();
        }

        @Override
        public <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> commands) {
            return delegate.apply(counters.counted(commands));
        }

        /// A retry is counted again: the counters count submissions to the node, not slots.
        @Override
        public <R> Promise<List<R>> apply(CorrelationId submissionId, List<KVCommand<AetherKey>> commands) {
            return delegate.apply(submissionId, counters.counted(commands));
        }
    }
}
