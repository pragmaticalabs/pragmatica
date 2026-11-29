// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.A;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.ID;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.KIND;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.T0;

/// E4-1, the key derivation (#3413 P13a, lane A): `derive(t)` is total and yields `none`, with ZERO reads made, unless every clause holds. Reds:
/// T2 (token 0), T3 (tenure 0), R15 rows 8, 9, 10 (a)/(b), 20, and the size red of E4-8.
///
/// Each red is a PAIR: the real assertion, `@Disabled` until the E4 core lands (lane B), and a `_today` tripwire that asserts today's behaviour
/// (nothing is read, submitted or derived, with a valid started head as the control) and goes red when the core lands, which is the signal to enable
/// the real test and delete the tripwire. Source of every row: design-3413/frozen/E4-redesign-r2 memo :183-260 and redesign-r5 :756-781.
class DrainE4DeriveTest {
    private static final String ENABLE = "E4-1 landed: enable DrainE4DeriveTest's real tests, delete the _today tripwires";

    private DrainE4World world;

    @BeforeEach
    void setUp() {
        world = DrainE4World.drainE4World();
    }

    @AfterEach
    void tearDown() {
        world.ctm().deactivate();
    }

    // ---- control: a valid started head derives a key ----

    @Disabled("lane B: enable with E4-1 (deriveKey)")
    @Test
    void deriveKey_validStartedEntry_yieldsTheFiveComponentKey() {
        world.activate();
        world.startedHead(T0, KIND, ID);

        var key = world.ctm().deriveKey(A);

        assertThat(key.isPresent()).as("the control: a started entry with a token, a pair, a committed source and its kind derives").isTrue();
        key.onPresent(k -> assertThat(k).isEqualTo(new ClusterTopologyManagerRecord.E4Key(world.ctm().drainTenure(),
                                                                                           T0,
                                                                                           SourceName.DEFAULT,
                                                                                           KIND,
                                                                                           ID)));
        assertThat(world.reads()).as("deriving reads nothing").isEmpty();
    }

    // ---- T2: token 0 ----

    @Disabled("lane B: enable with E4-1; mutation: drop the processToken != 0 clause")
    @Test
    void deriveKey_startedEntryWithTokenZero_noneAndNoReadOrSubmitInTenTicks() {
        world.activate();
        world.startedHead(0L, KIND, ID);

        world.ticks(10);

        assertThat(world.ctm().deriveKey(A).isPresent()).as("T2: a hand-built started entry with token 0 derives no key").isFalse();
        assertThat(world.reads()).as("T2: zero instanceStatus calls").isEmpty();
        assertThat(world.terminatedSubmits()).as("T2: zero TERMINATED submits").isEmpty();
    }

    @Test
    void deriveKey_startedEntryWithTokenZero_today_nothingHappens() {
        world.activate();
        world.assertUnwiredToday(ENABLE + " (T2)");
    }

    // ---- T3: tenure 0 ----

    @Disabled("lane B: enable with E4-1; mutation: drop the e != 0 clause")
    @Test
    void deriveKey_tenureZero_noneAndCallerIvInvokedDirectlyReadsNothing() {
        world.startedHead(T0, KIND, ID);

        world.tick();

        assertThat(world.ctm().drainTenure()).as("T3: the manager was never activated").isZero();
        assertThat(world.ctm().deriveKey(A).isPresent()).as("T3: tenure 0 derives no key").isFalse();
        assertThat(world.reads()).as("T3: zero calls, caller (iv) invoked directly with the manager inactive").isEmpty();
    }

    @Test
    void deriveKey_tenureZero_today_nothingHappens() {
        world.assertUnwiredToday(ENABLE + " (T3)");
    }

    // ---- rows 8, 9, 10, 20: the other clauses of E4-1 ----

    @Disabled("lane B: enable with E4-1; mutation: read at sourceOf(A) (its DEFAULT fallback)")
    @Test
    void deriveKey_row8_committedSourceEmpty_noReadAtTheDefaultSource() {
        world.activate();
        world.startedHead(T0, KIND, ID);
        world.committedSource(Option.none());

        world.ticks(2);

        assertThat(world.reads()).as("row 8: zero instanceStatus calls").isEmpty();
        assertThat(world.ctm().deriveKey(A).isPresent()).isFalse();
    }

    @Test
    void deriveKey_row8_today_nothingHappens() {
        world.activate();
        world.assertUnwiredToday(ENABLE + " (row 8)");
    }

    @Disabled("lane B: enable with E4-1; mutation: drop the kind comparison")
    @Test
    void deriveKey_row9_reportedKindDiffersFromTheSourcesKind_noRead() {
        world.activate();
        world.startedHead(T0, "aws", ID);

        world.ticks(2);

        assertThat(world.reads()).as("row 9: zero calls, a host's cloud id under another source's kind").isEmpty();
    }

    @Test
    void deriveKey_row9_today_nothingHappens() {
        world.activate();
        world.assertUnwiredToday(ENABLE + " (row 9)");
    }

    @Disabled("lane B: enable with E4-1; mutation: read the node's hostname as a default id")
    @Test
    void deriveKey_row10a_startedEntryWithoutReported_noRead() {
        world.activate();
        world.startedHeadWithoutPair();

        world.ticks(2);

        assertThat(world.reads()).as("row 10 (a): zero calls, an old-shape pong carries no pair").isEmpty();
    }

    @Disabled("lane B: enable with E4-1; mutation: drop the started clause")
    @Test
    void deriveKey_row10b_unstartedEntryCarryingReported_noRead() {
        world.activate();
        world.unstartedHeadWithPair();

        world.ticks(2);

        assertThat(world.reads()).as("row 10 (b): zero calls, an unstarted entry is not read").isEmpty();
        assertThat(world.ctm().deriveKey(A).isPresent()).isFalse();
    }

    @Test
    void deriveKey_row10_today_nothingHappens() {
        world.activate();
        world.assertUnwiredToday(ENABLE + " (row 10 (a), (b))");
    }

    @Disabled("lane B: enable with E4-1; mutation: write the gate as 'differs' (unknown is not different)")
    @Test
    void deriveKey_row20_theSeamAnswersNoKindForTheSource_noRead() {
        world.activate();
        world.startedHead(T0, KIND, ID);
        world.sourceKind(Causes.cause("no provider kind registered for the source").<String>result());

        world.ticks(2);

        assertThat(world.reads()).as("row 20: zero calls, an unknown kind is not a kind that differs").isEmpty();
    }

    @Test
    void deriveKey_row20_today_nothingHappens() {
        world.activate();
        world.assertUnwiredToday(ENABLE + " (row 20)");
    }

    // ---- the size red (E4-8) ----

    @Disabled("lane B: enable with E4-8 (M4); mutation: drop the clear of the sightings or of the issue map from activate (each is red on size only)")
    @Test
    void activate_withAReadInFlight_theSightingSetAndTheIssueMapAreBothEmpty() {
        world.activate();
        world.startedHead(T0, KIND, ID);
        world.answerFound(InstanceStatus.RUNNING, false);
        world.tick();
        world.answerHeld();
        world.heldTick();
        assertThat(world.ctm().e4Sightings()).as("the control: the Found(running) tick wrote one sighting").hasSize(1);
        assertThat(world.ctm().e4Issues()).as("the control: the held read left one marker for A").containsOnlyKeys(A);

        world.reactivate();

        assertThat(world.ctm().e4Sightings()).as("size red: activate clears the set before tenure.begin, with a read in flight").isEmpty();
        assertThat(world.ctm().e4Issues()).as("size red (M4): activate clears the issue map before tenure.begin, with a read in flight").isEmpty();
    }

    @Test
    void activate_sightingSetAndIssueMap_today_stayEmptyBecauseNothingWritesThem() {
        world.activate();
        world.startedHead(T0, KIND, ID);
        world.answerFound(InstanceStatus.RUNNING, false);

        world.tick();

        assertThat(world.ctm().e4Sightings()).as("E4 is unwired: no sighting is written. It writes now: " + ENABLE + " (the size red)").isEmpty();
        assertThat(world.ctm().e4Issues()).as("E4 is unwired: no marker is put. It marks now: " + ENABLE + " (the size red)").isEmpty();
    }
}
