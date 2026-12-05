// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager.DrainAttestRefusal;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Input;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Transition;
import org.pragmatica.consensus.drain.DrainEnd;
import org.pragmatica.consensus.drain.EndCause;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.A;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.B;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.ID;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.KIND;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.T0;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.T1;
import static org.pragmatica.testing.PollUntil.pollUntil;

/// E5, the operator's attestation of a running drain (#3413 P14a, Q5): R11 arms 1-3 (memo r5:722-728) at the manager, the entry-and-commit
/// double check of r5:594-595, and the rows the route's contract adds (any open entry, leader only, an unwired liveness refuses, the audit warning).
/// R11's fourth arm (the forced `clear-unconfirmed` stays node-scoped) is P14b's.
class DrainE5AttestTest {
    private static final String OPERATOR = "alice";
    private DrainE4World world;

    @BeforeEach
    void setUp() {
        world = DrainE4World.drainE4World();
        world.activate();
        world.startedHeadWithAnUnstartedEntryBehind(T0, KIND, ID);
    }

    @AfterEach
    void tearDown() {
        world.ctm().deactivate();
    }

    // ---- R11 (memo r5:722-728) ----

    /// R11 arm 1: A restarted, the leader recorded T1 for it, SWIM shows it healthy: `tokenOf(A) = T1` is KNOWN_DIFFERENT from the entry's T0, so
    /// the route accepts and submits E5, and the ledger answers `[B]` with `DrainEnd(A, ATTESTED, authorized=true)`.
    @Test
    void r11Arm1_nodeShownLiveUnderAnotherProcess_attested() {
        world.shownLive(T1);

        var outcome = world.ctm().attestDrain(A, OPERATOR).await();

        assertThat(outcome.isSuccess()).as("R11 arm 1 (memo r5:722-724): accepted: %s", outcome).isTrue();
        assertThat(world.submits()).as("R11 arm 1: one E5 input").containsExactly(DrainE4World.attestedEntryOfA(T0));
        var next = ((Transition.Next) DrainLedger.apply(world.ledger(), world.submits().getFirst()).unwrap()).next();

        assertThat(next.queue()).as("R11 arm 1: the ledger reads [B]").extracting(OpenDrain::target).containsExactly(B);
        assertThat(next.ends()).singleElement().satisfies(end -> {
            assertThat(end.target()).isEqualTo(A);
            assertThat(end.cause()).isEqualTo(EndCause.ATTESTED);
            assertThat(end.authorized()).isTrue();
        });
    }

    /// R11 arm 2 (control): `tokenOf(A) = T0`, the entry's own process, shown live: refused, nothing submitted.
    @Test
    void r11Arm2_nodeShownLiveUnderTheEntrysToken_refused() {
        world.shownLive(T0);

        assertRefusedAsLive("R11 arm 2 (memo r5:724-725)");
    }

    /// R11 arm 3 (control): `tokenOf(A) = 0` (a leader that recorded none, BT:46-49) is UNKNOWN, not KNOWN_DIFFERENT: refused, nothing submitted.
    @Test
    void r11Arm3_nodeShownLiveWithNoRecordedToken_refused() {
        world.shownLive(0L);

        assertRefusedAsLive("R11 arm 3 (memo r5:725)");
    }

    // ---- r5:594-595: at entry AND at commit ----

    /// The entry check passes (A not shown live), then A shows life under its own process before the submit: the commit-time check refuses.
    @Test
    void shownLiveBetweenEntryAndCommit_refused() {
        world.notShownLive();
        world.onLivenessAsked(() -> world.onLivenessAsked(() -> world.shownLive(T0)));

        assertRefusedAsLive("r5:594-595 (the second check, at commit)");
        assertThat(world.livenessAsks()).as("the check is asked at entry and again at commit").isEqualTo(2L);
    }

    /// The statement is about one entry: an entry replaced between the two checks (a new one for A, here another process token) is another statement, so
    /// nothing is submitted and the refusal says the drain changed.
    @Test
    void entryReplacedBetweenEntryAndCommit_refusedChanged() {
        world.notShownLive();
        world.onLivenessAsked(() -> world.replaceEntry(T1));

        assertRefusedWith(world.ctm().attestDrain(A, OPERATOR).await(), DrainAttestRefusal.Changed.class);
        assertThat(world.submits()).as("nothing submitted for a replaced entry").isEmpty();
    }

    // ---- P14c (v3898 F3): a 200 means the entry attested at commit is the entry the ledger ended ----

    /// Positive control for the harness below: with no replacement the applied submit ends A as ATTESTED and answers success, so the replacement tests
    /// below go red or green on the replacement and not on a double that applies nothing.
    @Test
    void appliedSubmit_withNoReplacement_endsTheAttestedEntry() {
        world.notShownLive();
        world.applyingSubmits();

        var outcome = world.ctm().attestDrain(A, OPERATOR).await();

        assertThat(outcome.isSuccess()).as("control: %s", outcome).isTrue();
        assertThat(world.ledger().fold(List::<OpenDrain> of, DrainLedger::queue)).extracting(OpenDrain::target).containsExactly(B);
    }

    /// The failure input: both checks pass on E1 (the started entry of A), then E1 ends and E2 (another attempt, the SAME process token) opens before the
    /// apply. The apply must refuse: E2 stays open, no end is recorded, and the route does not answer 200 (the refusal is the 409 `Changed`).
    @Test
    void entryReplacedAfterTheCommitCheck_refused_andTheNewEntryStaysOpen() {
        world.notShownLive();
        world.applyingSubmits();
        world.beforeApply(() -> world.reopenAsAnotherAttempt(T0));

        var outcome = world.ctm().attestDrain(A, OPERATOR).await();

        assertRefusedWith(outcome, DrainAttestRefusal.Changed.class);
        assertThat(world.submits()).as("the input reached the apply").hasSize(1);
        assertThat(world.ledger().fold(List::<OpenDrain> of, DrainLedger::queue)).as("E2 stays open").extracting(OpenDrain::target).contains(A);
        assertThat(world.ledger().fold(List::<DrainEnd> of, DrainLedger::ends)).as("nothing was ended").isEmpty();
    }

    /// The variant: E1 ends and no E2 opens before the apply. Nothing is ended, so the answer is not success.
    @Test
    void entryGoneAfterTheCommitCheck_notAnswered200() {
        world.notShownLive();
        world.applyingSubmits();
        world.beforeApply(world::endEntryOfA);

        var outcome = world.ctm().attestDrain(A, OPERATOR).await();

        assertThat(outcome.isFailure()).as("nothing was ended, so not a 200: %s", outcome).isTrue();
    }

    // ---- the route's contract (r5:586-588, Q5) ----

    /// Any open entry: an unstarted one is ended too.
    @Test
    void unstartedEntry_attested() {
        world.unstartedHeadWithPair();
        world.notShownLive();

        var outcome = world.ctm().attestDrain(A, OPERATOR).await();

        assertThat(outcome.isSuccess()).as("r5:586-588 any open entry: %s", outcome).isTrue();
        assertThat(world.submits()).containsExactly(DrainE4World.attestedEntryOfA(T0));
    }

    @Test
    void noOpenEntry_refusedNotHeld() {
        world.notShownLive();

        assertRefusedWith(world.ctm().attestDrain(DrainE4World.SELF, OPERATOR).await(), DrainAttestRefusal.NotHeld.class);
        assertThat(world.submits()).isEmpty();
    }

    @Test
    void notTheActiveLeader_refusedNotActive() {
        world.notShownLive();
        world.ctm().deactivate();

        assertRefusedWith(world.ctm().attestDrain(A, OPERATOR).await(), DrainAttestRefusal.NotActive.class);
        assertThat(world.submits()).isEmpty();
    }

    /// F2 (#3898 review): an unwired seam is never answered as a domain fact. The reader unset reads as an empty ledger, which would say "no open drain
    /// entry" about a drain that may well be open; the refusal names the missing seam instead.
    @Test
    void unsetLedgerReader_refusedSeamUnwired_notNotHeld() {
        var unwired = DrainE4World.drainE4WorldWithoutLedgerReader();

        unwired.activate();
        unwired.startedHead(T0, KIND, ID);
        try {
            assertRefusedWith(unwired.ctm().attestDrain(A, OPERATOR).await(), DrainAttestRefusal.SeamUnwired.class);
            assertThat(unwired.submits()).isEmpty();
        } finally {
            unwired.ctm().deactivate();
        }
    }

    /// The same invariant for the liveness seam: an unset liveness is not "the process is live".
    @Test
    void unwiredLiveness_refusedSeamUnwired_notProcessLive() {
        var unwired = DrainE4World.drainE4WorldWithoutLiveness();

        unwired.activate();
        unwired.startedHead(T0, KIND, ID);
        try {
            assertRefusedWith(unwired.ctm().attestDrain(A, OPERATOR).await(), DrainAttestRefusal.SeamUnwired.class);
            assertThat(unwired.submits()).isEmpty();
        } finally {
            unwired.ctm().deactivate();
        }
    }

    /// The audit warning names the operator and the node (Q5: the same shape as the forced clear's event), raised once the end committed. A refused
    /// statement raised nothing: the sink hands off in order, so when the committed statement's warning has arrived, a warning of the earlier refusal
    /// would already be in the list (the positive control: the list holds exactly the one warning, for the committed statement).
    @Test
    void attested_raisesTheAuditWarning_namingOperatorAndNode_andARefusalRaisesNone() {
        var raised = new CopyOnWriteArrayList<OperatorWarning>();

        world.ctm().setOperatorWarningSink(OperatorWarningSink.handingOffTo(raised::add));
        world.shownLive(T0);
        world.ctm().attestDrain(A, OPERATOR).await();
        world.shownLive(T1);
        world.ctm().attestDrain(A, "bob").await();

        var report = pollUntil(raised::size, size -> size >= 1, Duration.ofSeconds(5));

        assertThat(report.met()).as(report.describe("the audit warning")).isTrue();
        assertThat(raised).singleElement().satisfies(warning -> {
            assertThat(warning.code()).isEqualTo(OperatorWarningCode.DRAIN_ATTESTED);
            assertThat(warning.subject()).isEqualTo(A.id());
            assertThat(warning.message()).contains("bob").contains(A.id()).doesNotContain(OPERATOR);
        });
    }

    private void assertRefusedAsLive(String row) {
        var outcome = world.ctm().attestDrain(A, OPERATOR).await();

        assertRefusedWith(outcome, DrainAttestRefusal.ProcessLive.class);
        assertThat(world.submits()).as("%s: nothing submitted", row).isEmpty();
    }

    private static void assertRefusedWith(Result<Unit> outcome, Class<? extends DrainAttestRefusal> refusal) {
        assertThat(outcome.isFailure()).as("refused: %s", outcome).isTrue();
        outcome.onFailure(cause -> assertThat(cause).isInstanceOf(refusal));
    }
}
