// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.aether.deployment.membership.committed.Life;
import org.pragmatica.aether.deployment.membership.committed.MembershipState;
import org.pragmatica.aether.deployment.membership.committed.RingDrainQueue;
import org.pragmatica.lang.Option;


/// Lane L6b (C-L6B-1): the leader's DrainCommand sender. Its ONLY source is `ProjectAllCommanded` over the committed
/// records: [MembershipSlice#state] is the projection of the committed `NodeRecordKey` and `RingStateKey` rows, never an
/// in-memory queue, so the committed record is the durable command (#3413: no KV row of its own).
///
/// It sends at three points, each a [ClusterEffect.SendDrainCommand] per commanded life:
/// - after a committed membership row settles into the slice (the step's own transaction, or any other writer's);
/// - at leader activation (every `Rebuild`), so a leader that crashed between commit and send is covered by its successor;
/// - on every tick, the retry interval, so a dropped send is repeated.
///
/// A repeat is harmless: the node's gate keeps its `(ep, bootToken, drainSeq)` dedup (`NodeDrainGate`: a command waiting
/// while the push runs starts nothing, and the report fences the drain's sequence). A suspended leader sends nothing.
/// Unarmed until lane L7: no production writer commits a `DRAINING` record yet, and the production translator drops the
/// effect.
public sealed interface DrainCommands {
    Comparator<ClusterEffect.SendDrainCommand> NODE_ORDER = Comparator.comparing(command -> command.node()
                                                                                                   .id());

    static ClusterModel send(ClusterModel m, Ctx ctx) {
        return Lifecycle.isSuspended(m, ctx)
               ? m
               : emitted(m, ctx);
    }

    /// `ProjectAllCommanded(rState, dLives, fenceH)` over the committed projection, one command per commanded life, in
    /// node order so the effects of a step are deterministic.
    private static List<ClusterEffect.SendDrainCommand> commands(MembershipState state) {
        return commandedLives(state).flatMap(life -> commandOf(state, life).stream())
                             .sorted(NODE_ORDER)
                             .toList();
    }

    private static Stream<Life> commandedLives(MembershipState state) {
        return RingDrainQueue.projectAllCommanded(state.records(),
                                                  state.deadLives(),
                                                  state.ringFenceHolder())
                             .values()
                             .stream()
                             .flatMap(Set::stream);
    }

    private static ClusterModel emitted(ClusterModel m, Ctx ctx) {
        commands(m.membership.state()).forEach(ctx::emit);

        return m;
    }

    private static Option<ClusterEffect.SendDrainCommand> commandOf(MembershipState state, Life life) {
        return state.recordOf(life.node())
                    .map(record -> ClusterEffect.SendDrainCommand.sendDrainCommand(life.node(),
                                                                                   life.boot(),
                                                                                   record.ep(),
                                                                                   record.drainSeq()));
    }

    record unused() implements DrainCommands {}
}
