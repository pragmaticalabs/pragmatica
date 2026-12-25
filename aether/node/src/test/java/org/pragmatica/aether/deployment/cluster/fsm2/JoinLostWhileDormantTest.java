// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.Set;

import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;


/// #4049, quorum flap: a core departs, the leader's FSM goes Dormant, and the core's return (`NodeJoined`) arrives before the FSM is activated
/// again, so it is dropped. The `Rebuild` snapshot carries the admission and the core view, not the join. The instance the core lost comes back
/// without an operator, but only once the core has been listed for `AbsenceBounds#coreSuspicion` (264.6 s with these bounds).
/// This test pins the healing, not the time: the wait is read from the bounds, and the seconds above are calculated from them, not measured.
/// Since #4509 a core that answers the new leader's ping does not wait that long; the answer tests pin that path and its limits.
class JoinLostWhileDormantTest {
    private static final Set<NodeId> ALL_CORES = Set.of(CORE_1, CORE_2, CORE_3);
    private static final long TOKEN_2 = 0x2222L;
    private static final long OTHER_TOKEN_2 = 0x2223L;
    private static final long TICK_MS = 30_000L;
    private static final long FLAP_TEST_BOUND_MS = 60_000L;
    private static final SliceDesiredKey LOST_GOAL = new SliceDesiredKey(CORE_2, ORDERS);

    /// Three cores with one ACTIVE instance each. core-2 is removed by the active leader; the leader goes Dormant; core-2, the same process and
    /// still running its instance, returns and its join is dropped; the leader is activated again and lists core-2.
    private static MbWorld returnedWhileDormant() {
        var w = MbWorld.world(CORE_1, CORE_2, CORE_3);

        admitWithInstance(w, CORE_1, 0x1111L);
        admitWithInstance(w, CORE_2, TOKEN_2);
        admitWithInstance(w, CORE_3, 0x3333L);
        w.target(ORDERS, 3, "CORE_ONLY")
         .seams(s -> s.withCoreView(Option.some(ALL_CORES)))
         .activate()
         .refreshSeams(s -> s.withCoreView(Option.some(Set.of(CORE_1, CORE_3))));
        w.h.deliver(new ClusterInput.NodeRemoved(CORE_2));
        assertThat(w.recordOf(CORE_2).map(NodeDepartureValue::state)).isEqualTo(Option.some(DepartureState.DEPARTED));
        w.h.deliver(new ClusterInput.Deactivate());
        w.h.deliver(new ClusterInput.NodeJoined(CORE_2, w.admissionOf(CORE_2)));
        w.h.seedQuietly(new SliceObservedKey(CORE_2, ORDERS),
                        row(SliceObservedState.ACTIVE, 2L, gen(1), process(TOKEN_2)));
        w.seams(s -> s.withCoreView(Option.some(ALL_CORES))).activate();
        assertThat(w.h.isActive()).isTrue();
        assertThat(w.present(LOST_GOAL)).as("the departure removed core-2's goal, and the rebuild does not restore it")
                  .isFalse();

        return w;
    }

    private static void admitWithInstance(MbWorld w, NodeId node, long token) {
        w.admit(node, token);
        w.directive(node,
                    ActivationDirectiveValue.core())
         .instance(node,
                   ORDERS,
                   SliceGoal.ACTIVE,
                   SliceObservedState.ACTIVE,
                   gen(1),
                   token);
    }

    // Red when: a core whose join was dropped while the FSM was Dormant is never placed on again, or is placed on before it was listed for
    // coreSuspicion (a Rebuild seed alone promoted it, D-4 (ii)).
    @Test
    void joinDroppedWhileDormant_instanceIsPlacedAgain_onlyAfterCoreSuspicion() {
        var w = returnedWhileDormant();
        var suspicionMs = ms(w.h.settings.bounds().coreSuspicion());

        w.h.advance(FLAP_TEST_BOUND_MS);
        assertThat(w.present(LOST_GOAL)).as("no goal 60 s after the rebuild").isFalse();
        w.h.advance(suspicionMs - FLAP_TEST_BOUND_MS - 1L);
        assertThat(w.present(LOST_GOAL)).as("no goal just before coreSuspicion (%s ms)", suspicionMs).isFalse();
        w.h.advance(TICK_MS + 1L);
        assertThat(w.present(LOST_GOAL)).as("a goal within one tick after coreSuspicion (%s ms)", suspicionMs).isTrue();
    }

    // Red when: the join itself no longer places the lost instance, so the wait above is not caused by the dropped join.
    @Test
    void joinDeliveredAfterRebuild_instanceIsPlacedAtOnce() {
        var w = returnedWhileDormant();

        w.h.deliver(new ClusterInput.NodeJoined(CORE_2, w.admissionOf(CORE_2)));
        assertThat(w.present(LOST_GOAL)).as("a goal with no time elapsed").isTrue();
    }

    private static ClusterInput answer(MbWorld w, long incarnation) {
        return new ClusterInput.CoreAnswered(CORE_2, TOKEN_2, incarnation, w.h.seams);
    }

    // Red when: a core that answered this leader's ping after Rebuild still waits for coreSuspicion (#4509).
    @Test
    void coreAnswering_afterRebuild_isJoinedAtOnce() {
        var w = returnedWhileDormant();

        w.h.deliver(answer(w, w.h.model().incarnation()));
        assertThat(w.present(LOST_GOAL)).as("a goal with no time elapsed").isTrue();
    }

    // Red when: the answer of one core joins another listed core too, so a core that died while listed is counted without answering.
    @Test
    void listedCore_thatNeverAnswers_isNotJoinedByTheAnswersOfOthers() {
        var w = returnedWhileDormant();
        var incarnation = w.h.model().incarnation();

        w.h.deliver(new ClusterInput.CoreAnswered(CORE_1, 0x1111L, incarnation, w.h.seams));
        w.h.deliver(new ClusterInput.CoreAnswered(CORE_3, 0x3333L, incarnation, w.h.seams));
        w.h.advance(FLAP_TEST_BOUND_MS);
        assertThat(w.present(LOST_GOAL)).as("core-2 answered nothing").isFalse();
    }

    // Red when: an answer queued under an earlier activation joins a core in the current one.
    @Test
    void answerOfAnEarlierActivation_isIgnored() {
        var w = returnedWhileDormant();

        w.h.deliver(answer(w, w.h.model().incarnation() - 1));
        w.h.advance(FLAP_TEST_BOUND_MS);
        assertThat(w.present(LOST_GOAL)).isFalse();
    }

    // Red when: an answer that arrives before the core is listed leaves something behind that either joins it unlisted or blocks a later answer.
    @Test
    void answerBeforeTheListing_isNotUsedUp() {
        var w = returnedWhileDormant();

        w.refreshSeams(s -> s.withCoreView(Option.some(Set.of(CORE_1, CORE_3))));
        w.h.deliver(answer(w, w.h.model().incarnation()));
        assertThat(w.present(LOST_GOAL)).as("an answer from an unlisted core joins nothing").isFalse();
        w.refreshSeams(s -> s.withCoreView(Option.some(ALL_CORES)));
        w.h.deliver(answer(w, w.h.model().incarnation()));
        assertThat(w.present(LOST_GOAL)).as("the answer after the listing joins it").isTrue();
    }

    // Red when: a pong that carries no boot token is taken as the core's own answer.
    @Test
    void answerWithoutABootToken_isIgnored() {
        var w = returnedWhileDormant();

        w.h.deliver(new ClusterInput.CoreAnswered(CORE_2, 0L, w.h.model().incarnation(), w.h.seams));
        w.h.advance(FLAP_TEST_BOUND_MS);
        assertThat(w.present(LOST_GOAL)).isFalse();
    }

    // Red when: a core that is draining is joined by its answer, so the departure of a core that is about to exit is superseded. Once the core no
    // longer drains, its next answer joins it.
    @Test
    void answerOfADrainingCore_joinsNothing_untilTheDrainEnds() {
        var w = returnedWhileDormant();

        w.refreshSeams(s -> s.withDraining(Set.of(CORE_2)));
        w.h.deliver(answer(w, w.h.model().incarnation()));
        assertThat(w.h.model().isDeparted(CORE_2)).as("draining: its departure stands").isTrue();
        w.refreshSeams(s -> s.withDraining(Set.of()));
        assertThat(w.h.model().isDeparted(CORE_2)).as("control: the end of the drain alone joins nothing").isTrue();
        w.h.deliver(answer(w, w.h.model().incarnation()));
        assertThat(w.h.model().isDeparted(CORE_2)).as("no longer draining: joined by its answer").isFalse();
    }

    // Red when: an answer that carries another token than the one the model holds for the core joins the core or replaces that token; or when such
    // an answer stops the window from joining the core.
    @Test
    void answerWithAnotherTokenThanTheKnownOne_joinsAndTeachesNothing_andTheWindowDecides() {
        var w = returnedWhileDormant();

        w.h.deliver(new ClusterInput.CoreAnswered(CORE_2, OTHER_TOKEN_2, w.h.model().incarnation(), w.h.seams));
        assertThat(w.h.model().isDeparted(CORE_2)).as("not joined").isTrue();
        assertThat(knownToken(w)).as("the known token stands").isEqualTo(TOKEN_2);
        w.h.advance(ms(w.h.settings.bounds().coreSuspicion()) + TICK_MS);
        assertThat(w.h.model().isDeparted(CORE_2)).as("joined by the completed window").isFalse();
        assertThat(w.present(LOST_GOAL)).as("and placed on again").isTrue();
    }

    // Red when: a token the model does not have is not learned from the answer, so the departure record of another process reads as the answering
    // core's own.
    @Test
    void answerWithAToken_whileNoneIsKnown_isLearned_andJoinsTheAnsweringProcess() {
        var w = returnedWhileDormant();

        w.h.deliver(new ClusterInput.Deactivate());
        w.h.admissions.put(CORE_2, Admission.UNKNOWN);
        w.activate();
        assertThat(knownToken(w)).as("control: no token is known").isZero();
        w.h.deliver(new ClusterInput.CoreAnswered(CORE_2, OTHER_TOKEN_2, w.h.model().incarnation(), w.h.seams));
        assertThat(knownToken(w)).as("learned").isEqualTo(OTHER_TOKEN_2);
        assertThat(w.recordOf(CORE_2).map(NodeDepartureValue::state)).isEqualTo(Option.some(DepartureState.ADMITTED));
        assertThat(w.recordOf(CORE_2).map(record -> record.process().bootToken())).as("admitted as the answering process")
                                                                                  .isEqualTo(Option.some(OTHER_TOKEN_2));
    }

    private static long knownToken(MbWorld w) {
        return w.h.model().admissions.get(CORE_2)
                                     .or(Admission.UNKNOWN)
                                     .token();
    }
}
