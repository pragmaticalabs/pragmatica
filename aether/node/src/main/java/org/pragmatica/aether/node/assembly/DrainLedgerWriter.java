// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.EndKind;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Input;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Refusal.DuplicateOpenEntry;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Transition;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVCommand.RefusalKind;
import org.pragmatica.cluster.state.kvstore.KVCommand.TransactionResult;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.SharedScheduler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.option;


/// The one writer of the drain ledger (#3413 P11a, G24.1 and G24.4). A step is [DrainLedger#apply] over the ledger READ from the store on
/// each attempt, committed as one leader transaction through the cluster apply seam, whose mutation comes from [DrainLedger#commitMutation]
/// and whose guards are the step's own. A commit refused as WITNESS or EXPECTED lost a race on a key it read: the writer re-reads the ledger
/// and re-runs the whole step, budget included, up to [#MAX_ATTEMPTS] times (a marked guess: it bounds a livelock, and no measurement
/// stands behind the number); any other refusal is deterministic for the same step and fails the request.
///
/// ACCEPT resolves the target's process token from [BootTokens] here and nowhere else (G24.4). The token is non-optional: a target with no
/// recorded token (`0`) is refused as a failed [Promise], and nothing is committed. A step whose precondition does not hold on the ledger
/// (the transition function refused it) fails with that refusal.
///
/// The answer rests on the step (G37, superseding G28's post-hoc hold check): an ACCEPT or END succeeds only when its transaction COMMITTED, or,
/// for an END alone, when the transition function decided the target holds no entry the END concerns (nothing to end: the ledger's own
/// decision over the ledger read, never a claim about an entry). The replay of an ACCEPT is decided inside the committed step by
/// [DrainLedgerTransitions]'s admission: an open entry with an EQUAL AcceptId is the same attempt asking again, committed as the ledger
/// unchanged over the entry it found, so an END that commits in between makes that commit lose and the step re-run; an open entry of another
/// attempt is a refusal, reported as [Failure.OpenEntryOfAnotherOrigin] when the entry is another issuer's and as [Failure.NotHeld]
/// otherwise (G27 r2: the issuer never believes that entry is its own). The writer has no success answer without a committed step or that
/// END decision, and never reports a request as done while its commit is in flight or refused.
///
/// The [DrainCommandRegistry] is a DERIVED mirror of the committed ledger (G24.2, G37), and this is its only writer, through ONE method:
/// [#projectAll] (#3980 D1, INV-P'). After any registry write on this node the registry's drain pins are EXACTLY P(store, membership): the
/// ledger HEAD's pin, requested under the requester its origin names and pinned at the head's own life L of target T, unless membership CURRENTLY
/// holds T Dead at a life of at least L, or departing without an order (#4457; both read at projection time from the membership state machine; this
/// writer keeps no memo of ended lives);
/// otherwise no pin. No queued entry, earlier head, other requester or dead life is pinned. The producer is not the authority of process identity:
/// the receiver is (the head's `processToken` against its own boot token). The store is read there and never taken from a transition or an answer. The registry is rewritten whole, so no
/// path (a step here, a step on another target, an edge, an activation) can leave a pin another path wrote; the triggers are every answered
/// step, both DEAD edges, a departing node's return to membership ([#projectAgain]) and the leader's activation. A write the process does not survive is re-derived by the next trigger. Readers of the registry
/// (ping export, alerts, the DEAD-edge clear) move to the ledger in P10b, P10c and P11c; the registry is deleted by the last of them, and
/// the two edge clears below go with it.
public record DrainLedgerWriter(Supplier<Option<DrainLedger>> ledger,
                                Supplier<Option<LeaderValue>> authority,
                                Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> apply,
                                BootTokens tokens,
                                DrainCommandRegistry registry,
                                Supplier<Option<MembershipFsm>> membership,
                                Rederiving rederiving,
                                AtomicReference<Consumer<Option<OpenDrain>>> pinListener) {
    /// The writer is the authority of the node's leadership term (its tenure, [Rederiving]): it binds that term to the registry it projects into, so
    /// the ping dispatch compares a published projection's term with the tenure CURRENT then (round 3, I3).
    public DrainLedgerWriter {
        registry.bindTerm(rederiving::leadershipTerm);
    }

    private static final Logger log = LoggerFactory.getLogger(DrainLedgerWriter.class);
    static final int MAX_ATTEMPTS = 5;
    /// The guard of a step that no tenure owns: ACCEPT, END and the public GONE are always submitted.
    private static final BooleanSupplier ALWAYS = () -> true;
    /// Delay between the attempts of a dead life's terminal fact that did not commit (G44.2, G45). A marked guess: no measurement stands behind it.
    static final TimeSpan REDERIVE_DELAY = TimeSpan.timeSpan(1).seconds();

    /// The one authority of the dead-life reconciler (G45.2): the activation TENURE, a stamp the manager takes under its monitor ([#begin], from
    /// activatedUnderMonitor) and ends in its deactivate ([#cancel]). Stamps are minted by this writer, increasing and never 0; 0 is "no tenure" and is
    /// never current. The terminal facts of the dead lives still being committed (G45) are keyed by (target, life) and stamped with the tenure that
    /// started them, so a retry of an earlier tenure finds itself unheld and ends.
    static final class Rederiving {
        private static final long NO_TENURE = 0L;

        private final AtomicLong minted = new AtomicLong();

        /// The tenure and the leadership generation it began under, ONE value so a reader never pairs a stamp with another tenure's generation.
        private record Tenure(long stamp, long leadership) {}

        private final AtomicReference<Tenure> tenure = new AtomicReference<>(new Tenure(NO_TENURE, 0L));
        /// The identity of the leadership the node's leader manager reports NOW, synchronously with its `isLeader` ([LeaderManager#leadershipGeneration]).
        /// Constant `0` where no election runs (tests of the writer alone).
        private final LongSupplier leadership;
        private final ConcurrentMap<DeadKey, Long> pending = new ConcurrentHashMap<>();
        /// The (key, tenure) pairs whose refusal was already logged at WARN: a refusal that persists is retried every [#REDERIVE_DELAY] for the whole
        /// tenure, and its later ticks log at DEBUG.
        private final ConcurrentMap<DeadKey, Long> refused = new ConcurrentHashMap<>();
        /// The attempts whose entry this node opened, with the tenure that opened it (#4457): no earlier leader can have commanded such a drain.
        private final ConcurrentMap<AcceptId, Long> accepted = new ConcurrentHashMap<>();
        /// The clock of the retry: runs the task after the delay. The production clock is the shared scheduler; a test passes its own.
        private final BiConsumer<Runnable, TimeSpan> retryClock;

        private Rederiving(BiConsumer<Runnable, TimeSpan> retryClock, LongSupplier leadership) {
            this.retryClock = retryClock;
            this.leadership = leadership;
        }

        static Rederiving rederiving() {
            return rederiving(SharedScheduler::schedule);
        }

        static Rederiving rederiving(BiConsumer<Runnable, TimeSpan> retryClock) {
            return rederiving(retryClock, () -> 0L);
        }

        static Rederiving rederiving(BiConsumer<Runnable, TimeSpan> retryClock, LongSupplier leadership) {
            return new Rederiving(retryClock, leadership);
        }

        private long begin() {
            var stamp = minted.incrementAndGet();

            tenure.set(new Tenure(stamp, leadership.getAsLong()));

            return stamp;
        }

        private long current() {
            return tenure.get()
                         .stamp();
        }

        /// The term the registry stamps its projection with and the ping gate compares (#3980 D1 round 3b, I3' and E3): the current tenure, and only
        /// while the leadership the leader manager reports now is the one the tenure began under. The tenure ends in a QUEUED deactivate, so a node that
        /// loses and regains leadership before it runs still holds the old tenure; its leadership generation already differs, so this reads
        /// [#NO_TENURE] and the old tenure's pins are not shipped until the new activation projects under its own tenure.
        private long leadershipTerm() {
            var held = tenure.get();

            return held.leadership() == leadership.getAsLong()
                   ? held.stamp()
                   : NO_TENURE;
        }

        private boolean live(long stamp) {
            return stamp != NO_TENURE && tenure.get()
                                               .stamp() == stamp;
        }

        /// A key is admitted once per stamp (G45.3 invariants 1 and 3): ONE atomic update of the key's entry (the map's compute, under the bin's lock)
        /// that compares the stamp with the tenure and with the entry it finds. A stamp that is not current, or is not newer than the entry, leaves the
        /// entry as it is; an entry of an earlier tenure is replaced, an entry of this stamp is joined. [#cancel] ends the tenure and then clears the
        /// map, and clear takes the same bin lock: an admission that began before the clear is removed by it, one that begins after reads no tenure.
        private boolean admit(DeadKey key, long stamp) {
            var fresh = new AtomicBoolean();

            pending.compute(key, (_, held) -> stamped(held, stamp, fresh));

            return fresh.get();
        }

        @NullReturn
        private Long stamped(Long held, long stamp, AtomicBoolean fresh) {
            var newer = live(stamp) && option(held).or(NO_TENURE) < stamp;

            fresh.set(newer);

            return newer
                   ? Long.valueOf(stamp)
                   : held;
        }

        private boolean holds(DeadKey key, long stamp) {
            return live(stamp) && pending.getOrDefault(key, NO_TENURE) == stamp;
        }

        private void done(DeadKey key, long stamp) {
            pending.remove(key, stamp);
            refused.remove(key, stamp);
        }

        /// True once per (key, tenure) while the tenure holds the key: the first refusal of a key is the one the log reports at WARN. A tenure that
        /// ends between the held check and the put leaves one entry in `refused` (memory only, replaced by the key's next tenure, never read as a
        /// retry decision).
        private boolean firstRefusal(DeadKey key, long stamp) {
            return holds(key, stamp) && !Long.valueOf(stamp).equals(refused.put(key, stamp));
        }

        /// The tenure `stamp` opened the entry of `attempt`.
        @Contract
        private void accepted(long stamp, AcceptId attempt) {
            accepted.put(attempt, stamp);
        }

        private boolean acceptedIn(long stamp, AcceptId attempt) {
            return accepted.getOrDefault(attempt, NO_TENURE) == stamp;
        }

        private void retryAfterDelay(Runnable task) {
            retryClock.accept(task, REDERIVE_DELAY);
        }

        /// The tenure ends before the clear, never after it: see [#admit]. The clear is what removes every entry of the ended tenure (invariant 3).
        private void cancel() {
            tenure.set(new Tenure(NO_TENURE, 0L));
            pending.clear();
            refused.clear();
            accepted.clear();
        }
    }

    /// The target and the life whose terminal fact an activation commits.
    private record DeadKey(NodeId target, long life) {
        static DeadKey deadKey(NodeId target, long life) {
            return new DeadKey(target, life);
        }
    }

    /// Why a request did not commit. The transition function's own refusals pass through unchanged.
    public sealed interface Failure extends Cause {
        /// ACCEPT for a target with no recorded boot token (G24.4): nothing is committed.
        record NoBootToken(NodeId target, String message) implements Failure {
            static final Fn1<NoBootToken, NodeId> FACTORY = Causes.forOneValue("No boot token is recorded for node %s; its drain is refused",
                                                                               NoBootToken::new);
        }

        /// The committed core authority is not available, so no leader transaction can be formed.
        enum NotActive implements Failure {
            NOT_ACTIVE("No committed core authority; the drain ledger step is not committed");
            private final String message;
            NotActive(String message) {
                this.message = message;
            }
            @Override
            public String message() {
                return message;
            }
        }

        /// The ledger does not hold the input (G28): the request is refused. `input` is the step's kind (`Accept`, `End`), `target` the node
        /// it named.
        record NotHeld(String input, NodeId target, String message) implements Failure {
            static final Fn2<NotHeld, String, NodeId> FACTORY = Causes.forTwoValues("Drain ledger %s for node %s was refused: the ledger does not hold it",
                                                                                    NotHeld::new);
        }

        /// ACCEPT against an open entry of `target` that another issuer owns (G27 r2): an entry has one origin, and the request is refused so
        /// the issuer never believes that entry is its own.
        record OpenEntryOfAnotherOrigin(NodeId target, String message) implements Failure {
            static final Fn1<OpenEntryOfAnotherOrigin, NodeId> FACTORY = Causes.forOneValue("Node %s has an open drain entry of another origin; the request is refused",
                                                                                            OpenEntryOfAnotherOrigin::new);
        }

        /// The apply seam refused a transaction for a reason a re-read does not cure.
        record Refused(RefusalKind kind, String message) implements Failure {
            static final Fn1<Refused, RefusalKind> FACTORY = Causes.forOneValue("Drain ledger transaction refused: %s",
                                                                                Refused::new);
        }

        /// Every attempt lost its race: the ledger kept changing under the writer.
        record Contended(NodeId target, String message) implements Failure {
            static final Fn1<Contended, NodeId> FACTORY = Causes.forOneValue("Drain ledger step for node %s lost every compare-and-set attempt",
                                                                             Contended::new);
        }

        /// The apply seam returned no result under the transaction's id.
        record NoResult(String transactionId, String message) implements Failure {
            static final Fn1<NoResult, String> FACTORY = Causes.forOneValue("No result for drain ledger transaction %s",
                                                                            NoResult::new);
        }
    }

    private enum Verdict {
        COMMITTED,
        CONTENDED
    }

    public static DrainLedgerWriter drainLedgerWriter(Supplier<Option<DrainLedger>> ledger,
                                                      Supplier<Option<LeaderValue>> authority,
                                                      Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> apply,
                                                      BootTokens tokens,
                                                      DrainCommandRegistry registry,
                                                      Supplier<Option<MembershipFsm>> membership) {
        return new DrainLedgerWriter(ledger,
                                     authority,
                                     apply,
                                     tokens,
                                     registry,
                                     membership,
                                     Rederiving.rederiving(),
                                     noPinListener());
    }

    /// As above, with the node's leadership identity (`leaderManager::leadershipGeneration`): the term the pins are stamped with is the tenure only while
    /// that identity is the one the tenure began under (E3).
    public static DrainLedgerWriter drainLedgerWriter(Supplier<Option<DrainLedger>> ledger,
                                                      Supplier<Option<LeaderValue>> authority,
                                                      Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> apply,
                                                      BootTokens tokens,
                                                      DrainCommandRegistry registry,
                                                      Supplier<Option<MembershipFsm>> membership,
                                                      LongSupplier leadership) {
        return new DrainLedgerWriter(ledger,
                                     authority,
                                     apply,
                                     tokens,
                                     registry,
                                     membership,
                                     Rederiving.rederiving(SharedScheduler::schedule, leadership),
                                     noPinListener());
    }

    /// The holder of no listener ([#onPinned] sets one).
    static AtomicReference<Consumer<Option<OpenDrain>>> noPinListener() {
        return new AtomicReference<>(_ -> {});
    }

    /// `listener` is called after every projection of the registry with the entry it pinned, the one drain commanded now, or none (#4457). It may run
    /// under a membership guard, so it takes no monitor.
    @Contract
    void onPinned(Consumer<Option<OpenDrain>> listener) {
        pinListener.set(listener);
    }

    /// The leadership term the registry's projection is stamped with now; `0` outside a tenure.
    long leadershipTerm() {
        return rederiving.leadershipTerm();
    }

    /// Whether `term` is the term of the tenure this node holds now.
    boolean inTenure(long term) {
        return term != Rederiving.NO_TENURE && term == leadershipTerm();
    }

    /// Whether the committed ledger holds the entry the attempt `attempt` opened.
    boolean holdsEntryOf(AcceptId attempt) {
        return ledger.get()
                     .map(DrainLedger::queue)
                     .or(List.of())
                     .stream()
                     .anyMatch(entry -> entry.acceptId()
                                             .equals(attempt));
    }

    /// Whether the committed ledger records that the life `life` of `target` ended.
    boolean lifeEnded(NodeId target, long life) {
        return ledger.get()
                     .filter(held -> held.deadAt(target, life))
                     .isPresent();
    }

    /// The targets with an open entry in the committed ledger: the drains commanded and not yet ended.
    public Set<NodeId> queuedTargets() {
        return ledger.get()
                     .map(DrainLedger::queue)
                     .or(List.of())
                     .stream()
                     .map(OpenDrain::target)
                     .collect(Collectors.toUnmodifiableSet());
    }

    /// The edge into DEAD ended the life of `node` that reached `incarnation` (G41.1): the registry is projected again ([#projectAll], INV-P': membership
    /// holds the node Dead, so an entry of that life or an earlier one is pinned no more; a later life's stays), and, while an activation tenure is current (G45.2), the terminal fact of that life is fed to the one dead-life reconciler ([#reconcile]),
    /// which commits it ([#gone]: the ledger ENDS the target's entry of that life or an earlier one, whatever its origin and started state; an entry of
    /// a later life is not this edge's and stays) and retries every reply that is not a commit until it is committed (G45). The ledger step is the
    /// authority; the registry projection stays until the registry is deleted. Every node's membership state machine sees the edge, so a node with no
    /// tenure enqueues nothing: design-out, the follower issues no attempt, and the activation of the node that becomes the writer feeds every dead
    /// member ([#rederiveGone]). The committed LeaderValue is never an admission gate here (G45.2): it is what the write needs, and `NotActive` is
    /// retried inside the tenure.
    @Contract
    public void clearEndedLife(NodeId node, long incarnation) {
        var stamp = rederiving.current();

        projectAll();
        reconcile(DeadKey.deadKey(node, incarnation), stamp);
    }

    /// The edge out of DEAD re-admitted `node` at `incarnation` (as [#clearEndedLife]): the registry is projected again. Membership no longer holds the
    /// node Dead, so a head of an earlier life is pinned again whether the Gone committed or not: the producer cannot tell the same process back from
    /// a new boot, and the receiver's `processToken` compare refuses the drain of a process the entry is not bound to. The ledger has nothing to undo: a terminal fact ended a life, and the re-admitted life is a later one, which no earlier life's fact
    /// blocks (G41.1).
    @Contract
    public void clearPriorLives(NodeId node, long incarnation) {
        projectAll();
    }

    /// The terminal fact is a LEVEL (G44, F3; G45): at activation the dead life of EVERY member membership holds as Dead (`deadLives`, one read of each
    /// Dead state object, bounded by the admitted identities) is fed to the reconciler, whether or not an entry of it is open, so a target that died
    /// while no leader held authority has its life committed although no new DEAD edge reaches this writer, and an ACCEPT of that life is refused as
    /// gone. The manager calls this AFTER it released its monitor (G45 L1): the membership read and every first attempt run on the caller, never under
    /// the manager's monitor. `stamp` is the one [#beginTenure] answered for this activation (G45.2): a stamp no longer current (the tenure ended, or
    /// another began, between the manager's two halves) reads nothing and feeds nothing.
    /// The activation is also the registry's re-read (INV-P'): the registry is projected from the store and membership, so a pin an earlier tenure of
    /// this node left, while another leader moved the head, goes before this node commands anything.
    @Contract
    public void rederiveGone(long stamp, Supplier<Map<NodeId, Long>> deadLives) {
        if (rederiving.live(stamp)) {
            projectAll();
            deadLives.get().forEach((target, life) -> reconcile(DeadKey.deadKey(target, life), stamp));
        }
    }

    /// The manager's activation began a tenure (G45.2): the stamp every admission and every attempt of the reconciler carries. Called by the manager
    /// under its monitor, in the step that publishes its own tenure; it does no I/O.
    public long beginTenure() {
        return rederiving.begin();
    }

    /// The manager deactivated (G44.2, G45): the tenure ends, so no key is admitted and every retry of a terminal fact ends: no Gone is written for a tenure
    /// that is over.
    @Contract
    public void cancelRederive() {
        rederiving.cancel();
    }

    /// The one dead-life reconciler (G45): the activation and every DEAD edge feed the same path, keyed by (target, life), so a life already being
    /// committed is joined and not retried twice. Its lifetime is the writer's authority (G45.1): it starts at the activation or at an edge seen while
    /// a tenure is current, and ends with [#cancelRederive]; within it, every reply that is not a commit (`NotActive` in the window before the writer
    /// sees the leader's authority, `Contended`, `NoResult`, a refusal) is retried after [#REDERIVE_DELAY] until the life is committed (a higher life
    /// recorded is a commit of it). Strategy: FER (degrade forward): the entry of a dead target stays open while the retry runs, which is the state the
    /// ledger held before the attempt, and the guarantee is that the dead life is committed as soon as this node holds the authority and a commit
    /// wins; the mechanism is the tenure-stamped, keyed retry, checked before every attempt.
    @Contract
    private void reconcile(DeadKey key, long stamp) {
        if (rederiving.admit(key, stamp)) {
            commitGone(key, stamp);
        }
    }

    @Contract
    private void commitGone(DeadKey key, long stamp) {
        if (rederiving.holds(key, stamp)) {
            gone(key.target(),
                 key.life(),
                 () -> rederiving.holds(key, stamp)).onSuccess(_ -> rederiving.done(key, stamp))
                .onFailure(cause -> goneRetried(key, stamp, cause));
        }
    }

    @Contract
    private void goneRetried(DeadKey key, long stamp, Cause cause) {
        afterEdge(key, stamp, cause);
        rederiving.retryAfterDelay(() -> commitGone(key, stamp));
    }

    /// The life of `target` an ACCEPT requested now is for (the registry's, read from the membership view): the one value an attempt's ACCEPT carries
    /// and its END names (G44.1a).
    public long lifeOf(NodeId target) {
        return registry.incarnationOf(target);
    }

    /// A refusal that is not `NotActive` is reported at WARN once per (key, tenure); the retry continues until the life is committed or the tenure
    /// ends, so a refusal that persists logs its later ticks at DEBUG.
    @Contract
    private void afterEdge(DeadKey key, long stamp, Cause cause) {
        if (cause != Failure.NotActive.NOT_ACTIVE) {
            logRefusal(key, stamp, cause);
        }
    }

    @Contract
    private void logRefusal(DeadKey key, long stamp, Cause cause) {
        if (rederiving.firstRefusal(key, stamp)) {
            log.warn("The ledger step for the dead-life edge of {} did not commit: {}", key.target(), cause.message());
        } else {
            log.debug("The ledger step for the dead-life edge of {} still did not commit: {}",
                      key.target(),
                      cause.message());
        }
    }

    /// ACCEPT `target` (r5 section 2.1). `life` is the life of the target the request is for ([#lifeOf], read once by the caller, so the attempt that
    /// holds it names the same life in its END, G44.1a). `budget` and `floor` are read on every attempt: a re-run after a lost race judges the
    /// current voters and the current slice rows.
    public Promise<Unit> accept(NodeId target,
                                Origin origin,
                                AcceptId acceptId,
                                long life,
                                TargetRole role,
                                Supplier<Budget> budget,
                                Supplier<Floor> floor) {
        var token = tokens.tokenOf(target);

        return token == 0L
               ? Failure.NoBootToken.FACTORY.apply(target).promise()
               : attempt(target,
                         () -> Input.Accept.accept(target,
                                                   token,
                                                   origin,
                                                   acceptId,
                                                   role,
                                                   budget.get(),
                                                   floor.get(),
                                                   life),
                         1,
                         ALWAYS);
    }

    /// The terminal fact of the life `incarnation` of `target` (G41.1, its DEAD edge): ENDS its entry of that life or an earlier one, any origin and
    /// started state, and records the fact so no later ACCEPT for that life or an earlier one opens an entry. Nothing to end is an answer, not a failure.
    public Promise<Unit> gone(NodeId target, long incarnation) {
        return gone(target, incarnation, ALWAYS);
    }

    /// The reconciler's form (G45.3 invariant 2): `current` is read immediately before every submit of the terminal fact, the first attempt and each
    /// re-run after a lost compare-and-set, and a submit whose tenure is over is not made. The guarantee is that no transaction of this fact is
    /// SUBMITTED after the tenure ended as this thread observed it; a deactivate between that read and the apply seam is not prevented by this read; the
    /// leader value the transaction carries is what the cluster checks.
    private Promise<Unit> gone(NodeId target, long incarnation, BooleanSupplier current) {
        return attempt(target, () -> Input.Gone.gone(target, incarnation), 1, current);
    }

    /// END the unstarted entry of `target`; `kind` tells the operator-attention path why. A fact kind names no attempt.
    public Promise<Unit> end(NodeId target, EndKind kind) {
        return attempt(target, () -> Input.End.end(target, kind), 1, ALWAYS);
    }

    /// END the unstarted entry of `target` that the attempt `opened` opened (G35 E1): an entry another attempt opened is left as it is. `life` is the
    /// life the attempt's ACCEPT named (G44.1a), the life of the marker an END that finds no entry records.
    public Promise<Unit> end(NodeId target, EndKind kind, AcceptId opened, long life) {
        return attempt(target, () -> Input.End.end(target, kind, opened, life), 1, ALWAYS);
    }

    /// The manager's submit seam (E4's `Terminated`, E5's `Attested`, #3413 P14c): `input` as a step of this writer, so it is committed by the same
    /// attempts as an ACCEPT or an END (read, transition, one leader transaction, re-run on a lost compare-and-set). A step the ledger does not
    /// change (the entry it concerns is gone) fails with [Failure.NotHeld]: the manager's submit never reads a no-op as a commit.
    public Promise<Unit> submitInput(Input input) {
        return attempt(input.target(), () -> input, 1, ALWAYS);
    }

    private Promise<Unit> attempt(NodeId target, Supplier<Input> input, int number, BooleanSupplier current) {
        var expected = ledger.get();
        var step = input.get();

        return DrainLedger.apply(expected, step).fold(refusal -> refused(expected, step, refusal),
                                                      transition -> applied(expected,
                                                                            step,
                                                                            transition,
                                                                            retry(target, input, number, current),
                                                                            current));
    }

    private Supplier<Promise<Unit>> retry(NodeId target, Supplier<Input> input, int number, BooleanSupplier current) {
        return () -> rerun(target, input, number, current);
    }

    private Promise<Unit> rerun(NodeId target, Supplier<Input> input, int number, BooleanSupplier current) {
        return number < MAX_ATTEMPTS
               ? attempt(target, input, number + 1, current)
               : Failure.Contended.FACTORY.apply(target).promise();
    }

    private Promise<Unit> applied(Option<DrainLedger> expected,
                                  Input step,
                                  Transition transition,
                                  Supplier<Promise<Unit>> again,
                                  BooleanSupplier current) {
        return switch (transition) {
            case Transition.Unchanged _ -> decidedWithoutCommit(expected, step);
            case Transition.Next next -> committed(expected, step, next, again, current);
        };
    }

    /// The opened entry is noted before [#settle] projects it, under the tenure read before the commit.
    private Promise<Unit> committed(Option<DrainLedger> expected,
                                    Input step,
                                    Transition.Next next,
                                    Supplier<Promise<Unit>> again,
                                    BooleanSupplier current) {
        var term = rederiving.leadershipTerm();

        return commitOf(expected, next, current).map(verdict -> noted(verdict, expected, step, term))
                       .flatMap(verdict -> settle(verdict, step, again));
    }

    /// An ACCEPT that found its entry open is not noted: an earlier leader may have commanded that drain.
    private Verdict noted(Verdict verdict, Option<DrainLedger> expected, Input step, long term) {
        if (verdict == Verdict.COMMITTED && step instanceof Input.Accept accept && openEntry(expected, accept.target()).isEmpty()) {
            rederiving.accepted(term, accept.acceptId());
        }

        return verdict;
    }

    private Promise<Unit> settle(Verdict verdict, Input step, Supplier<Promise<Unit>> again) {
        return switch (verdict) {
            case COMMITTED -> answered(step.target());
            case CONTENDED -> again.get();
        };
    }

    /// The transition function decided the step changes nothing. Only an END or a terminal fact (G41) can end that way with a success: the read the step ran on holds
    /// no open entry the END concerns, so there is nothing to end (G37 section 6, b2: the answer is a function of that read and the END, no
    /// later read; an END(id) whose id no end of the target records is not this case, it commits an end naming id, G39.2a; a started entry the END concerns is not "nothing to end" and fails). Any other input has no answer without a committed
    /// step, so it fails closed. A terminal fact that ends nothing answers success WITHOUT a projection (G41.1): it names one life, the ledger it
    /// read holds no entry of that life or earlier, and the edge that fed it already projected the registry with membership holding that life ended (INV-P').
    private Promise<Unit> decidedWithoutCommit(Option<DrainLedger> expected, Input step) {
        return switch (step) {
            case Input.End end when unended(expected, end) -> answered(end.target());
            case Input.Gone _ -> Promise.unitPromise();
            default -> unheld(expected, step).promise();
        };
    }

    private static boolean unended(Option<DrainLedger> ledger, Input.End end) {
        return openEntry(ledger,
                         end.target()).filter(end::concerns)
                        .isEmpty();
    }

    /// The transition function refused the step: a refusal that is a duplicate of an open entry (another attempt's, G37) is reported as the
    /// open entry's owner shows it, and a refusal that is no duplicate (the budget, the floor) passes through unchanged. Nothing is
    /// committed and nothing is projected.
    private Promise<Unit> refused(Option<DrainLedger> expected, Input step, Cause refusal) {
        return (refusal instanceof DuplicateOpenEntry
                ? unheld(expected, step)
                : refusal).promise();
    }

    /// The one success answer: it rests on a step the ledger committed, or on an END the transition function decided had nothing to end.
    /// Only then is the registry projected, from the stored ledger. The step's target is not an input: the projection is the whole registry (INV-P').
    private Promise<Unit> answered(NodeId target) {
        return Promise.unitPromise().onSuccess(_ -> projectAll());
    }

    private Promise<Verdict> commitOf(Option<DrainLedger> expected, Transition.Next next, BooleanSupplier current) {
        return authority.get()
                        .fold(() -> Failure.NotActive.NOT_ACTIVE.<Verdict> promise(),
                              leader -> commit(leader, expected, next, current));
    }

    private static Cause unheld(Option<DrainLedger> ledger, Input step) {
        return switch (step) {
            case Input.Accept accept when ownedByAnother(ledger, accept) -> Failure.OpenEntryOfAnotherOrigin.FACTORY.apply(accept.target());
            default -> Failure.NotHeld.FACTORY.apply(step.getClass().getSimpleName(),
                                                     step.target());
        };
    }

    private static boolean ownedByAnother(Option<DrainLedger> ledger, Input.Accept accept) {
        return openEntry(ledger,
                         accept.target()).filter(entry -> entry.origin() != accept.origin())
                        .isPresent();
    }

    /// The ONE writer of the registry's drain pins (#3980 D1, INV-P'): makes the registry hold exactly [#projection], the pin of the stored ledger
    /// HEAD unless membership holds its target Dead at that life or later, or departing without an order ([#heldBack]), and none otherwise. The registry is the one source of the drain set the leader commands, so a QUEUED entry is
    /// pinned in no slot and a target is commanded only while it is the head. Nothing is patched incrementally: every pin the registry holds that
    /// is not the projection is dropped by the same write that makes it, so a leader change, an edge on another target or a re-opened head
    /// leaves no pin behind. The write is verified against a second computation of the projection and repeated while the store (or membership's
    /// state) moved under it, so of two interleaved projections the last write is the projection at its end, and a continuation that runs late
    /// (an ACCEPT's after a committed END) projects what the store holds now, not what its own step wrote.
    /// The projection is stamped with the leadership term read BEFORE the ledger is read (the tenure current when it began, none outside one; I3'): a
    /// projection that straddles a tenure change carries the OLD term and is never shipped. It is repeated when that
    /// term moved under it: a ping ships the pins only while the stamp is the current term, so the pins of an earlier tenure never reach a ping.
    @Contract
    private void projectAll() {
        var term = rederiving.leadershipTerm();
        var pinned = pinnedEntry();
        var projected = pinned.map(DrainLedgerWriter::pinOf);

        registry.projectExactly(projected, term);
        timeInheritedHead(term);
        pinListener.get().accept(pinned);
        if (!projected.equals(projection()) || term != rederiving.leadershipTerm()) {
            projectAll();
        }
    }

    /// P(store, membership): the pin of the head of the STORED ledger, requested under the requester its origin names and pinned at the ENTRY's
    /// life (G44 F4: the pin of the entry of life L is of life L whatever life the node is at now), none when there is no head or membership
    /// currently holds its target Dead at a life of at least the entry's, or departing without an order ([#heldBack]).
    private Option<DrainCommandRegistry.Head> projection() {
        return pinnedEntry().map(DrainLedgerWriter::pinOf);
    }

    private Option<OpenDrain> pinnedEntry() {
        return headOf(ledger.get()).filter(head -> !heldDead(head.target(), head.incarnation()) && !heldBack(head.target()));
    }

    /// Whether membership, read now, holds `target` as departing without an order (#4457): it fell silent or left, and is off this node's DHT ring. A drain
    /// commanded now would keep it off to the end of the drain, while the other nodes take it back at its next sign of life. So its entry is pinned only
    /// when it is a member again ([#projectAgain]); a node declared dead ends its entry. An entry an earlier leader commanded is held back too.
    boolean heldBack(NodeId target) {
        return membership.get()
                         .filter(fsm -> fsm.departsWithoutOrder(target))
                         .isPresent();
    }

    /// Membership took a departing node back, or an order found its node departing: the head may be pinned now, or no longer.
    @Contract
    void projectAgain() {
        projectAll();
    }

    /// The machine of a head that is not pinned (#4457). An entry this tenure did not accept may have been commanded by an earlier leader, and its node may
    /// still hand over its data: the time of the unseen command starts at the first sight of the entry, so the machine is held for the drain window.
    /// An entry accepted in this tenure has a time if this node commanded it, and else was commanded by nobody.
    @Contract
    private void timeInheritedHead(long term) {
        headOf(ledger.get()).filter(head -> inTenure(term) && !rederiving.acceptedIn(term,
                                                                                     head.acceptId()))
              .onPresent(head -> registry.commandedUnseen(head.target()));
    }

    private static DrainCommandRegistry.Head pinOf(OpenDrain head) {
        return DrainCommandRegistry.Head.head(head.target(),
                                              requesterOf(head.origin()),
                                              head.incarnation(),
                                              head.processToken());
    }

    /// Whether membership, read now, holds `target` Dead at a life of at least `life`. One of the two membership inputs of the projection, the other is [#heldBack]:
    /// this writer is not the authority of process identity. A re-admitted node (Member at a later incarnation) is pinned whatever its history, because
    /// an incarnation is a SWIM refutation counter and no reading of it separates a refutation of the same process from a re-admission of a new boot;
    /// the entry's `processToken` does, and the receiver compares it with its own (`ClusterSyncCollector#headsView`). No membership state machine
    /// holds nothing Dead.
    private boolean heldDead(NodeId target, long life) {
        return membership.get()
                         .flatMap(fsm -> fsm.deadLifeOf(target))
                         .filter(dead -> dead >= life)
                         .isPresent();
    }

    private static Option<OpenDrain> openEntry(Option<DrainLedger> ledger, NodeId target) {
        return ledger.flatMap(l -> Option.from(l.queue()
                                                .stream()
                                                .filter(entry -> entry.target()
                                                                      .equals(target))
                                                .findFirst()));
    }

    private static Option<OpenDrain> headOf(Option<DrainLedger> ledger) {
        return ledger.flatMap(l -> Option.from(l.queue().stream().findFirst()));
    }

    private static DrainCommandRegistry.Requester requesterOf(Origin origin) {
        return origin == Origin.MANAGER
               ? DrainCommandRegistry.Requester.MANAGER
               : DrainCommandRegistry.Requester.OPERATOR;
    }

    /// The one submit point of a step. `current` is read here, after the authority was read and immediately before the transaction is handed to the
    /// apply seam (G45.3 invariant 2): a step of an ended tenure is answered as not active and nothing is submitted.
    private Promise<Verdict> commit(LeaderValue leader,
                                    Option<DrainLedger> expected,
                                    Transition.Next next,
                                    BooleanSupplier current) {
        return current.getAsBoolean()
               ? submit(leader, expected, next)
               : Failure.NotActive.NOT_ACTIVE.<Verdict> promise();
    }

    private Promise<Verdict> submit(LeaderValue leader, Option<DrainLedger> expected, Transition.Next next) {
        var mutation = DrainLedger.commitMutation(expected, next.next());
        var id = UUID.randomUUID().toString();
        var command = new KVCommand.LeaderTransaction<AetherKey, AetherValue>(mutation.key(),
                                                                              id,
                                                                              leader,
                                                                              next.guards(),
                                                                              List.of(mutation));

        return apply.apply(List.of(command))
                    .flatMap(results -> verdictOf(id, results));
    }

    private static Promise<Verdict> verdictOf(String id, List<Object> results) {
        return Option.from(results.stream()
                                  .filter(TransactionResult.class::isInstance)
                                  .map(TransactionResult.class::cast)
                                  .filter(result -> result.transactionId()
                                                          .equals(id))
                                  .findFirst()).fold(() -> Failure.NoResult.FACTORY.apply(id).<Verdict> promise(),
                                                     DrainLedgerWriter::verdictOf);
    }

    private static Promise<Verdict> verdictOf(TransactionResult result) {
        return result.refusal()
                     .fold(() -> Promise.success(Verdict.COMMITTED),
                           refusal -> refusedVerdict(refusal.kind()));
    }

    private static Promise<Verdict> refusedVerdict(RefusalKind kind) {
        return isTransient(kind)
               ? Promise.success(Verdict.CONTENDED)
               : Failure.Refused.FACTORY.apply(kind).<Verdict> promise();
    }

    /// WITNESS and EXPECTED name a key the transaction read that changed since: a re-read may pass. The other kinds are deterministic for the
    /// same step (LEADER is the authority's own change: the next request reads the new one).
    private static boolean isTransient(RefusalKind kind) {
        return kind == RefusalKind.WITNESS || kind == RefusalKind.EXPECTED;
    }
}
