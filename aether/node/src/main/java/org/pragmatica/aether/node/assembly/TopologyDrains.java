// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.deployment.cluster.DrainQueue;
import org.pragmatica.aether.deployment.cluster.DrainQueue.WaitEnd;
import org.pragmatica.aether.deployment.cluster.DrainSink;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.EndKind;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Refusal;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.SharedScheduler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Promise.resolved;


/// The cluster topology manager's drains, written to the drain ledger through the [DrainLedgerWriter] (#3413 P11a).
///
/// The manager asks for a drain with a node id: [#request] is the ledger's ACCEPT with origin MANAGER. The membership state machine is told of a
/// drain, whatever its origin, only when the drain is commanded ([#pinned], #4457): a node whose drain waits stays an ordinary member. When its grace-terminate or withdrawal ends the drain, [#clear] is the ledger's END
/// CLEARED: the ledger decides, so an entry that has already started (or is no longer queued) is left as it is, and a node id needs no
/// held id.
///
/// One release rule (G39): this class holds every attempt it asked the ledger for, by its AcceptId, and an attempt leaves only on an outcome
/// the ledger committed or decided. A refused ACCEPT (nothing was written) leaves at once and records nothing, so another attempt's held id is
/// never replaced. An ACCEPT whose outcome is unknown (a final `ApplyTimeout`, no result) stays held and its END is issued after
/// [#RETRY_DELAY], so the entry it may have opened ends. An END that did not commit is issued again after [#RETRY_DELAY], until the ledger
/// answers it. An END is issued only after the ACCEPT of the same attempt has answered, so no END answers "nothing to end" while its own
/// ACCEPT is in flight on this writer. The attempt that ends leaving its command ([DrainSink#handOver], an eviction) is the one exception: it
/// leaves with no END, and the entry stays in the ledger until the node's DEAD edge ends it (P11c).
///
/// A manager attempt is held by the manager role, not by the leader instance (G43): the next leader's activation derives the attempts from the
/// committed ledger and tells this class through [DrainSink#adopt], and a deactivating leader issues no END.
///
/// An END that fails for a reason a re-run does not cure (the started entry is the protocol's now, no committed core authority) is the other
/// exit: design-out, the entry is ended by the next END of the ledger (E1, E4, E5, the DEAD edge), never by this manager, and the failure is
/// logged with its cause. [#RETRY_DELAY] is a marked guess: no measurement stands behind it.
final class TopologyDrains {
    /// Delay before an END is issued for an ACCEPT of unknown outcome, and between the attempts of an END the ledger did not answer.
    static final TimeSpan RETRY_DELAY = TimeSpan.timeSpan(1).seconds();
    private static final Logger log = LoggerFactory.getLogger(TopologyDrains.class);
    private static final int SETTLED = 1;
    private static final int END_REQUESTED = 2;
    private static final int COMMITTED = 4;

    /// An attempt asked of the ledger. `life` is the life of `target` its ACCEPT named, captured once when the attempt was asked (an adopted attempt:
    /// the committed entry's own life) and carried by its END (G44.1a). `state` tells whether its ACCEPT has answered and whether its END was asked for;
    /// the two moves are one atomic update, so exactly one of the ACCEPT's answer and the END's request runs the END.
    private record Held(NodeId target, AcceptId attempt, long life, AtomicInteger state) {
        static Held held(NodeId target, AcceptId attempt, long life) {
            return new Held(target, attempt, life, new AtomicInteger());
        }

        /// An attempt the ledger already holds (a leader's before it): its ACCEPT is answered, nothing is in flight.
        Held adopted() {
            commit();
            settle();

            return this;
        }

        /// The ACCEPT answered; true when an END was asked for while it was in flight (the caller runs it now).
        boolean settle() {
            return (state.getAndUpdate(current -> current | SETTLED) & END_REQUESTED) != 0;
        }

        /// The ledger committed the ACCEPT: from here an entry that is not in the ledger has ended.
        @Contract
        void commit() {
            state.getAndUpdate(current -> current | COMMITTED);
        }

        boolean committed() {
            return (state.get() & COMMITTED) != 0;
        }

        /// An END is asked for; true when the ACCEPT has answered and no END was asked for before (the caller runs it now).
        boolean requestEnd() {
            var before = state.getAndUpdate(current -> current | END_REQUESTED);

            return (before & SETTLED) != 0 && (before & END_REQUESTED) == 0;
        }
    }

    private final DrainLedgerWriter writer;
    private final DrainRoster roster;
    private final ConcurrentMap<AcceptId, Held> held = new ConcurrentHashMap<>();
    /// The attempts that wait for their command (#4457), each with the one call its wait ends by. A wait leaves when its entry is pinned, when its
    /// committed entry is no longer in the ledger, or with its attempt.
    private final ConcurrentMap<AcceptId, Consumer<WaitEnd>> waits = new ConcurrentHashMap<>();

    /// Tells the membership state machine that a node is ordered to leave ([#sink] sets it).
    private final AtomicReference<Consumer<NodeId>> membership = new AtomicReference<>(_ -> {});

    /// The last command membership was told of. One is enough: one drain is commanded at a time.
    private final AtomicReference<Option<Command>> told = new AtomicReference<>(Option.none());

    /// A drain commanded in one tenure. The projection repeats on every ledger step and DEAD edge, and a second order would undo a withdrawal, so an
    /// attempt is told once per tenure; the next leader, or this node in its next tenure, commands it anew.
    private record Command(AcceptId attempt, long term) {
        static Command command(AcceptId attempt, long term) {
            return new Command(attempt, term);
        }
    }

    private TopologyDrains(DrainLedgerWriter writer, DrainRoster roster) {
        this.writer = writer;
        this.roster = roster;
    }

    static TopologyDrains topologyDrains(DrainLedgerWriter writer, DrainRoster roster) {
        var drains = new TopologyDrains(writer, roster);

        writer.onPinned(drains::pinned);

        return drains;
    }

    /// The sink the topology manager requests its drains through: the ledger's ACCEPT by [#request]. `fsmCall` tells the membership state machine, and
    /// it runs when a drain is commanded ([#pinned]), so the ACCEPT itself tells it nothing. One place binds the two, so the wiring is the one the
    /// tests drive.
    DrainSink sink(Consumer<NodeId> fsmCall) {
        membership.set(fsmCall);

        return DrainSink.acknowledging(this::request,
                                       _ -> {},
                                       this::handOver,
                                       this::adopt,
                                       writer::beginTenure,
                                       this::rederive,
                                       this::cancelRederive,
                                       queue());
    }

    private DrainQueue queue() {
        return new DrainQueue() {
            @Contract
            @Override
            public void awaitCommand(NodeId target, AcceptId attempt, Consumer<WaitEnd> ended) {
                waits.put(attempt, ended);
            }

            @Override
            public TimeSpan drainWindow() {
                return roster.drainWindow();
            }

            @Override
            public Set<NodeId> targets() {
                return openTargets();
            }
        };
    }

    /// The targets of the ledger's open entries and of the attempts whose ACCEPT the ledger has not answered yet.
    private Set<NodeId> openTargets() {
        return Stream.concat(writer.queuedTargets().stream(),
                             held.values().stream().filter(Predicate.not(Held::committed)).map(Held::target))
                     .collect(Collectors.toUnmodifiableSet());
    }

    /// The registry was projected with `head` pinned: membership is told of the command, the wait of its attempt ends commanded, and the wait of every
    /// attempt whose committed entry has left the ledger ends too.
    @Contract
    private void pinned(Option<OpenDrain> head) {
        head.onPresent(this::tellMembership);
        head.flatMap(entry -> Option.option(waits.remove(entry.acceptId())))
            .onPresent(ended -> ended.accept(WaitEnd.COMMANDED));
        held.values().forEach(this::endWaitIfEnded);
    }

    /// Outside a tenure nothing is told: a follower projects on DEAD edges too, and it commands nothing. An entry the ledger no longer holds is an older
    /// projection's. The call is handed off, because the projection may run under another member's guard.
    @Contract
    private void tellMembership(OpenDrain head) {
        var command = Command.command(head.acceptId(), writer.leadershipTerm());

        if (commanded(command) && !told.getAndSet(Option.some(command)).equals(Option.some(command))) {
            SharedScheduler.schedule(() -> tellIfCommanded(head.target(), command),
                                     TimeSpan.timeSpan(0).nanos());
        }
    }

    /// Judged again where it runs: the drain may have ended, or the tenure, between the projection and here. A target that fell silent since is not
    /// ordered (#4457): the command is forgotten and the registry projected again, so it is told when the node is a member again.
    @Contract
    private void tellIfCommanded(NodeId target, Command command) {
        if (!commanded(command)) {
            return;
        }

        if (writer.heldBack(target)) {
            told.updateAndGet(held -> held.filter(last -> !last.equals(command)));
            writer.projectAgain();
        } else {
            membership.get().accept(target);
        }
    }

    private boolean commanded(Command command) {
        return writer.inTenure(command.term()) && writer.holdsEntryOf(command.attempt());
    }

    /// Reads the ledger only, never membership: it may run under the manager's monitor.
    @Contract
    private void endWaitIfEnded(Held entry) {
        if (entry.committed() && !writer.holdsEntryOf(entry.attempt())) {
            Option.option(waits.remove(entry.attempt())).onPresent(ended -> endUncommanded(entry, ended));
        }
    }

    /// The entry ended while it waited: the ledger holds nothing of the attempt, so it leaves with no END.
    @Contract
    private void endUncommanded(Held entry, Consumer<WaitEnd> ended) {
        held.remove(entry.attempt(), entry);
        ended.accept(writer.lifeEnded(entry.target(), entry.life())
                     ? WaitEnd.TARGET_GONE
                     : WaitEnd.WITHDRAWN);
    }

    /// The attempt leaves, and its wait with it.
    @Contract
    private void forget(Held entry) {
        if (held.remove(entry.attempt(), entry)) {
            waits.remove(entry.attempt());
        }
    }

    /// ACCEPT of `target` as the manager's drain of the attempt `attempt`; fails with the refusal that kept it from the ledger. The id is
    /// the manager's, minted once where its attempt began and carried by every retry of it (G37: this class never mints, so a retry is a
    /// replay the ledger's admission recognises by the equal id). The attempt is held from the moment it is asked, and leaves by the rule
    /// of the class: a refused ACCEPT records nothing (G39), an answered one is ended by [#clear], an unknown one is ended after
    /// [#RETRY_DELAY]. When [#clear] asked for the END while the ACCEPT was in flight, the END runs before the request answers.
    Promise<Unit> request(NodeId target, AcceptId attempt) {
        var entry = Held.held(target, attempt, writer.lifeOf(target));

        held.put(attempt, entry);

        return writer.accept(target,
                             Origin.MANAGER,
                             attempt,
                             entry.life(),
                             roster.roleOf(target),
                             roster::budget,
                             () -> roster.floorFor(target))
                     .fold(result -> answered(entry, result));
    }

    /// END CLEARED of the entries of `target` that the attempts asked for it opened (G35 E1): an entry another attempt opened stays, and
    /// a target no attempt asked for ends nothing. An END the ledger did not answer is issued again (G39), see the class.
    @Contract
    void clear(NodeId target) {
        held.values().stream().filter(entry -> entry.target()
                                                    .equals(target)).forEach(this::requestEnd);
    }

    /// The attempt `attempt` ended leaving its command in the ledger (an eviction, [DrainSink#handOver]): it is forgotten with no END, and
    /// the entry ends at the node's DEAD edge.
    @Contract
    private void handOver(NodeId target, AcceptId attempt) {
        held.remove(attempt);
        waits.remove(attempt);
    }

    /// The attempt `entry.acceptId()` of an earlier leader opened `entry`, and the manager's activation found it in the committed ledger (G43): it is
    /// held as if asked here, with the entry's own life (G44.1a), so the clear of the target ends it by the entry's own id. An attempt already held
    /// keeps its state.
    @Contract
    private void adopt(OpenDrain entry) {
        held.computeIfAbsent(entry.acceptId(),
                             id -> Held.held(entry.target(),
                                             id,
                                             entry.incarnation())
                                       .adopted());
    }

    /// The manager activated (G44, F3; G45): the dead life of every Dead member membership holds is fed to the writer's reconciler, open entry or not, so
    /// an entry whose target died while no leader held authority ends, and an ACCEPT of that life is refused (the writer owns the failure strategy).
    @Contract
    private void rederive(long stamp) {
        writer.rederiveGone(stamp, roster::deadLives);
    }

    /// The manager deactivated (G44.2): the activation's terminal-fact retries end with its tenure.
    @Contract
    private void cancelRederive() {
        writer.cancelRederive();
    }

    private Promise<Unit> answered(Held entry, Result<Unit> result) {
        return settled(entry, result).fold(_ -> resolved(result));
    }

    private Promise<Unit> settled(Held entry, Result<Unit> result) {
        return result.fold(cause -> failedAccept(entry, cause), _ -> committed(entry));
    }

    /// The entry may have ended between its commit and this answer, so its wait is judged here as well as at each projection.
    private Promise<Unit> committed(Held entry) {
        entry.commit();
        endWaitIfEnded(entry);

        return kept(entry);
    }

    private Promise<Unit> failedAccept(Held entry, Cause cause) {
        return nothingWritten(cause)
               ? forgotten(entry)
               : unknownOutcome(entry);
    }

    private Promise<Unit> forgotten(Held entry) {
        forget(entry);

        return Promise.unitPromise();
    }

    private Promise<Unit> unknownOutcome(Held entry) {
        endAfterDelay(entry);

        return kept(entry);
    }

    private Promise<Unit> kept(Held entry) {
        return entry.settle()
               ? endNow(entry)
               : Promise.unitPromise();
    }

    @Contract
    private void endAfterDelay(Held entry) {
        SharedScheduler.schedule(() -> endIfStillHeld(entry), RETRY_DELAY);
    }

    @Contract
    private void endIfStillHeld(Held entry) {
        if (held.get(entry.attempt()) == entry && entry.requestEnd()) {
            endNow(entry);
        }
    }

    @Contract
    private void requestEnd(Held entry) {
        if (entry.requestEnd()) {
            endNow(entry);
        }
    }

    /// One END of the attempt: the answer decides. Committed or decided ("nothing to end"): the attempt leaves. Not answered: it is issued
    /// again after [#RETRY_DELAY]. Refused for a reason a re-run does not cure: the attempt leaves, logged (design-out, see the class).
    private Promise<Unit> endNow(Held entry) {
        return writer.end(entry.target(),
                          EndKind.CLEARED,
                          entry.attempt(),
                          entry.life())
                     .onSuccess(_ -> forget(entry))
                     .onFailure(cause -> afterFailedEnd(entry, cause));
    }

    @Contract
    private void afterFailedEnd(Held entry, Cause cause) {
        if (unanswered(cause)) {
            log.warn("END of the drain of {} did not commit, it is issued again: {}", entry.target(), cause.message());
            SharedScheduler.schedule(() -> endAgain(entry), RETRY_DELAY);
        } else {
            log.warn("END of the drain of {} was refused, the entry is left to its own end: {}",
                     entry.target(),
                     cause.message());
            forget(entry);
        }
    }

    @Contract
    private void endAgain(Held entry) {
        if (held.get(entry.attempt()) == entry) {
            endNow(entry);
        }
    }

    /// The ledger wrote nothing for the ACCEPT: the transition function refused it, or the writer refused it before a commit, or every commit lost
    /// its compare-and-set. Any other failure (an `ApplyTimeout`, no result under the transaction's id, a failed seam) leaves the outcome unknown.
    private static boolean nothingWritten(Cause cause) {
        return cause instanceof Refusal || cause instanceof DrainLedgerWriter.Failure && !(cause instanceof DrainLedgerWriter.Failure.NoResult);
    }

    /// An END the ledger did not answer, as opposed to refused: the same END may be answered later.
    private static boolean unanswered(Cause cause) {
        return cause instanceof DrainLedgerWriter.Failure.Contended || cause instanceof DrainLedgerWriter.Failure.NoResult || !(cause instanceof DrainLedgerWriter.Failure || cause instanceof Refusal);
    }
}
