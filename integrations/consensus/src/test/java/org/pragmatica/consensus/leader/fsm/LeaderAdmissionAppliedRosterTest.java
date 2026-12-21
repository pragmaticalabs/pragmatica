/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.leader.LeaderManager.LeaderProposalHandler;
import org.pragmatica.consensus.leader.LeaderNotification.LeaderChange;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderCommitted;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.PassiveDirectory;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.statemachine.Fsm;
import org.pragmatica.statemachine.FsmTestHarness;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Promise.promise;
import static org.pragmatica.consensus.fsm.Observations.seq;
import static org.pragmatica.consensus.leader.fsm.LeaderCommits.commitLeaderOnDrainer;
import static org.assertj.core.api.Assertions.assertThat;


/// C-RV-LE-1 (rc6-plan/rulings.md): one membership source for leader admission. A `Passive` node admits a committed
/// leader iff that leader is in the node's APPLIED voter roster (the `PassiveDirectory` members `Passive.onEntry`
/// installs); the LE stored transport view is not an admission input.
///
/// The must-fail input is the leader-replacement order seen in the t5 diag run: the add commits (the replacement joins
/// the roster), the replacement wins the re-election at rank 0, the remove applies (the old leader leaves the roster
/// and enters `Passive`), and the old leader then receives `LeaderCommitted(replacement)`. The old leader's stored view
/// never received the replacement (the transport view it last applied predates it), so at the base code the admission
/// reads the stored view and logs "skipping LeaderCommitted(...) — absent from the applied view": the old leader follows
/// nobody and never acks its DRAIN.
///
/// - ROW 1 (red at base, green after the fix): the old leader follows the committed successor in its applied roster.
/// - ROW 2 (green before and after the fix): a committed leader absent from the applied roster is skipped, even when
///   the stored transport view holds it. ENFORCER (C-RV-LE-1 am.3): the one eligibility check of `observeCommittedLeader`
///   (the applied roster); a copy of it in `admittedToView` was unreachable and is deleted. The push row and the two pull
///   rows (entry pull, view-write pull; the pull reads the record unfiltered) go red when that one check always admits.
/// - ROW 3 (red at base for the hold, green after the fix; C-RV-LE-1 amendment 1): once `Passive` has admitted the
///   leader, a later view write that lacks it (`NodeAdded` / `NodeGone`) does not drop it: the hold reads the same
///   applied roster as the admission, so the leader stays and no `LeaderChange(none)` is announced. The stored view
///   holds the leader at admission, so the base admits it too and only the drop on the later write can fail.
/// - ROW 4 and ROW 5 (green before and after the fix; they pin the hold's roster read): an admitted leader that leaves
///   the applied roster is dropped by the next view write (the `holdLeaderToView` site) and by a `PassiveDirectory`
///   entry (the `dropLeaderOutOfViewOnEntry` site), whichever the stored view holds.
class LeaderAdmissionAppliedRosterTest {
    private static final NodeId REPLACEMENT = new NodeId("node-0");
    private static final NodeId OLD_LEADER = new NodeId("node-1");
    private static final NodeId PEER_2 = new NodeId("node-2");
    private static final NodeId PEER_3 = new NodeId("node-3");
    private static final NodeId OUTSIDER = new NodeId("node-9");
    private static final List<NodeId> ORIGINAL_ROSTER = List.of(OLD_LEADER, PEER_2, PEER_3);
    private static final List<NodeId> ROSTER_AFTER_ADD = List.of(REPLACEMENT, OLD_LEADER, PEER_2, PEER_3);
    private static final List<NodeId> ROSTER_AFTER_REMOVE = List.of(REPLACEMENT, PEER_2, PEER_3);
    private static final long N = 5L;
    private static final TimeSpan LONG = TimeSpan.timeSpan(60).seconds();

    private final List<Option<NodeId>> changes = new CopyOnWriteArrayList<>();
    private final AtomicReference<Option<LeaderCommitted>> kv = new AtomicReference<>(none());
    private FsmTestHarness<LeaderElectionState, ClusterFsmEvent> harness;

    @AfterEach
    void shutdown() {
        OnDrainer.dispatch(harness, new ClusterFsmEvent.Shutdown());
    }

    @Test
    void removedLeader_followsCommittedSuccessorInAppliedRoster() {
        removedOldLeaderInPassive();
        commitLeaderOnDrainer(harness, REPLACEMENT, N + 1);
        assertThat(harness.state().ctx().currentLeader()).as("C-RV-LE-1: the removed old leader follows the committed successor in its "
                                                            + "applied roster, whatever its stored transport view lacks")
                  .isEqualTo(some(REPLACEMENT));
        assertThat(changes).as("the successor is announced").last().isEqualTo(some(REPLACEMENT));
    }

    @Test
    void admittedLeader_survivesViewWritesLackingItWhileInAppliedRoster() {
        replacementAdmittedInPassive();
        OnDrainer.dispatch(harness,
                           new ClusterFsmEvent.NodeAdded(PEER_2, List.of(PEER_2, PEER_3), seq()));
        assertThat(harness.state().ctx().currentTopology()).as("instrument: the write lacks the replacement")
                  .doesNotContain(REPLACEMENT);
        OnDrainer.dispatch(harness,
                           new ClusterFsmEvent.NodeGone(PEER_3, List.of(PEER_2), seq()));
        assertThat(harness.state().ctx().currentLeader()).as("C-RV-LE-1 amendment 1: a view write lacking an admitted leader "
                                                            + "that is in the applied roster does not drop it")
                  .isEqualTo(some(REPLACEMENT));
        assertThat(changes).as("no LeaderChange(none) is announced by the view writes").isEmpty();
    }

    @Test
    void admittedLeader_droppedByViewWriteOnceOutOfAppliedRoster() {
        replacementAdmittedInPassive();
        var ctx = harness.state().ctx();

        OnDrainer.run(ctx,
                      () -> ctx.installVoters(List.of(PEER_2, PEER_3)));
        OnDrainer.dispatch(harness,
                           new ClusterFsmEvent.NodeAdded(REPLACEMENT, List.of(REPLACEMENT, PEER_2, PEER_3), seq()));
        assertThat(ctx.storedLeader()).as("C-RV-LE-1 amendment 1: the hold drops a leader that left the applied roster, "
                                         + "whatever the stored view holds")
                  .isEqualTo(none());
        assertThat(changes).as("the drop is announced").last().isEqualTo(none());
    }

    @Test
    void admittedLeader_droppedOnEntryWhenNewRosterLacksIt() {
        replacementAdmittedInPassive();
        OnDrainer.dispatch(harness, new PassiveDirectory(List.of(PEER_2, PEER_3)));
        assertThat(harness.state().ctx().storedLeader()).as("C-RV-LE-1 amendment 1: the entry hold drops the leader the "
                                                           + "installed roster lacks, and the pull refuses it")
                  .isEqualTo(none());
        assertThat(changes).as("the drop is announced").last().isEqualTo(none());
    }

    @Test
    void removedLeader_skipsCommittedLeaderAbsentFromAppliedRoster() {
        removedOldLeaderInPassive();
        OnDrainer.dispatch(harness, LeaderCommitted.leaderCommitted(OUTSIDER, N + 1));
        // storedLeader, not currentLeader: currentLeader filters by eligibility on read, which would hide an admitted outsider.
        assertThat(harness.state().ctx().storedLeader()).as("a committed leader outside the applied roster is skipped, even though the "
                                                           + "stored transport view holds it")
                  .isEqualTo(none());
        assertThat(changes).as("nothing names the outsider").doesNotContain(some(OUTSIDER));
    }

    /// The pull half of ROW 2 (the entry pull): the committed record in the KV-Store names a leader the applied roster
    /// lacks, and `Passive`'s entry pull must not adopt it. The record reaches the admission unfiltered, so the one
    /// roster check of `observeCommittedLeader` is what refuses it.
    @Test
    void removedLeader_entryPullSkipsCommittedLeaderAbsentFromAppliedRoster() {
        removedOldLeaderInPassive();
        kv.set(some(LeaderCommitted.leaderCommitted(OUTSIDER, N + 1)));
        OnDrainer.dispatch(harness, new PassiveDirectory(ROSTER_AFTER_REMOVE));
        assertThat(harness.state().ctx().storedLeader()).as("a pulled committed leader outside the applied roster is skipped on entry")
                  .isEqualTo(none());
        assertThat(changes).as("nothing names the outsider").doesNotContain(some(OUTSIDER));
    }

    /// The pull half of ROW 2 (the view-write pull): every sequenced `Passive` view write re-runs the pull, and the
    /// same one roster check refuses the outsider's record there.
    @Test
    void removedLeader_viewWritePullSkipsCommittedLeaderAbsentFromAppliedRoster() {
        removedOldLeaderInPassive();
        kv.set(some(LeaderCommitted.leaderCommitted(OUTSIDER, N + 1)));
        OnDrainer.dispatch(harness,
                           new ClusterFsmEvent.NodeAdded(PEER_2, List.of(PEER_2, PEER_3, OUTSIDER), seq()));
        assertThat(harness.state().ctx().storedLeader()).as("a pulled committed leader outside the applied roster is skipped on a view write")
                  .isEqualTo(none());
        assertThat(changes).as("nothing names the outsider").doesNotContain(some(OUTSIDER));
    }

    /// The replacement is in the stored view and the applied roster when the old leader, now `Passive`, admits it, so the
    /// base admits it too: a row built on it fails only on what happens after the admission.
    private void replacementAdmittedInPassive() {
        removedOldLeaderInPassive();
        OnDrainer.dispatch(harness,
                           new ClusterFsmEvent.NodeAdded(REPLACEMENT, List.of(REPLACEMENT, PEER_2, PEER_3), seq()));
        commitLeaderOnDrainer(harness, REPLACEMENT, N + 1);
        assertThat(harness.state().ctx().currentLeader()).as("instrument: Passive admitted the replacement")
                  .isEqualTo(some(REPLACEMENT));
        changes.clear();
    }

    /// The t5 diag order at the state-machine level: `Led(OLD_LEADER)` at N over a stored transport view that holds the
    /// outsider but never the replacement; the add applies (`votersChanged`); the remove applies (`PassiveDirectory`).
    private void removedOldLeaderInPassive() {
        startDormant();
        OnDrainer.dispatch(harness, new ClusterFsmEvent.QuorumEstablished());
        OnDrainer.dispatch(harness,
                           new ClusterFsmEvent.NodeAdded(OLD_LEADER,
                                                         List.of(OLD_LEADER, PEER_2, PEER_3, OUTSIDER),
                                                         seq()));
        OnDrainer.dispatch(harness, new LeaderElectionEvents.ConsensusReady());
        commitLeaderOnDrainer(harness, OLD_LEADER, N);
        assertThat(harness.state()).as("instrument: the old leader leads at N")
                  .isInstanceOf(LeaderElectionState.Led.class);
        var ctx = harness.state().ctx();

        OnDrainer.run(ctx, () -> ctx.installVoters(ROSTER_AFTER_ADD));
        OnDrainer.dispatch(harness, new PassiveDirectory(ROSTER_AFTER_REMOVE));
        assertThat(harness.state()).as("instrument: the applied removal moved the old leader to Passive")
                  .isInstanceOf(LeaderElectionState.Passive.class);
        assertThat(ctx.isEligible(REPLACEMENT)).as("instrument: the replacement is in the applied roster").isTrue();
        assertThat(ctx.isEligible(OUTSIDER)).as("instrument: the outsider is not in the applied roster").isFalse();
        assertThat(ctx.currentTopology()).as("instrument: the stored view lacks the replacement")
                  .doesNotContain(REPLACEMENT);
    }

    private void startDormant() {
        var router = MessageRouter.mutable();

        router.addRoute(LeaderChange.class, this::record);
        harness = FsmTestHarness.<LeaderElectionState, ClusterFsmEvent> harness("leader-admission-applied-roster-test",
                                                                                fsm -> context(fsm, router).dormant());
    }

    private void record(LeaderChange change) {
        changes.add(change.leaderId());
    }

    private LeaderElectionContext context(Fsm<LeaderElectionState, ClusterFsmEvent> fsm, MessageRouter router) {
        LeaderProposalHandler neverSettling = (_, _) -> promise();

        return new LeaderElectionContext(fsm,
                                         OLD_LEADER,
                                         some(neverSettling),
                                         ORIGINAL_ROSTER,
                                         router,
                                         LONG,
                                         LONG,
                                         LONG,
                                         LONG,
                                         LeaderElectionDefaults.DEFAULT_STUCK_ELECTION_THRESHOLD,
                                         LeaderElectionDefaults.DEFAULT_JITTER_SOURCE,
                                         LeaderElectionDefaults.DEFAULT_RABIA_TERM_SUPPLIER,
                                         () -> true,
                                         kv::get,
                                         LONG,
                                         LONG);
    }
}
