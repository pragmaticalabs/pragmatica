// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.List;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;


/// A core's read of the phase of its own committed node record, ordered by consensus (#4271). A closed serving gate reopens
/// only on its answer, and only while the node is a voter: a heartbeat committed before the node's removal can reach the node before the removal does, and only an ordered
/// read tells the two apart.
///
/// Outcomes:
/// - FOUND: `some(phase)`.
/// - ABSENT: `none()`, decoded only from the read's own result: no record is committed under the node's key.
/// - UNREADABLE: a failed promise: the engine refused the command (paused, or this node is not a voter), the read timed out, or
///   the result is not exactly one record answer. Never decoded as ABSENT.
///
/// Guarantee: a FOUND or ABSENT answer reflects every node-record write whose commit completed before the read was submitted,
/// because the read is one [KVCommand.Get] in the one consensus log and is answered where it is applied. Not claimed: anything
/// about a write still in flight while the read runs.
@FunctionalInterface
public interface OwnRecordRead {
    Promise<Option<NodePhase>> read();
    Cause NOT_WIRED = Causes.cause("no consensus-ordered read of this node's own record is wired");

    /// One [KVCommand.Get] of the record of `self` through `cluster` (the core's consensus `apply`), given up after `timeout`. The
    /// bound is what ends a read whose slot is never decided, so it must not wait for the engine's own, longer apply timeout.
    static OwnRecordRead consensusRead(NodeId self,
                                       TimeSpan timeout,
                                       Fn1<Promise<List<Object>>, List<KVCommand<AetherKey>>> cluster) {
        var get = List.<KVCommand<AetherKey>> of(new KVCommand.Get<AetherKey>(NodeRecordKey.nodeRecordKey(self)));

        return () -> cluster.apply(get)
                            .timeout(timeout)
                            .flatMap(results -> onlyAnswer(results).async());
    }

    /// A read that is never wired: every answer is UNREADABLE, so a gate over it never reopens.
    static OwnRecordRead unwired() {
        return NOT_WIRED::promise;
    }

    private static Result<Option<NodePhase>> onlyAnswer(List<?> results) {
        return results.size() == 1 && results.getFirst() instanceof Option<?> answer
               ? answer.fold(() -> Result.success(Option.none()),
                             OwnRecordRead::foundPhase)
               : malformed(results).result();
    }

    private static Result<Option<NodePhase>> foundPhase(Object value) {
        return value instanceof NodeRecordValue record
               ? committedPhase(record).map(Option::some)
               : malformed(value).result();
    }

    /// The wire phase and the committed phase share their names; the wire sentinel `UNKNOWN` has no committed counterpart, so a
    /// record that carries it is UNREADABLE.
    private static Result<NodePhase> committedPhase(NodeRecordValue record) {
        return Option.from(Stream.of(NodePhase.values())
                                 .filter(phase -> phase.name()
                                                       .equals(record.phase().name()))
                                 .findFirst()).toResult(malformed(record.phase()));
    }

    private static Cause malformed(Object answer) {
        return Causes.cause("the read of this node's own record returned " + answer + " instead of one record");
    }
}
