// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.cli.cluster.ApplyCommitRecovery.ClusterConfigView;
import org.pragmatica.aether.cli.cluster.ApplyCommitRecovery.Verb;
import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;

/// 4.6: exactly one verb is usable once the cluster can be read, for every place a crash can leave the commit.
class ApplyCommitRecoveryTest {
    private static final ClusterName CLUSTER = ClusterName.clusterName("recovery-test").unwrap();
    private static final long STORED = 5;
    private static final String HASH = "hash-desired";

    private static ApplyState ledgerIn(ApplyPhase phase) {
        return ledgerIn(phase, HASH);
    }

    private static ApplyState ledgerIn(ApplyPhase phase, String configHash) {
        var base = ApplyStateFixtures.state(CLUSTER);

        return ApplyState.applyState(base.applyId(), CLUSTER, configHash, STORED, base.startedAt(), phase, List.of(), List.of(), List.of(), List.of(), List.of());
    }

    /// What the cluster says: the three outcomes of the commit request, plus unreadable.
    private static final ClusterConfigView COMMITTED = new ClusterConfigView(HASH, STORED + 1);
    private static final ClusterConfigView UNMOVED = new ClusterConfigView("hash-previous", STORED);
    private static final ClusterConfigView MOVED_BY_OTHER = new ClusterConfigView("hash-other", STORED + 3);

    /// c1 (COMMITTING durable, request not sent), c2 (sent, outcome unknown), c3 (committed, reply lost) and c4 (committed,
    /// COMMITTED write failed) all leave the LEDGER at COMMITTING; c5 (COMMITTED durable) leaves it at COMMITTED. The
    /// cluster's answer is what tells them apart.
    @Test
    void crashAtEachCommittingStep_exactlyOneVerbUsable() {
        var cells = new java.util.LinkedHashMap<String, ApplyCommitRecovery.Decision>();

        for (var step : List.of("c1", "c2", "c3", "c4")) {
            cells.put(step + " committed", ApplyCommitRecovery.decide(ledgerIn(ApplyPhase.COMMITTING), Option.some(COMMITTED)));
            cells.put(step + " unmoved", ApplyCommitRecovery.decide(ledgerIn(ApplyPhase.COMMITTING), Option.some(UNMOVED)));
            cells.put(step + " moved-by-other", ApplyCommitRecovery.decide(ledgerIn(ApplyPhase.COMMITTING), Option.some(MOVED_BY_OTHER)));
        }

        for (var outcome : List.of(COMMITTED, UNMOVED, MOVED_BY_OTHER)) {
            cells.put("c5 " + outcome.configHash(), ApplyCommitRecovery.decide(ledgerIn(ApplyPhase.COMMITTED), Option.some(outcome)));
        }

        cells.forEach((cell, decision) -> assertThat(decision.usable()).as(cell).hasSize(1));
    }

    @Test
    void committedProof_resumeFinalises_rollbackRefused() {
        var decision = ApplyCommitRecovery.decide(ledgerIn(ApplyPhase.COMMITTING), Option.some(COMMITTED));

        assertThat(decision.usable()).containsExactly(Verb.RESUME);
        assertThat(decision.phase()).isEqualTo(ApplyPhase.COMMITTED);
    }

    @Test
    void unmovedConfig_resumeRetriesTheCommit_rollbackWaitsForADefinitiveAnswer() {
        var decision = ApplyCommitRecovery.decide(ledgerIn(ApplyPhase.COMMITTING), Option.some(UNMOVED));

        assertThat(decision.usable()).containsExactly(Verb.RESUME);
        assertThat(decision.phase()).isEqualTo(ApplyPhase.COMMITTING);
        assertThat(decision.explanation()).contains("may still land");
    }

    /// The B1 wedge of draft 2: resume refused on a moved version, the commit retry fenced, rollback refused while
    /// COMMITTING. Moved by another: not committed and never can be, so rollback opens and resume closes.
    @Test
    void committingUnresolved_versionMoved_rollbackAllowed() {
        var decision = ApplyCommitRecovery.decide(ledgerIn(ApplyPhase.COMMITTING), Option.some(MOVED_BY_OTHER));

        assertThat(decision.usable()).containsExactly(Verb.ROLLBACK);
        assertThat(decision.phase()).isEqualTo(ApplyPhase.ABORTED);
        assertThat(decision.explanation()).contains("moved");
    }

    /// The same config hash is only a commit when the version advanced: an unchanged version means nobody moved the config.
    @Test
    void sameHashButTheVersionDidNotAdvance_isNotCommitted() {
        var decision = ApplyCommitRecovery.decide(ledgerIn(ApplyPhase.COMMITTING), Option.some(new ClusterConfigView(HASH, STORED)));

        assertThat(decision.usable()).containsExactly(Verb.RESUME);
        assertThat(decision.phase()).isEqualTo(ApplyPhase.COMMITTING);
    }

    @Test
    void unreadableCluster_noVerbProceeds_andTheLedgerIsNotMoved() {
        var decision = ApplyCommitRecovery.decide(ledgerIn(ApplyPhase.COMMITTING), Option.none());

        assertThat(decision.usable()).isEmpty();
        assertThat(decision.phase()).isEqualTo(ApplyPhase.COMMITTING);
        assertThat(decision.explanation()).contains("cannot determine the commit state").contains("retry");
    }

    @Test
    void definitiveRefusal_movesToAborted() {
        var aborted = ApplyCommitRecovery.afterDefinitiveRefusal(ledgerIn(ApplyPhase.COMMITTING));

        assertThat(aborted.phase()).isEqualTo(ApplyPhase.ABORTED);
        assertThat(ApplyCommitRecovery.decide(aborted, Option.none()).usable()).containsExactly(Verb.ROLLBACK);
    }

    @Test
    void abortedOpensRollbackOnly_whateverTheCluster() {
        for (var view : List.of(Option.some(COMMITTED), Option.some(UNMOVED), Option.<ClusterConfigView> none())) {
            assertThat(ApplyCommitRecovery.decide(ledgerIn(ApplyPhase.ABORTED), view).usable()).containsExactly(Verb.ROLLBACK);
        }
    }

    @Test
    void ordinaryPhases_bothVerbs_exceptRollingBack_whichFinishesWithRollback() {
        assertThat(ApplyCommitRecovery.decide(ledgerIn(ApplyPhase.RUNNING), Option.none()).usable()).isEqualTo(Set.of(Verb.RESUME, Verb.ROLLBACK));
        assertThat(ApplyCommitRecovery.decide(ledgerIn(ApplyPhase.PLANNED), Option.none()).usable()).isEqualTo(Set.of(Verb.RESUME, Verb.ROLLBACK));
        assertThat(ApplyCommitRecovery.decide(ledgerIn(ApplyPhase.ROLLING_BACK), Option.none()).usable()).containsExactly(Verb.ROLLBACK);
    }

    // ---------------------------------------------------------------- TimeSpan PR0 (#4059), R-TAG: a foreign ledger hash

    private static final String TS_PR0_LANE_B = "TS PR0 lane B: enable the @Disabled twin";

    /// The ledger hash shapes R-TAG calls incomparable: another tag, today's untagged SHA-256 hex, and the `hashCode` fallback.
    private static final List<String> FOREIGN_LEDGER_HASHES = List.of("c9:abc",
                                                                      "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08",
                                                                      "7f3a9c01");

    /// What the cluster returns once identity is a `b1:` digest: a tagged hash that differs from every foreign ledger hash.
    private static final String B1_VIEW_HASH = "b1:" + "ab".repeat(32);

    private static List<ClusterConfigView> movedAndUnmoved() {
        return List.of(new ClusterConfigView(B1_VIEW_HASH, STORED + 1), new ClusterConfigView(B1_VIEW_HASH, STORED));
    }

    /// Tripwire: today a foreign tag is compared as if it were an identity, so a moved version rolls back and an unmoved one
    /// resumes.
    @Test
    void decide_committing_foreignTag_isComparedToday_tripwire() {
        for (var ledgerHash : FOREIGN_LEDGER_HASHES) {
            var moved = ApplyCommitRecovery.decide(ledgerIn(ApplyPhase.COMMITTING, ledgerHash),
                                                   Option.some(new ClusterConfigView(B1_VIEW_HASH, STORED + 1)));
            var unmoved = ApplyCommitRecovery.decide(ledgerIn(ApplyPhase.COMMITTING, ledgerHash),
                                                     Option.some(new ClusterConfigView(B1_VIEW_HASH, STORED)));

            assertThat(moved.usable()).as(TS_PR0_LANE_B + " (moved, " + ledgerHash + ")").containsExactly(Verb.ROLLBACK);
            assertThat(unmoved.usable()).as(TS_PR0_LANE_B + " (unmoved, " + ledgerHash + ")").containsExactly(Verb.RESUME);
        }
    }

    /// R-TAG: a ledger hash that is not a `b1:` digest is incomparable. In `decideCommitting` it is a zero-verb cause checked
    /// before the `!moved` branch: no ROLLBACK, no RESUME, the ledger phase unchanged, and the reason names the tag.
    @Disabled("TS PR0 lane B")
    @Test
    void decide_committing_foreignTag_neverRollback() {
        for (var ledgerHash : FOREIGN_LEDGER_HASHES) {
            for (var view : movedAndUnmoved()) {
                var state = ledgerIn(ApplyPhase.COMMITTING, ledgerHash);
                var decision = ApplyCommitRecovery.decide(state, Option.some(view));
                var cell = ledgerHash + " vs version " + view.configVersion();

                assertThat(decision.usable()).as(cell).doesNotContain(Verb.ROLLBACK, Verb.RESUME);
                assertThat(decision.phase()).as(cell).isEqualTo(state.phase());
                assertThat(decision.explanation()).as(cell).contains("b1:");
            }
        }
    }
}
