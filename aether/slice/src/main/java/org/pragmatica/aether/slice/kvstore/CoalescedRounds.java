// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.pragmatica.aether.slice.kvstore.AetherKey.StreamPartitionOwnershipKey;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Unit.unit;


/// No-op consensus rounds shared by the linearizable-read barriers of one node (#4333).
///
/// Per arc, at most one round of this instance is in flight, and at most one more is waiting for it to end.
/// A caller joins only a round that has NOT been submitted yet: a round already in flight may have been ordered
/// before a write the caller must see, so joining it would serve a stale read. A caller therefore waits for at
/// most two rounds: the one in flight when it arrived, and its own.
///
/// Each round is bounded by the timeout, counted from its submission, so a caller waits at most twice the
/// timeout. A failed or timed-out round fails only the callers that joined it; the waiting round is submitted
/// all the same. A timed-out round no longer counts as in flight here, although its command may still be
/// decided later.
///
/// The bound holds per instance: two instances serving one arc give two rounds in flight.
public final class CoalescedRounds {
    private final Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier;
    private final TimeSpan timeout;
    private final ConcurrentHashMap<StreamPartitionOwnershipKey, ArcRounds> arcs = new ConcurrentHashMap<>();

    private CoalescedRounds(Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier, TimeSpan timeout) {
        this.applier = applier;
        this.timeout = timeout;
    }

    /// `applier` must resolve only after the commands are committed AND applied to THIS node's state machine.
    public static CoalescedRounds coalescedRounds(Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                                  TimeSpan timeout) {
        return new CoalescedRounds(applier, timeout);
    }

    /// Completes once a round submitted after this call has been applied on this node. Every caller gets its own
    /// promise, so a caller that resolves or times out its promise does not affect the others.
    public Promise<Unit> awaitRound(StreamPartitionOwnershipKey arc) {
        var own = Promise.<Unit> promise();
        var rounds = arcs.compute(arc, (_, current) -> join(option(current), own));

        if (rounds.inFlight() == own) {
            submit(arc, own);
        }

        return rounds.joinable()
                     .mapToUnit();
    }

    private static ArcRounds join(Option<ArcRounds> current, Promise<Unit> own) {
        return current.fold(() -> ArcRounds.arcRounds(own), rounds -> rounds.withWaiting(own));
    }

    /// Called only by the thread whose atomic update made `round` the arc's round in flight, so once per round.
    private Unit submit(StreamPartitionOwnershipKey arc, Promise<Unit> round) {
        applier.apply(List.of(new KVCommand.Noop<AetherKey>(arc)))
               .timeout(timeout)
               .mapToUnit()
               .onResult(result -> complete(arc, round, result));

        return unit();
    }

    /// Runs for success, failure and timeout alike. The waiting round takes over before the finished one resolves,
    /// so a caller that arrives from here on can only join a later round. It is also submitted before that: steps
    /// chained on the finished callers run inline in `resolve`, and a waiting round has no timeout until submitted.
    private Unit complete(StreamPartitionOwnershipKey arc, Promise<Unit> round, Result<Unit> result) {
        var following = option(arcs.computeIfPresent(arc, (_, rounds) -> afterRound(rounds)));

        following.onPresent(rounds -> submit(arc, rounds.inFlight()));
        round.resolve(result);

        return unit();
    }

    /// Null removes the entry: an idle arc keeps no state.
    @NullReturn
    private static ArcRounds afterRound(ArcRounds rounds) {
        return rounds.waiting()
                     .fold(() -> null,
                           ArcRounds::arcRounds);
    }

    /// The rounds of one arc: the one submitted, and the one that arrivals share until it is submitted in turn.
    private record ArcRounds(Promise<Unit> inFlight, Option<Promise<Unit>> waiting) {
        static ArcRounds arcRounds(Promise<Unit> inFlight) {
            return new ArcRounds(inFlight, none());
        }

        ArcRounds withWaiting(Promise<Unit> own) {
            return waiting.isPresent()
                   ? this
                   : new ArcRounds(inFlight, some(own));
        }

        /// The round the caller whose arrival produced this state waits for: the waiting one, or its own first one.
        Promise<Unit> joinable() {
            return waiting.or(inFlight);
        }
    }
}
