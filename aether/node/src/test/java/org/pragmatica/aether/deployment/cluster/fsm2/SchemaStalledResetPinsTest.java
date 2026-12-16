// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.Set;

import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey.SchemaVersionKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaReach;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaVersionValue;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.SlFixtures.*;

/// CF-3 (I2: no automatic path re-dispatches a MIGRATING schema script without a fence), ported from the legacy engine's
/// `SchemaStalledResetGuardTest` and `SchemaStalledResetLeaderRaceTest` (#2584 P0, D01) before the legacy delete (#2768).
/// The reset of a lock-less MIGRATING record to PENDING (`Schemas.resetStalled`) is fsm2's only schema write and the only automatic
/// path that makes a MIGRATING script run again. It is a compare-and-set on the record read and a `LeaderTransaction` under the
/// leader record the FSM observed. The tests drive production order: the rebuild derives the reset, the real applier decides, the
/// committed notifications and the settlement come back to the FSM.
class SchemaStalledResetPinsTest {
    private static final String DATASOURCE = "ds";
    private static final SchemaVersionKey KEY = new SchemaVersionKey(DATASOURCE);
    private static final BlueprintId OWNER = blueprintId("org.example:app:1.0.0");
    private static final LeaderValue NEWER_LEADER = new LeaderValue(CORE_2, 2L);

    private static SchemaVersionValue record(SchemaStatus status, long updatedAt) {
        return new SchemaVersionValue(DATASOURCE, 1, "m1", status, "g:a:1", OWNER, 2, updatedAt, SchemaReach.MIGRATED);
    }

    private static SchemaVersionValue migrating() {
        return record(SchemaStatus.MIGRATING, FsmHarness.START_WALL);
    }

    private static SchemaVersionValue completed() {
        return record(SchemaStatus.COMPLETED, FsmHarness.START_WALL + 1L);
    }

    /// A stalled migration: MIGRATING with no lock (the migrating node died mid-flight), left by the previous leader, then a rebuild.
    private static FsmHarness stalledMigration(Set<SubmitKind> held) {
        var h = threeCores();

        h.seedQuietly(KEY, migrating());
        h.holdKinds = held;

        return h;
    }

    private static Option<SchemaStatus> committedStatus(FsmHarness h) {
        return h.store.get(KEY).map(value -> ((SchemaVersionValue) value).status());
    }

    private static ClusterEffect.Submit theReset(FsmHarness h) {
        return h.submits(SubmitKind.SCHEMA).getFirst();
    }

    /// The reset is applied (or refused) as the production applier would, and its settlement reaches the FSM.
    private static void applyTheReset(FsmHarness h) {
        var reset = theReset(h);

        h.settleHeld(reset, h.applyHeld(reset.correlationId()));
    }

    // CF-3 legacy reset_recordMovedSinceRead_refused. The migration completed between the read and the apply, and the FSM learned of
    // it before the verdict came back.
    // Red when: the reset stops being a compare-and-set on the record read (the COMPLETED record is overwritten with PENDING), or the
    // refused reset is sent again or dispatches a script (a re-run of a migration that already completed).
    @Test
    void reset_recordMovedSinceRead_refused_notResentAndNotDispatched() {
        var h = stalledMigration(Set.of(SubmitKind.SCHEMA));

        h.activate();
        assertThat(h.submits(SubmitKind.SCHEMA)).as("precondition: the reset was issued once").hasSize(1);
        h.seed(KEY, completed());
        h.drain();
        applyTheReset(h);

        assertThat(committedStatus(h)).as("the completed migration keeps its record").isEqualTo(Option.some(SchemaStatus.COMPLETED));
        assertThat(h.submits(SubmitKind.SCHEMA)).as("the refused reset is not sent again").hasSize(1);
        assertThat(h.effects(ClusterEffect.DispatchMigration.class)).as("no script is dispatched for a record that completed").isEmpty();
    }

    // CF-3 legacy reset_recordMovedSinceRead_refused, the mirror-lag arm: the committed move has not reached the FSM when the verdict
    // returns, so the refusal itself carries the new value.
    // Red when: a refused reset is resubmitted unchanged against a mirror that is stale (the blind resubmission of a moved draft), or
    // the committed record is overwritten.
    @Test
    void reset_recordMovedSinceRead_mirrorLags_refusalCorrectsTheMirror_notResent() {
        var h = stalledMigration(Set.of(SubmitKind.SCHEMA));

        h.activate();
        h.seedQuietly(KEY, completed());
        applyTheReset(h);

        assertThat(committedStatus(h)).as("the completed migration keeps its record").isEqualTo(Option.some(SchemaStatus.COMPLETED));
        assertThat(h.submits(SubmitKind.SCHEMA)).as("the refused reset is not sent again").hasSize(1);
        assertThat(h.effects(ClusterEffect.DispatchMigration.class)).as("no script is dispatched for a record that completed").isEmpty();
    }

    // CF-3 legacy reset_recordUnchanged_resetToPending, the positive control: with nothing racing it the reset lands and re-fires the
    // dispatch once, so the refusals above are the guard's doing and not a reset that never works.
    // Red when: the unraced reset does not commit PENDING, or does not dispatch exactly once.
    @Test
    void reset_recordUnchanged_resetToPending_dispatchedOnce() {
        var h = stalledMigration(Set.of());

        h.activate();

        assertThat(committedStatus(h)).isEqualTo(Option.some(SchemaStatus.PENDING));
        assertThat(h.submits(SubmitKind.SCHEMA)).as("one reset").hasSize(1);
        assertThat(h.effects(ClusterEffect.DispatchMigration.class)).as("the committed PENDING is the only dispatch")
                  .extracting(ClusterEffect.DispatchMigration::datasource)
                  .containsExactly(DATASOURCE);
    }

    // CF-3 legacy reset_newerLeaderCommitsAfterTheCheck_notAcceptedUnderTheNewLeader. The reset was built under the leader record the
    // FSM held; a newer leader commits before the verdict. The reset carries the record held at the check, the applier refuses it, and
    // the deposed FSM does not resubmit it under the newer leader's record (which the applier would accept).
    // Red when: the reset carries a leader record other than the one held at the check, or a refusal by a newer leader makes the node
    // resubmit the reset under that leader's record, so the reset lands from a node that is no longer leader. The refusal route is pinned by
    // its metric because a second guard (the flush's suspension) also stops the resubmission: the route is the first guard, and only its
    // outcome tells it from the second.
    @Test
    void reset_newerLeaderCommitsAfterTheCheck_notAcceptedUnderTheNewLeader() {
        var h = stalledMigration(Set.of(SubmitKind.SCHEMA));

        h.activate();
        var reset = theReset(h);

        assertThat(reset.transaction().leader()).as("the reset carries the record held at the check").isEqualTo(new LeaderValue(FsmHarness.SELF, 1L));
        h.commitLeader(NEWER_LEADER.leader(), NEWER_LEADER.viewSequence());
        h.drain();
        var verdict = h.applyHeld(reset.correlationId());

        assertThat(verdict).as("the applier refuses the deposed leader's reset").isInstanceOf(ClusterInput.Settlement.Refused.class);
        h.settleHeld(reset, verdict);

        assertThat(committedStatus(h)).as("the deposed leader's reset did not land").isEqualTo(Option.some(SchemaStatus.MIGRATING));
        assertThat(h.submits(SubmitKind.SCHEMA))
                  .as("no reset is sent under any leader record other than the one checked")
                  .allSatisfy(submit -> assertThat(submit.transaction().leader()).isEqualTo(reset.transaction().leader()));
        assertThat(h.effects(ClusterEffect.DispatchMigration.class)).as("no script is dispatched by a deposed leader").isEmpty();
        assertThat(outcomeCount(h, "refused_deposed")).as("the refusal is settled as a deposition: the reset is dropped, nothing is queued again").isEqualTo(1L);
        assertThat(outcomeCount(h, "refused_witness_stale")).as("never as a stale witness, which resubmits the reset under the new record").isZero();
    }

    private static long outcomeCount(FsmHarness h, String outcome) {
        return h.metricTotal("aether_deployment_fsm_submissions_total",
                             tags -> SubmitKind.SCHEMA.name().equals(tags.get("kind")) && outcome.equals(tags.get("outcome")));
    }

    // CF-3 legacy leader-race, the earlier arm: the newer leader's record is already observed when the reset reaches the flush, so
    // nothing is written at all (the legacy built the reset under the record read after the check).
    // Red when: a reset is submitted after the FSM observed a leader record that does not name this node.
    @Test
    void reset_newerLeaderObservedBeforeTheFlush_nothingIsSubmitted() {
        var h = stalledMigration(Set.of());

        h.deliverTogether(new ClusterInput.Activate(), new ClusterInput.LeaderObserved(NEWER_LEADER));

        assertThat(h.submits(SubmitKind.SCHEMA)).as("a node that observed a newer leader writes no reset").isEmpty();
        assertThat(h.effects(ClusterEffect.DispatchMigration.class)).isEmpty();
        assertThat(committedStatus(h)).isEqualTo(Option.some(SchemaStatus.MIGRATING));
    }
}
