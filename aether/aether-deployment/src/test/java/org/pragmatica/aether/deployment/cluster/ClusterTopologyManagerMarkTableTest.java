// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.apache.logging.log4j.Level;
import org.assertj.core.api.SoftAssertions;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.testing.ControlledTime;
import org.pragmatica.lang.utils.Time;
import org.junit.jupiter.api.extension.RegisterExtension;
import java.util.function.Predicate;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.MarkRecord.Attempt;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.ProvisionSpec;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.UnconfirmedTerminationKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AutoHealStateValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.UnconfirmedTerminationValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.consensus.topology.MembershipView;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.testlogging.LogCapture;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4363: an asynchronous answer changes the record of a node only if the record still carries the attempt the asker read ([MarkRecords#answered]).
///
/// The table is every kind of answer times what happened to the record while the answer was under way. The step that takes the answer is called directly
/// and under the CURRENT tenure: end to end, the tenure fence drops an answer of an earlier tenure first and would hide whether the attempt is compared.
/// In a refused cell the attempt held now owes the same kind of answer wherever that is possible, so nothing but the attempt tells the old answer from its own.
class ClusterTopologyManagerMarkTableTest {
    private static final NodeId SELF = nodeId("node-self").unwrap();
    /// No other test class uses this id: the logger is shared by every manager in the JVM, and [#observed] counts only the lines that name it (#4636).
    private static final NodeId LOST = nodeId("aether-prod-node-01J00000000000000000MARK01").unwrap();
    private static final Predicate<String> RETRY_OF_LOST = message -> message.contains("retries left") && message.contains(LOST.id());
    private static final String LOGGER_NAME = "org.pragmatica.aether.deployment.cluster.ClusterTopologyManager";
    /// A failed reap is retried every sixth of it (300 ms); a refused reap takes the whole of it; a mark is re-checked every five of it (9 s).
    private static final long PROVISIONING_WINDOW_MILLIS = 1800;
    private static final TimeSpan PATIENCE = timeSpan(15).seconds();
    /// Two retry intervals of a failed reap: long enough for a wrong act to show.
    private static final TimeSpan QUIET_POLL = timeSpan(100).millis();
    private static final int QUIET_POLLS = 3;
    private static final TimeSpan SETTLE = timeSpan(PROVISIONING_WINDOW_MILLIS / 3).millis();
    private static final Cause FAILURE = EnvironmentError.operationNotSupported("the provider did not answer");
    /// A mark whose instance no listing has shown: a re-check has nothing to list, so it leaves the record alone.
    private static final UnconfirmedTerminationValue EARLIER_MARK = new UnconfirmedTerminationValue("left by an earlier tenure", false, true);

    /// The answers of the design table.
    enum Kind {
        /// The store committed the mark.
        S,
        /// The confirming write of a mark was refused or timed out.
        F,
        /// The delete an operator clear asked for committed.
        D,
        /// The listing of a reap.
        L,
        /// The second look at a confirmed node.
        X,
        /// The reap is confirmed.
        C,
        /// A re-check ended unconfirmed.
        W,
        /// An attempt of a reap failed.
        R,
        /// The retry timer of a failed reap.
        T,
        /// The timer of a refused reap.
        P
    }

    enum Column {
        SAME_ATTEMPT("sameAttempt"),
        /// Confirmed, then raised again, in one tenure.
        LATER_ATTEMPT("laterAttempt"),
        /// Deactivated and activated; the committed mark was adopted.
        NEW_TENURE("newTenure"),
        /// The node joined again.
        RECORD_GONE("recordGone"),
        /// Confirmed and not raised again.
        LATER_ATTEMPT_NOT_RAISED("laterAttemptNotRaised"),
        /// Deactivated and activated; the store held no mark.
        NEW_TENURE_NOT_MARKED("newTenureNotMarked"),
        /// As before, then raised by the new tenure; the answer to its own write is under way.
        NEW_TENURE_RAISED("newTenureRaised");

        private final String title;

        Column(String title) {
            this.title = title;
        }
    }

    record Cell(Kind kind, Column column) {
        static Cell cell(Kind kind, Column column) {
            return new Cell(kind, column);
        }

        @Override
        public String toString() {
            return "markAnswer_" + kind + "_" + column.title;
        }
    }

    /// Everything an answer can change or cause.
    private record Observed(MarkRecord held,
                            boolean present,
                            Map<NodeId, UnconfirmedTerminationValue> committed,
                            int writes,
                            List<OperatorWarningCode> events,
                            int listings,
                            int reads,
                            List<String> terminated,
                            int refusalChecks,
                            long retries) {}

    private final AtomicReference<List<InstanceInfo>> shown = new AtomicReference<>(List.of());
    private final List<String> terminated = new CopyOnWriteArrayList<>();
    private final AtomicInteger listings = new AtomicInteger();
    private final AtomicInteger reads = new AtomicInteger();
    /// While set, a listing is asked for and never answered.
    private final AtomicBoolean listingsUnanswered = new AtomicBoolean(false);

    private final Map<NodeId, UnconfirmedTerminationValue> committed = new ConcurrentHashMap<>();
    private final AtomicInteger writes = new AtomicInteger();
    private final AtomicInteger markReads = new AtomicInteger();
    /// A mark commits, and its answer stays under way unless this is set: the raise of an attempt is then not known stored.
    private final AtomicBoolean writesAnswered = new AtomicBoolean(false);

    private final Set<NodeId> live = ConcurrentHashMap.newKeySet();
    private final AtomicReference<Option<String>> refusal = new AtomicReference<>(Option.none());
    private final AtomicInteger refusalChecks = new AtomicInteger();
    private final RecordedWarnings events = new RecordedWarnings();
    private LogCapture log;
    private ClusterTopologyManagerRecord ctm;
    /// The delete of the last [#deleteCommitted].
    private long delete;

    /// Timers, retries and awaits run on this clock; it moves only inside a call of the test.
    @RegisterExtension
    final ControlledTime time = ControlledTime.controlledTime();

    @BeforeEach
    void setUp() {
        log = LogCapture.capture(LOGGER_NAME, Level.WARN, false);
        ctm = (ClusterTopologyManagerRecord) newCtm();
        ctm.setRetirementRefusal(this::refusalOf);
        ctm.setOperatorWarningSink(events.sink());
        ctm.setHierarchyStateWriter(HierarchyStateWriter.hierarchyStateWriter(() -> Option.some(new LeaderValue(SELF, 1)),
                                                                              _ -> Option.none(),
                                                                              this::apply));
        ctm.setUnconfirmedMarks(this::readMarks);
        shown.set(List.of(instance("i-1")));
        ctm.activate();
        // The adoption reads the marks once and the first re-check once more; that one has then copied its (empty) set of nodes.
        awaitUntil(() -> markReads.get() >= 2);
    }

    @AfterEach
    void tearDown() {
        ctm.deactivate();
        log.close();
    }

    static Stream<Cell> refusedCells() {
        var table = Arrays.stream(Kind.values())
                          .flatMap(kind -> Stream.of(Column.LATER_ATTEMPT, Column.NEW_TENURE, Column.RECORD_GONE)
                                                 .map(column -> Cell.cell(kind, column)));
        // In S_newTenure, D_laterAttempt and D_newTenure the old answer would write what the record already says, so only the refusal itself can be seen
        // there. These three are the nearest states in which the same answer would do harm.
        var harmful = Stream.of(Cell.cell(Kind.S, Column.NEW_TENURE_RAISED),
                                Cell.cell(Kind.D, Column.LATER_ATTEMPT_NOT_RAISED),
                                Cell.cell(Kind.D, Column.NEW_TENURE_NOT_MARKED));

        return Stream.concat(table, harmful);
    }

    static Stream<Cell> appliedCells() {
        return Arrays.stream(Kind.values()).map(kind -> Cell.cell(kind, Column.SAME_ATTEMPT));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refusedCells")
    void markAnswer_attemptEndedMeanwhile_changesAndCausesNothing(Cell cell) {
        var carried = askedAndUnderWay(cell.kind());

        happensMeanwhile(cell);
        var before = quiet();

        answer(cell.kind(), carried);
        settle();

        var after = observed();
        var refused = ctm.marks().answered(LOST, carried, held -> held);

        SoftAssertions.assertSoftly(softly -> {
            softly.assertThat(after.held()).as("%s: RECORD", cell).isEqualTo(before.held());
            softly.assertThat(after).as("%s: EFFECTS", cell).isEqualTo(before);
            softly.assertThat(refused.isEmpty()).as("%s: ANSWERED EMPTY", cell).isTrue();
        });
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("appliedCells")
    void markAnswer_attemptStillHeld_hasItsEffect(Cell cell) {
        var carried = askedAndUnderWay(cell.kind());
        var before = quiet();

        switch (cell.kind()) {
            case S -> assertStored(carried);
            case F -> assertAbsentDropped(carried);
            case D -> assertMarkDropped(carried);
            case L -> assertEvidenceSet(carried);
            case X -> assertConfirmationDropped(carried);
            case C -> assertClosedOnce(carried, before);
            case W -> assertWarnedOnce(carried);
            case R -> assertRaisedAndStored(carried);
            case T -> assertRetriedOnce(carried);
            case P -> assertRefusalAskedAgain(carried, before);
        }
    }

    /// The ask is made before any raise and carries the attempt the raise finds, so the raise does not end it.
    @Test
    void markAnswer_L_askedBeforeTheRaise_seenIsKept() {
        var carried = ask();
        raise();

        answer(Kind.L, carried);

        assertThat(held().seen()).as("seen").isTrue();
        assertThat(held().marked()).as("marked").isTrue();
    }

    @Test
    void markAnswer_C_askedBeforeTheRaise_closesTheWarning() {
        var carried = ask();
        raise();

        answer(Kind.C, carried);

        awaitUntil(() -> eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_CONFIRMED) == 1);
        assertThat(held().warningOpen()).as("warning open").isFalse();
        assertThat(held().confirmed()).as("confirmed").isTrue();
        assertThat(committed).as("committed marks").isEmpty();
    }

    @Test
    void markAnswer_R_askedBeforeTheRaise_warnsOnce() {
        var carried = ask();
        raise();

        attemptFailed(carried, 0);
        settle();

        assertThat(held().marked()).as("marked").isTrue();
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED)).as("UNCONFIRMED events: %s", events.delivered()).isEqualTo(1);
    }

    @Test
    void deliveredDelete_adopted_storeEmpty_drops() {
        adoptInANewTenure();
        var before = held();

        committed.remove(LOST);
        deliverDelete();

        assertThat(before.adopted()).as("adopted before").isTrue();
        assertThat(held().warningOpen()).as("warning open").isFalse();
        assertThat(held().attempt()).as("attempt").isNotEqualTo(before.attempt());
    }

    @Test
    void deliveredDelete_adopted_storeHoldsANewerMark_stays() {
        adoptInANewTenure();
        var before = held();

        committed.put(LOST, new UnconfirmedTerminationValue("a newer mark", true, false));
        deliverDelete();

        assertThat(before.adopted()).as("adopted before").isTrue();
        assertThat(held()).as("record").isEqualTo(before);
    }

    /// The store is empty at the delivery, so the origin of the mark alone decides: a mark this tenure raised is not dropped although it is STORED.
    @Test
    void deliveredDelete_raised_stays() {
        writesAnswered.set(true);
        ask();
        raise();
        awaitUntil(() -> held().stored());
        var before = held();

        committed.remove(LOST);
        deliverDelete();

        assertThat(before.adopted()).as("adopted before").isFalse();
        assertThat(held()).as("record").isEqualTo(before);
    }

    /// Asks, and leaves the record as the asker of `kind` finds it. Returns the attempt the answer will carry.
    private Attempt askedAndUnderWay(Kind kind) {
        var asked = ask();

        return switch (kind) {
            case S, C -> raised(asked);
            case F, W -> raised(listedAbsent(asked));
            case D -> deleteCommitted(raised(asked));
            case X -> confirmed(listedPresent(asked));
            case L, R -> asked;
            case T -> retryDue(asked);
            case P -> refusalPending(asked);
        };
    }

    private void happensMeanwhile(Cell cell) {
        switch (cell.column()) {
            case SAME_ATTEMPT -> {}
            case LATER_ATTEMPT -> confirmedAndRaisedAgain(cell.kind());
            case LATER_ATTEMPT_NOT_RAISED -> confirmed(held().attempt());
            case NEW_TENURE -> adoptInANewTenure();
            case NEW_TENURE_NOT_MARKED -> newTenure(Map.of());
            case NEW_TENURE_RAISED -> raisedInANewTenure();
            case RECORD_GONE -> joinedAgain(cell.kind());
        }

        if (cell.column() == Column.LATER_ATTEMPT || cell.column() == Column.NEW_TENURE) {
            owesTheSame(cell.kind());
        }
    }

    /// The listing of an earlier chain of the same attempt covers `i-1`, so the listing under way (L, X) shows nothing the confirmation did not.
    private void confirmedAndRaisedAgain(Kind kind) {
        if (kind == Kind.L) {
            listedPresent(held().attempt());
        }

        confirmed(held().attempt());
        raise();
    }

    private void raisedInANewTenure() {
        newTenure(Map.of());
        raise();
    }

    private void adoptInANewTenure() {
        ask();
        newTenure(Map.of(LOST, EARLIER_MARK));
    }

    /// The node shows life from here on, so the re-check of the activation leaves it alone.
    private void newTenure(Map<NodeId, UnconfirmedTerminationValue> marks) {
        ctm.deactivate();
        live.add(LOST);
        committed.clear();
        committed.putAll(marks);
        ctm.activate();
    }

    private void joinedAgain(Kind kind) {
        ctm.onMembershipDecision(MembershipDecision.nodeJoined(LOST, List.of(SELF, LOST)));

        if (kind == Kind.C) {
            committed.put(LOST, EARLIER_MARK);
        }
    }

    /// What the attempt held now waits for itself.
    private void owesTheSame(Kind kind) {
        var current = held().attempt();

        switch (kind) {
            case F, W -> listedAbsent(current);
            case T -> retryDue(current);
            case P -> refusalPending(current);
            case S, D, L, X, C, R -> {}
        }
    }

    /// The answer of `kind` as its asker, which carried `carried`, takes it.
    private void answer(Kind kind, Attempt carried) {
        switch (kind) {
            case S -> ctm.markStored(LOST, carried);
            case F -> ctm.confirmingWriteFailed(LOST, carried);
            case D -> ctm.forgotten(epoch(), LOST, carried, delete);
            case L -> ctm.reapListed(epoch(), ticket(), carried, SourceName.DEFAULT, shown.get(), false, Option::none);
            case X -> ctm.afterConfirmedListing(LOST, epoch(), ticket(), carried, 1, shown.get());
            case C -> ctm.reapConfirmed(LOST, carried);
            case W -> ctm.operatorWarned(epoch(), LOST, Option.none(), ticket(), carried);
            case R -> failedWithAndWithoutRetriesLeft(carried);
            case T -> ctm.retryConfirmedReap(LOST, epoch(), ticket(), carried, 1);
            case P -> ctm.retryRefusedReap(LOST, epoch(), carried, 2);
        }
    }

    /// The reap ticket of a decision taken now: the rows here are about the attempt, not the gate.
    private ReapTicket ticket() {
        return ctm.gate().decide(LOST, Option.none());
    }

    private void failedWithAndWithoutRetriesLeft(Attempt carried) {
        attemptFailed(carried, 1);
        attemptFailed(carried, 0);
    }

    private void attemptFailed(Attempt carried, int retriesLeft) {
        ctm.attemptFailed(LOST, epoch(), ticket(), carried, retriesLeft, FAILURE);
    }

    private void assertStored(Attempt carried) {
        assertThat(held().stored()).as("stored before").isFalse();

        answer(Kind.S, carried);

        assertThat(held().stored()).as("stored").isTrue();
        assertThat(held().marked()).as("marked").isTrue();
    }

    private void assertAbsentDropped(Attempt carried) {
        assertThat(held().absent()).as("absent before").isTrue();

        answer(Kind.F, carried);

        assertThat(held().absent()).as("absent").isFalse();
        assertThat(held().marked()).as("marked").isTrue();
    }

    private void assertMarkDropped(Attempt carried) {
        assertThat(held().warningOpen()).as("warning open before").isTrue();

        answer(Kind.D, carried);

        assertThat(held().warningOpen()).as("warning open").isFalse();
        assertThat(held().attested()).as("attested").isTrue();
        assertThat(held().attempt()).as("attempt").isNotEqualTo(carried);
    }

    private void assertEvidenceSet(Attempt carried) {
        answer(Kind.L, carried);

        assertThat(held().seen()).as("seen").isTrue();
        assertThat(held().absent()).as("absent").isFalse();
        assertThat(held().instances()).as("instances").containsExactly("i-1");
        awaitUntil(() -> !terminated.isEmpty());
        settle();
        assertThat(terminated).as("instances terminated").containsExactly("i-1");
    }

    /// The reap of the new instance is left at its listing, so the record is read before a later answer changes it again.
    private void assertConfirmationDropped(Attempt carried) {
        listingsUnanswered.set(true);
        shown.set(List.of(instance("i-2")));

        answer(Kind.X, carried);

        assertThat(held().confirmed()).as("confirmed").isFalse();
        assertThat(held().attempt()).as("attempt").isNotEqualTo(carried);
        awaitUntil(() -> listings.get() == 1);
    }

    private void assertClosedOnce(Attempt carried, Observed before) {
        answer(Kind.C, carried);
        answer(Kind.C, carried);
        settle();

        assertThat(before.committed()).as("committed marks before").containsOnlyKeys(LOST);
        assertThat(held().confirmed()).as("confirmed").isTrue();
        assertThat(held().warningOpen()).as("warning open").isFalse();
        assertThat(committed).as("committed marks").isEmpty();
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_CONFIRMED)).as("CONFIRMED events: %s", events.delivered()).isEqualTo(1);
    }

    /// The raise of the set-up is the first warning; the one that asks for a hand is the second, and a repeated answer adds none.
    private void assertWarnedOnce(Attempt carried) {
        writesAnswered.set(true);
        committed.clear();

        answer(Kind.W, carried);
        awaitUntil(() -> held().stored());
        answer(Kind.W, carried);
        settle();

        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED)).as("UNCONFIRMED events: %s", events.delivered()).isEqualTo(2);
        assertThat(committed.get(LOST).absent()).as("the committed mark is absent").isTrue();
    }

    private void assertRaisedAndStored(Attempt carried) {
        writesAnswered.set(true);

        attemptFailed(carried, 0);
        awaitUntil(() -> held().stored());
        settle();

        assertThat(held().marked()).as("marked").isTrue();
        assertThat(committed).as("committed marks").containsOnlyKeys(LOST);
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED)).as("UNCONFIRMED events: %s", events.delivered()).isEqualTo(1);
    }

    private void assertRetriedOnce(Attempt carried) {
        answer(Kind.T, carried);
        answer(Kind.T, carried);
        awaitUntil(() -> !terminated.isEmpty());
        settle();

        assertThat(held().retryDue()).as("retry due").isFalse();
        assertThat(terminated).as("instances terminated").containsExactly("i-1");
    }

    private void assertRefusalAskedAgain(Attempt carried, Observed before) {
        refusal.set(Option.some("still an installed voter"));

        answer(Kind.P, carried);
        settle();

        assertThat(refusalChecks.get()).as("refusal checks").isEqualTo(before.refusalChecks() + 1);
        assertThat(held().refusalPending()).as("refusal pending").isTrue();
        assertThat(held().attempt()).as("attempt").isEqualTo(carried);
        assertThat(listings.get()).as("listings").isZero();
    }

    private Attempt ask() {
        return ctm.marks().asked(LOST, epoch(), record -> record).attempt();
    }

    private void raise() {
        ctm.attemptFailed(LOST, epoch(), ticket(), ask(), 0, Causes.cause("raised by the test"));
    }

    private Attempt raised(Attempt attempt) {
        raise();

        return attempt;
    }

    /// The operator's delete committed and its answer is under way.
    private Attempt deleteCommitted(Attempt attempt) {
        delete = ctm.marks().clearing(LOST);
        committed.remove(LOST);

        return attempt;
    }

    private Attempt confirmed(Attempt attempt) {
        ctm.reapConfirmed(LOST, attempt);

        return held().attempt();
    }

    private Attempt listedPresent(Attempt attempt) {
        ctm.marks().answered(LOST, attempt, record -> record.listed(shown.get(), false));

        return attempt;
    }

    private Attempt listedAbsent(Attempt attempt) {
        ctm.marks().answered(LOST, attempt, record -> record.listed(List.of(), false));

        return attempt;
    }

    private Attempt retryDue(Attempt attempt) {
        ctm.marks().answered(LOST, attempt, record -> record.withRetryDue(true));

        return attempt;
    }

    private Attempt refusalPending(Attempt attempt) {
        ctm.marks().answered(LOST, attempt, record -> record.withRefusalPending(true));

        return attempt;
    }

    private MarkRecord held() {
        return ctm.marks().read(LOST);
    }

    private long epoch() {
        return ctm.tenure().current();
    }

    private Observed observed() {
        return new Observed(held(),
                            ctm.marks().nodes().contains(LOST),
                            Map.copyOf(committed),
                            writes.get(),
                            events.delivered().stream().map(OperatorWarning::code).toList(),
                            listings.get(),
                            reads.get(),
                            List.copyOf(terminated),
                            refusalChecks.get(),
                            log.messages().stream().filter(RETRY_OF_LOST).count());
    }

    /// What is observed once the set-up has had all its effects: events are handed over on another thread.
    private Observed quiet() {
        var last = new AtomicReference<>(observed());
        var deadline = Time.nanos() + PATIENCE.nanos();

        for (var unchanged = 0; unchanged < QUIET_POLLS; ) {
            assertThat(Time.nanos()).as("the set-up went quiet").isLessThan(deadline);
            time.advance(QUIET_POLL);
            unchanged = unchangedSince(last) ? unchanged + 1 : 0;
        }

        return last.get();
    }

    private boolean unchangedSince(AtomicReference<Observed> last) {
        var now = observed();

        return now.equals(last.getAndSet(now));
    }

    private long eventsOf(OperatorWarningCode code) {
        return events.delivered().stream().filter(event -> event.code() == code && event.subject().equals(LOST.id())).count();
    }

    private void awaitUntil(BooleanSupplier condition) {
        time.until(condition, PATIENCE);
    }

    private void settle() {
        time.advance(SETTLE);
    }

    private Option<String> refusalOf(NodeId node) {
        if (node.equals(LOST)) {
            refusalChecks.incrementAndGet();
        }

        return refusal.get();
    }

    private Map<NodeId, UnconfirmedTerminationValue> readMarks() {
        markReads.incrementAndGet();

        return Map.copyOf(committed);
    }

    /// The committed store of the marks: a transaction applies only if every value it expects is the committed one, as the real applier does.
    @SuppressWarnings("unchecked")
    private Promise<List<Object>> apply(List<KVCommand<AetherKey>> commands) {
        var transaction = (KVCommand.LeaderTransaction<AetherKey, AetherValue>) commands.getFirst();
        var accepted = transaction.mutations().stream().allMatch(this::expectationHolds);

        writes.incrementAndGet();

        if (accepted) {
            transaction.mutations().forEach(this::applyMutation);
        }

        return writesAnswered.get()
               ? Promise.success(List.of(new KVCommand.TransactionResult(transaction.transactionId(), accepted)))
               : Promise.promise();
    }

    private boolean expectationHolds(KVCommand.Mutation<AetherKey, AetherValue> mutation) {
        return mutation.key() instanceof UnconfirmedTerminationKey key
               && mutation.expected().equals(Option.option(committed.get(key.nodeId())));
    }

    private void applyMutation(KVCommand.Mutation<AetherKey, AetherValue> mutation) {
        var node = ((UnconfirmedTerminationKey) mutation.key()).nodeId();

        mutation.replacement()
                .onPresent(mark -> committed.put(node, (UnconfirmedTerminationValue) mark))
                .onEmpty(() -> committed.remove(node));
    }

    private void deliverDelete() {
        ctm.onUnconfirmedMarkRemove(new ValueRemove<>(new KVCommand.Remove<>(new UnconfirmedTerminationKey(LOST)), Option.none()));
    }

    private static InstanceInfo instance(String instanceId) {
        return new InstanceInfo(InstanceId.instanceId(instanceId).unwrap(),
                                InstanceStatus.RUNNING,
                                List.of(),
                                InstanceType.ON_DEMAND,
                                Map.of("aether.node-id", LOST.id(), "aether-role", "worker"),
                                Option.some(LOST.id()),
                                Option.none());
    }

    private ClusterTopologyManager newCtm() {
        var snapshotSource = new StubSnapshotSource();
        var self = NodeInfo.nodeInfo(SELF, NodeAddress.nodeAddress("localhost", 5000).unwrap());
        var config = new TopologyConfig(SELF, 3, timeSpan(60).seconds(), timeSpan(1).seconds(), List.of(self));
        var router = MessageRouter.mutable();
        var observer = TopologyObserver.topologyObserver(config, router, snapshotSource, TopologyObserver.NEVER_DECOMMISSIONED, router).unwrap();
        var autoHeal = AutoHealConfig.autoHealConfig(timeSpan(1).millis(), timeSpan(PROVISIONING_WINDOW_MILLIS).millis()).unwrap();
        var liveness = MembershipLiveness.membershipLiveness(Set::of,
                                                             Set::of,
                                                             live::contains,
                                                             _ -> false,
                                                             Set::of,
                                                             () -> 3,
                                                             _ -> Option.some("worker"));

        return ClusterTopologyManager.clusterTopologyManager(observer,
                                                             new ListedLifecycle(),
                                                             autoHeal,
                                                             DeploymentMap.deploymentMap(),
                                                             snapshotSource,
                                                             () -> Option.<ClusterConfigValue> none(),
                                                             _ -> Promise.success(List.<Object> of()),
                                                             () -> AetherValue.ClusterPhase.NORMAL,
                                                             DrainSink.synchronous(_ -> {}, _ -> {}),
                                                             _ -> {},
                                                             () -> Option.some(new AutoHealStateValue(true, "test", 0L, 0L, Map.of())),
                                                             liveness);
    }

    /// Lists what the test shows. A terminate records the instances shown at that moment and removes them.
    private final class ListedLifecycle implements NodeLifecycleManager {
        @Override
        public Promise<List<InstanceInfo>> instancesForNode(NodeId node, SourceName source) {
            listings.incrementAndGet();

            return listingsUnanswered.get()
                   ? Promise.promise()
                   : Promise.success(shown.get());
        }

        @Override
        public Promise<List<InstanceInfo>> readInstancesForNode(NodeId node, SourceName source) {
            reads.incrementAndGet();

            return Promise.success(shown.get());
        }

        @Override
        public Promise<Unit> terminateNode(NodeId node, SourceName source) {
            shown.getAndSet(List.of()).forEach(instance -> terminated.add(instance.id().value()));

            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> terminateNode(ReapTicket ticket, SourceName source) {
            return ticket.issue(() -> terminateNode(ticket.node(), source));
        }

        @Override
        public Promise<Unit> terminateNode(NodeId node) {
            return terminateNode(node, SourceName.DEFAULT);
        }

        @Override
        public Option<SourceName> sourceOf(NodeId node) {
            return Option.some(SourceName.DEFAULT);
        }

        @Override
        public boolean holdsReservation(NodeId node) {
            return false;
        }

        @Override
        public Promise<ActionResult> executeAction(NodeAction action) {
            return EnvironmentError.operationNotSupported("executeAction").promise();
        }

        @Override
        public Promise<InstanceInfo> provisionNode(ProvisionSpec spec) {
            return EnvironmentError.operationNotSupported("provisionNode").promise();
        }

        @Override
        public boolean isCloudManaged() {
            return true;
        }
    }

    private static final class StubSnapshotSource implements GenerationSnapshotSource {
        @Override
        public Option<MembershipView> currentMembershipView() {
            return Option.none();
        }

        @Override
        public long observedRabiaTerm() {
            return 0L;
        }
    }
}
